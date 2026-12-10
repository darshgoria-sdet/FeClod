package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.StepRecordingService;
import com.jar.flowcapture.inspect.PageSourceTreeService;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Drives the app from a written test case, recording what it does as an ordinary flow.
 *
 * <h2>It is a second client of the recording path, not a second recorder</h2>
 *
 * Every action goes through {@link StepRecordingService}, the same code a QA tapping the
 * mirror goes through. So a flow this produces is indistinguishable from a recorded one, and
 * everything the studio already does to a flow — replay, locator re-pointing, loops,
 * assertions, codegen, the style gate — works on it unchanged. When the runner gets a step
 * wrong, and it will, a person opens that flow in the editor and fixes the step. A tool that
 * generated Java directly would have nothing to open.
 *
 * <h2>Stopping is a feature</h2>
 *
 * Most of what follows is about ending the run early and saying why. An agent that keeps
 * going produces a long flow that looks like work and tests nothing, and the cost of that is
 * not the wasted minutes — it is that the next person stops trusting any flow the runner
 * made.
 */
@Slf4j
@Service
public class AutonomousRunner {

    /** Enough for a real journey, few enough that a lost runner is stopped rather than billed. */
    public static final int DEFAULT_STEP_BUDGET = 40;

    /** A model that cannot produce a usable reply three times running will not on the fourth. */
    public static final int MAX_CONSECUTIVE_REJECTIONS = 3;

    /** Two actions that changed nothing means the runner is pressing something inert. */
    public static final int MAX_NO_PROGRESS = 2;

    /** The same action on the same element, three times, is a loop and not persistence. */
    public static final int MAX_REPEATS = 3;

    public enum Outcome {
        /** The model says every step of the test case has been carried out. */
        DONE,
        /** The model could not see a way forward and said so. */
        STUCK,
        /** The step budget ran out. */
        BUDGET_EXHAUSTED,
        /** Actions stopped changing the screen. */
        NO_PROGRESS,
        /** The same action, over and over. */
        LOOPING,
        /** The device left the app under test. */
        LEFT_THE_APP,
        /** The model could not be reached, or would not answer in the agreed shape. */
        MODEL_UNAVAILABLE,
        /** Someone pressed stop. */
        CANCELLED;

        public boolean isSuccess() {
            return this == DONE;
        }
    }

    /** One turn, kept for the dashboard so a reviewer sees what the runner thought it was doing. */
    public record Turn(int number, String action, String reasoning, String note) {}

    public record RunReport(Outcome outcome, String reason, List<Turn> turns, int stepsRecorded) {
        public boolean isSuccess() {
            return outcome.isSuccess();
        }
    }

    @Data
    public static class Settings {
        private int stepBudget = DEFAULT_STEP_BUDGET;
        /** Off by default: a first run should be watched, not trusted. */
        private boolean stopOnLowConfidence;
    }

    private final AppiumSessionService appium;
    private final PageSourceTreeService trees;
    private final ScreenDigestService digests;
    private final DecisionParser parser;
    private final ModelVoice model;
    private final StepRecordingService recorder;

    public AutonomousRunner(AppiumSessionService appium, PageSourceTreeService trees,
                            ScreenDigestService digests, DecisionParser parser,
                            ModelVoice model, StepRecordingService recorder) {
        this.appium = appium;
        this.trees = trees;
        this.digests = digests;
        this.parser = parser;
        this.model = model;
        this.recorder = recorder;
    }

    public RunReport run(RunnerTestCase testCase, Settings settings) {
        return run(testCase, settings, () -> false, turn -> {});
    }

    public RunReport run(RunnerTestCase testCase, Settings settings,
                         java.util.function.BooleanSupplier stopRequested) {
        return run(testCase, settings, stopRequested, turn -> {});
    }

    /**
     * @param stopRequested checked once per turn. A run takes minutes and a person watching it
     *                      go wrong should not have to wait for a guardrail to notice — but it
     *                      stops between turns rather than mid-action, so the flow is never
     *                      left with a tap that happened and was not recorded.
     */
    public RunReport run(RunnerTestCase testCase, Settings settings,
                         java.util.function.BooleanSupplier stopRequested,
                         java.util.function.Consumer<Turn> onTurn) {
        if (!model.isAvailable()) {
            return new RunReport(Outcome.MODEL_UNAVAILABLE,
                    "No model is configured — set flow-capture.bifrost.enabled and an API key.",
                    List.of(), 0);
        }

        List<BifrostClient.Message> conversation = new ArrayList<>();
        List<Turn> turns = new ArrayList<>();
        Map<String, Integer> repeats = new LinkedHashMap<>();
        String previousPageHash = null;
        boolean lastActionTouchedTheDevice = false;
        int noProgress = 0;
        int rejections = 0;
        int recorded = 0;

        for (int turn = 1; turn <= settings.getStepBudget(); turn++) {
            if (stopRequested.getAsBoolean()) {
                return report(Outcome.CANCELLED, "Stopped by hand after " + turns.size() + " turn(s).",
                        turns, recorded);
            }

            String wandered = foregroundWarningSafely();
            if (wandered != null) {
                // Nobody wants it loose in Settings, and a flow that walks out of the app is
                // not a flow anybody can generate a test from.
                return report(Outcome.LEFT_THE_APP, wandered, turns, recorded);
            }

            String pageSource = appium.capturePageSource();
            String pageHash = hashOf(pageSource);
            ScreenDigest digest = digests.digest(trees.build(pageSource, null, null));

            // Checked here, after the screen is in hand, so "nothing changed" is measured
            // against what the device actually shows rather than against what was asked for.
            // An assertion changes nothing on screen by design, so the turn after one must not
            // be read as the device having gone inert.
            if (lastActionTouchedTheDevice && previousPageHash != null && previousPageHash.equals(pageHash)) {
                if (++noProgress >= MAX_NO_PROGRESS) {
                    return report(Outcome.NO_PROGRESS,
                            "The last " + noProgress + " actions left the screen exactly as it was.",
                            turns, recorded);
                }
            } else {
                noProgress = 0;
            }
            previousPageHash = pageHash;

            conversation.add(BifrostClient.Message.userWithScreenshot(
                    turnPrompt(testCase, turns, digest, noProgress > 0),
                    screenshotSafely()));

            String reply;
            try {
                reply = model.respond(systemPrompt(), conversation, 1500);
            } catch (Exception e) {
                return report(Outcome.MODEL_UNAVAILABLE, "The model could not be reached: " + e.getMessage(),
                        turns, recorded);
            }
            conversation.add(BifrostClient.Message.assistant(reply));

            DecisionParser.Result result = parser.parse(reply, digest);
            if (result instanceof DecisionParser.Result.Rejected rejected) {
                // Said back to the model rather than thrown: one unusable reply should not end
                // a run that is otherwise going fine.
                if (++rejections >= MAX_CONSECUTIVE_REJECTIONS) {
                    return report(Outcome.MODEL_UNAVAILABLE,
                            "The model would not answer in the agreed shape: " + rejected.feedback(),
                            turns, recorded);
                }
                conversation.add(BifrostClient.Message.user(rejected.feedback()));
                record(turns, new Turn(turn, "rejected", rejected.feedback(), "asked again"), onTurn);
                // The screen did not change because nothing was done to it, and that is not
                // the device being inert.
                lastActionTouchedTheDevice = false;
                continue;
            }
            rejections = 0;

            RunnerDecision decision = ((DecisionParser.Result.Accepted) result).decision();

            if (decision.endsTheRun()) {
                record(turns, new Turn(turn, decision.action().name(), decision.reasoning(), null), onTurn);
                return report(decision.action() == RunnerDecision.Action.DONE ? Outcome.DONE : Outcome.STUCK,
                        decision.reasoning(), turns, recorded);
            }

            if (settings.isStopOnLowConfidence() && decision.confidence() == RunnerDecision.Confidence.LOW) {
                record(turns, new Turn(turn, decision.action().name(), decision.reasoning(),
                        "low confidence"), onTurn);
                return report(Outcome.STUCK,
                        "Stopped at a step the model was not sure about: " + decision.reasoning(),
                        turns, recorded);
            }

            String fingerprint = decision.action() + ":" + decision.nodeId();
            if (repeats.merge(fingerprint, 1, Integer::sum) >= MAX_REPEATS) {
                return report(Outcome.LOOPING,
                        "The same action on the same element " + MAX_REPEATS + " times: " + fingerprint,
                        turns, recorded);
            }

            lastActionTouchedTheDevice = decision.touchesTheDevice();
            Performed performed = perform(decision, digest);
            // "Did it, but you should know something" and "could not do it" are different
            // things: the first leaves a step in the flow and the second does not, and
            // conflating them makes the run report lie about how much it actually recorded.
            if (performed.recorded()) recorded++;
            if (performed.feedback() != null) {
                conversation.add(BifrostClient.Message.user(performed.feedback()));
            }
            record(turns, new Turn(turn, decision.action().name(), decision.reasoning(),
                    performed.feedback()), onTurn);
        }

        return report(Outcome.BUDGET_EXHAUSTED,
                "Ran out of steps after " + settings.getStepBudget()
                        + " without finishing the test case.", turns, recorded);
    }

    /**
     * @param recorded whether a step was appended to the flow
     * @param feedback a sentence for the model, or null when there is nothing to say
     */
    private record Performed(boolean recorded, String feedback) {
        static Performed ok() {
            return new Performed(true, null);
        }

        static Performed okWithWarning(String feedback) {
            return new Performed(true, feedback);
        }

        static Performed refused(String feedback) {
            return new Performed(false, feedback);
        }
    }

    private Performed perform(RunnerDecision decision, ScreenDigest digest) {
        switch (decision.action()) {
            case TAP -> {
                Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
                if (element.isEmpty() || element.get().centre() == null) {
                    return Performed.refused("Element #" + decision.nodeId() + " has no position on screen.");
                }
                int[] centre = element.get().centre();
                // The model chose an element; the coordinates come from that element's own
                // bounds. A model that invents pixels taps the wrong thing.
                StepRecordingService.Recorded step = recorder.recordTap(centre[0], centre[1], decision.label());
                return warnIfUnfindable(step.step())
                        .map(Performed::okWithWarning)
                        .orElseGet(Performed::ok);
            }
            case INPUT -> {
                Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
                if (element.isEmpty() || element.get().centre() == null) {
                    return Performed.refused("Element #" + decision.nodeId() + " has no position on screen.");
                }
                int[] centre = element.get().centre();
                StepRecordingService.Recorded step =
                        recorder.recordInput(centre[0], centre[1], decision.label(), decision.value());
                return warnIfUnfindable(step.step())
                        .map(Performed::okWithWarning)
                        .orElseGet(Performed::ok);
            }
            case SCROLL -> {
                recorder.recordScroll(decision.direction() == RunnerDecision.Direction.DOWN);
                return Performed.ok();
            }
            case BACK -> {
                recorder.recordBack();
                return Performed.ok();
            }
            case ASSERT -> {
                return recordCheck(decision, digest);
            }
            default -> {
                return Performed.refused(decision.action() + " is not something this runner can do yet.");
            }
        }
    }

    /**
     * Records the check the model asked for, against the element the model named.
     *
     * The element matters: a UI test almost always verifies something other than the thing it
     * just pressed — tap a tab, check a title appeared. An earlier version ignored the node id
     * and hung every check on the previous step, which generated an assertion against the
     * previous step's element and so asserted the wrong thing. The recorder decides whether
     * this becomes a step of its own or folds into the previous one.
     */
    private Performed recordCheck(RunnerDecision decision, ScreenDigest digest) {
        Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
        if (element.isEmpty() || element.get().centre() == null) {
            return Performed.refused("Element #" + decision.nodeId() + " has no position on screen, "
                    + "so there is nothing to check. Name an element from the list.");
        }

        StepAssertion assertion = new StepAssertion();
        assertion.setKind(StepAssertion.Kind.valueOf(decision.assertKind().name()));
        assertion.setExpected(decision.expected());
        // Deliberately no message: codegen writes one from the element and the kind
        // ("rewards title was not visible"), which is what a failure report should say. The
        // model's reasoning is first-person narration about its own turn — "Step 1 is done;
        // for step 2 I assert..." — which reads as nonsense in CI. It is kept in the run log,
        // where it explains the decision to whoever is watching.

        int[] centre = element.get().centre();
        StepRecordingService.Recorded recorded =
                recorder.recordCheck(centre[0], centre[1], labelFor(decision, element.get()), assertion);

        // Whether this became a step of its own is the recorder's call, so ask rather than
        // assume: the run report must not claim a step that was folded into the previous one.
        boolean isOwnStep = recorded.step().getActionType() == RecordedStep.ActionType.CHECK;
        return warnIfUnfindable(recorded.step())
                .map(warning -> new Performed(isOwnStep, warning))
                .orElseGet(() -> new Performed(isOwnStep, null));
    }

    /**
     * A name for the checked element, since the schema does not ask the model for one.
     *
     * Falls back to what is on the element, because the name becomes a Java field on the
     * generated Locators class and "element47" helps nobody reading the test later.
     */
    private String labelFor(RunnerDecision decision, ScreenElement element) {
        if (decision.label() != null && !decision.label().isBlank()) return decision.label();
        for (String candidate : new String[]{element.text(), element.contentDesc(), element.resourceId()}) {
            if (candidate != null && !candidate.isBlank()) return candidate + " check";
        }
        return "element " + decision.nodeId() + " check";
    }

    /**
     * A step whose element cannot be found again is recorded, but the model is told.
     *
     * Not an abort: on a Compose screen plenty of elements are only reachable by an index, and
     * a human recording would hit the same thing and carry on. But a run that quietly
     * accumulates unfindable elements generates a test that passes without doing anything,
     * and the model is the one that can choose a different element while the screen is still up.
     */
    private Optional<String> warnIfUnfindable(RecordedStep step) {
        if (step.getCandidateLocators() == null || step.getCandidateLocators().isEmpty()) {
            return Optional.of("That element exposes nothing to find it by again. If anything else "
                    + "on screen does the same job, prefer it.");
        }
        var best = step.getCandidateLocators().get(0);
        if (best.isAmbiguous()) {
            return Optional.of("The best locator for that element matches " + best.getMatchCount()
                    + " elements, so a generated test could click the wrong one. Prefer an element "
                    + "with its own id if there is one.");
        }
        return Optional.empty();
    }

    private String systemPrompt() {
        return """
                You are driving a real Android phone to carry out a written test case, one action
                at a time. You see the screen as a screenshot and as a list of its elements.

                What you are producing is a recording that will become an automated test, so
                prefer elements with stable ids, and stop rather than guess.

                """ + DecisionParser.SCHEMA_INSTRUCTIONS;
    }

    private String turnPrompt(RunnerTestCase testCase, List<Turn> turns, ScreenDigest digest, boolean stalled) {
        StringBuilder prompt = new StringBuilder();
        prompt.append(testCase.asPromptText()).append("\n");

        if (turns.isEmpty()) {
            prompt.append("Nothing has been done yet. This is the first action.\n\n");
        } else {
            prompt.append("Done so far:\n");
            for (Turn turn : turns) {
                prompt.append("- ").append(turn.action());
                if (turn.reasoning() != null && !turn.reasoning().isBlank()) {
                    prompt.append(" (").append(turn.reasoning()).append(")");
                }
                if (turn.note() != null) prompt.append(" [").append(turn.note()).append("]");
                prompt.append("\n");
            }
            prompt.append("\n");
        }

        if (stalled) {
            prompt.append("Note: the last action left the screen unchanged. Whatever you pressed did "
                    + "nothing — try something else rather than pressing it again.\n\n");
        }

        prompt.append(digest.asPromptText());
        return prompt.toString();
    }

    private Optional<ScreenElement> elementOf(ScreenDigest digest, Integer nodeId) {
        if (nodeId == null) return Optional.empty();
        return digest.elements().stream().filter(e -> e.id() == nodeId).findFirst();
    }

    /**
     * Keeps the turn and tells whoever is watching.
     *
     * Published as it happens rather than with the final report, because a run takes minutes
     * and the whole value of watching one is being able to press stop at turn 3 instead of
     * reading a wrong flow at turn 30.
     */
    private void record(List<Turn> turns, Turn turn, java.util.function.Consumer<Turn> onTurn) {
        turns.add(turn);
        try {
            onTurn.accept(turn);
        } catch (Exception e) {
            // A watcher that throws must not take the run down with it.
            log.debug("Turn listener threw: {}", e.getMessage());
        }
    }

    private RunReport report(Outcome outcome, String reason, List<Turn> turns, int recorded) {
        log.info("Autonomous run ended: {} — {} ({} step(s) recorded)", outcome, reason, recorded);
        return new RunReport(outcome, reason, List.copyOf(turns), recorded);
    }

    /** Cheap identity for a screen: if this is unchanged, the device did not move. */
    private String hashOf(String pageSource) {
        return pageSource == null ? "" : Integer.toHexString(pageSource.hashCode()) + ":" + pageSource.length();
    }

    private String foregroundWarningSafely() {
        try {
            return appium.foregroundPackageWarning();
        } catch (Exception e) {
            return null;
        }
    }

    private String screenshotSafely() {
        try {
            return appium.captureScreenshotBase64();
        } catch (Exception e) {
            log.debug("Screenshot failed this turn: {}", e.getMessage());
            return null;
        }
    }
}
