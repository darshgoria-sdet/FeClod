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
        /** Set to stand for a phone that has gone away entirely. */
        volatile String gone;

        @Override
        public synchronized void ensureAlive() {
            if (gone != null) throw new IllegalStateException("Could not connect to the phone: " + gone);
        }

        int restarts;
        volatile boolean failRestart;
        /** How many reads the screen keeps changing for after a restart. */
        volatile int unsettledReads;
        volatile int pageReads;

        int refreshes;
        /** Pulls to refresh before the feed shows the flag's words. */
        volatile int reflectsAfter = Integer.MAX_VALUE;

        @Override
        public synchronized void scrollUp() {
            refreshes++;
        }

        @Override
        public synchronized void scrollDown() {
        }

        CountingDevice() {
            super(new FlowCaptureProperties());
        }

        @Override
        public synchronized String capturePageSource() {
            pageReads++;
            // Each read differs while the app is still starting, then they repeat.
            return unsettledReads-- > 0 ? "<still-starting " + pageReads + "/>"
                    : refreshes >= reflectsAfter ? "<settled text=\"Save &#8377;200\"/>" : "<settled/>";
        }

        /** True while the app shows its home screen. */
        volatile boolean onHome = true;
        /** How many coming restarts land somewhere other than home, with back no help either. */
        volatile int restartsAwayFromHome;

        @Override
        public synchronized void closeApp() {
            if (failRestart) throw new IllegalStateException("adb went away");
            restarts++;
        }

        @Override
        public synchronized void openApp() {
            if (failRestart) throw new IllegalStateException("adb went away");
            onHome = restartsAwayFromHome-- <= 0;
        }

        @Override
        public synchronized org.openqa.selenium.By firstVisible(List<org.openqa.selenium.By> locators) {
            return onHome ? locators.get(0) : null;
        }

        @Override
        public synchronized org.openqa.selenium.By navigateBackUntilAnyFound(List<org.openqa.selenium.By> locators) {
            return firstVisible(locators);
        }
    }

    /** Answers with whatever outcome the script says for that case name. */
    private static class ScriptedRunner extends AutonomousRunner {
        final List<String> ran = new ArrayList<>();
        final java.util.Map<String, Outcome> outcomes = new java.util.HashMap<>();
        final java.util.Map<String, RuntimeException> throwFor = new java.util.HashMap<>();
        CountDownLatch holdAt;
        String holdCase;
        /** The case wanders off and does not come back, as a stuck one does. */
        volatile boolean leaveOffHome;
        CountingDevice device;

        ScriptedRunner() {
            super(null, null, null, null, null, null);
        }

        @Override
        public RunReport run(RunnerTestCase testCase, Settings settings,
                             java.util.function.BooleanSupplier stopRequested,
                             java.util.function.Consumer<Turn> onTurn) {
            ran.add(testCase.name());
            if (leaveOffHome) device.onHome = false;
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
    /** With the target repo's home anchor: every case must prove it starts on the home feed. */
    private final HomeScreenTest.RepoIndex repo = new HomeScreenTest.RepoIndex();
    {
        repo.hasProfileIcon = true;
    }
    private final com.jar.flowcapture.unleash.FakeUnleash unleash = new com.jar.flowcapture.unleash.FakeUnleash();
    private final com.jar.flowcapture.unleash.FlagKeeper flags = quickKeeper();
    private final BatchRunService service = newService();

    private com.jar.flowcapture.unleash.FlagKeeper quickKeeper() {
        try {
            return new com.jar.flowcapture.unleash.FlagKeeper(unleash,
                    java.nio.file.Files.createTempDirectory("flags").resolve("restore.json")) {
                @Override
                public void settle(java.util.function.BooleanSupplier stopped) {
                }
            };
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static RunnerTestCase withFlag(String name, String variant) {
        return new RunnerTestCase(name, List.of(), List.of("do the thing"), List.of(), null,
                List.of(new com.jar.flowcapture.unleash.FlagSetting("locker-cta", true, variant, null)));
    }

    {
        runner.device = device;
    }

    private BatchRunService newServiceSettlingFor(long settleMs) {
        HomeScreen home = new HomeScreen(device, repo,
                new com.jar.flowcapture.catalog.MethodCatalogService(), new FlowCaptureProperties());
        home.settleTimeoutMs = settleMs;
        home.settlePollMs = 5;
        home.refreshWaitMs = 1;
        home.signTimeoutMs = 150;
        return new BatchRunService(runner, flows, library, home, flags);
    }

    private BatchRunService newService() {
        HomeScreen home = new HomeScreen(device, repo,
                new com.jar.flowcapture.catalog.MethodCatalogService(), new FlowCaptureProperties());
        // Real timings would make this class take a minute; the behaviour is the same.
        home.settleTimeoutMs = 400;
        home.settlePollMs = 5;
        home.refreshWaitMs = 1;
        home.signTimeoutMs = 150;
        return new BatchRunService(runner, flows, library, home, flags);
    }

    private static RunnerTestCase one(String name) {
        return new RunnerTestCase(name, List.of("do the thing"));
    }

    private void getStuckOnEvery(String... names) {
        for (String name : names) runner.outcomes.put(name, AutonomousRunner.Outcome.STUCK);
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
    void aCaseThatEndedOnTheHomeFeedNeedsNoRestartBeforeTheNext() throws Exception {
        runner.outcomes.put("B", AutonomousRunner.Outcome.FAILED);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertEquals(List.of("A", "B", "C"), runner.ran);
        assertEquals(0, device.restarts);
    }

    @Test
    void onceTheModelRefusesTheKeyNoFurtherCaseIsTried() throws Exception {
        // 17 Dec: the budget ran out at case 31 and 20 more were run, each with a restart.
        runner.outcomes.put("B", AutonomousRunner.Outcome.MODEL_REFUSED);
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("A", "B"), runner.ran);
        assertEquals("skipped", batch.cases().get(2).state());
        assertTrue(batch.cases().get(2).note().startsWith("Not run: "), batch.cases().get(2).note());
    }

    @Test
    void theAppIsRestartedAfterACaseThatEndedAnywhereElseButNotBeforeTheFirst() throws Exception {
        getStuckOnEvery("A", "B");
        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        // Two restarts for three cases: the phone is left as the person had it to begin with,
        // and each later case starts where its steps assume.
        assertEquals(2, device.restarts);
    }

    @Test
    void theNextCaseWaitsForTheRestartedAppToStopChanging() throws Exception {
        getStuckOnEvery("A");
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
    void stopCutsAHomeRecoveryShortInsteadOfSittingItOut() throws Exception {
        // The app never settles and never reaches home: a full recovery is two long settles.
        device.onHome = false;
        device.restartsAwayFromHome = 10;
        device.unsettledReads = Integer.MAX_VALUE;
        BatchRunService slow = newServiceSettlingFor(5_000);

        slow.start(List.of(one("A")), TargetArea.GOLD, new AutonomousRunner.Settings());
        Thread.sleep(100);
        long stoppedAt = System.currentTimeMillis();
        slow.stop();
        for (int i = 0; i < 200 && !(slow.batch() != null && slow.batch().finished()); i++) Thread.sleep(20);

        assertTrue(slow.batch().finished(), "it stopped");
        assertTrue(System.currentTimeMillis() - stoppedAt < 2_000, "without waiting out the settle");
        assertEquals(List.of(), runner.ran);
        assertEquals("skipped", slow.batch().cases().get(0).state());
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

    @Test
    void aCaseThatCannotBeBroughtHomeIsSkippedSayingWhyAndTheNextIsStillTried() throws Exception {
        getStuckOnEvery("A");
        repo.hasProfileIcon = true;
        // B's restart, back presses and second restart all miss home; C's restart finds it.
        device.restartsAwayFromHome = 2;

        service.start(three, TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("A", "C"), runner.ran, "B would have started on the wrong screen");
        var b = batch.cases().get(1);
        assertEquals("skipped", b.state());
        assertNull(b.report());
        assertTrue(b.note().contains("could not get back to the home screen"), b.note());
        assertEquals("finished", batch.cases().get(2).state());
        assertNull(batch.cases().get(2).note(), "a clean start needs no note");
        assertEquals(List.of("A", "C"), library.saved, "a skipped case leaves nothing to archive");
    }

    @Test
    void withNoWayToProveTheHomeFeedNothingRuns() throws Exception {
        repo.hasProfileIcon = false;

        service.start(List.of(one("A"), one("B")), TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of(), runner.ran, "strict: a case that cannot prove it starts on home is not run");
        for (var c : batch.cases()) {
            assertEquals("skipped", c.state());
            assertTrue(c.note().contains("no home-screen anchor"), c.note());
        }
    }

    @Test
    void aFirstCaseNotOnTheHomeFeedIsBroughtThereBeforeItRuns() throws Exception {
        device.onHome = false;

        service.start(List.of(one("A")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertEquals(List.of("A"), runner.ran);
        assertEquals(1, device.restarts, "restarted to reach home, since it did not start there");
    }

    @Test
    void aFirstCaseThatCannotReachTheHomeFeedIsNotRun() throws Exception {
        device.onHome = false;
        device.restartsAwayFromHome = 10;

        service.start(List.of(one("A")), TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of(), runner.ran);
        assertTrue(batch.cases().get(0).note().contains("could not get back to the home screen"),
                batch.cases().get(0).note());
    }

    @Test
    void thePhoneIsLeftOnTheHomeFeedAfterTheLastCase() throws Exception {
        runner.leaveOffHome = true;

        service.start(List.of(one("A")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertTrue(device.onHome, "the batch ends on the home feed");
        assertEquals(1, device.restarts);
    }

    @Test
    void flagsAreSetBeforeTheCaseTheAppIsRestartedAndTheyGoBackAtTheEnd() throws Exception {
        String before = unleash.environment.toString();
        service.start(List.of(withFlag("A", "TEST"), withFlag("B", "TEST")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertEquals(List.of("A", "B"), runner.ran);
        assertEquals(1, device.restarts, "the app reads its flags when it starts; B needs the same ones");
        assertEquals("", unleash.rule().optString("title", ""));
        unleash.rule().put("title", org.json.JSONObject.NULL);
        assertTrue(new org.json.JSONObject(unleash.environment.toString()).similar(new org.json.JSONObject(before)));
        assertEquals(4, unleash.writes.size(), "set once for both cases, put back once: " + unleash.writes);
    }

    @Test
    void aCaseWhoseFlagsCannotBeSetIsSkippedAndTheNextOneRuns() throws Exception {
        service.start(List.of(withFlag("A", "NOPE"), one("B")), TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("B"), runner.ran);
        assertTrue(batch.cases().get(0).note().contains("no variant NOPE"), batch.cases().get(0).note());
    }

    @Test
    void stoppingStillPutsTheFlagsBack() throws Exception {
        runner.holdAt = new CountDownLatch(1);
        runner.holdCase = "A";
        service.start(List.of(withFlag("A", "TEST"), withFlag("B", "TEST")), TargetArea.GOLD, new AutonomousRunner.Settings());
        for (int i = 0; i < 100 && runner.ran.isEmpty(); i++) Thread.sleep(20);
        service.stop();
        runner.holdAt.countDown();
        waitForFinish();
        for (int i = 0; i < 100 && !flags.heldNames().isEmpty(); i++) Thread.sleep(20);

        assertEquals(List.of("A"), runner.ran);
        assertEquals(List.of(), flags.heldNames());
        assertFalse(unleash.environment.getBoolean("enabled"));
    }

    private static RunnerTestCase withSign(String name) {
        return new RunnerTestCase(name, List.of(), List.of("do the thing"), List.of(), null,
                List.of(new com.jar.flowcapture.unleash.FlagSetting("locker-cta", true, "TEST", null, "Save ₹200")));
    }

    @Test
    void aFlagChangeRefreshesTheFeedTwiceOnceForCasesThatShareIt() throws Exception {
        service.start(List.of(withFlag("A", "TEST"), withFlag("B", "TEST")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertEquals(2, device.refreshes);
        assertEquals(List.of("A", "B"), runner.ran);
    }

    @Test
    void theCaseWaitsUntilTheFeedShowsTheChange() throws Exception {
        device.reflectsAfter = 4;
        service.start(List.of(withSign("A")), TargetArea.GOLD, new AutonomousRunner.Settings());
        waitForFinish();

        assertEquals(List.of("A"), runner.ran);
        assertTrue(device.refreshes >= 4, "refreshed " + device.refreshes + " times");
    }

    @Test
    void aChangeThatNeverShowsSkipsEveryCaseThatNeedsItAndSaysSo() throws Exception {
        service.start(List.of(withSign("A"), withSign("B"), one("C")), TargetArea.GOLD, new AutonomousRunner.Settings());
        var batch = waitForFinish();

        assertEquals(List.of("C"), runner.ran);
        assertTrue(batch.cases().get(0).note().contains("Save ₹200"), batch.cases().get(0).note());
        assertEquals(batch.cases().get(0).note(), batch.cases().get(1).note());
        assertEquals(List.of(), flags.heldNames());
    }
}
