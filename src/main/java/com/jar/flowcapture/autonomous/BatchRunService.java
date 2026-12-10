package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.FlowSession;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.library.FlowLibraryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs a ticket's worth of test cases back to back, unattended.
 *
 * One case at a time was still a person clicking Run, reading the result, resetting the phone
 * and clicking Run again — six times for the six cases a ticket produces. That is the clicking
 * this whole thing exists to remove.
 *
 * Each case gets its own flow, because each becomes its own generated test class. Between
 * cases the app is restarted: the drafted cases all begin "open the X tab from the home
 * screen", and a case that starts wherever the last one happened to stop would fail for
 * reasons that have nothing to do with the feature.
 *
 * Finished flows go to the library rather than to the repo. Writing six generated test classes
 * into somebody's automation repo unasked is not a batch run, it is a mess to clean up.
 */
@Slf4j
@Service
public class BatchRunService {

    /**
     * Long enough for a cold start and a session restore on a real device.
     *
     * Fields rather than constants so a test can turn them down: waiting twenty real seconds
     * per restart would make the batch tests slow enough that nobody runs them.
     */
    long settleTimeoutMs = 20_000;
    long settlePollMs = 1_000;

    private final AutonomousRunner runner;
    private final FlowSession flowSession;
    private final FlowLibraryService library;
    private final AppiumSessionService appium;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "autonomous-batch");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Batch batch;
    private volatile AtomicBoolean stopFlag;

    public BatchRunService(AutonomousRunner runner, FlowSession flowSession,
                           FlowLibraryService library, AppiumSessionService appium) {
        this.runner = runner;
        this.flowSession = flowSession;
        this.library = library;
        this.appium = appium;
    }

    /** @param report null while this case is still running or was never reached */
    public record CaseResult(String name, String state, AutonomousRunner.RunReport report) {
        public static final String WAITING = "waiting";
        public static final String RUNNING = "running";
        public static final String FINISHED = "finished";
        public static final String SKIPPED = "skipped";
    }

    public record Batch(boolean finished, Instant startedAt, List<CaseResult> cases,
                        List<AutonomousRunner.Turn> currentTurns) {
        public long passed() {
            return cases.stream()
                    .filter(c -> c.report() != null && c.report().outcome().isSuccess())
                    .count();
        }
    }

    public synchronized void start(List<RunnerTestCase> cases, TargetArea area,
                                   AutonomousRunner.Settings settings) {
        if (isRunning()) {
            throw new IllegalStateException("A batch is already running — stop it before starting another");
        }
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("There are no cases to run");
        }

        List<CaseResult> results = Collections.synchronizedList(new ArrayList<>());
        cases.forEach(c -> results.add(new CaseResult(c.name(), CaseResult.WAITING, null)));

        AtomicBoolean stop = new AtomicBoolean(false);
        stopFlag = stop;
        batch = new Batch(false, Instant.now(), List.copyOf(results), List.of());

        executor.submit(() -> runAll(cases, area, settings, results, stop));
    }

    private void runAll(List<RunnerTestCase> cases, TargetArea area,
                        AutonomousRunner.Settings settings, List<CaseResult> results,
                        AtomicBoolean stop) {
        Instant startedAt = batch.startedAt();
        for (int i = 0; i < cases.size(); i++) {
            RunnerTestCase testCase = cases.get(i);
            if (stop.get()) {
                markRemainingSkipped(results, i, startedAt);
                break;
            }

            // Not before the first case: the phone is wherever the person left it, and
            // restarting the app under them is a surprise. From the second case on, the
            // previous case left the app somewhere arbitrary and a reset is the only way the
            // next one starts where its steps assume.
            if (i > 0) restartApp();

            results.set(i, new CaseResult(testCase.name(), CaseResult.RUNNING, null));
            publish(results, List.of(), startedAt, false);

            RecordedFlow flow = flowSession.startNewFlow(testCase.name());
            flow.setTargetArea(area);
            flowSession.persistCurrentState();

            List<AutonomousRunner.Turn> live = Collections.synchronizedList(new ArrayList<>());
            AutonomousRunner.RunReport report;
            try {
                report = runner.run(testCase, settings, stop::get, turn -> {
                    live.add(turn);
                    publish(results, List.copyOf(live), startedAt, false);
                });
            } catch (Exception e) {
                log.warn("Case '{}' threw", testCase.name(), e);
                report = new AutonomousRunner.RunReport(AutonomousRunner.Outcome.MODEL_UNAVAILABLE,
                        "The case stopped unexpectedly: " + e.getMessage(), List.copyOf(live), 0);
            }

            results.set(i, new CaseResult(testCase.name(), CaseResult.FINISHED, report));
            archive();
            publish(results, List.copyOf(live), startedAt, false);
        }
        publish(results, List.of(), startedAt, true);
        log.info("Batch finished: {} of {} case(s) passed", batch.passed(), results.size());
    }

    /**
     * A case that fails must not take the rest of the batch with it.
     *
     * The point of running six cases unattended is finding out about all six. Stopping at the
     * first failure would make the batch no more useful than running them one at a time, which
     * is what this replaces.
     */
    private void markRemainingSkipped(List<CaseResult> results, int from, Instant startedAt) {
        for (int i = from; i < results.size(); i++) {
            results.set(i, new CaseResult(results.get(i).name(), CaseResult.SKIPPED, null));
        }
        publish(results, List.of(), startedAt, true);
    }

    private void restartApp() {
        try {
            appium.closeApp();
            appium.openApp();
            waitForAppToSettle();
        } catch (Exception e) {
            // Worth saying but not worth stopping for: the next case will fail its first step
            // and report that honestly, which is more informative than aborting the batch.
            log.warn("Could not restart the app between cases: {}", e.getMessage());
        }
    }

    /**
     * Waits for the restarted app to stop changing before the next case looks at it.
     *
     * Found by running a batch for real: a freshly opened app spends several seconds on a
     * splash and a session-restore spinner, and the agent — correctly — refuses to act on a
     * screen it cannot read, so every case after the first reported STUCK on a loading state.
     * The app was fine; it just had not finished starting.
     *
     * Settled means two reads in a row that match, which catches the common case of a screen
     * still animating. The timeout is deliberately generous and the fallback is to carry on
     * anyway: a slow start is a reason to wait longer, not to abandon the batch.
     */
    private void waitForAppToSettle() {
        String previous = null;
        long deadline = System.currentTimeMillis() + settleTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(settlePollMs);
                String now = appium.capturePageSource();
                if (now != null && now.equals(previous)) return;
                previous = now;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                // Still starting, most likely. Keep waiting rather than reading this as
                // the device being gone.
                log.debug("Page source unavailable while the app settles: {}", e.getMessage());
            }
        }
        log.warn("The app was still changing {}ms after restart — starting the next case anyway",
                settleTimeoutMs);
    }

    /** Keeps the finished flow, since the next case is about to replace the current one. */
    private void archive() {
        try {
            RecordedFlow flow = flowSession.requireCurrentFlow();
            if (flow.getSteps().isEmpty()) return;
            FlowLibraryService.SavedFlow saved = new FlowLibraryService.SavedFlow();
            saved.setFlow(flow);
            saved.setFinishedAt(Instant.now());
            library.save(saved);
        } catch (Exception e) {
            log.warn("Could not archive the finished case: {}", e.getMessage());
        }
    }

    private void publish(List<CaseResult> results, List<AutonomousRunner.Turn> turns,
                         Instant startedAt, boolean finished) {
        batch = new Batch(finished, startedAt, List.copyOf(results), turns);
    }

    public void stop() {
        AtomicBoolean stop = stopFlag;
        if (stop != null) stop.set(true);
    }

    public boolean isRunning() {
        Batch current = batch;
        return current != null && !current.finished();
    }

    /** Null before the first batch of this session. */
    public Batch batch() {
        return batch;
    }
}
