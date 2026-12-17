package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.AutonomousRunner;
import com.jar.flowcapture.autonomous.BatchRunService;
import com.jar.flowcapture.autonomous.RunnerTestCase;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.reuse.LocatorIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Editing a plan, automating its cases, and getting the results back onto them. */
class TestPlanServiceTest {

    @TempDir
    Path dir;

    private final com.jar.flowcapture.unleash.FakeUnleash unleash = new com.jar.flowcapture.unleash.FakeUnleash();
    private TestPlanStore store;
    private TestPlanService service;
    private final TestPlanDrafterTest.Scripted model = new TestPlanDrafterTest.Scripted();
    private final FlowCaptureProperties.Figma figmaSettings = new FlowCaptureProperties.Figma();

    /** A phone that connects when asked, unless told it cannot. */
    static class FakePhone extends com.jar.flowcapture.appium.AppiumSessionService {
        boolean active;
        boolean refuses;
        int connects;

        FakePhone() {
            super(new com.jar.flowcapture.config.FlowCaptureProperties());
        }

        @Override
        public synchronized void startSession() {
            connects++;
            if (refuses) throw new IllegalStateException("no device attached.");
            active = true;
        }

        @Override
        public synchronized boolean isActive() {
            return active;
        }

        /** Whether the server still knows the session; false stands for Appium having timed it out. */
        boolean alive = true;

        @Override
        protected boolean responds() {
            if (!alive) throw new IllegalStateException("A session is either terminated or not started");
            return true;
        }
    }

    private final FakePhone phone = new FakePhone();

    /** Records what it was asked to run; the test writes the results. */
    static class FakeBatches extends BatchRunService {
        List<RunnerTestCase> started;
        Batch batch;

        FakeBatches() {
            super(null, null, null, null, null);
        }

        @Override
        public synchronized void start(List<RunnerTestCase> cases, TargetArea area, AutonomousRunner.Settings settings) {
            started = cases;
            List<CaseResult> waiting = new ArrayList<>();
            cases.forEach(c -> waiting.add(new CaseResult(c.name(), CaseResult.WAITING, null)));
            batch = new Batch(false, Instant.parse("2026-12-16T10:00:00Z"), waiting, List.of());
        }

        @Override
        public Batch batch() {
            return batch;
        }

        @Override
        public boolean isRunning() {
            return batch != null && !batch.finished();
        }
    }

    private final FakeBatches batches = new FakeBatches();

    @BeforeEach
    void setUp() {
        store = new TestPlanStore(dir);
        LocatorIndexService index = new LocatorIndexService(new FlowCaptureProperties()) {
            @Override
            public synchronized void refresh() {
            }
        };
        FigmaClient figma = new FigmaClient(figmaSettings, null);
        service = new TestPlanService(store, new TestPlanDrafter(model), figma, batches, index, phone,
                new com.jar.flowcapture.unleash.FlagKeeper(unleash, dir.resolve("restore.json")));
    }

    private static TestPlan.PlanCase planCase(String id, String name, TestPlan.PlanCase.Kind kind) {
        TestPlan.PlanCase c = new TestPlan.PlanCase();
        c.setId(id);
        c.setName(name);
        c.setKind(kind);
        c.setSteps(new ArrayList<>(List.of("Tap Buy Gold", " ", "Tap Buy Now")));
        c.setExpected(new ArrayList<>(List.of("", "", "Payment successful")));
        c.setPreconditions(new ArrayList<>(List.of("Unleash: Buy Gold revamp ON")));
        return c;
    }

    private TestPlan readyPlan() {
        TestPlan plan = new TestPlan();
        plan.setId("p1");
        plan.setStatus(TestPlan.Status.READY);
        plan.setCreatedAt("2026-12-16T09:00:00Z");
        TestPlan.PlanCase pay = planCase("C1", "BuyGoldSuccess", TestPlan.PlanCase.Kind.AUTOMATE);
        pay.setPaymentMock(new TestPlan.PaymentMock("SUCCESS", "SUCCESS"));
        plan.getCases().add(pay);
        plan.getCases().add(planCase("C2", "BannerSpacing", TestPlan.PlanCase.Kind.MANUAL));
        plan.getCases().add(planCase("C3", "PriceNotchDoesNothing", TestPlan.PlanCase.Kind.AUTOMATE));
        store.save(plan);
        return plan;
    }

    private static PrdDocument prd() {
        return new PrdDocument("p.pdf", List.of(new PrdDocument.Page(1, "text", null)));
    }

    // --- creating ---

    @Test
    void aFigmaLinkWithoutATokenIsRefusedBeforeAnythingIsSaved() {
        var thrown = assertThrows(IllegalStateException.class, () -> service.create("t", "", prd(), List.of(),
                "https://www.figma.com/design/K/N?node-id=1-2", List.of()));

        assertTrue(thrown.getMessage().contains("Setup page"));
        assertTrue(store.all().isEmpty());
    }

    @Test
    void withoutAModelNothingIsSaved() {
        model.available = false;

        assertThrows(IllegalStateException.class, () -> service.create("t", "", prd(), List.of(), "", List.of()));
        assertTrue(store.all().isEmpty());
    }

    @Test
    void draftingFailureIsKeptOnThePlanWithTheReason() {
        TestPlan plan = new TestPlan();
        plan.setId("p9");
        plan.setStatus(TestPlan.Status.DRAFTING);
        store.save(plan);
        model.replies.add("not json");

        service.draftInBackground("p9", prd(), List.of(), List.of(), List.of());

        TestPlan after = store.find("p9").orElseThrow();
        assertEquals(TestPlan.Status.FAILED, after.getStatus());
        assertTrue(after.getStatusMessage().contains("JSON"), after.getStatusMessage());
    }

    // --- editing ---

    @Test
    void anEditKeepsTheLastRunAndANewCaseGetsTheNextId() {
        TestPlan plan = readyPlan();
        TestPlan.RunResult run = new TestPlan.RunResult();
        run.setOutcome("DONE");
        plan.getCases().get(0).setLastRun(run);
        store.save(plan);

        TestPlan.PlanCase edited = planCase("C1", "BuyGoldSuccessEdited", TestPlan.PlanCase.Kind.AUTOMATE);
        service.saveCase("p1", edited);
        TestPlan.PlanCase added = service.saveCase("p1", planCase(null, "BrandNew", TestPlan.PlanCase.Kind.AUTOMATE));

        TestPlan after = store.find("p1").orElseThrow();
        assertEquals("DONE", after.getCases().get(0).getLastRun().getOutcome());
        assertEquals("C4", added.getId());
    }

    @Test
    void aNameThatCannotBeAClassOrIsTakenIsRefused() {
        readyPlan();

        assertThrows(IllegalArgumentException.class, () -> service.saveCase("p1", planCase(null, "Buy gold!", TestPlan.PlanCase.Kind.AUTOMATE)));
        var taken = assertThrows(IllegalArgumentException.class,
                () -> service.saveCase("p1", planCase(null, "bannerspacing", TestPlan.PlanCase.Kind.AUTOMATE)));
        assertTrue(taken.getMessage().contains("already called"));
        assertEquals(3, store.find("p1").orElseThrow().getCases().size());
    }

    @Test
    void aPaymentMockStatusTheRepoDoesNotHaveIsRefused() {
        readyPlan();
        TestPlan.PlanCase c = planCase("C1", "BuyGoldSuccess", TestPlan.PlanCase.Kind.AUTOMATE);
        c.setPaymentMock(new TestPlan.PaymentMock("SUCCESS", "DECLINED"));

        assertThrows(IllegalArgumentException.class, () -> service.saveCase("p1", c));
    }

    // --- automating ---

    @Test
    void automateAllRunsOnlyAutomateCasesWithTheirMockAndPreconditions() {
        readyPlan();

        List<String> started = service.automate("p1", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());

        assertEquals(List.of("C1", "C3"), started, "a manual case is not handed to the autopilot");
        RunnerTestCase pay = batches.started.get(0);
        assertEquals(new RunnerTestCase.PaymentMock("SUCCESS", "SUCCESS"), pay.paymentMock());
        assertEquals(List.of("Tap Buy Gold", "Tap Buy Now"), pay.steps(), "blank steps dropped");
        assertEquals(List.of("", "Payment successful"), pay.expected(), "and each step keeps its expectation");
        assertEquals(List.of("Unleash: Buy Gold revamp ON"), pay.preconditions());
        assertNull(batches.started.get(1).paymentMock());
    }

    @Test
    void automatingAManualCaseIsRefused() {
        readyPlan();

        assertThrows(IllegalArgumentException.class,
                () -> service.automate("p1", List.of("C2"), TargetArea.GOLD, new AutonomousRunner.Settings()));
    }

    @Test
    void resultsLandOnTheCasesThatRan() {
        readyPlan();
        service.automate("p1", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());
        var startedAt = batches.batch.startedAt();
        batches.batch = new BatchRunService.Batch(true, startedAt, List.of(
                new BatchRunService.CaseResult("BuyGoldSuccess", BatchRunService.CaseResult.FINISHED,
                        new AutonomousRunner.RunReport(AutonomousRunner.Outcome.DONE, "all checked", List.of(), 4)),
                new BatchRunService.CaseResult("PriceNotchDoesNothing", BatchRunService.CaseResult.SKIPPED, null,
                        "could not get back to the home screen")), List.of());

        TestPlan plan = service.get("p1");

        assertTrue(plan.getCases().get(0).getLastRun().isSuccess());
        assertEquals(4, plan.getCases().get(0).getLastRun().getStepsRecorded());
        assertNull(plan.getCases().get(1).getLastRun());
        assertEquals("SKIPPED", plan.getCases().get(2).getLastRun().getOutcome());
        assertEquals("SKIPPED", store.find("p1").orElseThrow().getCases().get(2).getLastRun().getOutcome(), "and are saved");
    }

    @Test
    void aBatchStartedSomewhereElseDoesNotWriteIntoThePlan() {
        readyPlan();
        service.automate("p1", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());
        batches.batch = new BatchRunService.Batch(true, Instant.parse("2026-12-16T11:00:00Z"), List.of(
                new BatchRunService.CaseResult("BuyGoldSuccess", BatchRunService.CaseResult.FINISHED,
                        new AutonomousRunner.RunReport(AutonomousRunner.Outcome.FAILED, "x", List.of(), 1))), List.of());

        assertNull(service.get("p1").getCases().get(0).getLastRun());
    }

    @Test
    void aRunWithACopyDifferenceStillPassesWithItsSoftFailuresNoted() {
        readyPlan();
        service.automate("p1", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());
        batches.batch = new BatchRunService.Batch(true, batches.batch.startedAt(), List.of(
                new BatchRunService.CaseResult("BuyGoldSuccess", BatchRunService.CaseResult.FINISHED,
                        new AutonomousRunner.RunReport(AutonomousRunner.Outcome.DONE, "done", List.of(), 3,
                                List.of("step 1: expected \"Instant Save\", the screen shows \"INSTANT SAVING\"")))),
                List.of());

        TestPlan.PlanCase c1 = service.get("p1").getCases().get(0);

        assertEquals(TestPlan.CaseStatus.PASS, c1.getStatus());
        assertEquals("automation", c1.getStatusSource());
        assertEquals(1, c1.getLastRun().getSoftFailures().size());
    }

    @Test
    void qaCanSetAResultOnAnyCaseWithoutRunningIt() {
        readyPlan();

        service.setResult("p1", "C2", TestPlan.CaseStatus.PASS, null);
        service.setResult("p1", "C3", TestPlan.CaseStatus.FAIL, "  notch moved the price  ");

        TestPlan saved = store.find("p1").orElseThrow();
        assertEquals(TestPlan.CaseStatus.NOT_RUN, saved.getCases().get(0).getStatus());
        assertEquals(TestPlan.CaseStatus.PASS, saved.getCases().get(1).getStatus(), "a manual case, set by hand");
        assertEquals("QA", saved.getCases().get(1).getStatusSource());
        assertEquals("notch moved the price", saved.getCases().get(2).getQaResult().getNote());

        service.setResult("p1", "C3", null, null);
        assertEquals(TestPlan.CaseStatus.NOT_RUN, store.find("p1").orElseThrow().getCases().get(2).getStatus(), "cleared");
    }

    @Test
    void qaOverrulesARunAndALaterRunOverrulesQa() {
        TestPlan.PlanCase c = new TestPlan.PlanCase();
        TestPlan.RunResult run = new TestPlan.RunResult();
        run.setOutcome("STUCK");
        run.setFinishedAt("2026-12-16T10:00:00Z");
        c.setLastRun(run);
        assertEquals(TestPlan.CaseStatus.BLOCKED, c.getStatus(), "a run that could not finish says nothing about the app");
        run.setOutcome("CANCELLED");
        assertEquals(TestPlan.CaseStatus.NOT_RUN, c.getStatus(), "stopped by hand is not run");
        run.setOutcome("STUCK");

        TestPlan.QaResult qa = new TestPlan.QaResult();
        qa.setStatus(TestPlan.CaseStatus.PASS);
        qa.setSetAt("2026-12-16T10:05:00Z");
        c.setQaResult(qa);
        assertEquals(TestPlan.CaseStatus.PASS, c.getStatus());

        run.setOutcome("FAILED");
        run.setFinishedAt("2026-12-16T11:00:00Z");
        assertEquals(TestPlan.CaseStatus.FAIL, c.getStatus(), "the newer of the two decides");
        assertEquals("automation", c.getStatusSource());
    }

    @Test
    void editingACaseKeepsItsQaResult() {
        readyPlan();
        service.setResult("p1", "C2", TestPlan.CaseStatus.PASS, null);
        TestPlan.PlanCase edited = planCase("C2", "BannerSpacingRenamed", TestPlan.PlanCase.Kind.MANUAL);

        service.saveCase("p1", edited);

        assertEquals(TestPlan.CaseStatus.PASS, store.find("p1").orElseThrow().getCases().get(1).getStatus());
    }

    /** Found on the phone: a batch an hour after the last one ran against a session Appium had ended. */
    @Test
    void aSessionAppiumHasEndedIsReplacedBeforeAnythingRuns() {
        readyPlan();
        phone.active = true;
        phone.alive = false;

        service.automate("p1", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());

        assertEquals(1, phone.connects, "a fresh session, not the dead one");
        assertNotNull(batches.batch);
    }

    // --- changing many cases at once ---

    /** The C1 and C3 renames: "Buy Gold" became "Save Instantly"; C2 repeated word for word. */
    private static final String RENAME = """
            {"changes":[
              {"id":"C1","why":"Renamed the entry button","case":{"name":"BuyGoldSuccess","kind":"AUTOMATE",
                "preconditions":["Unleash: Buy Gold revamp ON"],"paymentMock":{"autoPay":"SUCCESS","manualPay":"SUCCESS"},
                "steps":[{"action":"Tap Save Instantly","expected":""},{"action":"Tap Buy Now","expected":"Payment successful"}]}},
              {"id":"C2","why":"nothing really","case":{"name":"BannerSpacing","kind":"MANUAL",
                "preconditions":["Unleash: Buy Gold revamp ON"],
                "steps":[{"action":"Tap Buy Gold","expected":""},{"action":"Tap Buy Now","expected":"Payment successful"}]}},
              {"id":"C3","why":"Renamed the entry button","case":{"name":"PriceNotchDoesNothing","kind":"AUTOMATE",
                "preconditions":["Unleash: Buy Gold revamp ON"],
                "steps":[{"action":"Tap Save Instantly","expected":""},{"action":"Tap Buy Now","expected":"Payment successful"}]}},
              {"id":"C99","why":"a case that does not exist","case":{"name":"Ghost","kind":"AUTOMATE","steps":[{"action":"x"}]}}
            ]}""";

    private TestPlan waitForRevision() throws Exception {
        for (int i = 0; i < 200; i++) {
            TestPlan plan = store.find("p1").orElseThrow();
            if (plan.getRevision() != null && plan.getRevision().getState() != TestPlan.Revision.State.WORKING) return plan;
            Thread.sleep(10);
        }
        throw new AssertionError("the revision never finished");
    }

    @Test
    void anInstructionProposesEditsAndChangesNothingYet() throws Exception {
        readyPlan();
        model.replies.add(RENAME);

        service.revise("p1", "The Buy Gold button is now called Save Instantly", List.of());
        TestPlan plan = waitForRevision();

        assertEquals(TestPlan.Revision.State.READY, plan.getRevision().getState());
        assertEquals(List.of("C1", "C3"), plan.getRevision().getChanges().stream().map(TestPlan.CaseChange::getCaseId).toList(),
                "C2 did not differ and C99 does not exist");
        assertEquals("Tap Buy Gold", plan.getCases().get(0).getSteps().get(0), "nothing applied on its own");
        assertTrue(model.messages.get(0).toString().contains("now called Save Instantly")
                || model.systems.get(0).contains("instruction"), "the instruction reaches the model");
    }

    @Test
    void applyingChangesOnlyTheChosenCasesAndKeepsTheirResults() throws Exception {
        readyPlan();
        service.setResult("p1", "C1", TestPlan.CaseStatus.PASS, null);
        model.replies.add(RENAME);
        service.revise("p1", "The Buy Gold button is now called Save Instantly", List.of());
        waitForRevision();

        service.applyRevision("p1", List.of("C1"));

        TestPlan plan = store.find("p1").orElseThrow();
        assertEquals(List.of("Tap Save Instantly", "Tap Buy Now"), plan.getCases().get(0).getSteps());
        assertEquals("C1", plan.getCases().get(0).getId());
        assertEquals(TestPlan.CaseStatus.PASS, plan.getCases().get(0).getStatus(), "its result is kept");
        assertEquals("SUCCESS", plan.getCases().get(0).getPaymentMock().getAutoPay());
        assertEquals("Tap Buy Gold", plan.getCases().get(2).getSteps().get(0), "C3 was not chosen");
        assertEquals(List.of("C3"), plan.getRevision().getChanges().stream().map(TestPlan.CaseChange::getCaseId).toList());

        service.discardRevision("p1");
        assertNull(store.find("p1").orElseThrow().getRevision());
    }

    @Test
    void onlyTheNamedCasesAreSentToTheModel() throws Exception {
        readyPlan();
        service.revise("p1", "make it manual", List.of("C2"));
        waitForRevision();

        String sent = model.messages.get(0).toString();
        assertTrue(sent.contains("BannerSpacing"), sent);
        assertFalse(sent.contains("PriceNotchDoesNothing"), "only C2 was asked about");
    }

    @Test
    void aBlankInstructionIsRefused() {
        readyPlan();
        assertThrows(IllegalArgumentException.class, () -> service.revise("p1", "  ", List.of()));
    }

    @Test
    void aFailedRevisionSaysWhyAndChangesNothing() throws Exception {
        readyPlan();
        model.replies.add("not json");

        service.revise("p1", "rename it", List.of());
        TestPlan plan = waitForRevision();

        assertEquals(TestPlan.Revision.State.FAILED, plan.getRevision().getState());
        assertTrue(plan.getRevision().getMessage().contains("JSON"), plan.getRevision().getMessage());
        assertThrows(IllegalStateException.class, () -> service.applyRevision("p1", List.of()));
    }

    @Test
    void aPlanStillDraftingCannotBeEditedOrRun() {
        TestPlan plan = new TestPlan();
        plan.setId("p2");
        plan.setStatus(TestPlan.Status.DRAFTING);
        store.save(plan);

        assertThrows(IllegalStateException.class,
                () -> service.automate("p2", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings()));
        assertThrows(IllegalStateException.class,
                () -> service.saveCase("p2", planCase(null, "X", TestPlan.PlanCase.Kind.AUTOMATE)));
    }

    @Test
    void automateConnectsToThePhoneWhenNoSessionIsOpen() {
        String id = readyPlan().getId();

        service.automate(id, List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());
        service.automate(id, List.of(), TargetArea.GOLD, new AutonomousRunner.Settings());

        assertEquals(1, phone.connects, "connected once, then reused");
        assertNotNull(batches.started);
    }

    @Test
    void withNoPhoneNothingStartsAndTheTesterIsToldWhy() {
        String id = readyPlan().getId();
        phone.refuses = true;

        var thrown = assertThrows(IllegalStateException.class,
                () -> service.automate(id, List.of(), TargetArea.GOLD, new AutonomousRunner.Settings()));

        assertTrue(thrown.getMessage().contains("Could not connect to the phone"), thrown.getMessage());
        assertNull(batches.started, "no batch started");
    }

    @Test
    void casesWithTheSameFlagsRunTogetherAndFlagsSurviveTheDisk() {
        var on = new com.jar.flowcapture.unleash.FlagSetting("locker-cta", true, "TEST", "{\"amount\":500}");
        TestPlan plan = new TestPlan();
        plan.getExperiments().add(experiment("amount"));
        plan.setId("flags");
        plan.setStatus(TestPlan.Status.READY);
        for (String id : List.of("C1", "C2", "C3", "C4")) {
            plan.getCases().add(planCase(id, "Case" + id, TestPlan.PlanCase.Kind.AUTOMATE));
        }
        store.save(plan);
        service.setFlags("flags", List.of("C1", "C3"), List.of(on));

        assertEquals(List.of("C1", "C3", "C2", "C4"),
                service.automate("flags", List.of(), TargetArea.GOLD, new AutonomousRunner.Settings()));
        assertEquals(List.of(on), batches.started.get(1).flags());
        assertThrows(IllegalArgumentException.class, () -> service.setFlags("flags", List.of("C2"), List.of(on, on)));
    }

    private static TestPlan.Experiment experiment(String... changeable) {
        TestPlan.Experiment e = new TestPlan.Experiment();
        e.setName("locker-cta");
        e.setPurpose("amount on the Locker button");
        e.setChangeable(new ArrayList<>(List.of(changeable)));
        return e;
    }

    private TestPlan planWithExperiment(String... changeable) {
        TestPlan plan = new TestPlan();
        plan.setId("exp");
        plan.setStatus(TestPlan.Status.READY);
        for (String id : List.of("C1", "C2")) plan.getCases().add(planCase(id, "Case" + id, TestPlan.PlanCase.Kind.AUTOMATE));
        plan.getCases().get(0).setPreconditions(new ArrayList<>(List.of("Unleash: value CTA ON", "user has a gold balance")));
        store.save(plan);
        return service.setExperiments("exp", List.of(experiment(changeable)));
    }

    private static com.jar.flowcapture.unleash.FlagSetting flag(String name, String payload) {
        return new com.jar.flowcapture.unleash.FlagSetting(name, true, "TEST", payload);
    }

    @Test
    void onlyListedExperimentsAndOnlyTheirTickedFieldsCanBeSet() {
        planWithExperiment();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.setFlags("exp", List.of("C1"),
                List.of(flag("other-flag", null)))).getMessage().contains("Experiments"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.setFlags("exp", List.of("C1"),
                List.of(flag("locker-cta", "{\"amount\":500}")))).getMessage().contains("not ticked"));
        service.setFlags("exp", List.of("C1"), List.of(flag("locker-cta", null)));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.setExperiments("exp", List.of()))
                .getMessage().contains("C1 uses locker-cta"));
        assertEquals(List.of(), unleash.writes, "looking things up changes nothing");
    }

    @Test
    void suggestedFlagsWaitForApprovalAndTakeOverTheirPreconditions() throws Exception {
        planWithExperiment("amount");
        model.replies.add("""
                {"cases":[
                  {"id":"C1","why":"needs ₹500","flags":[{"name":"locker-cta","enabled":true,"variant":"TEST","set":{"amount":500},"homeFeedShows":"Save ₹500"}],
                   "handledPreconditions":["Unleash: value CTA ON"]},
                  {"id":"C2","why":"bad","flags":[{"name":"locker-cta","enabled":true,"variant":"TEST","set":{"colour":"red"}}]}]}""");
        service.suggestFlags("exp");
        TestPlan plan = service.get("exp");
        for (int i = 0; i < 200 && plan.getRevision().getState() == TestPlan.Revision.State.WORKING; i++) {
            Thread.sleep(10);
            plan = service.get("exp");
        }
        assertEquals(TestPlan.Revision.State.READY, plan.getRevision().getState(), plan.getRevision().getMessage());
        assertEquals(List.of(), plan.getCases().get(0).getFlags(), "nothing is set until it is applied");
        assertTrue(plan.getRevision().getMessage().contains("C2"), plan.getRevision().getMessage());

        service.applyRevision("exp", List.of("C1"));
        TestPlan.PlanCase c = service.get("exp").getCases().get(0);
        assertEquals("Save ₹500", c.getFlags().get(0).sign());
        assertTrue(new org.json.JSONObject(c.getFlags().get(0).payload()).similar(new org.json.JSONObject("{\"amount\":500}")));
        assertEquals(List.of("user has a gold balance"), c.getPreconditions());
    }

    @Test
    void whenFigmaRefusesTheScreenshotsCarryThePlan() {
        TestPlan plan = new TestPlan();
        plan.setId("shots");
        plan.setStatus(TestPlan.Status.DRAFTING);
        store.save(plan);
        model.replies.add("{\"screens\":[{\"screenshot\":1,\"name\":\"Pause page\",\"texts\":[\"Pause savings\"]}]}");
        model.replies.add("{\"title\":\"Pause\",\"requirements\":[{\"text\":\"Pause shows a page\"}]}");

        service.draftInBackground("shots", prd(), List.of(), FigmaLink.parseAll("https://www.figma.com/design/K/N?node-id=1-2"),
                List.of(new ScreenshotReader.Screenshot("a.png", "/9j/", List.of())));

        TestPlan after = store.find("shots").orElseThrow();
        assertEquals(TestPlan.Status.READY, after.getStatus(), after.getStatusMessage());
        assertEquals(List.of("Pause page"), after.getFigmaScreens());
        assertTrue(after.getNotes().get(0).contains("only the screenshots were used"), after.getNotes().toString());
        assertTrue(model.systems.get(2).contains("Pause savings"), "cases can quote the copy");
    }
}
