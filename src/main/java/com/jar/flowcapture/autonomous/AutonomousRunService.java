package com.jar.flowcapture.autonomous;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Holds the one run that can be in progress, so the dashboard can watch it.
 *
 * A run takes minutes — one vision call per turn — which is far too long for an HTTP request
 * to sit open. So starting a run returns immediately and the page polls. There is exactly one
 * slot because there is exactly one phone: a second run would be two agents fighting over the
 * same screen, and the resulting flow would be neither one's.
 *
 * Progress is readable while the run is going, not only at the end. That is not a nicety —
 * watching the step tree fill in is how somebody decides to press stop at turn 3 instead of
 * reading a wrong flow at turn 30.
 */
@Slf4j
@Service
public class AutonomousRunService {

    private final AutonomousRunner runner;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "autonomous-runner");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Progress progress;
    private volatile AtomicBoolean stopFlag;

    public AutonomousRunService(AutonomousRunner runner) {
        this.runner = runner;
    }

    /**
     * @param finished false while the device is still being driven
     * @param report   null until the run ends
     */
    public record Progress(String testCaseName, boolean finished, Instant startedAt,
                           List<AutonomousRunner.Turn> turns, AutonomousRunner.RunReport report) {}

    public synchronized void start(RunnerTestCase testCase, AutonomousRunner.Settings settings) {
        if (isRunning()) {
            throw new IllegalStateException("A run is already in progress — stop it before starting another");
        }
        AtomicBoolean stop = new AtomicBoolean(false);
        stopFlag = stop;
        progress = new Progress(testCase.name(), false, Instant.now(), List.of(), null);

        List<AutonomousRunner.Turn> live = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        executor.submit(() -> {
            AutonomousRunner.RunReport report;
            try {
                report = runner.run(testCase, settings, stop::get, turn -> {
                    live.add(turn);
                    progress = new Progress(testCase.name(), false, progress.startedAt(),
                            List.copyOf(live), null);
                });
            } catch (Exception e) {
                // A thrown exception must still end the run visibly. A page polling a status
                // that never changes is worse than a failure it can read.
                log.warn("Autonomous run threw", e);
                report = new AutonomousRunner.RunReport(AutonomousRunner.Outcome.MODEL_UNAVAILABLE,
                        "The run stopped unexpectedly: " + e.getMessage(), List.copyOf(live), 0);
            }
            progress = new Progress(testCase.name(), true, progress.startedAt(),
                    report.turns(), report);
        });
    }

    public void stop() {
        AtomicBoolean stop = stopFlag;
        if (stop != null) stop.set(true);
    }

    public boolean isRunning() {
        Progress current = progress;
        return current != null && !current.finished();
    }

    /** Null before the first run of this session. */
    public Progress progress() {
        return progress;
    }
}
