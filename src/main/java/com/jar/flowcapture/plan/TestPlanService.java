package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.AutonomousRunner;
import com.jar.flowcapture.autonomous.BatchRunService;
import com.jar.flowcapture.autonomous.RunnerTestCase;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.reuse.LocatorIndexService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Test plans: drafting them in the background, editing them, and automating their cases.
 *
 * Automating goes through the batch runner even for one case. One path means one set of
 * guardrails — the same home check, the same per-case flow, the same status a page can poll —
 * and "automate this case" is just a batch of one.
 */
@Slf4j
@Service
public class TestPlanService {

    private final TestPlanStore store;
    private final TestPlanDrafter drafter;
    private final FigmaClient figma;
    private final BatchRunService batches;
    private final LocatorIndexService locatorIndex;
    private final com.jar.flowcapture.appium.AppiumSessionService appium;
    private final ExecutorService drafting = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "test-plan-drafter");
        thread.setDaemon(true);
        return thread;
    });

    /** Which plan the batch in flight belongs to, so its results land on the right cases. */
    private record ActiveRun(String planId, Instant batchStartedAt, Map<String, String> caseIdByName) {}

    private volatile ActiveRun active;

    public TestPlanService(TestPlanStore store, TestPlanDrafter drafter, FigmaClient figma,
                           BatchRunService batches, LocatorIndexService locatorIndex,
                           com.jar.flowcapture.appium.AppiumSessionService appium) {
        this.appium = appium;
        this.store = store;
        this.drafter = drafter;
        this.figma = figma;
        this.batches = batches;
        this.locatorIndex = locatorIndex;
    }

    /**
     * Saves the plan as DRAFTING and drafts it in the background.
     *
     * Everything that can be refused without the network is refused here, before anything is
     * saved: a bad Figma link or a missing token should be an error on the form, not a plan
     * that fails a minute later.
     */
    public TestPlan create(String title, String entryPath, PrdDocument prd, String figmaUrl) {
        if (prd == null || prd.isEmpty()) {
            throw new IllegalArgumentException("Upload the PRD as a PDF, or paste its text.");
        }
        List<FigmaLink> links = FigmaLink.parseAll(figmaUrl);
        if (!links.isEmpty() && !figma.isConfigured()) {
            throw new IllegalStateException("A Figma link was given but no Figma token is set. Launch the studio "
                    + "with FIGMA_TOKEN set, or leave the link out to draft from the PRD alone.");
        }
        if (!drafter.isAvailable()) {
            throw new IllegalStateException("No model is configured — set flow-capture.bifrost.enabled and "
                    + "FLOW_CAPTURE_BIFROST_KEY.");
        }

        TestPlan plan = new TestPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setTitle(title == null ? "" : title.trim());
        plan.setEntryPath(entryPath == null ? "" : entryPath.trim());
        plan.setCreatedAt(Instant.now().toString());
        plan.setPrdName(prd.name());
        plan.setFigmaUrl(figmaUrl == null ? "" : figmaUrl.trim());
        plan.setStatus(TestPlan.Status.DRAFTING);
        plan.setStatusMessage(links.isEmpty() ? "Waiting to read the PRD" : "Waiting to read the PRD and Figma");
        store.save(plan);

        drafting.submit(() -> draftInBackground(plan.getId(), prd, links));
        return plan;
    }

    void draftInBackground(String planId, PrdDocument prd, List<FigmaLink> links) {
        TestPlan plan = store.find(planId).orElse(null);
        if (plan == null) return;
        try {
            FigmaDesign design = null;
            if (links != null && !links.isEmpty()) {
                progress(plan, "Reading the Figma design");
                design = figma.readAll(links);
                plan.setFigmaScreens(design.screens().stream().map(FigmaDesign.Screen::name).toList());
                plan.setFigmaSkipped(design.skipped());
                plan.getNotes().addAll(design.notes());
            }
            drafter.draft(plan, prd, design, message -> progress(plan, message));
            plan.setStatus(TestPlan.Status.READY);
            plan.setStatusMessage(plan.getCases().size() + " cases for " + plan.getRequirements().size() + " requirements");
        } catch (Exception e) {
            log.warn("Drafting test plan {} failed", planId, e);
            plan.setStatus(TestPlan.Status.FAILED);
            plan.setStatusMessage(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        store.save(plan);
    }

    private void progress(TestPlan plan, String message) {
        plan.setStatusMessage(message);
        store.save(plan);
    }

    public List<TestPlan> all() {
        return store.all();
    }

    /** The plan, with the latest results of any run of its cases written in. */
    public TestPlan get(String id) {
        TestPlan plan = require(id);
        if (absorbResults(plan)) store.save(plan);
        return plan;
    }

    public boolean delete(String id) {
        return store.delete(id);
    }

    // --- editing -------------------------------------------------------------------------

    public TestPlan.PlanCase saveCase(String planId, TestPlan.PlanCase edited) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        validate(edited);
        List<TestPlan.PlanCase> cases = plan.getCases();
        if (edited.getId() == null || edited.getId().isBlank()) {
            edited.setId(nextId(cases));
            cases.add(edited);
        } else {
            int at = indexOf(cases, edited.getId());
            // The result belongs to the run, not the edit: an edit that dropped it would make a
            // failed case look never-run.
            edited.setLastRun(cases.get(at).getLastRun());
            edited.setQaResult(cases.get(at).getQaResult());
            cases.set(at, edited);
        }
        requireUniqueName(cases, edited);
        store.save(plan);
        return edited;
    }

    public void deleteCase(String planId, String caseId) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        plan.getCases().remove(indexOf(plan.getCases(), caseId));
        store.save(plan);
    }

    static void validate(TestPlan.PlanCase c) {
        if (c.getName() == null || !c.getName().matches("[A-Za-z][A-Za-z0-9]*")) {
            throw new IllegalArgumentException("A case name becomes a Java class name: letters and digits, "
                    + "starting with a letter.");
        }
        List<String> steps = c.getSteps() == null ? List.of() : c.getSteps().stream()
                .map(s -> s == null ? "" : s.trim()).toList();
        if (steps.stream().allMatch(String::isEmpty)) {
            throw new IllegalArgumentException("A case needs at least one step.");
        }
        if (c.getKind() == null) c.setKind(TestPlan.PlanCase.Kind.AUTOMATE);
        if (c.getPaymentMock() != null) {
            TestPlan.PaymentMock mock = TestPlan.PaymentMock.of(c.getPaymentMock().getAutoPay(), c.getPaymentMock().getManualPay());
            if (mock == null) {
                throw new IllegalArgumentException("Payment mock statuses must be one of " + TestPlan.PaymentMock.STATUSES);
            }
            c.setPaymentMock(mock);
        }
        if (c.getCovers() == null) c.setCovers(new ArrayList<>());
        if (c.getPreconditions() == null) c.setPreconditions(new ArrayList<>());
        if (c.getExpected() == null) c.setExpected(new ArrayList<>());
    }

    // --- automating ----------------------------------------------------------------------

    /**
     * Runs the chosen AUTOMATE cases, or all of them when none are named.
     *
     * Manual and deferred cases are left out rather than refused, so "automate all" means
     * "everything the autopilot can do".
     */
    public List<String> automate(String planId, List<String> caseIds, TargetArea area,
                                 AutonomousRunner.Settings settings) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        boolean all = caseIds == null || caseIds.isEmpty();
        List<TestPlan.PlanCase> chosen = plan.getCases().stream()
                .filter(c -> all || caseIds.contains(c.getId()))
                .filter(c -> c.getKind() == TestPlan.PlanCase.Kind.AUTOMATE)
                .toList();
        if (chosen.isEmpty()) {
            throw new IllegalArgumentException(all ? "This plan has no cases marked AUTOMATE."
                    : "That case is not marked AUTOMATE; a manual or deferred case is not run.");
        }

        connectToThePhone();
        List<RunnerTestCase> runnable = chosen.stream().map(TestPlanService::toRunnerCase).toList();
        Map<String, String> ids = new HashMap<>();
        chosen.forEach(c -> ids.put(c.getName(), c.getId()));

        locatorIndex.refresh();
        batches.start(runnable, area == null ? TargetArea.GOLD : area, settings);
        var batch = batches.batch();
        active = new ActiveRun(planId, batch == null ? null : batch.startedAt(), ids);
        return chosen.stream().map(TestPlan.PlanCase::getId).toList();
    }

    /**
     * The recorder page has a Connect button; a plan has only Automate, so Automate connects.
     * Without a session every case fails for a reason that is not about it ("could not get
     * back to the home screen"), so no phone means nothing starts and the tester is told why.
     */
    private void connectToThePhone() {
        if (appium.isActive()) return;
        try {
            appium.startSession();
        } catch (Exception e) {
            throw new IllegalStateException("Could not connect to the phone, so nothing was run: " + e.getMessage()
                    + " Check that the phone is plugged in and allowed for USB debugging, and that Appium is running.", e);
        }
        if (!appium.isActive()) {
            throw new IllegalStateException("Could not connect to the phone, so nothing was run.");
        }
    }

    static RunnerTestCase toRunnerCase(TestPlan.PlanCase c) {
        List<String> steps = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < c.getSteps().size(); i++) {
            String step = c.getSteps().get(i) == null ? "" : c.getSteps().get(i).trim();
            if (step.isEmpty()) continue;
            steps.add(step);
            expected.add(c.getExpected() != null && i < c.getExpected().size() ? c.getExpected().get(i) : "");
        }
        TestPlan.PaymentMock mock = c.getPaymentMock();
        return new RunnerTestCase(c.getName(), c.getPreconditions(), steps, expected,
                mock == null ? null : new RunnerTestCase.PaymentMock(mock.getAutoPay(), mock.getManualPay()));
    }

    /** @return true when a case's result changed */
    boolean absorbResults(TestPlan plan) {
        ActiveRun run = active;
        var batch = batches.batch();
        if (run == null || batch == null || !run.planId().equals(plan.getId())
                || !Objects.equals(run.batchStartedAt(), batch.startedAt())) {
            return false;
        }
        boolean changed = false;
        for (BatchRunService.CaseResult result : batch.cases()) {
            String caseId = run.caseIdByName().get(result.name());
            if (caseId == null) continue;
            boolean skipped = BatchRunService.CaseResult.SKIPPED.equals(result.state());
            if (result.report() == null && !skipped) continue;
            TestPlan.RunResult outcome = new TestPlan.RunResult();
            if (skipped) {
                outcome.setOutcome("SKIPPED");
                outcome.setReason(result.note());
            } else {
                outcome.setOutcome(result.report().outcome().name());
                outcome.setSuccess(result.report().outcome().isSuccess());
                outcome.setReason(result.report().reason());
                outcome.setStepsRecorded(result.report().stepsRecorded());
                outcome.setSoftFailures(new java.util.ArrayList<>(result.report().softFailures()));
            }
            for (TestPlan.PlanCase c : plan.getCases()) {
                if (!c.getId().equals(caseId) || sameResult(c.getLastRun(), outcome)) continue;
                outcome.setFinishedAt(Instant.now().toString());
                c.setLastRun(outcome);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * QA's own verdict on a case, for a manual case or instead of (or over) a run. A null
     * status takes QA's verdict away, so the case shows its run again, or NOT_RUN.
     */
    public TestPlan.PlanCase setResult(String planId, String caseId, TestPlan.CaseStatus status, String note) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        TestPlan.PlanCase target = plan.getCases().stream().filter(c -> c.getId().equals(caseId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No case " + caseId + " in this plan"));
        if (status == null || status == TestPlan.CaseStatus.NOT_RUN && target.getLastRun() == null) {
            target.setQaResult(null);
        } else {
            TestPlan.QaResult result = new TestPlan.QaResult();
            result.setStatus(status);
            result.setNote(note == null || note.isBlank() ? null : note.strip());
            result.setSetAt(Instant.now().toString());
            target.setQaResult(result);
        }
        store.save(plan);
        return target;
    }

    private static boolean sameResult(TestPlan.RunResult a, TestPlan.RunResult b) {
        return a != null && Objects.equals(a.getOutcome(), b.getOutcome()) && Objects.equals(a.getReason(), b.getReason())
                && a.getStepsRecorded() == b.getStepsRecorded()
                && Objects.equals(a.getSoftFailures(), b.getSoftFailures());
    }

    // --- helpers -------------------------------------------------------------------------

    private TestPlan require(String id) {
        return store.find(id).orElseThrow(() -> new IllegalArgumentException("No test plan " + id));
    }

    private static void requireEditable(TestPlan plan) {
        if (plan.getStatus() == TestPlan.Status.DRAFTING) {
            throw new IllegalStateException("The plan is still being drafted.");
        }
    }

    private static int indexOf(List<TestPlan.PlanCase> cases, String id) {
        for (int i = 0; i < cases.size(); i++) {
            if (cases.get(i).getId().equals(id)) return i;
        }
        throw new IllegalArgumentException("No case " + id + " in this plan");
    }

    private static String nextId(List<TestPlan.PlanCase> cases) {
        int max = 0;
        for (TestPlan.PlanCase c : cases) {
            try {
                max = Math.max(max, Integer.parseInt(c.getId().substring(1)));
            } catch (RuntimeException ignored) {
                // a hand-made id; numbering carries on past the rest
            }
        }
        return "C" + (max + 1);
    }

    private static void requireUniqueName(List<TestPlan.PlanCase> cases, TestPlan.PlanCase edited) {
        long same = cases.stream().filter(c -> c.getName().equalsIgnoreCase(edited.getName())).count();
        if (same > 1) {
            throw new IllegalArgumentException("Another case is already called " + edited.getName()
                    + "; each becomes its own test class.");
        }
    }
}
