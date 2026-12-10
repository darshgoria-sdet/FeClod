package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.FlowSession;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.library.FlowLibraryService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Running a ticket's worth of cases unattended.
 *
 * The behaviour worth pinning is what happens when things go wrong partway: nobody is watching
 * a batch, so a batch that quietly stops at case two is worse than one that never ran.
 */
class BatchRunServiceTest {

    private static class CountingDevice extends AppiumSessionService {
        int restarts;
        volatile boolean failRestart;
        /** How many reads the screen keeps changing for after a restart. */
        volatile int unsettledReads;
        volatile int pageReads;

        CountingDevice() {
            super(new FlowCaptureProperties());
        }

        @Override
        public synchronized String capturePageSource() {
            pageReads++;
            // Each read differs while the app is still starting, then they repeat.
            return unsettledReads-- > 0 ? "<still-starting " + pageReads + "/>" : "<settled/>";
        }

        @Override
        public synchronized void closeApp() {
            if (failRestart) throw new IllegalStateException("adb went away");
            restarts++;
        }

        @Override
        public synchronized void openApp() {
            if (failRestart) throw new IllegalStateException("adb went away");
        }
    }

    /** Answers with whatever outcome the script says for that case name. */
    private static class ScriptedRunner extends AutonomousRunner {
        final List<String> ran = new ArrayList<>();
        final java.util.Map<String, Outcome> outcomes = new java.util.HashMap<>();
        final java.util.Map<String, RuntimeException> throwFor = new java.util.HashMap<>();
        CountDownLatch holdAt;
        String holdCase;

        ScriptedRunner() {
            super(null, null, null, null, null, null);
        }

        @Override
        public RunReport run(RunnerTestCase testCase, Settings settings,
                             java.util.function.BooleanSupplier stopRequested,
                             java.util.function.Consumer<Turn> onTurn) {
            ran.add(testCase.name());
            onTurn.accept(new Turn(1, "TAP", "doing " + testCase.name(), null));
            if (testCase.name().equals(holdCase) && holdAt != null) {
                try {
                    holdAt.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            RuntimeException boom = throwFor.get(testCase.name());
            if (boom != null) throw boom;
            if (stopRequested.getAsBoolean()) {
                return new RunReport(Outcome.CANCELLED, "stopped", List.of(), 0);
            }
            Outcome outcome = outcomes.getOrDefault(testCase.name(), Outcome.DONE);
            return new RunReport(outcome, outcome.name().toLowerCase(java.util.Locale.ROOT), List.of(), 1);
        }
    }

    /** Holds one flow in memory, with none of the persistence the real one carries. */
    private static class MemoryFlows implements FlowSession {
        RecordedFlow flow = new RecordedFlow();

        @Override
        public synchronized RecordedFlow startNewFlow(String flowName) {
            flow = new RecordedFlow();
            flow.setFlowName(flowName);
            // A case that records nothing is not archived, so give every flow a step.
            flow.getSteps().add(new RecordedStep());
            return flow;
        }

        @Override
        public synchronized RecordedFlow requireCurrentFlow() {
            return flow;
        }

        @Override
        public void persistCurrentState() {
        }
    }

    private static class CountingLibrary extends FlowLibraryService {
        final List<String> saved = new ArrayList<>();

        @Override
        public void save(SavedFlow flow) {
            saved.add(flow.getFlow().getFlowName());
        }
    }

    private final CountingDevice device = new CountingDevice();
    private final ScriptedRunner runner = new ScriptedRunner();
    private final MemoryFlows flows = new MemoryFlows();
    private final CountingLibrary library = new CountingLibrary();
    private final BatchRunService service = newService();

    private BatchRunService newService() {
        BatchRunService built = new BatchRunService(runner, flows, library, device);
        // Real timings would make this class take a minute; the behaviour is the same.
        built.settleTimeoutMs = 400;
        built.settlePollMs = 5;
        return built;
    }

    private static RunnerTestCase one(String name) {
        return new RunnerTestCase(name, List.of("do the thing"));
    }

    private final List<RunnerTestCase> three = List.of(one("A"), one("B"), one("C"));

    private BatchRunService.Batch waitForFinish() throws Exception {
        for (int i = 0; i < 200; i++) {
            var batch = service.batch();
            if (batch != null && batch.finished()) return batch;
            Thread.sleep(20);
        }
        throw new AssertionError("the batch never finished");
    }

    @Test
    void everyCaseRunsAndEachIsArchivedUnderItsOwnName() throws Exception {
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("A", "B", "C"), runner.ran);
        assertEquals(3, batch.passed());
        // Each case becomes its own generated class, so each needs its own flow kept.
        assertEquals(List.of("A", "B", "C"), library.saved);
        assertFalse(service.isRunning());
    }

    @Test
    void aFailingCaseDoesNotTakeTheRestOfTheBatchWithIt() throws Exception {
        runner.outcomes.put("A", AutonomousRunner.Outcome.LOOPING);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        // The whole point of running six unattended is finding out about all six.
        assertEquals(List.of("A", "B", "C"), runner.ran);
        assertEquals(2, batch.passed());
        assertEquals(AutonomousRunner.Outcome.LOOPING, batch.cases().get(0).report().outcome());
    }

    @Test
    void aCaseThatThrowsIsReportedAndTheBatchCarriesOn() throws Exception {
        runner.throwFor.put("B", new IllegalStateException("driver died"));
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("A", "B", "C"), runner.ran);
        assertTrue(batch.cases().get(1).report().reason().contains("driver died"));
        assertEquals(2, batch.passed());
    }

    @Test
    void theAppIsRestartedBetweenCasesButNotBeforeTheFirst() throws Exception {
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        // Two restarts for three cases: the phone is left as the person had it to begin with,
        // and each later case starts where its steps assume.
        assertEquals(2, device.restarts);
    }

    @Test
    void theNextCaseWaitsForTheRestartedAppToStopChanging() throws Exception {
        // Found by running a batch for real: a freshly opened app spends seconds on a splash
        // and a session-restore spinner, and every case after the first reported STUCK on a
        // loading screen that was about to become the home screen.
        device.unsettledReads = 3;
        service.start(List.of(one("A"), one("B")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertTrue(device.pageReads >= 4,
                "it should have kept looking until two reads matched, saw " + device.pageReads);
        assertEquals(List.of("A", "B"), runner.ran);
    }

    @Test
    void anAppThatNeverSettlesStartsTheNextCaseAnyway() throws Exception {
        // A slow start is a reason to wait longer, not to abandon the batch — and the case
        // itself will report honestly if the screen really is unusable.
        device.unsettledReads = Integer.MAX_VALUE;
        service.start(List.of(one("A"), one("B")), TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("A", "B"), runner.ran);
        assertTrue(batch.finished());
    }

    @Test
    void aRestartThatFailsIsLoggedRatherThanEndingTheBatch() throws Exception {
        device.failRestart = true;
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        // The next case failing its first step and saying so is more useful than an abort.
        assertEquals(List.of("A", "B", "C"), runner.ran);
        assertTrue(batch.finished());
    }

    @Test
    void stoppingLeavesTheCasesItNeverReachedMarkedAsSkipped() throws Exception {
        runner.holdCase = "A";
        runner.holdAt = new CountDownLatch(1);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());

        for (int i = 0; i < 100 && runner.ran.isEmpty(); i++) Thread.sleep(20);
        service.stop();
        runner.holdAt.countDown();

        var batch = waitForFinish();
        assertEquals(List.of("A"), runner.ran, "nothing should start after a stop");
        assertEquals("skipped", batch.cases().get(1).state());
        assertEquals("skipped", batch.cases().get(2).state());
    }

    @Test
    void progressIsVisibleWhileTheBatchIsStillGoing() throws Exception {
        runner.holdCase = "B";
        runner.holdAt = new CountDownLatch(1);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());

        for (int i = 0; i < 200; i++) {
            var batch = service.batch();
            if (batch != null && "running".equals(batch.cases().get(1).state())) break;
            Thread.sleep(20);
        }
        var mid = service.batch();
        assertEquals("finished", mid.cases().get(0).state());
        assertEquals("running", mid.cases().get(1).state());
        assertEquals("waiting", mid.cases().get(2).state());
        assertFalse(mid.currentTurns().isEmpty(), "the turns of the case in flight should show");

        runner.holdAt.countDown();
        waitForFinish();
    }

    @Test
    void aSecondBatchIsRefusedWhileOneIsGoing() throws Exception {
        runner.holdCase = "A";
        runner.holdAt = new CountDownLatch(1);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        for (int i = 0; i < 100 && runner.ran.isEmpty(); i++) Thread.sleep(20);

        assertThrows(IllegalStateException.class,
                () -> service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings()));

        runner.holdAt.countDown();
        waitForFinish();
    }

    @Test
    void anEmptyBatchIsRefusedRatherThanStartingAndImmediatelyFinishing() {
        assertThrows(IllegalArgumentException.class,
                () -> service.start(List.of(), TargetArea.GOLD, new AutonomousRunner.Settings()));
        assertNull(service.batch());
    }
}
