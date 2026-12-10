package com.jar.flowcapture.capture;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.codegen.NameUtils;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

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

    public StepRecordingService(AppiumSessionService appium, ClickResolverService clickResolver,
                                FlowSessionService flowSession) {
        this.appium = appium;
        this.clickResolver = clickResolver;
        this.flowSession = flowSession;
    }

    /**
     * @param candidates every locator the ranker offered for the element, kept alongside the
     *                   step because the caller needs them to warn about an ambiguous one —
     *                   and the runner needs them to decide whether to carry on at all.
     */
    public record Recorded(RecordedStep step, List<CandidateLocator> candidates) {}

    public Recorded recordTap(int x, int y, String actionLabel) {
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
        String pageSource = appium.capturePageSource();
        ClickResolverService.ResolvedElement resolved = clickResolver.resolve(pageSource, x, y);

        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.INPUT);
        step.setActionLabel(actionLabel);
        step.setCandidateLocators(resolved.candidates());
        step.setElementFieldName(NameUtils.toFieldName(actionLabel));
        step.setInputValue(value);

        appium.tap(x, y);
        appium.typeText(value);
        step.setScreenshotThumbnailBase64(screenshotSafely());

        append(step);
        return new Recorded(step, resolved.candidates());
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
        String pageSource = appium.capturePageSource();
        ClickResolverService.ResolvedElement resolved = clickResolver.resolve(pageSource, x, y);

        Optional<RecordedStep> previous = lastStep();
        if (previous.isPresent() && sameElement(previous.get(), resolved)) {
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
    private boolean sameElement(RecordedStep step, ClickResolverService.ResolvedElement resolved) {
        List<CandidateLocator> theirs = step.getCandidateLocators();
        if (theirs == null || theirs.isEmpty() || resolved.candidates().isEmpty()) return false;
        CandidateLocator a = theirs.get(0);
        CandidateLocator b = resolved.candidates().get(0);
        return a.getStrategy() == b.getStrategy()
                && a.getValue() != null && a.getValue().equals(b.getValue());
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
