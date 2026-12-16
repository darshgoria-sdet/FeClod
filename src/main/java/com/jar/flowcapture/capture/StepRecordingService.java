package com.jar.flowcapture.capture;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.codegen.NameUtils;
import com.jar.flowcapture.execute.UtilityExecutor;
import com.jar.flowcapture.reuse.LocatorIndexService;

import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.By;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Performing an action on the device and recording what it was.
 *
 * Pulled out of the controller because there are now two callers. A QA tapping the mirror and
 * the autonomous runner choosing where to tap must produce *identical* steps — same locator
 * ranking, same screenshot, same reuse check against the target repo — or a recorded flow
 * would mean one thing and a generated flow another, and every tool downstream (replay,
 * codegen, the editor) would have to care which made it.
 *
 * The controller keeps everything that is about answering an HTTP request: the code preview,
 * the reuse prompt, the ambiguity warning. This is only the part that touches the phone and
 * appends to the flow.
 */
@Slf4j
@Service
public class StepRecordingService {

    private final AppiumSessionService appium;
    private final ClickResolverService clickResolver;
    private final FlowSessionService flowSession;
    private final LocatorIndexService locatorIndex;
    private final UtilityExecutor utilityExecutor;

    public StepRecordingService(AppiumSessionService appium, ClickResolverService clickResolver,
                                FlowSessionService flowSession, LocatorIndexService locatorIndex,
                                UtilityExecutor utilityExecutor) {
        this.appium = appium;
        this.clickResolver = clickResolver;
        this.flowSession = flowSession;
        this.locatorIndex = locatorIndex;
        this.utilityExecutor = utilityExecutor;
    }

    /**
     * @param candidates every locator the ranker offered for the element, kept alongside the
     *                   step because the caller needs them to warn about an ambiguous one —
     *                   and the runner needs them to decide whether to carry on at all.
     */
    public record Recorded(RecordedStep step, List<CandidateLocator> candidates) {}

    public Recorded recordTap(int x, int y, String actionLabel) {
        requireNative();
        String pageSource = appium.capturePageSource();
        ClickResolverService.ResolvedElement resolved = clickResolver.resolve(pageSource, x, y);

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(actionLabel);
        step.setCandidateLocators(resolved.candidates());
        step.setElementFieldName(NameUtils.toFieldName(actionLabel));

        appium.tap(x, y);
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, resolved.candidates());
    }

    public Recorded recordInput(int x, int y, String actionLabel, String value) {
        requireNative();
        String pageSource = appium.capturePageSource();
        ClickResolverService.ResolvedElement resolved = clickResolver.resolve(pageSource, x, y);

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.INPUT);
        step.setActionLabel(actionLabel);
        step.setCandidateLocators(resolved.candidates());
        step.setElementFieldName(NameUtils.toFieldName(actionLabel));
        step.setInputValue(value);

        appium.tap(x, y);
        enter(resolved.candidates(), value);
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, resolved.candidates());
    }

    /** The field the tap just focused; Compose focuses the EditText itself. */
    static final By FOCUSED_FIELD = By.xpath("//*[@focused='true' and contains(@class,'EditText')]");

    /**
     * Puts exactly this value in the field. An INPUT step means "the field holds this", which is
     * what the tester and the model mean by "enter 5" — not "add 5 to whatever was there". The
     * field is found by its own locator, then as the focused field; only a field that is
     * neither (a custom keypad that never focuses a text field) is typed into key by key.
     */
    private void enter(List<CandidateLocator> candidates, String value) {
        By own = LocatorBy.firstExecutable(candidates);
        try {
            if (own != null && appium.replaceText(own, value)) return;
            if (appium.replaceText(FOCUSED_FIELD, value)) return;
        } catch (RuntimeException e) {
            log.warn("Could not replace the field's text, typing instead: {}", e.getMessage());
        }
        appium.typeText(value);
    }

    /**
     * Android back, recorded as a call to the repo's own helper.
     *
     * Deliberately a UTILITY_CALL rather than a bare driver command: the generated code then
     * reads {@code ActionUtils.navigateBack()}, which is what the repo already does by hand
     * everywhere else. Emitting raw Selenium here would make a generated page object the one
     * file in the repo that does it differently.
     */
    public Recorded recordBack() {
        appium.pressBack();

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
        step.setActionLabel("navigate back");
        step.setUtilityMethodKind(ReusableMethod.Kind.NAVIGATE_BACK.name());
        step.setUtilityArgs(new UtilityArgs());
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, List.of());
    }

    public Recorded recordScroll(boolean down) {
        RecordedStep step = new RecordedStep();
        step.setActionType(down ? RecordedStep.ActionType.SCROLL_DOWN : RecordedStep.ActionType.SCROLL_UP);
        step.setActionLabel(down ? "scroll down" : "scroll up");

        if (down) appium.scrollDown(); else appium.scrollUp();
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, List.of());
    }

    /**
     * Records a check on the element at these coordinates, touching nothing.
     *
     * When that element is the one the previous step already acted on, the check hangs off
     * that step instead of becoming one of its own — that is the common "tap it, then verify
     * it" case and a separate step for it would read as noise. Otherwise it becomes a CHECK
     * step with its own locators, which is the case that matters: a UI test usually verifies
     * something other than the thing it just pressed, and attaching that to the previous step
     * generates an assertion against the wrong element.
     */
    public Recorded recordCheck(int x, int y, String actionLabel, StepAssertion assertion) {
        requireNative();
        String pageSource = appium.capturePageSource();
        ClickResolverService.ResolvedElement resolved = clickResolver.resolve(pageSource, x, y);

        Optional<RecordedStep> previous = lastStep();
        if (previous.isPresent() && sameElement(previous.get(), resolved.candidates())) {
            attachAssertion(previous.get(), assertion);
            return new Recorded(previous.get(), resolved.candidates());
        }

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.CHECK);
        step.setActionLabel(actionLabel);
        step.setCandidateLocators(resolved.candidates());
        step.setElementFieldName(NameUtils.toFieldName(actionLabel));
        step.setAssertion(assertion);
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, resolved.candidates());
    }

    /** Same element if their best locators agree — the only identity a recorded step has. */
    private boolean sameElement(RecordedStep step, List<CandidateLocator> candidates) {
        List<CandidateLocator> theirs = step.getCandidateLocators();
        if (theirs == null || theirs.isEmpty() || candidates.isEmpty()) return false;
        CandidateLocator a = theirs.get(0);
        CandidateLocator b = candidates.get(0);
        return a.getStrategy() == b.getStrategy()
                && a.getValue() != null && a.getValue().equals(b.getValue());
    }

    // --- inside a WebView ---------------------------------------------------------------
    //
    // An HTML element has no place in the native page source and no meaning as a screen
    // coordinate, so these take the element's web locators instead and act through them —
    // which is also exactly how the generated test will find it.

    public Recorded recordWebTap(List<CandidateLocator> candidates, String actionLabel) {
        List<CandidateLocator> ranked = rankWeb(candidates);
        RecordedStep step = webStep(RecordedStep.ActionType.TAP, actionLabel, ranked);
        appium.clickResolved(LocatorBy.toBy(ranked.get(0)));
        step.setScreenshotThumbnailBase64(screenshotSafely());
        append(step);
        return new Recorded(step, ranked);
    }

    public Recorded recordWebInput(List<CandidateLocator> candidates, String actionLabel, String value) {
        List<CandidateLocator> ranked = rankWeb(candidates);
        RecordedStep step = webStep(RecordedStep.ActionType.INPUT, actionLabel, ranked);
        step.setInputValue(value);
        appium.typeIntoResolved(LocatorBy.toBy(ranked.get(0)), value);
        step.setScreenshotThumbnailBase64(screenshotSafely());
        append(step);
        return new Recorded(step, ranked);
    }

    public Recorded recordWebCheck(List<CandidateLocator> candidates, String actionLabel, StepAssertion assertion) {
        List<CandidateLocator> ranked = rankWeb(candidates);
        Optional<RecordedStep> previous = lastStep();
        if (previous.isPresent() && sameElement(previous.get(), ranked)) {
            attachAssertion(previous.get(), assertion);
            return new Recorded(previous.get(), ranked);
        }
        RecordedStep step = webStep(RecordedStep.ActionType.CHECK, actionLabel, ranked);
        step.setAssertion(assertion);
        step.setScreenshotThumbnailBase64(screenshotSafely());
        append(step);
        return new Recorded(step, ranked);
    }

    private RecordedStep webStep(RecordedStep.ActionType type, String actionLabel, List<CandidateLocator> ranked) {
        RecordedStep step = new RecordedStep();
        step.setActionType(type);
        step.setActionLabel(actionLabel);
        step.setCandidateLocators(ranked);
        step.setElementFieldName(NameUtils.toFieldName(actionLabel));
        return step;
    }

    /**
     * Keeps the locators that actually find the element, those finding exactly one thing
     * first. Measured on the live page rather than trusted: a text XPath on "Buy" can match
     * three buttons, and the generated test would click whichever came first.
     *
     * @throws IllegalArgumentException when nothing can find it — the step is not recorded,
     *         because a generated test could not find it either
     */
    private List<CandidateLocator> rankWeb(List<CandidateLocator> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            throw new IllegalArgumentException("That element has no id, test attribute or text to find it "
                    + "by again, so a test could not use it. If another element does the same job, use that.");
        }
        List<CandidateLocator> unique = new ArrayList<>();
        List<CandidateLocator> shared = new ArrayList<>();
        for (CandidateLocator candidate : candidates) {
            int matches = appium.countMatches(LocatorBy.toBy(candidate));
            candidate.setMatchCount(matches);
            if (matches == 1) unique.add(candidate);
            else if (matches > 1) shared.add(candidate);
        }
        unique.addAll(shared);
        if (unique.isEmpty()) {
            throw new IllegalArgumentException("None of that element's locators found it on the page ("
                    + candidates.stream().map(CandidateLocator::getValue).toList() + ").");
        }
        return unique;
    }

    /** The coordinate-based recorders read the native page source, which a WebView context does not have. */
    private void requireNative() {
        if (appium.isInWebView()) {
            throw new IllegalStateException("The driver is inside the app's WebView, where elements are not "
                    + "picked by screen position. Switch back to native (WebUtils.switchToNative) first.");
        }
    }

    /**
     * Ranked locators for whatever is at this point on screen, touching nothing.
     *
     * For an element that is an argument to a utility call rather than a step of its own — the
     * coin in a swipe-to-buy drag, the section in a scroll-to-end.
     */
    public List<CandidateLocator> candidatesAt(int x, int y) {
        requireNative();
        return clickResolver.resolve(appium.capturePageSource(), x, y).candidates();
    }

    /**
     * Runs a catalogued utility method on the device and records it as a step.
     *
     * Both the dashboard's quick actions and the autopilot come through here, so a call one of
     * them records is the call the other would have — the same preset arguments, the same
     * names, the same reuse of a locator the repo already declares.
     *
     * The order is the point. Arguments are named and resolved first, then the method runs,
     * and only then is anything appended: a method that throws (an element it cannot find, an
     * argument that is missing) leaves the flow exactly as it was, rather than generating a
     * call that would fail at playback.
     *
     * @throws IllegalArgumentException when the method cannot run as asked — the message says
     *         why, in terms a person (or a model) can act on
     */
    public Recorded recordUtility(ReusableMethod method, UtilityArgs args) {
        UtilityArgs resolved = args == null ? new UtilityArgs() : args;
        prepareUtilityArgs(method, resolved);

        if (utilityExecutor.isExecutable(method)) {
            utilityExecutor.execute(method, resolved);
        }

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
        step.setActionLabel(method.getHumanDescription());
        step.setUtilityMethodKind(method.getKind().name());
        step.setUtilityArgs(resolved);
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, List.of());
    }

    /**
     * Fills in and names a utility call's element arguments, without running anything.
     *
     * Separate from {@link #recordUtility} because inserting a step between two recorded ones
     * must not run it — the phone is not on that step's screen — but its arguments still need
     * names and still need to reuse a locator the repo already has.
     */
    public void prepareUtilityArgs(ReusableMethod method, UtilityArgs args) {
        applyPresetArgs(method, args);
        nameElementTargets(method, args);
    }

    /**
     * Supplies the element argument for a method pinned to a known repo locator, so nobody has
     * to re-describe the same element on every recording.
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
        var declared = locatorIndex.findDeclared(cls, field);
        if (declared.isEmpty()) {
            // The index is rebuilt per flow, but the repo is a live working copy — one retry
            // covers the case where the file appeared after this flow started.
            locatorIndex.refresh();
            declared = locatorIndex.findDeclared(cls, field);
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
    private void nameElementTargets(ReusableMethod method, UtilityArgs args) {
        String generating = NameUtils.toClassName(flowSession.requireCurrentFlow().getFlowName()) + "Locators";
        for (UtilityArgs.ElementTarget target : args.getElements()) {
            if (target.getFieldName() == null || target.getFieldName().isBlank()) {
                target.setFieldName(NameUtils.toFieldName(
                        target.getParamName() == null ? method.getKind().name() : target.getParamName()));
            }
            if (target.getReusedFrom() == null) {
                locatorIndex.findExisting(target.getCandidateLocators(), generating)
                        .ifPresent(target::setReusedFrom);
            }
        }
    }

    /** The step most recently added to the flow, for a caller wanting to hang a check on it. */
    public Optional<RecordedStep> lastStep() {
        List<RecordedStep> steps = flowSession.requireCurrentFlow().getSteps();
        return steps.isEmpty() ? Optional.empty() : Optional.of(steps.get(steps.size() - 1));
    }

    /**
     * Hangs a check on a step already in the flow.
     *
     * Here rather than in the caller so that nothing outside this class has to know how a flow
     * is held or when it is written to disk.
     */
    public void attachAssertion(RecordedStep step, StepAssertion assertion) {
        step.setAssertion(assertion);
        flowSession.persistCurrentState();
    }

    private void append(RecordedStep step) {
        RecordedFlow flow = flowSession.requireCurrentFlow();
        flow.addStep(step);
        flowSession.persistCurrentState();
    }

    /**
     * A screenshot is evidence, not a precondition. Losing one should never cost the step it
     * belongs to — least of all during an unattended run, where the alternative to a missing
     * thumbnail is an aborted flow nobody was watching.
     */
    private String screenshotSafely() {
        try {
            return appium.captureScreenshotBase64();
        } catch (Exception e) {
            log.debug("Screenshot failed, recording the step without one: {}", e.getMessage());
            return null;
        }
    }
}
