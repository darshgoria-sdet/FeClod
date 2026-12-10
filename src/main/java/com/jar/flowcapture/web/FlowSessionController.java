package com.jar.flowcapture.web;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.capture.*;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.codegen.*;
import com.jar.flowcapture.execute.UtilityExecutor;
import com.jar.flowcapture.mirror.ScreenMirrorService;
import com.jar.flowcapture.replay.FlowReplayService;
import com.jar.flowcapture.replay.ReplayGate;
import com.jar.flowcapture.autonomous.AutonomousRunService;
import com.jar.flowcapture.autonomous.BatchRunService;
import com.jar.flowcapture.autonomous.AutonomousRunner;
import com.jar.flowcapture.autonomous.RunnerTestCase;
import com.jar.flowcapture.autonomous.TestCaseDrafter;
import com.jar.flowcapture.codegen.FileDiffService;
import com.jar.flowcapture.library.FlowLibraryService;
import com.jar.flowcapture.library.FragmentLibraryService;
import com.jar.flowcapture.settings.OutputPathService;
import com.jar.flowcapture.replay.ReplayReport;
import com.jar.flowcapture.reuse.LocatorIndexService;
import com.jar.flowcapture.style.StyleConformanceChecker;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * REST surface the dashboard talks to: device session lifecycle, recording a flow
 * step at a time, previewing generated code live, and finishing a flow to trigger
 * codegen + verification + the style gate + file write.
 */
@Slf4j
@RestController
@RequestMapping("/api/flow")
public class FlowSessionController {

    private final AppiumSessionService appiumSessionService;
    private final FlowSessionService flowSessionService;
    private final ClickResolverService clickResolverService;
    private final LocatorVerificationService locatorVerificationService;
    private final MethodCatalogService methodCatalogService;
    private final LocatorsClassGenerator locatorsClassGenerator;
    private final PageClassGenerator pageClassGenerator;
    private final TestClassGenerator testClassGenerator;
    private final StyleConformanceChecker styleConformanceChecker;
    private final FileWriterService fileWriterService;
    private final UtilityExecutor utilityExecutor;
    private final LocatorIndexService locatorIndexService;
    private final FlowReplayService flowReplayService;
    private final ScreenMirrorService screenMirrorService;
    private final ReplayGate replayGate;
    private final OutputPathService outputPathService;
    private final FlowLibraryService flowLibraryService;
    private final StepCloner stepCloner;
    private final StepRecordingService stepRecordingService;
    private final AutonomousRunService autonomousRunService;
    private final TestCaseDrafter testCaseDrafter;
    private final BatchRunService batchRunService;
    private final FragmentLibraryService fragmentLibraryService;
    private final FileDiffService fileDiffService;

    public FlowSessionController(AppiumSessionService appiumSessionService,
                                  FlowSessionService flowSessionService,
                                  ClickResolverService clickResolverService,
                                  LocatorVerificationService locatorVerificationService,
                                  MethodCatalogService methodCatalogService,
                                  LocatorsClassGenerator locatorsClassGenerator,
                                  PageClassGenerator pageClassGenerator,
                                  TestClassGenerator testClassGenerator,
                                  StyleConformanceChecker styleConformanceChecker,
                                  FileWriterService fileWriterService,
                                  UtilityExecutor utilityExecutor,
                                  LocatorIndexService locatorIndexService,
                                  FlowReplayService flowReplayService,
                                  ScreenMirrorService screenMirrorService,
                                  ReplayGate replayGate,
                                  OutputPathService outputPathService,
                                  FlowLibraryService flowLibraryService,
                                  StepCloner stepCloner,
                                  StepRecordingService stepRecordingService,
                                  AutonomousRunService autonomousRunService,
                                  TestCaseDrafter testCaseDrafter,
                                  BatchRunService batchRunService,
                                  FragmentLibraryService fragmentLibraryService,
                                  FileDiffService fileDiffService) {
        this.appiumSessionService = appiumSessionService;
        this.flowSessionService = flowSessionService;
        this.clickResolverService = clickResolverService;
        this.locatorVerificationService = locatorVerificationService;
        this.methodCatalogService = methodCatalogService;
        this.locatorsClassGenerator = locatorsClassGenerator;
        this.pageClassGenerator = pageClassGenerator;
        this.testClassGenerator = testClassGenerator;
        this.styleConformanceChecker = styleConformanceChecker;
        this.fileWriterService = fileWriterService;
        this.utilityExecutor = utilityExecutor;
        this.locatorIndexService = locatorIndexService;
        this.flowReplayService = flowReplayService;
        this.screenMirrorService = screenMirrorService;
        this.replayGate = replayGate;
        this.outputPathService = outputPathService;
        this.flowLibraryService = flowLibraryService;
        this.stepCloner = stepCloner;
        this.stepRecordingService = stepRecordingService;
        this.autonomousRunService = autonomousRunService;
        this.testCaseDrafter = testCaseDrafter;
        this.batchRunService = batchRunService;
        this.fragmentLibraryService = fragmentLibraryService;
        this.fileDiffService = fileDiffService;
    }

    @PostMapping("/device/connect")
    public Map<String, Object> connectDevice() {
        appiumSessionService.startSession();
        return deviceState();
    }

    /**
     * Connection state plus any foreground-package mismatch. The warning is advisory and never
     * blocks recording — the QA engineer may genuinely be mid-switch between builds — but it
     * has to be visible, because recording against the wrong build fails silently.
     * Map.of rejects null values, so the warning key is only present when there is one.
     */
    private Map<String, Object> deviceState() {
        boolean connected = appiumSessionService.isActive();
        Map<String, Object> state = new java.util.LinkedHashMap<>();
        state.put("connected", connected);
        if (!connected) return state;

        String warning = appiumSessionService.foregroundPackageWarning();
        if (warning != null) state.put("packageWarning", warning);

        // Set up the fast mirror here rather than at boot: the adb forward it depends on is
        // lost every time the cable is unplugged, and connect is the one path guaranteed to
        // run afterwards.
        state.put("mirror", screenMirrorService.prepare().name());

        // The dashboard maps a click to device coordinates with this, not with the mirrored
        // image's pixel size, which is downscaled on the MJPEG path.
        try {
            int[] size = appiumSessionService.screenSize();
            state.put("screenWidth", size[0]);
            state.put("screenHeight", size[1]);
        } catch (RuntimeException e) {
            log.warn("Could not read the device screen size: {}", e.getMessage());
        }
        return state;
    }

    /**
     * Whether a device session is already live. The dashboard is stateless across reloads,
     * so without this it shows "not connected" even while a session is active — misleading,
     * and it leaves the screen mirror blank until the user clicks Connect again.
     */
    @GetMapping("/device/status")
    public Map<String, Object> deviceStatus() {
        return deviceState();
    }

    @PostMapping("/device/disconnect")
    public Map<String, Object> disconnectDevice() {
        appiumSessionService.stopSession();
        return Map.of("connected", false);
    }

    @PostMapping("/start")
    public RecordedFlow startFlow(@RequestBody StartFlowRequest request) {
        // The target repo is a live working copy QA may pull or edit between recordings, so
        // the reuse index is rebuilt per flow rather than once at boot — a stale index would
        // offer to reuse a locator that no longer exists.
        locatorIndexService.refresh();
        replayGate.clear();
        RecordedFlow flow = flowSessionService.startNewFlow(request.getFlowName());
        flow.setTargetArea(request.getTargetArea() != null ? request.getTargetArea() : TargetArea.GOLD);
        if (request.getGenerateAssertions() != null) {
            flow.setGenerateAssertions(request.getGenerateAssertions());
        }
        flowSessionService.persistCurrentState();
        return flow;
    }

    @Data
    public static class StartFlowRequest {
        private String flowName;
        private TargetArea targetArea;
        /** Boxed so "not sent" is distinguishable from "sent false" and can keep the default. */
        private Boolean generateAssertions;
    }

    /** Resumes a session persisted by a previous (possibly crashed) run of this app, if one exists. */
    @GetMapping("/resumable")
    public Map<String, Object> resumable() {
        boolean hasActive = flowSessionService.hasActiveFlow();
        return Map.of("hasActiveFlow", hasActive, "flow", hasActive ? flowSessionService.requireCurrentFlow() : Map.of());
    }

    /** Discards the in-progress flow with no codegen and no file write — distinct from /finish, which always generates and writes. */
    @PostMapping("/discard")
    public Map<String, Object> discard() {
        flowSessionService.endFlow();
        replayGate.clear();
        return Map.of("discarded", true);
    }

    /**
     * Called when QA clicks a point on the mirrored screenshot. Actually taps the
     * device (the dashboard is a real remote control, not just an observer — without
     * this, the phone never advances and nothing downstream has anything real to show),
     * captures a thumbnail for the step log, records the step, and returns ranked
     * candidate locators plus a live preview of the generated code so far.
     */
    @PostMapping("/step/tap")
    public StepResponse recordTap(@RequestBody TapRequest request) {
        // The device work and the appending live in StepRecordingService because the
        // autonomous runner performs the identical action without an HTTP request. What stays
        // here is what belongs to answering one: the preview, the reuse prompt, the warning.
        var recorded = stepRecordingService.recordTap(request.getX(), request.getY(), request.getActionLabel());
        RecordedStep step = recorded.step();

        ReusableMethod suggestion = methodCatalogService.suggestFor(step);
        RecordedFlow flow = flowSessionService.requireCurrentFlow();

        return new StepResponse(step, suggestion, buildPreview(flow), existingLocatorFor(flow, step),
                locatorWarningFor(recorded.candidates()));
    }

    @Data
    public static class TapRequest {
        private int x;
        private int y;
        private String actionLabel;
    }

    @Data
    public static class StepResponse {
        private final RecordedStep step;
        private final ReusableMethod suggestedExistingMethod;
        private final PreviewResponse preview;
        /** Non-null when this element's locator is already declared elsewhere in the repo and QA should be asked whether to reuse it. */
        private final ExistingLocatorRef existingLocator;
        /**
         * Non-null when the element this step captured has no locator that identifies it
         * uniquely. Said at capture time because that is when the screen is still in front
         * of the person who can fix it; left unsaid, it surfaces much later as a replay that
         * passes without doing anything, or as a flaky generated test.
         */
        private final String locatorWarning;

        public StepResponse(RecordedStep step, ReusableMethod suggestedExistingMethod, PreviewResponse preview) {
            this(step, suggestedExistingMethod, preview, null, null);
        }

        public StepResponse(RecordedStep step, ReusableMethod suggestedExistingMethod,
                            PreviewResponse preview, ExistingLocatorRef existingLocator) {
            this(step, suggestedExistingMethod, preview, existingLocator, null);
        }

        public StepResponse(RecordedStep step, ReusableMethod suggestedExistingMethod,
                            PreviewResponse preview, ExistingLocatorRef existingLocator,
                            String locatorWarning) {
            this.step = step;
            this.suggestedExistingMethod = suggestedExistingMethod;
            this.preview = preview;
            this.existingLocator = existingLocator;
            this.locatorWarning = locatorWarning;
        }
    }

    /**
     * Whether this element can be found again reliably, in one sentence.
     *
     * The ranker already counts each candidate against the captured screen, and when nothing
     * resolves uniquely it returns the ambiguous ones anyway rather than offering nothing.
     * That is the right call, but until now the count went no further than the data model:
     * a tap whose only locator matched 104 elements was recorded, generated and replayed with
     * nothing ever saying so.
     */
    private String locatorWarningFor(List<CandidateLocator> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        CandidateLocator best = candidates.stream()
                .filter(c -> c.getStrategy() != CandidateLocator.Strategy.INDEX_BASED)
                .findFirst().orElse(null);
        if (best == null) {
            return "This element exposes no id, text or content-description — the only locator "
                    + "available is an index placeholder you have to fill in by hand. "
                    + "Open the Inspector to pick a usable one.";
        }
        if (best.isAmbiguous()) {
            return "The best locator for this element matches " + best.getMatchCount()
                    + " elements on this screen, so a click can land on the wrong one. "
                    + "Open the Inspector and pick a locator that matches exactly one.";
        }
        return null;
    }

    /**
     * Looks for an existing declaration of this step's element, excluding the Locators class
     * this flow is itself generating — an intra-flow duplicate is deduped silently by
     * LocatorsClassGenerator, and prompting for it would be noise.
     */
    private ExistingLocatorRef existingLocatorFor(RecordedFlow flow, RecordedStep step) {
        String generating = NameUtils.toClassName(flow.getFlowName()) + "Locators";
        return locatorIndexService.findExisting(step.getCandidateLocators(), generating).orElse(null);
    }

    @PostMapping("/step/input")
    public StepResponse recordInput(@RequestBody InputStepRequest request) {
        var recorded = stepRecordingService.recordInput(request.getX(), request.getY(),
                request.getActionLabel(), request.getValue());
        RecordedFlow flow = flowSessionService.requireCurrentFlow();

        return new StepResponse(recorded.step(), null, buildPreview(flow),
                existingLocatorFor(flow, recorded.step()), locatorWarningFor(recorded.candidates()));
    }

    @Data
    public static class InputStepRequest {
        private int x;
        private int y;
        private String actionLabel;
        private String value;
    }

    /** QA presses an explicit "I scrolled down/up" button rather than us inferring gestures — more reliable for v1. */
    @PostMapping("/step/scroll")
    public StepResponse recordScroll(@RequestBody ScrollRequest request) {
        RecordedStep step = stepRecordingService.recordScroll(request.isDown()).step();
        ReusableMethod suggestion = methodCatalogService.suggestFor(step);
        return new StepResponse(step, suggestion, buildPreview(flowSessionService.requireCurrentFlow()));
    }

    @Data
    public static class ScrollRequest {
        private boolean down;
    }


    /**
     * A gesture made on the mirror: performed on the device exactly as drawn, then recorded as
     * whichever repo helper actually does that gesture.
     *
     * Two separate things used to be missing. The mirror only understood a click, so a screen
     * that needs a flick, a half-swipe or a drag could not be walked through at all — the
     * recording stopped where the app wanted a finger. And the only scrolls available were the
     * two canned ones behind the Scroll buttons, which move a fixed distance that is not
     * necessarily the distance the screen needs.
     *
     * The recorded step is always a call to a method that already exists in the target repo.
     * The alternative — emitting a raw pointer sequence per gesture — would put a dozen lines
     * of Selenium plumbing into a page object for every swipe, which is not this repo's style
     * and is not something anybody would want to maintain.
     */
    @PostMapping("/step/gesture")
    public StepResponse recordGesture(@RequestBody GestureRequest request) {
        int dx = request.getEndX() - request.getStartX();
        int dy = request.getEndY() - request.getStartY();
        boolean vertical = Math.abs(dy) >= Math.abs(dx);
        // Below this the finger did not really travel; treating it as a swipe would record a
        // scroll for what was a tap with a shaky hand.
        boolean moved = Math.abs(dx) > 30 || Math.abs(dy) > 30;
        if (!moved) {
            throw new IllegalArgumentException(
                    "That was barely a movement — tap the element instead, or drag further");
        }

        // The page source is read BEFORE the gesture, because the element the gesture starts on
        // is only on screen until the screen moves.
        String pageSourceBefore = appiumSessionService.capturePageSource();

        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = new RecordedStep();
        String warning = null;

        if (vertical) {
            // A finger travelling up pulls the content up, which is scrolling down the page.
            boolean down = dy < 0;
            step.setActionType(down ? RecordedStep.ActionType.SCROLL_DOWN : RecordedStep.ActionType.SCROLL_UP);
            step.setActionLabel(down ? "scroll down" : "scroll up");
            // Said plainly: the generated call scrolls by the repo helper's own fixed distance,
            // not by however far this particular drag went. A flow that depends on the exact
            // distance will behave differently when it runs, and that is worth knowing now
            // rather than from a failing test.
            warning = "Recorded as " + (down ? "a scroll down" : "a scroll up")
                    + ". The generated call uses ActionUtils' own scroll distance, not the length of your drag — "
                    + "if this screen needs a precise amount, scroll to the element and tap it instead.";
        } else if (dx > 0) {
            ReusableMethod method = methodCatalogService
                    .byKind(ReusableMethod.Kind.DRAG_LEFT_TO_RIGHT.name()).orElse(null);
            if (method == null) throw new IllegalStateException("No left-to-right drag in the method catalogue");
            ClickResolverService.ResolvedElement resolved = clickResolverService
                    .resolve(pageSourceBefore, request.getStartX(), request.getStartY());
            UtilityArgs args = new UtilityArgs();
            String paramName = method.getParams().get(0).getName();
            args.getElements().add(new UtilityArgs.ElementTarget(paramName,
                    NameUtils.toFieldName(request.getActionLabel() == null ? "dragged element" : request.getActionLabel()),
                    resolved.candidates(), null));
            nameElementTargets(flow, method, args);
            step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
            step.setActionLabel(method.getHumanDescription());
            step.setUtilityMethodKind(method.getKind().name());
            step.setUtilityArgs(args);
        } else {
            // dragLeftToRight is the only horizontal drag the repo has, and it always ends at
            // 90% of the screen width. There is no right-to-left counterpart to call, and
            // inventing one belongs in the automation repo, not in generated code.
            throw new IllegalArgumentException(
                    "The automation repo has no right-to-left drag helper — ActionUtils only has "
                    + "dragLeftToRight. Drag the other way, or add a helper to ActionUtils first.");
        }

        appiumSessionService.swipe(request.getStartX(), request.getStartY(),
                request.getEndX(), request.getEndY(), request.getHoldMs(), request.getMoveMs());
        step.setScreenshotThumbnailBase64(captureThumbnailSafely());

        ReusableMethod suggestion = methodCatalogService.suggestFor(step);
        flow.addStep(step);
        flowSessionService.persistCurrentState();
        return new StepResponse(step, suggestion, buildPreview(flow), null, warning);
    }

    /**
     * Moves the app without recording anything.
     *
     * Needed because of what "scroll until this element is visible" actually requires: the
     * element is below the fold, so to point at it you first have to scroll to it — and that
     * scrolling is navigation, not a step of the flow. Without this, arriving at the element
     * cost you a recorded scroll step you then had to go and delete.
     */
    @PostMapping("/device/swipe")
    public Map<String, Object> swipeWithoutRecording(@RequestBody GestureRequest request) {
        appiumSessionService.swipe(request.getStartX(), request.getStartY(),
                request.getEndX(), request.getEndY(), request.getHoldMs(), request.getMoveMs());
        return Map.of("moved", true);
    }

    @Data
    public static class GestureRequest {
        /** Device pixels, the same frame the mirror already converts clicks into. */
        private int startX;
        private int startY;
        private int endX;
        private int endY;
        /** Milliseconds the finger was held still before moving — a long-press-then-drag. */
        private int holdMs;
        /** How long the movement itself took, so a flick stays a flick. */
        private int moveMs;
        /** Only used for a drag, where the element being dragged needs a name. */
        private String actionLabel;
    }

    /**
     * Explicit quick-action buttons for parameterless utility methods (Back, close
     * keyboard, open/close app, switch WebView context) — these call the real device
     * action directly, never a UI-element tap, matching how ActionUtils.navigateBack()
     * etc. work in the target repo. Distinct from the tap flow's locator-based reuse
     * suggestion, since these actions have no element to tap in the first place.
     */
    @PostMapping("/step/utility")
    public StepResponse recordUtilityCall(@RequestBody UtilityCallRequest request) {
        ReusableMethod method = methodCatalogService.byKind(request.getMethodKind())
                .orElseThrow(() -> new IllegalArgumentException("Unknown utility method: " + request.getMethodKind()));

        UtilityArgs args = request.getArgs() == null ? new UtilityArgs() : request.getArgs();
        RecordedFlow flow = flowSessionService.requireCurrentFlow();

        // Fill in any argument the tool supplies itself (RETURN_TO_HOME's home-screen anchor)
        // before naming, so it goes through the same path as a QA-picked element.
        applyPresetArgs(method, args);

        // Name every element argument and resolve its locators before executing, so a failure
        // mid-execution still leaves the flow untouched rather than half-recorded.
        nameElementTargets(flow, method, args);

        if (utilityExecutor.isExecutable(method)) {
            // Throws on a missing argument or an element that cannot be found. Nothing is
            // recorded in that case — matching the real methods returning false rather than
            // generating a call that would not work at playback.
            utilityExecutor.execute(method, args);
        }

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
        step.setActionLabel(method.getHumanDescription());
        step.setUtilityMethodKind(method.getKind().name());
        step.setUtilityArgs(args);
        step.setScreenshotThumbnailBase64(captureThumbnailSafely());

        flow.addStep(step);
        flowSessionService.persistCurrentState();

        return new StepResponse(step, null, buildPreview(flow));
    }

    /**
     * Adds a step at a chosen position WITHOUT performing it on the device.
     *
     * This is the editing counterpart of /step/utility, and the difference is deliberate.
     * Recording a step means doing it: the method runs, the app moves, and the step describes
     * what happened. Inserting one between two existing steps cannot mean that — the phone is
     * not on the screen that step belongs to, so running it there would either fail or, worse,
     * do something to a screen the flow never visits at that point.
     *
     * So nothing runs. The flow gains a step, the generated code gains a line, and whether the
     * sequence still works is a question for Replay — which can answer it, because it starts
     * from the beginning.
     */
    @PostMapping("/step/insert")
    public StepResponse insertStep(@RequestBody InsertStepRequest request) {
        ReusableMethod method = methodCatalogService.byKind(request.getMethodKind())
                .orElseThrow(() -> new IllegalArgumentException("Unknown utility method: " + request.getMethodKind()));

        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        UtilityArgs args = request.getArgs() == null ? new UtilityArgs() : request.getArgs();
        applyPresetArgs(method, args);
        nameElementTargets(flow, method, args);

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
        step.setActionLabel(method.getHumanDescription());
        step.setUtilityMethodKind(method.getKind().name());
        step.setUtilityArgs(args);
        // No thumbnail: the screen in front of us is not the screen this step belongs to, and a
        // picture of the wrong screen is worse than none.

        flow.insertStep(request.getAt(), step);
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    @Data
    public static class InsertStepRequest {
        /** 0 puts the step before the first one; a value equal to the step count appends. */
        private int at;
        private String methodKind;
        private UtilityArgs args;
    }

    /**
     * Wraps a run of steps in try/catch.
     *
     * Nothing is executed and nothing changes on the phone — this is purely a statement about
     * how the generated test should treat a failure in those steps. Replay honours it too, so
     * the check and the generated code agree about which steps are allowed to be missing.
     */
    @PostMapping("/try-block")
    public StepResponse wrapInTryBlock(@RequestBody TryBlockRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        TryBlock block = new TryBlock();
        block.setOnFailure(request.getOnFailure() == null ? TryBlock.OnFailure.CONTINUE : request.getOnFailure());
        block.setNote(request.getNote());
        if (block.getOnFailure() == TryBlock.OnFailure.FAIL_WITH_MESSAGE
                && (block.getNote() == null || block.getNote().isBlank())) {
            throw new IllegalArgumentException(
                    "Say what went wrong — the whole point of this option is a better message than the driver's");
        }
        // Re-wrapping steps that already belong to a block moves them out of it; a block left
        // with no steps would otherwise keep generating an empty try/catch.
        flow.wrapSteps(request.getFrom(), request.getTo(), block);
        if (block.getOnFailure() == TryBlock.OnFailure.RUN_RECOVERY_STEPS) {
            if (request.getCatchFrom() == null || request.getCatchTo() == null) {
                throw new IllegalArgumentException("Pick the steps that should run instead when the try fails");
            }
            flow.assignToCatch(request.getCatchFrom(), request.getCatchTo(), block.getId());
            if (flow.recoveryStepsFor(block.getId()).isEmpty()) {
                throw new IllegalArgumentException("A backup route with no steps in it would do nothing");
            }
        }
        flow.pruneEmptyTryBlocks();
        flowSessionService.persistCurrentState();
        return new StepResponse(flow.getSteps().get(request.getFrom()), null, buildPreview(flow));
    }

    @DeleteMapping("/try-block/{id}")
    public StepResponse removeTryBlock(@PathVariable String id) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.unwrap(id);
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class TryBlockRequest {
        /** 0-based, inclusive on both ends. */
        private int from;
        private int to;
        private TryBlock.OnFailure onFailure;
        private String note;
        /** Optional: the steps to run instead when the try fails — the backup route. */
        private Integer catchFrom;
        private Integer catchTo;
    }

    /**
     * Moves a step to another position — what dragging it in the list does.
     *
     * Nothing runs on the device. Reordering a recorded flow is an edit, and whether the
     * steps still work in the new order is a question only Replay can answer.
     */
    @PostMapping("/step/{ref}/move")
    public StepResponse moveStep(@PathVariable("ref") String stepRef, @RequestBody MoveStepRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.moveStep(indexFor(flow, stepRef), request.getTo());
        flowSessionService.persistCurrentState();
        return new StepResponse(flow.getSteps().get(request.getTo()), null, buildPreview(flow));
    }

    @Data
    public static class MoveStepRequest {
        /** 0-based position the step should end up at. */
        private int to;
    }

    /** The methods offered for insertion between steps: pure timing, nothing that moves the app. */
    @GetMapping("/insertable-waits")
    public List<ReusableMethod> insertableWaits() {
        return methodCatalogService.insertableWaits();
    }

    /**
     * Supplies the element argument for a method pinned to a known repo locator, so QA gets a
     * one-click button instead of re-describing the same element every recording.
     *
     * The resolved target carries reusedFrom, which is the whole point: the generated code
     * calls homeScreenLocators.getProfileIcon() rather than redeclaring a fifth copy of that
     * locator in this flow's own Locators class.
     */
    private void applyPresetArgs(ReusableMethod method, UtilityArgs args) {
        if (!method.isAutoResolvedArgs()) return;
        if (!args.elementsFor("element").isEmpty()) return;

        String cls = method.getPresetLocatorClass();
        String field = method.getPresetLocatorField();
        var declared = locatorIndexService.findDeclared(cls, field);
        if (declared.isEmpty()) {
            // The index is rebuilt per flow, but the repo is a live working copy — one retry
            // covers the case where the file appeared after this flow started.
            locatorIndexService.refresh();
            declared = locatorIndexService.findDeclared(cls, field);
        }
        var found = declared.orElseThrow(() -> new IllegalArgumentException(
                cls + "." + field + " was not found in the target repo's locaters/ tree — it may have been "
                        + "renamed or moved. Use \"navigateBackUntilElementFound\" and pick the element by hand."));

        UtilityArgs.ElementTarget target = new UtilityArgs.ElementTarget();
        target.setParamName("element");
        target.setFieldName(found.ref().getFieldName());
        target.setCandidateLocators(found.candidates());
        target.setReusedFrom(found.ref());
        args.getElements().add(target);
    }

    /**
     * Gives each element argument a Java field name and, where the locator already exists in
     * the repo, attaches that reference so codegen calls through the existing class instead of
     * declaring the element again.
     */
    private void nameElementTargets(RecordedFlow flow, ReusableMethod method, UtilityArgs args) {
        String generating = NameUtils.toClassName(flow.getFlowName()) + "Locators";
        for (UtilityArgs.ElementTarget target : args.getElements()) {
            if (target.getFieldName() == null || target.getFieldName().isBlank()) {
                target.setFieldName(NameUtils.toFieldName(
                        target.getParamName() == null ? method.getKind().name() : target.getParamName()));
            }
            if (target.getReusedFrom() == null) {
                locatorIndexService.findExisting(target.getCandidateLocators(), generating)
                        .ifPresent(target::setReusedFrom);
            }
        }
    }

    @Data
    public static class UtilityCallRequest {
        private String methodKind;
        /** Null or empty for parameterless quick actions. */
        private UtilityArgs args;
    }

    /**
     * Replays every recorded step against the device, in order, and reports what passed.
     *
     * Recording proves each step worked once, in isolation, with a human pausing between
     * them. It does not prove the flow runs as a flow — which is the thing the generated
     * test will actually do. Running it here, before any code is written, turns a class of
     * failures that would otherwise show up as a flaky test days later into a report QA
     * reads while the phone is still in their hand.
     */
    @PostMapping("/replay")
    public ReplayReport replay(@RequestBody(required = false) ReplayRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        if (flow.getSteps().isEmpty()) {
            throw new IllegalArgumentException("Nothing to replay — record at least one step first");
        }
        boolean restart = request != null && request.isRestartApp();
        ReplayReport report = flowReplayService.replay(flow, restart);
        // A manual replay counts towards the finish gate: having just watched the flow run
        // clean, being made to sit through it again before generating would be absurd.
        replayGate.record(flow, report);
        return report;
    }

    @Data
    public static class ReplayRequest {
        /**
         * Close and reopen the app first, so replay starts from the same state a real test
         * run would. Off by default: QA may want to replay from where the phone already is.
         */
        private boolean restartApp;
    }

    /**
     * Resolves a point on the mirrored screen into ranked candidate locators WITHOUT
     * recording a step or touching the device — used by the parameterised-action modal so QA
     * can pick an element as an argument without that tap also becoming a step of its own.
     */
    @PostMapping("/resolve-element")
    public ResolveElementResponse resolveElement(@RequestBody TapRequest request) {
        String pageSource = appiumSessionService.capturePageSource();
        ClickResolverService.ResolvedElement resolved =
                clickResolverService.resolve(pageSource, request.getX(), request.getY());
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        String generating = NameUtils.toClassName(flow.getFlowName()) + "Locators";
        return new ResolveElementResponse(
                resolved.candidates(),
                locatorIndexService.findExisting(resolved.candidates(), generating).orElse(null));
    }

    @Data
    public static class ResolveElementResponse {
        private final List<CandidateLocator> candidates;
        private final ExistingLocatorRef existingLocator;
    }

    /**
     * Builds candidate locators from text / resource-id / content-desc that QA typed, for an
     * element that is NOT currently on screen — the case scrollUntilElementFound exists for,
     * where the target cannot be tapped on the mirror because it is below the fold.
     */
    @PostMapping("/describe-element")
    public ResolveElementResponse describeElement(@RequestBody DescribeElementRequest request) {
        List<CandidateLocator> candidates = new ArrayList<>();
        String value = request.getValue() == null ? "" : request.getValue().trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Describe the element by its visible text, resource-id or content-description");
        }

        switch (request.getKind() == null ? "TEXT" : request.getKind()) {
            case "RESOURCE_ID" -> candidates.add(new CandidateLocator(
                    CandidateLocator.Strategy.RESOURCE_ID, value, null));
            case "CONTENT_DESC" -> candidates.add(new CandidateLocator(
                    CandidateLocator.Strategy.CONTENT_DESC, value, null));
            default -> candidates.addAll(textCandidates(value));
        }

        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        String generating = NameUtils.toClassName(flow.getFlowName()) + "Locators";
        return new ResolveElementResponse(candidates,
                locatorIndexService.findExisting(candidates, generating).orElse(null));
    }

    /**
     * Every plausible way a typed label identifies an element, best-first.
     *
     * QA types what they can SEE, which is not necessarily what the element exposes. On this
     * app in particular the visible label is often a Compose content-desc rather than a text
     * attribute, exact matches miss when the label wraps or carries a suffix ("Offers" inside
     * "View all offers"), and the capitalisation on screen is a guess. Each of these is a
     * separate reason a correct-looking description finds nothing, so all of them get a
     * candidate — and the one that actually matches on the device is promoted to the front
     * before codegen, so the generated locator is the proven one rather than the first guess.
     */
    private List<CandidateLocator> textCandidates(String value) {
        String escaped = value.replace("\"", "\\\"");
        List<CandidateLocator> candidates = new ArrayList<>();
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.EXACT_TEXT_XPATH,
                "//*[@text=\"" + escaped + "\"]", null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.CONTENT_DESC, value, null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.TEXT_CONTAINS_UIAUTOMATOR,
                "new UiSelector().textContains(\"" + escaped + "\")", null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.EXACT_TEXT_XPATH,
                "//*[contains(@content-desc,\"" + escaped + "\")]", null));
        // Last resort: same substring, ignoring case. Quoted so a label containing regex
        // metacharacters ("Save ₹500+", "24K gold (live)") matches literally.
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.TEXT_CONTAINS_UIAUTOMATOR,
                "new UiSelector().textMatches(\"(?i).*\\\\Q" + escaped + "\\\\E.*\")", null));
        return candidates;
    }

    @Data
    public static class DescribeElementRequest {
        /** TEXT (default), RESOURCE_ID or CONTENT_DESC. */
        private String kind;
        private String value;
    }

    /** QA accepted the "this locator already exists — reuse it?" prompt for a recorded step. */
    @PostMapping("/step/{ref}/reuse-locator")
    public StepResponse acceptLocatorReuse(@PathVariable("ref") String stepRef,
                                           @RequestBody ExistingLocatorRef ref) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        step.setReusedLocator(ref);
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    /**
     * QA picked a locator in the inspector for an element argument. Wraps it the same way a
     * tap-resolved element is wrapped, so the param modal treats both identically, and still
     * checks whether the repo already declares it — a hand-picked locator is just as worth
     * reusing as a captured one.
     */
    @PostMapping("/adopt-locator")
    public ResolveElementResponse adoptLocator(@RequestBody CandidateLocator chosen) {
        if (chosen == null || chosen.getValue() == null || chosen.getValue().isBlank()) {
            throw new IllegalArgumentException("Pick a locator first");
        }
        List<CandidateLocator> candidates = List.of(chosen);
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        String generating = NameUtils.toClassName(flow.getFlowName()) + "Locators";
        return new ResolveElementResponse(candidates,
                locatorIndexService.findExisting(candidates, generating).orElse(null));
    }

    /**
     * Replaces a recorded step's locator with one QA chose in the inspector.
     *
     * The chosen locator becomes the only candidate rather than being pushed to the front of
     * the ranked list: a deliberate choice should not be silently fallen back from. Any
     * earlier "reuse the repo's declaration" decision is dropped, because it referred to the
     * locator being replaced.
     */
    @PostMapping("/step/{ref}/locator")
    public StepResponse setStepLocator(@PathVariable("ref") String stepRef, @RequestBody CandidateLocator chosen) {
        if (chosen == null || chosen.getValue() == null || chosen.getValue().isBlank()) {
            throw new IllegalArgumentException("Pick a locator first");
        }
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        if (step.getCandidateLocators() == null || step.getCandidateLocators().isEmpty()) {
            throw new IllegalArgumentException("That step has no element of its own to re-point");
        }
        step.setCandidateLocators(new ArrayList<>(List.of(chosen)));
        step.setReusedLocator(null);
        step.setVerifiedBeforeWrite(null);
        flowSessionService.persistCurrentState();
        // Warn here too: the Inspector shows the match count next to every candidate, but a
        // deliberate choice of an ambiguous one should still be said out loud afterwards.
        return new StepResponse(step, null, buildPreview(flow), existingLocatorFor(flow, step),
                locatorWarningFor(step.getCandidateLocators()));
    }

    /** Every catalogued method that needs arguments, with its parameter shapes, so the dashboard can build modals generically. */
    @GetMapping("/parameterised-actions")
    public List<ReusableMethod> parameterisedActions() {
        return methodCatalogService.parameterisedActions();
    }

    /** Size of the reuse index, so the dashboard can show whether the target repo was found. */
    @GetMapping("/locator-index")
    public LocatorIndexService.IndexStats locatorIndex() {
        return locatorIndexService.stats();
    }

    @GetMapping("/quick-actions")
    public List<ReusableMethod> quickActions() {
        return methodCatalogService.quickActions();
    }

    @PostMapping("/step/screen-boundary")
    public StepResponse recordScreenBoundary(@RequestBody ScreenBoundaryRequest request) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.SCREEN_BOUNDARY);
        step.setScreenName(request.getScreenName());
        step.setScreenshotThumbnailBase64(captureThumbnailSafely());

        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.addStep(step);
        flowSessionService.persistCurrentState();

        return new StepResponse(step, null, buildPreview(flow));
    }

    @Data
    public static class ScreenBoundaryRequest {
        private String screenName;
    }

    /** Removes the most recently recorded step — recovery from a mis-tap without restarting the whole flow. Does not undo the physical tap already performed on the device. */
    @PostMapping("/step/undo")
    public StepResponse undoLastStep() {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep removed = flow.removeLastStep();
        flowSessionService.persistCurrentState();
        return new StepResponse(removed, null, buildPreview(flow));
    }

    /**
     * Removes one step from anywhere in the flow, not just the end.
     *
     * Deliberately does not touch the device: the app is wherever the recording left it, and
     * silently trying to "undo" a tap would be guesswork. Deleting a step in the middle can
     * leave the remaining ones depending on state that is no longer produced — Replay is what
     * tells you whether it did, so the dashboard points there rather than refusing the delete.
     */
    @DeleteMapping("/step/{ref}")
    public StepResponse deleteStep(@PathVariable("ref") String stepRef) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep removed = flow.removeStep(indexFor(flow, stepRef));
        // Removing the last step of a try block would otherwise leave the block behind,
        // generating an empty try/catch around nothing.
        flow.pruneEmptyTryBlocks();
        flow.pruneEmptyMethodGroups();
        flowSessionService.persistCurrentState();
        return new StepResponse(removed, null, buildPreview(flow));
    }

    /**
     * Toggles assertions mid-recording. It is a live setting rather than a finish-time one so
     * the code preview shows the real output as QA records — deciding whether to keep
     * assertions is much easier when you can see the assertion.
     */
    @PostMapping("/assertions")
    public StepResponse setAssertions(@RequestBody AssertionsRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.setGenerateAssertions(request.isEnabled());
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class AssertionsRequest {
        private boolean enabled;
    }

    /**
     * Where generated files land. Exposed because QA works across more than one checkout, and
     * the old launch-time-only setting meant a recording could go into the wrong clone with
     * nothing on screen to suggest it would.
     */
    @GetMapping("/output")
    public Map<String, Object> outputPath(@RequestParam(required = false) TargetArea area) {
        Map<String, Object> state = new java.util.LinkedHashMap<>();
        String path = outputPathService.currentPath();
        state.put("repoPath", path);
        String warning = outputPathService.warningFor(path);
        if (warning != null) state.put("warning", warning);
        state.put("destinations", outputPathService.destinationsFor(area == null ? TargetArea.GOLD : area));
        return state;
    }

    @PostMapping("/output")
    public Map<String, Object> setOutputPath(@RequestBody OutputPathRequest request) {
        outputPathService.setPath(request.getRepoPath());
        // The reuse index is built from the target repo, so a different repo means a different
        // set of existing locators — leaving the old index loaded would offer reuse of
        // locators that do not exist in the repo now being written to.
        locatorIndexService.refresh();
        return outputPath(request.getArea());
    }

    /**
     * Opens the Mac's folder chooser and, if a folder was picked, makes it the output repo.
     *
     * The dialog is the user's own: it is theirs to cancel, which is reported as "nothing
     * chosen" rather than as an error.
     */
    @PostMapping("/output/browse")
    public Map<String, Object> browseForOutputPath(@RequestBody(required = false) OutputPathRequest request) {
        java.util.Optional<String> picked = outputPathService.chooseFolderNatively();
        if (picked.isEmpty()) return Map.of("cancelled", true);
        outputPathService.setPath(picked.get());
        locatorIndexService.refresh();
        Map<String, Object> state = new java.util.LinkedHashMap<>(
                outputPath(request == null ? null : request.getArea()));
        state.put("cancelled", false);
        return state;
    }

    @GetMapping("/output/recent")
    public List<String> recentOutputPaths() {
        return outputPathService.recentPaths();
    }

    @Data
    public static class OutputPathRequest {
        private String repoPath;
        private TargetArea area;
    }

    /** QA accepts the "use existing method X?" suggestion shown after a tap/scroll step. */
    @PostMapping("/step/{ref}/accept-reuse")
    public Map<String, Object> acceptReuseSuggestion(@PathVariable("ref") String stepRef,
                                                     @RequestBody AcceptReuseRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        stepFor(flow, stepRef).setMatchedExistingMethod(request.getMethodKind());
        flowSessionService.persistCurrentState();
        return Map.of("accepted", true);
    }

    @Data
    public static class AcceptReuseRequest {
        private String methodKind;
    }


    // --- Editing a recorded flow -------------------------------------------------------
    //
    // Everything below addresses steps by id rather than by position. Position is the one
    // property of a step that changes whenever anybody edits anything, and the step list is now
    // a tree, where a row has no single position to read off the DOM at all.

    /**
     * A step by id. Numeric refs are still accepted so an older dashboard page left open in a
     * browser tab keeps working rather than failing with a parse error nobody can interpret.
     */
    private RecordedStep stepFor(RecordedFlow flow, String ref) {
        return flow.getSteps().get(indexFor(flow, ref));
    }

    private int indexFor(RecordedFlow flow, String ref) {
        if (ref == null || ref.isBlank()) throw new IllegalArgumentException("Which step?");
        if (ref.chars().allMatch(Character::isDigit)) {
            int index = Integer.parseInt(ref);
            if (index < 0 || index >= flow.getSteps().size()) {
                throw new IllegalArgumentException("No step at position " + (index + 1)
                        + " — this flow has " + flow.getSteps().size() + " step(s)");
            }
            return index;
        }
        return flow.indexOfStep(ref);
    }

    /**
     * Pastes copies of a run of steps.
     *
     * The copies are new steps that happen to do the same thing — new ids, no thumbnail, no
     * carried-over verification. What they do keep is the locator work, which is the whole
     * reason copying beats re-recording the same three taps for the fourth time.
     */
    @PostMapping("/steps/copy")
    public StepResponse copySteps(@RequestBody StepSelectionRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<RecordedStep> originals = flow.stepsByIds(request.getStepIds());
        if (originals.isEmpty()) throw new IllegalArgumentException("Select the steps to copy first");
        List<RecordedStep> copies = stepCloner.copies(originals, false);
        int at = request.getBeforeStepId() == null
                ? flow.getSteps().size()
                : indexFor(flow, request.getBeforeStepId());
        flow.insertSteps(at, copies);
        flowSessionService.persistCurrentState();
        return new StepResponse(copies.get(0), null, buildPreview(flow));
    }

    /** Moves a selection as one unit, keeping the steps' relative order. */
    @PostMapping("/steps/move")
    public StepResponse moveSteps(@RequestBody StepSelectionRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.moveSteps(request.getStepIds(), request.getBeforeStepId());
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    /** Deletes a selection in one go, rather than one confirmation dialog per step. */
    @PostMapping("/steps/delete")
    public StepResponse deleteSteps(@RequestBody StepSelectionRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<String> ids = flow.stepsByIds(request.getStepIds()).stream().map(RecordedStep::getId).toList();
        if (ids.isEmpty()) throw new IllegalArgumentException("Select the steps to remove first");
        ids.forEach(flow::removeStepById);
        flow.pruneEmptyTryBlocks();
        flow.pruneEmptyMethodGroups();
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    /**
     * Mutes or unmutes a selection.
     *
     * A muted step stays in the list and keeps its locator; it is simply not part of the
     * program. This is the non-destructive way to answer "is this step the problem?", which
     * otherwise costs a delete and a re-record.
     */
    @PostMapping("/steps/disabled")
    public StepResponse setStepsDisabled(@RequestBody StepSelectionRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<RecordedStep> chosen = flow.stepsByIds(request.getStepIds());
        if (chosen.isEmpty()) throw new IllegalArgumentException("Select the steps first");
        chosen.forEach(step -> step.setDisabled(Boolean.TRUE.equals(request.getDisabled())));
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class StepSelectionRequest {
        private List<String> stepIds;
        /** The step the selection should land in front of, or null for the end of the flow. */
        private String beforeStepId;
        private Boolean disabled;
    }

    /**
     * Renames a step.
     *
     * The label is not decoration: it is what NameUtils turns into the locator field name and
     * the generated variable, so a typo in it used to mean deleting the step and walking the
     * phone back to re-record it.
     */
    @PostMapping("/step/{ref}/label")
    public StepResponse relabelStep(@PathVariable("ref") String stepRef, @RequestBody LabelRequest request) {
        if (request.getLabel() == null || request.getLabel().isBlank()) {
            throw new IllegalArgumentException("Give the step a name — it becomes the element's field name");
        }
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        step.setActionLabel(request.getLabel().trim());
        // The field name is derived from the label, so leaving the old one would generate a
        // locator called one thing and described as another.
        if (step.getActionType() == RecordedStep.ActionType.TAP
                || step.getActionType() == RecordedStep.ActionType.INPUT) {
            step.setElementFieldName(NameUtils.toFieldName(request.getLabel().trim()));
        }
        if (step.getActionType() == RecordedStep.ActionType.SCREEN_BOUNDARY) {
            step.setScreenName(request.getLabel().trim());
        }
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    /** A note on a step, emitted as a comment above it in the generated code. */
    @PostMapping("/step/{ref}/note")
    public StepResponse noteStep(@PathVariable("ref") String stepRef, @RequestBody LabelRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        String note = request.getLabel() == null || request.getLabel().isBlank() ? null : request.getLabel().trim();
        step.setNote(note);
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    @Data
    public static class LabelRequest {
        private String label;
    }

    /**
     * Groups a run of steps into its own named method on the generated Page class.
     *
     * One recording is rarely one unit of meaning, and a forty-line method cannot be reused a
     * third at a time — which is how the same navigation ends up re-recorded in four flows and
     * then drifts. Naming the parts is what makes them callable.
     */
    @PostMapping("/method-group")
    public StepResponse createMethodGroup(@RequestBody MethodGroupRequest request) {
        if (request.getName() == null || request.getName().isBlank()) {
            throw new IllegalArgumentException("Name the method — e.g. \"redirect to rewards\"");
        }
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        MethodGroup group = request.getId() == null ? new MethodGroup()
                : flow.methodGroup(request.getId()).orElseGet(MethodGroup::new);
        group.setName(request.getName().trim());
        group.setNote(request.getNote() == null || request.getNote().isBlank() ? null : request.getNote().trim());
        flow.assignToMethod(request.getStepIds(), group);
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    /** Renames a method without touching which steps are in it. */
    @PostMapping("/method-group/{id}/rename")
    public StepResponse renameMethodGroup(@PathVariable String id, @RequestBody MethodGroupRequest request) {
        if (request.getName() == null || request.getName().isBlank()) {
            throw new IllegalArgumentException("Name the method");
        }
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        MethodGroup group = flow.methodGroup(id)
                .orElseThrow(() -> new IllegalArgumentException("That method is no longer in this flow"));
        group.setName(request.getName().trim());
        group.setNote(request.getNote() == null || request.getNote().isBlank() ? null : request.getNote().trim());
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    /** Dissolves a named method. Its steps stay exactly where they are, in the flow's own method. */
    @DeleteMapping("/method-group/{id}")
    public StepResponse removeMethodGroup(@PathVariable String id) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.ungroup(id);
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class MethodGroupRequest {
        /** Set to re-use an existing group rather than make a new one. */
        private String id;
        private String name;
        private String note;
        private List<String> stepIds;
    }

    /**
     * Where the next recorded action lands.
     *
     * Without this, adding a missing step to the middle of a flow meant recording it at the
     * end and dragging it up through every row in between — enough friction that flows were
     * being re-recorded from scratch instead of repaired.
     */
    @PostMapping("/insert-cursor")
    public Map<String, Object> setInsertCursor(@RequestBody StepSelectionRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        String before = request.getBeforeStepId();
        if (before != null && !before.isBlank()) {
            // Checked now: a cursor pointing at a step that is not there would silently append.
            indexFor(flow, before);
            flow.setInsertBeforeStepId(before);
        } else {
            flow.setInsertBeforeStepId(null);
        }
        flowSessionService.persistCurrentState();
        return Map.of("insertBeforeStepId", flow.getInsertBeforeStepId() == null ? "" : flow.getInsertBeforeStepId(),
                "midFlow", flow.isInsertingMidFlow());
    }

    /** Steps back or forward through this session's editing history. */
    @PostMapping("/history/{direction}")
    public StepResponse timeTravel(@PathVariable String direction) {
        boolean forward = "redo".equalsIgnoreCase(direction);
        RecordedFlow restored = flowSessionService.timeTravel(forward)
                .orElseThrow(() -> new IllegalArgumentException(
                        forward ? "Nothing to redo" : "Nothing left to undo"));
        return new StepResponse(null, null, buildPreview(restored));
    }

    @GetMapping("/history")
    public Map<String, Object> history() {
        return Map.of("canUndo", flowSessionService.canUndo(), "canRedo", flowSessionService.canRedo());
    }

    /**
     * Every distinct locator this flow uses, with the steps that use it.
     *
     * The per-step "locator" button fixes one step. A locator used by six steps needed six
     * visits to the inspector, and missing one left a flow where the same element is found two
     * different ways — which passes until the day one of them stops matching.
     */
    @GetMapping("/flow-locators")
    public List<Map<String, Object>> flowLocators() {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        Map<String, Map<String, Object>> byKey = new java.util.LinkedHashMap<>();
        for (RecordedStep step : flow.getSteps()) {
            String key = locatorKeyOf(step);
            if (key == null) continue;
            Map<String, Object> entry = byKey.computeIfAbsent(key, k -> {
                Map<String, Object> fresh = new java.util.LinkedHashMap<>();
                fresh.put("key", k);
                fresh.put("stepIds", new ArrayList<String>());
                fresh.put("labels", new java.util.LinkedHashSet<String>());
                if (step.getReusedLocator() != null) {
                    ExistingLocatorRef reused = step.getReusedLocator();
                    fresh.put("source", "repo");
                    fresh.put("description", reused.getLocatorsClassName() + "." + reused.getFieldName());
                    fresh.put("strategy", "");
                    fresh.put("value", "");
                } else {
                    CandidateLocator chosen = step.getCandidateLocators().get(0);
                    fresh.put("source", "flow");
                    fresh.put("description", step.getElementFieldName());
                    fresh.put("strategy", chosen.getStrategy() == null ? "" : chosen.getStrategy().name());
                    fresh.put("value", chosen.getValue());
                    fresh.put("matchCount", chosen.getMatchCount());
                }
                return fresh;
            });
            @SuppressWarnings("unchecked")
            List<String> ids = (List<String>) entry.get("stepIds");
            ids.add(step.getId());
            @SuppressWarnings("unchecked")
            Set<String> labels = (Set<String>) entry.get("labels");
            if (step.getActionLabel() != null) labels.add(step.getActionLabel());
        }
        return new ArrayList<>(byKey.values());
    }

    /**
     * Re-points every step that shares a locator, in one action.
     *
     * Deliberately all-or-nothing per locator: the reason to do this at all is that the same
     * element should be found the same way everywhere in the flow.
     */
    @PostMapping("/flow-locators/repoint")
    public StepResponse repointLocator(@RequestBody RepointRequest request) {
        if (request.getChosen() == null || request.getChosen().getValue() == null
                || request.getChosen().getValue().isBlank()) {
            throw new IllegalArgumentException("Pick a locator first");
        }
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        int changed = 0;
        for (RecordedStep step : flow.getSteps()) {
            if (!java.util.Objects.equals(request.getKey(), locatorKeyOf(step))) continue;
            step.setCandidateLocators(new ArrayList<>(List.of(request.getChosen())));
            step.setReusedLocator(null);
            step.setVerifiedBeforeWrite(null);
            changed++;
        }
        if (changed == 0) throw new IllegalArgumentException("Nothing in this flow uses that locator any more");
        flowSessionService.persistCurrentState();
        log.info("Re-pointed {} step(s) onto {} {}", changed,
                request.getChosen().getStrategy(), request.getChosen().getValue());
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class RepointRequest {
        private String key;
        private CandidateLocator chosen;
    }

    /**
     * What makes two steps "the same locator".
     *
     * A reused repo declaration is identified by the field it points at; a locator of this
     * flow's own by its strategy and value, not by its field name — two steps that found the
     * same element under different labels are still one locator, and re-pointing one and not
     * the other is exactly the inconsistency this is for.
     */
    private String locatorKeyOf(RecordedStep step) {
        if (step.getReusedLocator() != null) {
            ExistingLocatorRef reused = step.getReusedLocator();
            return "repo:" + reused.getLocatorsClassName() + "." + reused.getFieldName();
        }
        if (step.getCandidateLocators() == null || step.getCandidateLocators().isEmpty()) return null;
        CandidateLocator chosen = step.getCandidateLocators().get(0);
        return "flow:" + chosen.getStrategy() + "|" + chosen.getValue();
    }


    /**
     * What this build of the server can do.
     *
     * It exists because of a failure that is specific to how this tool is run: `mvn
     * spring-boot:run` serves static files straight from target/classes, so rebuilding while
     * the server is up swaps the dashboard underneath a JVM still holding the old Java
     * classes. The page then speaks a newer API than the server understands, and what the user
     * sees is "Failed to convert value of type 'java.lang.String' to required type 'int'" —
     * a message that says nothing about the actual problem, which is "restart the server".
     */
    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return Map.of("apiVersion", API_VERSION);
    }

    /**
     * Raised whenever the dashboard starts relying on something this controller did not have
     * before. The page refuses to run against an older server rather than failing later with
     * a message about an int.
     */
    static final int API_VERSION = 6;

    // --- Fragments: runs of steps that can be dropped into any flow --------------------

    @PostMapping("/fragments")
    public Map<String, Object> saveFragment(@RequestBody FragmentRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<RecordedStep> chosen = flow.stepsByIds(request.getStepIds());
        if (chosen.isEmpty()) throw new IllegalArgumentException("Select the steps to save first");
        // Copies, not the steps themselves: the fragment must not change when the flow it came
        // from is edited afterwards.
        var fragment = fragmentLibraryService.save(request.getName(), request.getNote(),
                flow.getFlowName(), stepCloner.copies(chosen, false));
        return Map.of("id", fragment.getId(), "name", fragment.getName(), "steps", fragment.stepCount());
    }

    @GetMapping("/fragments")
    public List<Map<String, Object>> fragments() {
        return fragmentLibraryService.all().stream().map(fragment -> {
            Map<String, Object> summary = new java.util.LinkedHashMap<>();
            summary.put("id", fragment.getId());
            summary.put("name", fragment.getName());
            summary.put("note", fragment.getNote());
            summary.put("steps", fragment.stepCount());
            summary.put("fromFlow", fragment.getFromFlow());
            summary.put("savedAt", fragment.getSavedAt());
            return summary;
        }).toList();
    }

    /**
     * Drops a fragment into the flow.
     *
     * Inserted as a copy rather than a reference. A live reference would mean editing one flow
     * silently changed another, which is a worse surprise than a copy somebody can see and
     * change.
     */
    @PostMapping("/fragments/{id}/insert")
    public StepResponse insertFragment(@PathVariable String id, @RequestBody FragmentRequest request) {
        var fragment = fragmentLibraryService.byId(id)
                .orElseThrow(() -> new IllegalArgumentException("That fragment is no longer saved"));
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<RecordedStep> copies = stepCloner.copies(fragment.getSteps(), false);
        int at = request.getBeforeStepId() == null || request.getBeforeStepId().isBlank()
                ? flow.getSteps().size()
                : indexFor(flow, request.getBeforeStepId());
        flow.insertSteps(at, copies);
        // Inserting a known, named run of steps as its own method is almost always what is
        // wanted — it is already a unit of meaning, which is why it was saved.
        if (Boolean.TRUE.equals(request.getAsMethod())) {
            MethodGroup group = new MethodGroup();
            group.setName(fragment.getName());
            group.setNote(fragment.getNote());
            flow.assignToMethod(copies.stream().map(RecordedStep::getId).toList(), group);
        }
        flowSessionService.persistCurrentState();
        return new StepResponse(copies.isEmpty() ? null : copies.get(0), null, buildPreview(flow));
    }

    @DeleteMapping("/fragments/{id}")
    public Map<String, Object> deleteFragment(@PathVariable String id) {
        fragmentLibraryService.delete(id);
        return Map.of("deleted", true);
    }

    @Data
    public static class FragmentRequest {
        private String name;
        private String note;
        private List<String> stepIds;
        private String beforeStepId;
        private Boolean asMethod;
    }

    // --- Loops -------------------------------------------------------------------------

    /**
     * Repeats a run of steps.
     *
     * What people do without this is paste the same three steps five times, which is five
     * places to fix when the screen changes — and in practice three of them never get fixed.
     */
    @PostMapping("/loop")
    public StepResponse createLoop(@RequestBody LoopRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        LoopBlock loop = new LoopBlock();
        loop.setTimes(request.getTimes());
        loop.setNote(request.getNote() == null || request.getNote().isBlank() ? null : request.getNote().trim());
        flow.repeat(request.getStepIds(), loop);
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @DeleteMapping("/loop/{id}")
    public StepResponse removeLoop(@PathVariable String id) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        flow.unloop(id);
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @Data
    public static class LoopRequest {
        private List<String> stepIds;
        private int times;
        private String note;
    }

    // --- Per-step assertions -----------------------------------------------------------

    /**
     * Sets or clears the check made right after a step.
     *
     * The flow-level assertion can only say the flow arrived somewhere. A tap that silently
     * did nothing still arrives, which is how a test passes having proved nothing.
     */
    @PostMapping("/step/{ref}/assertion")
    public StepResponse setStepAssertion(@PathVariable("ref") String stepRef,
                                         @RequestBody(required = false) StepAssertion assertion) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        if (assertion == null || assertion.getKind() == null) {
            step.setAssertion(null);
        } else {
            boolean needsText = assertion.getKind() == StepAssertion.Kind.TEXT_EQUALS
                    || assertion.getKind() == StepAssertion.Kind.TEXT_CONTAINS;
            if (needsText && (assertion.getExpected() == null || assertion.getExpected().isBlank())) {
                throw new IllegalArgumentException("Say what the text should be");
            }
            if (step.getCandidateLocators() == null && step.getReusedLocator() == null) {
                throw new IllegalArgumentException(
                        "This step has no element of its own to check — assertions go on taps and inputs");
            }
            step.setAssertion(assertion);
        }
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    // --- Data-driven flows --------------------------------------------------------------

    /**
     * Names the value an input step types, so the flow takes it as a parameter.
     *
     * One recording then covers three amounts, instead of three recordings differing by a
     * single literal — which is the shape those three copies always end up drifting from.
     */
    @PostMapping("/step/{ref}/parameter")
    public StepResponse parameteriseStep(@PathVariable("ref") String stepRef, @RequestBody LabelRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        RecordedStep step = stepFor(flow, stepRef);
        if (step.getActionType() != RecordedStep.ActionType.INPUT) {
            throw new IllegalArgumentException("Only a typed value can be a parameter");
        }
        String name = request.getLabel() == null || request.getLabel().isBlank() ? null : request.getLabel().trim();
        step.setParameterName(name);
        flowSessionService.persistCurrentState();
        return new StepResponse(step, null, buildPreview(flow));
    }

    /** The rows the generated test runs for, one @DataProvider row each. */
    @PostMapping("/data-rows")
    public StepResponse setDataRows(@RequestBody DataRowsRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        List<String> parameters = flow.parameterNames();
        if (parameters.isEmpty() && request.getRows() != null && !request.getRows().isEmpty()) {
            throw new IllegalArgumentException(
                    "Name a typed value as a parameter first — otherwise there is nothing for the rows to fill in");
        }
        flow.setDataRows(request.getRows() == null ? new java.util.ArrayList<>() : request.getRows());
        flowSessionService.persistCurrentState();
        return new StepResponse(null, null, buildPreview(flow));
    }

    @GetMapping("/data-rows")
    public Map<String, Object> dataRows() {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        return Map.of("parameters", flow.parameterNames(), "rows", flow.getDataRows());
    }

    @Data
    public static class DataRowsRequest {
        private List<java.util.LinkedHashMap<String, String>> rows;
    }

    // --- What finishing would actually change on disk -----------------------------------

    /**
     * The diff between what is on disk and what finishing would write.
     *
     * The preview says what will be generated; for a file that already exists that is not the
     * same question. The dangerous case is a page object somebody has since edited by hand,
     * where what matters is which of their lines this would replace.
     */
    @GetMapping("/diff")
    public List<FileDiffService.FileDiff> diff() {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        TargetArea area = flow.getTargetArea() != null ? flow.getTargetArea() : TargetArea.GOLD;
        var locators = locatorsClassGenerator.generate(flow, area.getLocatorsPackage());
        var page = pageClassGenerator.generate(flow, locators.className(),
                area.getLocatorsPackage(), area.getPagePackage());
        var test = testClassGenerator.generate(flow, page.className(),
                area.getPagePackage(), area.getTestPackage(), page);

        // The paths come from the writer itself, so a diff can never be taken against somewhere
        // the files are not going. A diff that reads "brand new file" for something about to be
        // overwritten would be worse than showing no diff at all.
        return List.of(
                fileDiffService.diff("Locators",
                        fileWriterService.locatorsFileFor(area.getLocatorsRelativePath(), locators.className()).toString(),
                        locators.fileContent()),
                fileDiffService.diff("Page",
                        fileWriterService.pageFileFor(area.getPageRelativePath(), page.className()).toString(),
                        page.fileContent()),
                fileDiffService.diff("Test",
                        fileWriterService.testFileFor(area.getTestRelativePath(), test.className()).toString(),
                        test.fileContent()));
    }


    // --- Autopilot: a written test case, driven on the device ----------------------------

    /**
     * Starts a flow and hands the device to the runner.
     *
     * The flow is started here, exactly as {@code /start} does for a person, because what the
     * runner produces has to be an ordinary recording — same locator index refresh, same
     * target area, same everything. The only difference is who decides where to tap.
     */
    @PostMapping("/autonomous/run")
    public Map<String, Object> startAutonomousRun(@RequestBody AutonomousRunRequest request) {
        if (autonomousRunService.isRunning()) {
            throw new IllegalStateException("A run is already in progress — stop it before starting another");
        }
        List<String> steps = request.getSteps() == null ? List.of() : request.getSteps().stream()
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .toList();
        RunnerTestCase testCase = new RunnerTestCase(request.getName(), steps);

        locatorIndexService.refresh();
        replayGate.clear();
        RecordedFlow flow = flowSessionService.startNewFlow(request.getName());
        flow.setTargetArea(request.getTargetArea() != null ? request.getTargetArea() : TargetArea.GOLD);
        flowSessionService.persistCurrentState();

        AutonomousRunner.Settings settings = new AutonomousRunner.Settings();
        if (request.getStepBudget() != null && request.getStepBudget() > 0) {
            settings.setStepBudget(request.getStepBudget());
        }
        settings.setStopOnLowConfidence(Boolean.TRUE.equals(request.getStopOnLowConfidence()));

        autonomousRunService.start(testCase, settings);
        return Map.of("started", true, "flowName", flow.getFlowName());
    }


    /**
     * Drafts test cases from a ticket or PRD section.
     *
     * Drafting and running are separate on purpose: a person reads what came back, edits it,
     * and picks one. A tool that read a ticket and immediately started driving the phone would
     * be impressive once and untrusted thereafter.
     */
    @PostMapping("/autonomous/draft")
    public Map<String, Object> draftTestCases(@RequestBody DraftRequest request) {
        TestCaseDrafter.Result result = testCaseDrafter.draft(request.getText());
        if (result instanceof TestCaseDrafter.Result.Failed failed) {
            return Map.of("ok", false, "message", failed.message());
        }
        TestCaseDrafter.Result.Drafted drafted = (TestCaseDrafter.Result.Drafted) result;
        return Map.of("ok", true, "cases", drafted.cases());
    }

    @Data
    public static class DraftRequest {
        private String text;
    }


    /**
     * Runs every drafted case, one after another, unattended.
     *
     * The single-case endpoint stays: a person debugging one case does not want five others
     * running first. This is for the other half of the job — a ticket arrives, and nobody
     * wants to sit clicking Run six times.
     */
    @PostMapping("/autonomous/batch")
    public Map<String, Object> startBatch(@RequestBody BatchRequest request) {
        List<RunnerTestCase> cases = (request.getCases() == null ? List.<BatchCase>of() : request.getCases())
                .stream()
                .map(c -> new RunnerTestCase(c.getName(), c.getSteps() == null ? List.<String>of()
                        : c.getSteps().stream().map(String::trim).filter(line -> !line.isBlank()).toList()))
                .filter(c -> c.name() != null && !c.name().isBlank() && !c.steps().isEmpty())
                .toList();
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("None of those cases had both a name and steps");
        }

        locatorIndexService.refresh();
        replayGate.clear();

        AutonomousRunner.Settings settings = new AutonomousRunner.Settings();
        if (request.getStepBudget() != null && request.getStepBudget() > 0) {
            settings.setStepBudget(request.getStepBudget());
        }
        settings.setStopOnLowConfidence(Boolean.TRUE.equals(request.getStopOnLowConfidence()));

        batchRunService.start(cases,
                request.getTargetArea() != null ? request.getTargetArea() : TargetArea.GOLD, settings);
        return Map.of("started", true, "cases", cases.size());
    }

    @GetMapping("/autonomous/batch/status")
    public Map<String, Object> batchStatus() {
        var batch = batchRunService.batch();
        Map<String, Object> status = new java.util.LinkedHashMap<>();
        status.put("running", batchRunService.isRunning());
        if (batch == null) {
            status.put("idle", true);
            return status;
        }
        status.put("finished", batch.finished());
        status.put("passed", batch.passed());
        status.put("currentTurns", batch.currentTurns());
        status.put("cases", batch.cases().stream().map(c -> {
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("name", c.name());
            one.put("state", c.state());
            if (c.report() != null) {
                one.put("outcome", c.report().outcome().name());
                one.put("success", c.report().outcome().isSuccess());
                one.put("reason", c.report().reason());
                one.put("stepsRecorded", c.report().stepsRecorded());
            }
            return one;
        }).toList());
        return status;
    }

    @PostMapping("/autonomous/batch/stop")
    public Map<String, Object> stopBatch() {
        batchRunService.stop();
        // Stops after the case in flight, not mid-case: a half-driven case saved to the
        // library would look like a finished one later.
        return Map.of("stopping", true);
    }

    @Data
    public static class BatchRequest {
        private List<BatchCase> cases;
        private TargetArea targetArea;
        private Integer stepBudget;
        private Boolean stopOnLowConfidence;
    }

    @Data
    public static class BatchCase {
        private String name;
        private List<String> steps;
    }

    @GetMapping("/autonomous/status")
    public Map<String, Object> autonomousStatus() {
        var progress = autonomousRunService.progress();
        Map<String, Object> status = new java.util.LinkedHashMap<>();
        status.put("running", autonomousRunService.isRunning());
        if (progress == null) {
            status.put("idle", true);
            return status;
        }
        status.put("testCaseName", progress.testCaseName());
        status.put("turns", progress.turns());
        status.put("finished", progress.finished());
        if (progress.report() != null) {
            status.put("outcome", progress.report().outcome().name());
            status.put("success", progress.report().isSuccess());
            status.put("reason", progress.report().reason());
            status.put("stepsRecorded", progress.report().stepsRecorded());
        }
        return status;
    }

    @PostMapping("/autonomous/stop")
    public Map<String, Object> stopAutonomousRun() {
        autonomousRunService.stop();
        // Stops between turns, not mid-action, so the flow is never left with a tap that
        // happened and was not recorded.
        return Map.of("stopping", true);
    }

    @Data
    public static class AutonomousRunRequest {
        private String name;
        private List<String> steps;
        private TargetArea targetArea;
        private Integer stepBudget;
        private Boolean stopOnLowConfidence;
    }

    @GetMapping("/current")
    public RecordedFlow currentFlow() {
        return flowSessionService.requireCurrentFlow();
    }

    @GetMapping("/method-catalog")
    public List<ReusableMethod> methodCatalog() {
        return methodCatalogService.all();
    }

    @GetMapping("/target-areas")
    public TargetArea[] targetAreas() {
        return TargetArea.values();
    }

    /** Live preview of the generated Locators/Page classes from the flow recorded so far, with no file write — lets QA catch a bad name/locator mid-recording instead of only at the end. */
    @GetMapping("/preview")
    public PreviewResponse preview() {
        return buildPreview(flowSessionService.requireCurrentFlow());
    }

    private PreviewResponse buildPreview(RecordedFlow flow) {
        TargetArea area = flow.getTargetArea() != null ? flow.getTargetArea() : TargetArea.GOLD;
        var locatorsResult = locatorsClassGenerator.generate(flow, area.getLocatorsPackage());
        var pageResult = pageClassGenerator.generate(flow, locatorsResult.className(), area.getLocatorsPackage(), area.getPagePackage());
        var testResult = testClassGenerator.generate(flow, pageResult.className(), area.getPagePackage(), area.getTestPackage(), pageResult);
        return new PreviewResponse(locatorsResult.fileContent(), pageResult.fileContent(), testResult.fileContent());
    }

    @Data
    public static class PreviewResponse {
        private final String locatorsFileContent;
        private final String pageFileContent;
        private final String testFileContent;
    }

    /**
     * Finishes the flow: re-verifies every step's chosen locator against the device's
     * current screen (skipped per-step if no device is connected — a verification
     * failure here is informational, never a reason to block finishing, since the
     * app may have simply navigated elsewhere since recording), runs codegen for
     * Locators/Page/Test, the style gate, and writes files into the target repo.
     */
    @PostMapping("/finish")
    public FinishResponse finish(@RequestBody FinishRequest request) {
        RecordedFlow flow = flowSessionService.requireCurrentFlow();
        TargetArea area = flow.getTargetArea() != null ? flow.getTargetArea() : TargetArea.GOLD;

        // The gate. Generating a test that has never run end to end is how a flaky test reaches
        // the repo, so nothing is written until the whole sequence has passed on the device.
        // The flow stays open on failure — QA fixes a step and finishes again, rather than
        // losing the recording.
        ReplayReport gateReport = runFinishGate(flow, request);
        if (gateReport != null && !gateReport.isSuccess()) {
            return FinishResponse.blockedByReplay(gateReport);
        }

        List<String> verificationWarnings = verifyLocatorsIfPossible(flow);

        var locatorsResult = locatorsClassGenerator.generate(flow, area.getLocatorsPackage());
        var pageResult = pageClassGenerator.generate(flow, locatorsResult.className(), area.getLocatorsPackage(), area.getPagePackage());
        var testResult = testClassGenerator.generate(flow, pageResult.className(), area.getPagePackage(), area.getTestPackage(), pageResult);

        // Hand edits replace the generated body but keep the generated class name, because the
        // name decides the filename and the three files reference each other by it. Renaming a
        // class in the editor would otherwise write it to a path that does not match.
        String locatorsContent = contentOrEdited(locatorsResult.fileContent(), request.getLocatorsFileContent());
        String pageContent = contentOrEdited(pageResult.fileContent(), request.getPageFileContent());
        String testContent = contentOrEdited(testResult.fileContent(), request.getTestFileContent());

        // The style gate runs on what will actually be written, edits included — an edited
        // file that breaks repo convention must be caught just as a generated one would be.
        List<StyleConformanceChecker.Finding> locatorFindings =
                styleConformanceChecker.checkLocatorsFile(locatorsContent);
        List<StyleConformanceChecker.Finding> pageFindings =
                styleConformanceChecker.checkPageFile(pageContent);
        List<StyleConformanceChecker.Finding> testFindings =
                styleConformanceChecker.checkTestFile(testContent);

        if (styleConformanceChecker.hasBlockingErrors(locatorFindings)
                || styleConformanceChecker.hasBlockingErrors(pageFindings)
                || styleConformanceChecker.hasBlockingErrors(testFindings)) {
            flowSessionService.endFlow();
            replayGate.clear();
            return new FinishResponse(null, null, null, locatorFindings, pageFindings, testFindings, verificationWarnings,
                    "Blocking style errors found — files NOT written. Fix generator output and retry.", gateReport);
        }

        // What this tool wrote to these three files last time it generated THIS flow, if it
        // ever did. Without it, regenerating a re-opened flow could only ever produce another
        // *GeneratedDraft.java — the file you actually run would never change.
        var previous = flowLibraryService.load(flow.getId()).orElse(null);

        var locatorsWrite = fileWriterService.writeLocatorsClass(
                area.getLocatorsRelativePath(), locatorsResult.className(), locatorsContent,
                request.isAllowOverwrite(), hashOf(previous == null ? null : previous.getLocatorsFile()));
        var pageWrite = fileWriterService.writePageClass(
                area.getPageRelativePath(), pageResult.className(), pageContent,
                request.isAllowOverwrite(), hashOf(previous == null ? null : previous.getPageFile()));
        var testWrite = fileWriterService.writeTestClass(
                area.getTestRelativePath(), testResult.className(), testContent,
                request.isAllowOverwrite(), hashOf(previous == null ? null : previous.getTestFile()));

        archiveFinishedFlow(flow, locatorsWrite, locatorsContent, pageWrite, pageContent, testWrite, testContent);

        flowSessionService.endFlow();
        replayGate.clear();

        String message = "Files written. Review the diff in Jar_Frontend_Automation before committing — nothing here runs git.";
        if (locatorsWrite.isCollisionAvoided() || pageWrite.isCollisionAvoided() || testWrite.isCollisionAvoided()) {
            message = "A file with that name already existed, so generated output was written to a "
                    + "*GeneratedDraft.java file instead of overwriting it — review and merge manually, "
                    + "or re-run finish with allowOverwrite=true if you're sure.";
        }

        return new FinishResponse(locatorsWrite.getPath().toString(), pageWrite.getPath().toString(), testWrite.getPath().toString(),
                locatorFindings, pageFindings, testFindings, verificationWarnings, message, gateReport);
    }

    /**
     * Returns the replay that satisfied (or failed) the gate, or null when the gate did not run.
     *
     * Skipped in three cases, each for a real reason: QA explicitly overrode it, this exact
     * sequence already replayed clean, or there is no device to replay against — in which case
     * blocking would strand a recording that QA may well want written anyway. "Not run" and
     * "ran and passed" are deliberately both allowed through; only an actual failure blocks.
     */
    private ReplayReport runFinishGate(RecordedFlow flow, FinishRequest request) {
        if (request.isSkipReplay()) {
            log.info("Replay gate skipped by request for '{}'", flow.getFlowName());
            return null;
        }
        if (replayGate.hasPassed(flow)) {
            log.info("Replay gate already satisfied for '{}' — not re-running", flow.getFlowName());
            return null;
        }
        if (!appiumSessionService.isActive() || flow.getSteps().isEmpty()) {
            return null;
        }
        // Relaunch first, so the replay starts from the app's own startup path rather than
        // from whatever exploring left behind. Worth knowing: terminate+activate does NOT
        // guarantee a clean home screen — Android restores the task, so the app usually comes
        // back on the screen it was on, scroll position included. Verified on a real device.
        // The gate therefore checks that the flow runs from where the phone IS, which is the
        // honest thing to check; it is not a substitute for a fresh-install run in CI.
        ReplayReport report = flowReplayService.replay(flow, true);
        replayGate.record(flow, report);
        return report;
    }

    private String hashOf(FlowLibraryService.WrittenFile file) {
        return file == null ? null : file.getSha256();
    }

    /**
     * Keeps the recording after the files are written, with a fingerprint of each file.
     *
     * Finishing used to be the end of a flow: the Java landed in the repo and the steps that
     * produced it were dropped, so changing one step later meant recording the whole journey
     * again. Saving it here is what makes a generated test something you can re-open, adjust
     * and regenerate — and the fingerprints are what let that regeneration update its own
     * output without ever overwriting something a person has edited since.
     */
    private void archiveFinishedFlow(RecordedFlow flow,
                                     FileWriterService.WriteResult locatorsWrite, String locatorsContent,
                                     FileWriterService.WriteResult pageWrite, String pageContent,
                                     FileWriterService.WriteResult testWrite, String testContent) {
        var saved = new FlowLibraryService.SavedFlow();
        saved.setFlow(flow);
        saved.setFinishedAt(java.time.Instant.now());
        saved.setLocatorsFile(new FlowLibraryService.WrittenFile(
                locatorsWrite.getPath().toString(), locatorsContent, locatorsWrite.isCollisionAvoided()));
        saved.setPageFile(new FlowLibraryService.WrittenFile(
                pageWrite.getPath().toString(), pageContent, pageWrite.isCollisionAvoided()));
        saved.setTestFile(new FlowLibraryService.WrittenFile(
                testWrite.getPath().toString(), testContent, testWrite.isCollisionAvoided()));
        flowLibraryService.save(saved);
    }

    /** Every finished flow, newest first — the dashboard's "open a past flow" list. */
    @GetMapping("/library")
    public List<FlowLibraryService.Summary> library() {
        return flowLibraryService.list();
    }

    /**
     * Re-opens a finished flow for editing. Refuses while another recording is in progress
     * rather than silently replacing it — losing an unfinished recording to a mis-click is
     * exactly the kind of thing this tool should not do.
     */
    @PostMapping("/library/{id}/open")
    public Map<String, Object> openSavedFlow(@PathVariable String id) {
        if (flowSessionService.hasActiveFlow()) {
            throw new IllegalArgumentException(
                    "Finish or discard the flow you have open before opening another one");
        }
        var saved = flowLibraryService.load(id)
                .orElseThrow(() -> new IllegalArgumentException("No saved flow with id " + id));
        RecordedFlow flow = flowSessionService.adoptFlow(saved.getFlow());
        // The gate belongs to the previous generation of this flow, not to whatever is about
        // to be edited into it.
        replayGate.clear();
        // All three, not just the test: a hand edit to the Page class is the likeliest one of
        // the three to exist, and reporting on the test file alone would promise a clean
        // regeneration that the writer is then going to refuse.
        boolean untouched = flowLibraryService.isUnchangedSinceWrite(saved.getLocatorsFile())
                && flowLibraryService.isUnchangedSinceWrite(saved.getPageFile())
                && flowLibraryService.isUnchangedSinceWrite(saved.getTestFile());
        return Map.of(
                "flow", flow,
                "preview", buildPreview(flow),
                "filesStillUntouched", untouched);
    }

    @DeleteMapping("/library/{id}")
    public Map<String, Object> forgetSavedFlow(@PathVariable String id) {
        flowLibraryService.delete(id);
        return Map.of("deleted", true);
    }

    /** Blank counts as absent: an accidentally cleared editor must not write an empty file. */
    private String contentOrEdited(String generated, String edited) {
        return (edited == null || edited.isBlank()) ? generated : edited;
    }

    private List<String> verifyLocatorsIfPossible(RecordedFlow flow) {
        List<String> warnings = new ArrayList<>();

        // Checked here as well as at connect time: the foreground app can change mid-recording,
        // and this is the last moment before locators are written into the target repo.
        String packageWarning = appiumSessionService.foregroundPackageWarning();
        if (packageWarning != null) warnings.add(packageWarning);

        if (!appiumSessionService.isActive()) {
            warnings.add("No active device session — skipped locator verification. Connect a device before finishing to catch stale locators.");
            return warnings;
        }

        for (RecordedStep step : flow.getSteps()) {
            if (step.getCandidateLocators() == null || step.getCandidateLocators().isEmpty()) continue;
            CandidateLocator chosen = step.getCandidateLocators().get(0);
            var result = locatorVerificationService.verify(chosen);
            step.setVerifiedBeforeWrite(result.found());
            if (!result.found()) {
                warnings.add("Step \"" + step.getActionLabel() + "\": " + result.detail()
                        + " — the app may have moved past the screen this was recorded on, which is expected for later steps.");
            }
        }
        return warnings;
    }

    @Data
    public static class FinishRequest {
        private boolean allowOverwrite;

        /**
         * Generate without requiring a passing replay. The escape hatch exists because some
         * flows genuinely cannot replay unattended — anything built around the PhonePe
         * simulator or the Dev Tools payment screen has steps only a human can perform.
         */
        private boolean skipReplay;

        /**
         * Hand-edited file contents from the dashboard's code panel, used verbatim in place
         * of the generated text. Null (the normal case) means "use what the generator
         * produced".
         *
         * Generation gets the boilerplate right but cannot know everything — a better field
         * name, an assertion, a locator the QA engineer knows is more stable than the one
         * captured. Without this the only way to apply such a change is to let the tool write
         * a file and then edit it in the IDE, which loses the style check and the
         * overwrite protection that run here.
         */
        private String locatorsFileContent;
        private String pageFileContent;
        private String testFileContent;
    }

    @Data
    public static class FinishResponse {
        private final String locatorsFilePath;
        private final String pageFilePath;
        private final String testFilePath;
        private final List<StyleConformanceChecker.Finding> locatorFindings;
        private final List<StyleConformanceChecker.Finding> pageFindings;
        private final List<StyleConformanceChecker.Finding> testFindings;
        private final List<String> verificationWarnings;
        private final String message;
        /** The replay that ran as part of this finish, or null when the gate did not run. */
        private final ReplayReport replayReport;

        /**
         * Nothing written and the flow left open on purpose: QA deletes or re-records the
         * failing step and finishes again, instead of losing the whole recording to a gate.
         */
        static FinishResponse blockedByReplay(ReplayReport report) {
            return new FinishResponse(null, null, null, List.of(), List.of(), List.of(), List.of(),
                    "Replay failed — nothing was written. " + report.getSummary()
                            + ". Fix the step and finish again, or generate anyway if this flow "
                            + "needs a human to drive part of it.",
                    report);
        }
    }

    /** A thumbnail failure should never interrupt recording — null just means the step log shows no image for that step. */
    private String captureThumbnailSafely() {
        try {
            return appiumSessionService.captureScreenshotBase64();
        } catch (Exception e) {
            return null;
        }
    }
}
