package com.jar.flowcapture.autonomous;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The slot that holds the one run in progress.
 *
 * What matters here is what a page polling it sees: progress while the device is still being
 * driven, a readable ending however the run ends, and no second run started on top of the
 * first.
 */
class AutonomousRunServiceTest {

    /** A run whose timing the test controls. */
    private static class ScriptedRunner extends AutonomousRunner {
        final CountDownLatch released = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);
        volatile boolean sawStopRequest;
        volatile RuntimeException throwThis;

        ScriptedRunner() {
            super(null, null, null, null, null, null);
        }

        @Override
        public RunReport run(RunnerTestCase testCase, Settings settings,
                             java.util.function.BooleanSupplier stopRequested,
                             java.util.function.Consumer<Turn> onTurn) {
            started.countDown();
            onTurn.accept(new Turn(1, "TAP", "first thing", null));
            try {
                released.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (throwThis != null) throw throwThis;
            sawStopRequest = stopRequested.getAsBoolean();
            Outcome outcome = sawStopRequest ? Outcome.CANCELLED : Outcome.DONE;
            return new RunReport(outcome, sawStopRequest ? "stopped by hand" : "finished",
                    List.of(new Turn(1, "TAP", "first thing", null)), 1);
        }
    }

    private final RunnerTestCase testCase = new RunnerTestCase("Flow", List.of("do the thing"));

    private AutonomousRunService.Progress waitForFinish(AutonomousRunService service) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (service.progress() != null && service.progress().finished()) return service.progress();
            Thread.sleep(20);
        }
        throw new AssertionError("the run never reported finishing");
    }

    @Test
    void progressIsReadableWhileTheDeviceIsStillBeingDriven() throws Exception {
        ScriptedRunner runner = new ScriptedRunner();
        AutonomousRunService service = new AutonomousRunService(runner);

        service.start(testCase, new AutonomousRunner.Settings());
        assertTrue(runner.started.await(2, TimeUnit.SECONDS));

        // The whole point of polling: the first turn is visible long before the run ends.
        for (int i = 0; i < 100 && service.progress().turns().isEmpty(); i++) Thread.sleep(20);
        assertEquals(1, service.progress().turns().size());
        assertFalse(service.progress().finished());
        assertTrue(service.isRunning());
        assertNull(service.progress().report(), "no report until it is over");

        runner.released.countDown();
        var finished = waitForFinish(service);
        assertEquals(AutonomousRunner.Outcome.DONE, finished.report().outcome());
        assertFalse(service.isRunning());
    }

    @Test
    void aSecondRunIsRefusedWhileOneIsGoing() throws Exception {
        ScriptedRunner runner = new ScriptedRunner();
        AutonomousRunService service = new AutonomousRunService(runner);
        service.start(testCase, new AutonomousRunner.Settings());
        assertTrue(runner.started.await(2, TimeUnit.SECONDS));

        // One phone, one run. Two agents on the same screen would produce a flow that is
        // neither one's.
        assertThrows(IllegalStateException.class,
                () -> service.start(testCase, new AutonomousRunner.Settings()));

        runner.released.countDown();
        waitForFinish(service);
        // And once it is over, starting again is fine.
        assertDoesNotThrow(() -> service.start(testCase, new AutonomousRunner.Settings()));
        runner.released.countDown();
    }

    @Test
    void stoppingReachesTheRun() throws Exception {
        ScriptedRunner runner = new ScriptedRunner();
        AutonomousRunService service = new AutonomousRunService(runner);
        service.start(testCase, new AutonomousRunner.Settings());
        assertTrue(runner.started.await(2, TimeUnit.SECONDS));

        service.stop();
        runner.released.countDown();

        var finished = waitForFinish(service);
        assertTrue(runner.sawStopRequest);
        assertEquals(AutonomousRunner.Outcome.CANCELLED, finished.report().outcome());
    }

    @Test
    void aRunThatThrowsStillEndsVisiblyRatherThanHangingThePage() throws Exception {
        ScriptedRunner runner = new ScriptedRunner();
        runner.throwThis = new IllegalStateException("the driver died");
        AutonomousRunService service = new AutonomousRunService(runner);
        service.start(testCase, new AutonomousRunner.Settings());
        runner.released.countDown();

        // A status that never changes is worse than a failure somebody can read.
        var finished = waitForFinish(service);
        assertEquals(AutonomousRunner.Outcome.MODEL_UNAVAILABLE, finished.report().outcome());
        assertTrue(finished.report().reason().contains("the driver died"), finished.report().reason());
        // The turns it managed before dying are kept, not thrown away with the exception.
        assertEquals(1, finished.report().turns().size());
        assertFalse(service.isRunning());
    }

    @Test
    void nothingIsReportedBeforeTheFirstRunOfTheSession() {
        assertNull(new AutonomousRunService(new ScriptedRunner()).progress());
        assertFalse(new AutonomousRunService(new ScriptedRunner()).isRunning());
    }
}
