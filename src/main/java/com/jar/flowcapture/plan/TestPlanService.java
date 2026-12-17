package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.AutonomousRunner;
import com.jar.flowcapture.autonomous.BatchRunService;
import com.jar.flowcapture.autonomous.RunnerTestCase;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.reuse.LocatorIndexService;
import com.jar.flowcapture.unleash.FlagKeeper;
import com.jar.flowcapture.unleash.FlagSetting;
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
    private final FlagKeeper flagKeeper;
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
                           com.jar.flowcapture.appium.AppiumSessionService appium, FlagKeeper flagKeeper) {
        this.flagKeeper = flagKeeper;
        this.appium = appium;
        this.store = store;
        this.drafter = drafter;
        this.figma = figma;
        this.batches = batches;
        this.locatorIndex = locatorIndex;
    }

    /** Whether a Bifrost key is set. */
    public boolean canDraft() {
        return drafter.isAvailable();
    }

    /**
     * Saves the plan as DRAFTING and drafts it in the background.
     *
     * Everything that can be refused without the network is refused here, before anything is
     * saved: a bad Figma link or a missing token should be an error on the form, not a plan
     * that fails a minute later.
     */
    public TestPlan create(String title, String entryPath, PrdDocument prd, List<PrdDocument> techDocs, String figmaUrl,
                           List<ScreenshotReader.Screenshot> screenshots) {
        if (prd == null || prd.isEmpty()) {
            throw new IllegalArgumentException("Upload the PRD as a PDF, or paste its text.");
        }
        List<FigmaLink> links = FigmaLink.parseAll(figmaUrl);
        if (!links.isEmpty() && !figma.isConfigured() && screenshots.isEmpty()) {
            throw new IllegalStateException("A Figma link was given but no Figma token is set. Add yours on "
                    + "the Setup page, or upload screenshots of the design.");
        }
        if (!drafter.isAvailable()) {
            throw new IllegalStateException("No Bifrost API key is set. Add yours "
                    + "on the Setup page.");
        }

        TestPlan plan = new TestPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setTitle(title == null ? "" : title.trim());
        plan.setEntryPath(entryPath == null ? "" : entryPath.trim());
        plan.setCreatedAt(Instant.now().toString());
        plan.setPrdName(prd.name());
        plan.setFigmaUrl(figmaUrl == null ? "" : figmaUrl.trim());
        plan.setScreenshots(screenshots.stream().map(ScreenshotReader.Screenshot::name).toList());
        plan.setTechDocs(techDocs.stream().map(PrdDocument::name).toList());
        plan.setStatus(TestPlan.Status.DRAFTING);
        plan.setStatusMessage("Waiting to start");
        store.save(plan);

        drafting.submit(() -> draftInBackground(plan.getId(), prd, techDocs, links, screenshots));
        return plan;
    }

    void draftInBackground(String planId, PrdDocument prd, List<PrdDocument> techDocs, List<FigmaLink> links,
                           List<ScreenshotReader.Screenshot> screenshots) {
        TestPlan plan = store.find(planId).orElse(null);
        if (plan == null) return;
        try {
            FigmaDesign design = null;
            if (!links.isEmpty()) {
                progress(plan, "Reading the Figma design");
                try {
                    design = figma.readAll(links);
                } catch (RuntimeException e) {
                    if (screenshots.isEmpty()) throw e;
                    plan.getNotes().add("The Figma link could not be read, so only the screenshots were used. " + e.getMessage());
                }
            }
            if (!screenshots.isEmpty()) {
                FigmaDesign pictures = drafter.readScreenshots(screenshots, message -> progress(plan, message));
                design = design == null ? pictures : design.plus(pictures);
            }
            if (design != null) {
                plan.setFigmaScreens(design.screens().stream().map(FigmaDesign.Screen::name).toList());
                plan.setFigmaSkipped(design.skipped());
                plan.getNotes().addAll(design.notes());
            }
            drafter.draft(plan, prd, techDocs, design, message -> progress(plan, message));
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
        checkFlags(plan, edited.getFlags());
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
        if (c.getKind() == null) c.setKind(TestPlan.PlanCase.Kind.AUTOMATE);
        boolean sentenceWillDo = c.getKind() != TestPlan.PlanCase.Kind.AUTOMATE && c.getTitle() != null && !c.getTitle().isBlank();
        if (steps.stream().allMatch(String::isEmpty) && !sentenceWillDo) {
            throw new IllegalArgumentException("A case needs at least one step.");
        }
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
        c.setFlags(checked(c.getFlags()));
    }

    private static List<FlagSetting> checked(List<FlagSetting> flags) {
        List<FlagSetting> kept = flags == null ? new ArrayList<>() : new ArrayList<>(flags);
        if (kept.stream().map(FlagSetting::name).distinct().count() < kept.size()) {
            throw new IllegalArgumentException("The same flag is listed twice.");
        }
        return kept;
    }

    /** Only listed experiments, and only what their list entry allows. Asks Unleash; changes nothing there. */
    private void checkFlags(TestPlan plan, List<FlagSetting> flags) {
        if (flags == null || flags.isEmpty()) return;
        Map<String, List<String>> changeable = new HashMap<>();
        plan.getExperiments().forEach(e -> changeable.put(e.getName(), e.getChangeable()));
        for (FlagSetting flag : flags) {
            if (!changeable.containsKey(flag.name())) {
                throw new IllegalArgumentException(flag.name() + " is not in this plan's Experiments list. Add it there first.");
            }
        }
        flagKeeper.check(flags, changeable::get);
    }

    /** Replaces the plan's list of experiments. */
    public TestPlan setExperiments(String planId, List<TestPlan.Experiment> experiments) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        List<TestPlan.Experiment> kept = experiments == null ? new ArrayList<>() : new ArrayList<>(experiments);
        java.util.Set<String> names = new java.util.HashSet<>();
        for (TestPlan.Experiment e : kept) {
            e.setName(new FlagSetting(e.getName(), true, null, null).name());
            if (!names.add(e.getName())) throw new IllegalArgumentException(e.getName() + " is listed twice.");
            if (e.getPurpose() == null || e.getPurpose().isBlank()) {
                throw new IllegalArgumentException("Say in a few words what " + e.getName() + " is for.");
            }
            if (e.getChangeable() == null) e.setChangeable(new ArrayList<>());
            flagKeeper.live(e.getName());
        }
        for (TestPlan.PlanCase c : plan.getCases()) {
            for (FlagSetting f : c.getFlags() == null ? List.<FlagSetting>of() : c.getFlags()) {
                if (!names.contains(f.name())) {
                    throw new IllegalArgumentException(c.getId() + " uses " + f.name() + ". Take it off the case before removing it here.");
                }
            }
        }
        plan.setExperiments(kept);
        store.save(plan);
        return plan;
    }

    /**
     * Asks the model which experiments each automated case needs. A proposal like any other
     * change to the cases: a person applies it.
     */
    public TestPlan suggestFlags(String planId) {
        TestPlan plan = require(planId);
        if (plan.getExperiments().isEmpty()) {
            throw new IllegalArgumentException("List the experiments first, so the right flags can be suggested.");
        }
        List<String> automated = plan.getCases().stream()
                .filter(c -> c.getKind() == TestPlan.PlanCase.Kind.AUTOMATE).map(TestPlan.PlanCase::getId).toList();
        if (automated.isEmpty()) throw new IllegalArgumentException("This plan has no cases marked AUTOMATE.");
        return propose(planId, "Set the Unleash flags each case needs", automated, (p, cases, progress) -> {
            Map<String, org.json.JSONObject> live = new HashMap<>();
            p.getExperiments().forEach(e -> live.put(e.getName(), flagKeeper.live(e.getName())));
            return drafter.suggestFlags(p, cases, live, progress);
        });
    }

    /** Gives the named cases the same flags, in place of any they had. */
    public TestPlan setFlags(String planId, List<String> caseIds, List<FlagSetting> flags) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        if (caseIds == null || caseIds.isEmpty()) throw new IllegalArgumentException("Say which cases get the flags.");
        checkFlags(plan, checked(flags));
        for (TestPlan.PlanCase c : plan.getCases()) {
            if (caseIds.contains(c.getId())) c.setFlags(checked(flags));
        }
        store.save(plan);
        return plan;
    }

    /**
     * Cases that need the same flags one after another, otherwise in plan order: each change
     * of flags costs a wait and puts test values in front of everyone on the environment.
     */
    static List<TestPlan.PlanCase> groupedByFlags(List<TestPlan.PlanCase> cases) {
        Map<List<FlagSetting>, List<TestPlan.PlanCase>> groups = new java.util.LinkedHashMap<>();
        for (TestPlan.PlanCase c : cases) {
            List<FlagSetting> key = c.getFlags() == null ? List.of() : c.getFlags().stream()
                    .sorted(java.util.Comparator.comparing(FlagSetting::name)).toList();
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(c);
        }
        return groups.values().stream().flatMap(List::stream).toList();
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
        List<TestPlan.PlanCase> chosen = groupedByFlags(plan.getCases().stream()
                .filter(c -> all || caseIds.contains(c.getId()))
                .filter(c -> c.getKind() == TestPlan.PlanCase.Kind.AUTOMATE)
                .toList());
        if (chosen.isEmpty()) {
            throw new IllegalArgumentException(all ? "This plan has no cases marked AUTOMATE."
                    : "That case is not marked AUTOMATE; a manual or deferred case is not run.");
        }

        // All of them before the phone is touched: a typo in the last case should not surface an hour in.
        chosen.stream().map(TestPlan.PlanCase::getFlags).filter(Objects::nonNull).distinct().forEach(f -> checkFlags(plan, f));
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
        try {
            appium.ensureAlive();
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage() + " Nothing was run.", e);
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
                mock == null ? null : new RunnerTestCase.PaymentMock(mock.getAutoPay(), mock.getManualPay()), c.getFlags());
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
                outcome.setModelCalls(result.report().modelCalls());
                outcome.setRemembered(result.report().remembered());
                outcome.setQuickCalls(result.report().quickCalls());
                outcome.setDollars(result.report().dollars());
                outcome.setSoftFailures(new java.util.ArrayList<>(result.report().softFailures()));
            }
            for (TestPlan.PlanCase c : plan.getCases()) {
                if (!c.getId().equals(caseId) || sameResult(c.getLastRun(), outcome)) continue;
                // Not having run says nothing new about a case that has.
                if (skipped && c.getLastRun() != null && !"SKIPPED".equals(c.getLastRun().getOutcome())) continue;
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

    // --- changing many cases at once ------------------------------------------------------

    /**
     * Asks the model which cases an instruction changes, and how, in the background. Nothing
     * is changed here: the proposal waits on the plan for a person to apply.
     */
    public TestPlan revise(String planId, String instruction, List<String> caseIds) {
        if (instruction == null || instruction.isBlank()) {
            throw new IllegalArgumentException("Say what changed, e.g. \"The Buy Gold button is now called Save Instantly\".");
        }
        return propose(planId, instruction, caseIds, (plan, cases, progress) ->
                new TestPlanDrafter.Proposal(drafter.revise(plan, cases, instruction, progress), null));
    }

    private interface Work {
        TestPlanDrafter.Proposal run(TestPlan plan, List<TestPlan.PlanCase> cases, java.util.function.Consumer<String> progress);
    }

    private TestPlan propose(String planId, String instruction, List<String> caseIds, Work work) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        if (!drafter.isAvailable()) {
            throw new IllegalStateException("No Bifrost API key is set. Add yours "
                    + "on the Setup page.");
        }
        if (plan.getRevision() != null && plan.getRevision().getState() == TestPlan.Revision.State.WORKING) {
            throw new IllegalStateException("A change is already being worked out for this plan.");
        }
        boolean all = caseIds == null || caseIds.isEmpty();
        List<TestPlan.PlanCase> cases = plan.getCases().stream().filter(c -> all || caseIds.contains(c.getId())).toList();
        if (cases.isEmpty()) throw new IllegalArgumentException("There are no cases to change.");

        TestPlan.Revision revision = new TestPlan.Revision();
        revision.setState(TestPlan.Revision.State.WORKING);
        revision.setInstruction(instruction.strip());
        revision.setStartedAt(Instant.now().toString());
        revision.setMessage("Reading " + cases.size() + " cases");
        plan.setRevision(revision);
        store.save(plan);

        List<TestPlan.PlanCase> snapshot = cases.stream().map(TestPlanService::copyOf).toList();
        drafting.submit(() -> {
            try {
                TestPlanDrafter.Proposal proposal = work.run(plan, snapshot, message -> {
                    revision.setMessage(message);
                    saveRevision(planId, revision);
                });
                revision.setChanges(proposal.changes());
                revision.setState(TestPlan.Revision.State.READY);
                revision.setMessage(proposal.note() != null ? proposal.note()
                        : proposal.changes().isEmpty() ? "No case needs changing for that." : null);
            } catch (Exception e) {
                log.warn("Revising plan {} failed", planId, e);
                revision.setState(TestPlan.Revision.State.FAILED);
                revision.setMessage(e.getMessage());
            }
            saveRevision(planId, revision);
        });
        return plan;
    }

    /** Writes the revision onto the latest saved plan, so edits made meanwhile are not lost. */
    private synchronized void saveRevision(String planId, TestPlan.Revision revision) {
        store.find(planId).ifPresent(latest -> {
            latest.setRevision(revision);
            store.save(latest);
        });
    }

    /**
     * Applies the chosen proposed edits (all when none are named). A case keeps its id, its
     * coverage, its screen and its results; what it says is replaced. A case deleted since the
     * proposal is skipped.
     */
    public synchronized TestPlan applyRevision(String planId, List<String> caseIds) {
        TestPlan plan = require(planId);
        requireEditable(plan);
        TestPlan.Revision revision = plan.getRevision();
        if (revision == null || revision.getState() != TestPlan.Revision.State.READY) {
            throw new IllegalStateException("There are no proposed changes to apply.");
        }
        boolean all = caseIds == null || caseIds.isEmpty();
        List<TestPlan.CaseChange> applied = new ArrayList<>();
        for (TestPlan.CaseChange change : revision.getChanges()) {
            if (!all && !caseIds.contains(change.getCaseId())) continue;
            plan.getCases().stream().filter(c -> c.getId().equals(change.getCaseId())).findFirst().ifPresent(c -> {
                TestPlan.PlanCase after = change.getAfter();
                c.setName(after.getName());
                c.setModule(after.getModule());
                c.setTitle(after.getTitle());
                c.setExpectedResult(after.getExpectedResult());
                c.setKind(after.getKind());
                c.setKindReason(after.getKindReason());
                c.setCovers(new ArrayList<>(after.getCovers()));
                c.setPreconditions(new ArrayList<>(after.getPreconditions()));
                c.setPaymentMock(after.getPaymentMock());
                c.setFlags(checked(after.getFlags()));
                c.setSteps(new ArrayList<>(after.getSteps()));
                c.setExpected(new ArrayList<>(after.getExpected()));
            });
            applied.add(change);
        }
        revision.getChanges().removeAll(applied);
        if (revision.getChanges().isEmpty()) plan.setRevision(null);
        store.save(plan);
        return plan;
    }

    /** Throws the proposal away (or clears a failed one). */
    public synchronized TestPlan discardRevision(String planId) {
        TestPlan plan = require(planId);
        if (plan.getRevision() != null && plan.getRevision().getState() == TestPlan.Revision.State.WORKING) {
            throw new IllegalStateException("Still working it out; wait for it to finish.");
        }
        plan.setRevision(null);
        store.save(plan);
        return plan;
    }

    private static TestPlan.PlanCase copyOf(TestPlan.PlanCase c) {
        TestPlan.PlanCase copy = new TestPlan.PlanCase();
        copy.setId(c.getId());
        copy.setName(c.getName());
        copy.setModule(c.getModule());
        copy.setTitle(c.getTitle());
        copy.setExpectedResult(c.getExpectedResult());
        copy.setScreen(c.getScreen());
        copy.setKind(c.getKind());
        copy.setKindReason(c.getKindReason());
        copy.setCovers(new ArrayList<>(c.getCovers()));
        copy.setPreconditions(new ArrayList<>(c.getPreconditions()));
        copy.setPaymentMock(c.getPaymentMock());
        copy.setFlags(c.getFlags() == null ? new ArrayList<>() : new ArrayList<>(c.getFlags()));
        copy.setSteps(new ArrayList<>(c.getSteps()));
        copy.setExpected(new ArrayList<>(c.getExpected()));
        return copy;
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
