package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.capture.FlowSession;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.library.FlowLibraryService;
import com.jar.flowcapture.unleash.FlagKeeper;
import com.jar.flowcapture.unleash.FlagSetting;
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
 * cases the app is brought back to its home screen, and that is checked rather than assumed
 * (see {@link HomeScreen}): the drafted cases all begin "open the X tab from the home screen",
 * and a case that starts wherever the last one happened to stop would fail for reasons that
 * have nothing to do with the feature. A case that cannot be put on the home screen is
 * skipped and says why, rather than run and reported as a failure of the feature.
 *
 * Finished flows go to the library rather than to the repo. Writing six generated test classes
 * into somebody's automation repo unasked is not a batch run, it is a mess to clean up.
 */
@Slf4j
@Service
public class BatchRunService {

    private final AutonomousRunner runner;
    private final FlowSession flowSession;
    private final FlowLibraryService library;
    private final HomeScreen homeScreen;
    private final FlagKeeper flags;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "autonomous-batch");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Batch batch;
    private volatile AtomicBoolean stopFlag;

    public BatchRunService(AutonomousRunner runner, FlowSession flowSession,
                           FlowLibraryService library, HomeScreen homeScreen, FlagKeeper flags) {
        this.runner = runner;
        this.flowSession = flowSession;
        this.library = library;
        this.homeScreen = homeScreen;
        this.flags = flags;
    }

    /**
     * @param report null while this case is still running or was never reached
     * @param note   where the case started, when that is worth knowing: not checked, reached
     *               only after back presses, or — for a skipped case — why it was not run
     */
    public record CaseResult(String name, String state, AutonomousRunner.RunReport report, String note) {
        public CaseResult(String name, String state, AutonomousRunner.RunReport report) {
            this(name, state, report, null);
        }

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
        // Why the flags now set cannot be trusted, for the next case that needs the same ones.
        String notReflected = null;
        // The last case proved the home feed as it ended, so a restart would only cost time.
        boolean endedAtHome = false;
        for (int i = 0; i < cases.size(); i++) {
            RunnerTestCase testCase = cases.get(i);
            if (stop.get()) {
                markRemainingSkipped(results, i, startedAt);
                break;
            }

            boolean flagsChanged;
            try {
                flagsChanged = flags.apply(testCase.flags());
                if (flagsChanged) {
                    notReflected = null;
                    flags.settle(stop::get);
                }
            } catch (RuntimeException e) {
                // Run with the wrong flags, the case would pass or fail for the wrong feature.
                results.set(i, new CaseResult(testCase.name(), CaseResult.SKIPPED, null, "Not run: " + e.getMessage()));
                publish(results, List.of(), startedAt, false);
                continue;
            }

            if (notReflected != null) {
                results.set(i, new CaseResult(testCase.name(), CaseResult.SKIPPED, null, notReflected));
                publish(results, List.of(), startedAt, false);
                continue;
            }

            // The app reads its flags when it starts, so a change always means a restart.
            boolean asLeft = (i == 0 || endedAtHome) && !flagsChanged;
            endedAtHome = false;

            // Strict: every case starts on the home feed, the first included. The first is only
            // looked at when it is already there — no restart under the person who just set
            // the phone up — and brought back like any other when it is not.
            HomeScreen.Arrival arrival = asLeft ? homeScreen.check() : homeScreen.returnTo(stop::get);
            if (asLeft && arrival.status() != HomeScreen.Status.AT_HOME) arrival = homeScreen.returnTo(stop::get);
            if (stop.get()) {
                markRemainingSkipped(results, i, startedAt);
                break;
            }
            if (arrival.status() != HomeScreen.Status.AT_HOME) {
                results.set(i, new CaseResult(testCase.name(), CaseResult.SKIPPED, null, arrival.note()));
                publish(results, List.of(), startedAt, false);
                // The next case tries again from scratch: whatever stopped this one (a dialog,
                // a slow start) may well have cleared by then.
                continue;
            }
            String note = arrival.note();
            if (flagsChanged) {
                List<String> signs = testCase.flags().stream().map(FlagSetting::sign).filter(java.util.Objects::nonNull).toList();
                notReflected = homeScreen.refreshAfterFlagChange(signs, stop::get);
                if (notReflected != null && !stop.get()) {
                    results.set(i, new CaseResult(testCase.name(), CaseResult.SKIPPED, null, notReflected));
                    publish(results, List.of(), startedAt, false);
                    continue;
                }
            }
            if (stop.get()) {
                markRemainingSkipped(results, i, startedAt);
                break;
            }

            results.set(i, new CaseResult(testCase.name(), CaseResult.RUNNING, null, note));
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

            results.set(i, new CaseResult(testCase.name(), CaseResult.FINISHED, report, note));
            archive();
            publish(results, List.copyOf(live), startedAt, false);
            endedAtHome = settings.isHomeToHome() && (report.outcome() == AutonomousRunner.Outcome.DONE
                    || report.outcome() == AutonomousRunner.Outcome.FAILED);

            if (report.outcome() == AutonomousRunner.Outcome.MODEL_REFUSED) {
                // Every case after it would end the same way, after a restart each.
                for (int rest = i + 1; rest < results.size(); rest++) {
                    results.set(rest, new CaseResult(results.get(rest).name(), CaseResult.SKIPPED, null,
                            "Not run: " + report.reason()));
                }
                break;
            }
        }
        // Also after Stop: the flags are everybody's, not this run's.
        flags.restoreAll(false);
        leaveOnHome(stop);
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

    /** Cases end on the home feed, and so does the batch: the phone is left where the next run expects it. */
    private void leaveOnHome(AtomicBoolean stop) {
        if (stop.get()) return;
        try {
            if (homeScreen.check().status() != HomeScreen.Status.AT_HOME) homeScreen.returnTo();
        } catch (Exception e) {
            log.warn("Could not leave the phone on the home feed: {}", e.getMessage());
        }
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
