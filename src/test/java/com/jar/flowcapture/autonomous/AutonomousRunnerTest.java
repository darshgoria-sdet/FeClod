package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.StepRecordingService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.inspect.PageSourceTreeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The loop, and specifically the ways it stops.
 *
 * A model is scripted rather than called: the point of these tests is that a particular
 * sequence of replies provokes a particular ending, and a real model would answer differently
 * every time, slowly, for money.
 */
class AutonomousRunnerTest {

    /** A screen whose page source changes whenever the device is touched. */
    private static class FakeDevice extends AppiumSessionService {
        int version = 0;
        /** When true, actions stop changing the screen — a dead button. */
        boolean frozen;
        String warning;
        final List<String> taps = new ArrayList<>();

        FakeDevice() {
            super(new FlowCaptureProperties());
        }

        @Override
        public synchronized String capturePageSource() {
            return """
                    <hierarchy>
                      <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id="com.jar.app:id/screen%d"
                          content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                        <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/next"
                            content-desc="" text="Next" bounds="[40,100][1040,220]" clickable="true" enabled="true"/>
                        <android.widget.EditText class="android.widget.EditText" resource-id="com.jar.app:id/amount"
                            content-desc="" text="" bounds="[40,300][1040,400]" clickable="true" enabled="true"/>
                      </android.widget.FrameLayout>
                    </hierarchy>
                    """.formatted(version);
        }

        @Override
        public synchronized String captureScreenshotBase64() {
            return "screenshot-base64";
        }

        @Override
        public synchronized String foregroundPackageWarning() {
            return warning;
        }

        void touched() {
            if (!frozen) version++;
        }
    }

    /** Records steps into a list instead of into a persisted flow. */
    private static class FakeRecorder extends StepRecordingService {
        final FakeDevice device;
        final List<RecordedStep> steps = new ArrayList<>();
        final List<String> checkedAt = new ArrayList<>();
        boolean ambiguous;

        FakeRecorder(FakeDevice device) {
            super(device, null, null);
            this.device = device;
        }

        @Override
        public Recorded recordTap(int x, int y, String actionLabel) {
            device.taps.add(actionLabel + "@" + x + "," + y);
            device.touched();
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.TAP);
            step.setActionLabel(actionLabel);
            CandidateLocator locator =
                    new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/next", "Button");
            locator.setMatchCount(ambiguous ? 14 : 1);
            step.setCandidateLocators(List.of(locator));
            steps.add(step);
            return new Recorded(step, step.getCandidateLocators());
        }

        @Override
        public Recorded recordInput(int x, int y, String actionLabel, String value) {
            device.taps.add("type \"" + value + "\" into " + actionLabel + "@" + x + "," + y);
            device.touched();
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.INPUT);
            step.setActionLabel(actionLabel);
            step.setInputValue(value);
            step.setCandidateLocators(List.of(
                    new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/amount", "EditText")));
            steps.add(step);
            return new Recorded(step, step.getCandidateLocators());
        }

        @Override
        public Recorded recordBack() {
            device.taps.add("back");
            device.touched();
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
            step.setActionLabel("navigate back");
            step.setUtilityMethodKind("NAVIGATE_BACK");
            steps.add(step);
            return new Recorded(step, List.of());
        }

        @Override
        public Recorded recordCheck(int x, int y, String actionLabel, StepAssertion assertion) {
            // Mirrors the real rule: same element as the last step folds into it, a different
            // element becomes a CHECK step of its own.
            RecordedStep previous = steps.isEmpty() ? null : steps.get(steps.size() - 1);
            if (previous != null && sameSpot(previous, x, y)) {
                previous.setAssertion(assertion);
                return new Recorded(previous, List.of());
            }
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.CHECK);
            step.setActionLabel(actionLabel);
            step.setAssertion(assertion);
            step.setCandidateLocators(List.of(new CandidateLocator(
                    CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/title", "TextView")));
            checkedAt.add(x + "," + y);
            steps.add(step);
            return new Recorded(step, step.getCandidateLocators());
        }

        /** The fake records where it was told to act, which is enough to tell elements apart. */
        private boolean sameSpot(RecordedStep previous, int x, int y) {
            return device.taps.stream().reduce((a, b) -> b)
                    .map(last -> last.endsWith("@" + x + "," + y)).orElse(false);
        }

        @Override
        public java.util.Optional<RecordedStep> lastStep() {
            return steps.isEmpty() ? java.util.Optional.empty()
                    : java.util.Optional.of(steps.get(steps.size() - 1));
        }

        @Override
        public void attachAssertion(RecordedStep step, StepAssertion assertion) {
            step.setAssertion(assertion);
        }

        @Override
        public Recorded recordScroll(boolean down) {
            device.touched();
            RecordedStep step = new RecordedStep();
            step.setActionType(down ? RecordedStep.ActionType.SCROLL_DOWN : RecordedStep.ActionType.SCROLL_UP);
            steps.add(step);
            return new Recorded(step, List.of());
        }
    }

    /** Replies in the order given; the last one repeats once the script runs out. */
    private static class ScriptedModel implements ModelVoice {
        final Deque<String> replies = new ArrayDeque<>();
        String last = "{\"action\":\"STUCK\",\"reasoning\":\"script exhausted\"}";
        boolean available = true;
        RuntimeException throwThis;
        final List<List<BifrostClient.Message>> seen = new ArrayList<>();

        ScriptedModel say(String... lines) {
            for (String line : lines) replies.add(line);
            return this;
        }

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            if (throwThis != null) throw throwThis;
            seen.add(List.copyOf(conversation));
            return replies.isEmpty() ? last : replies.poll();
        }

        @Override
        public boolean isAvailable() {
            return available;
        }
    }

    private FakeDevice device;
    private FakeRecorder recorder;
    private ScriptedModel model;
    private AutonomousRunner.Settings settings;

    @BeforeEach
    void setUp() {
        device = new FakeDevice();
        recorder = new FakeRecorder(device);
        model = new ScriptedModel();
        settings = new AutonomousRunner.Settings();
    }

    private AutonomousRunner runner() {
        return new AutonomousRunner(device, new PageSourceTreeService(), new ScreenDigestService(),
                new DecisionParser(), model, recorder);
    }

    private final RunnerTestCase testCase =
            new RunnerTestCase("Next Flow", List.of("Tap Next", "Confirm the next screen appears"));

    private String tapNext() {
        // #0 hierarchy, #1 the FrameLayout, #2 the Button, #3 the EditText.
        return "{\"action\":\"TAP\",\"nodeId\":2,\"label\":\"next cta\",\"reasoning\":\"step 1\",\"confidence\":\"HIGH\"}";
    }

    @Test
    void aRunThatReachesDoneReportsSuccessAndTheStepsItRecorded() {
        model.say(tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"both steps carried out\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess());
        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals(1, report.stepsRecorded());
        assertEquals(1, recorder.steps.size());
        assertEquals("next cta", recorder.steps.get(0).getActionLabel());
    }

    @Test
    void theTapLandsOnTheCentreOfTheElementTheModelNamed() {
        model.say(tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"done\"}");
        runner().run(testCase, settings);

        // Bounds [40,100][1040,220] — the runner reads them, the model never sees a coordinate.
        assertEquals(List.of("next cta@540,160"), device.taps);
    }

    @Test
    void anActionThatChangesNothingTwiceStopsTheRun() {
        device.frozen = true;
        model.say(tapNext(), tapNext(), tapNext(), tapNext());

        var report = runner().run(testCase, settings);

        // The most common autonomous failure, and the cheapest to detect: the page source is
        // byte-identical, so whatever was pressed did nothing.
        assertEquals(AutonomousRunner.Outcome.NO_PROGRESS, report.outcome());
        assertTrue(report.reason().contains("exactly as it was"), report.reason());
    }

    @Test
    void theSameActionOnTheSameElementThreeTimesIsTreatedAsALoop() {
        // The screen keeps changing, so no-progress never fires — this is the other shape of
        // being stuck, where something happens but it is always the same something.
        model.say(tapNext(), tapNext(), tapNext(), tapNext());

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.LOOPING, report.outcome());
        assertTrue(report.reason().contains("TAP:2"), report.reason());
    }

    @Test
    void leavingTheAppUnderTestStopsTheRunBeforeAnythingElse() {
        device.warning = "The app in front is com.android.settings, not com.jar.app";
        model.say(tapNext());

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.LEFT_THE_APP, report.outcome());
        assertEquals(0, report.stepsRecorded(), "nothing should be recorded once it has wandered off");
    }

    @Test
    void theStepBudgetIsAHardStop() {
        settings.setStepBudget(3);
        // Alternating nodes so the loop detector does not fire first.
        model.say(tapNext(), "{\"action\":\"SCROLL\",\"direction\":\"DOWN\",\"reasoning\":\"look lower\"}",
                tapNext(), tapNext(), tapNext());

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.BUDGET_EXHAUSTED, report.outcome());
        assertEquals(3, report.turns().size());
    }

    @Test
    void oneUnusableReplyIsAnsweredRatherThanFatal() {
        model.say("I think you should tap Next.", tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        // The rejection is a turn of its own, and the feedback went back as a user message.
        assertTrue(report.turns().stream().anyMatch(t -> "rejected".equals(t.action())));
        assertTrue(model.seen.get(1).stream()
                .anyMatch(m -> m.role() == BifrostClient.Role.USER && m.text().contains("one JSON object")));
    }

    @Test
    void threeUnusableRepliesInARowEndTheRun() {
        model.say("no.", "still no.", "nope.");

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.MODEL_UNAVAILABLE, report.outcome());
        assertEquals(0, report.stepsRecorded());
    }

    @Test
    void anAmbiguousLocatorIsRecordedButTheModelIsToldWhileTheScreenIsStillUp() {
        recorder.ambiguous = true;
        model.say(tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess());
        // Not an abort — a human recording would hit the same thing and carry on — but the
        // model is the only one who can pick a better element before the screen moves.
        assertTrue(model.seen.get(1).stream()
                .anyMatch(m -> m.text().contains("matches 14 elements")), "the warning should reach the model");
        // And the step really is in the flow, so the report must not pretend otherwise.
        assertEquals(1, report.stepsRecorded());
        assertEquals(1, recorder.steps.size());
    }

    @Test
    void aModelThatCannotBeReachedEndsTheRunWithoutPretendingItWorked() {
        model.throwThis = new IllegalStateException("gateway timeout");

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.MODEL_UNAVAILABLE, report.outcome());
        assertTrue(report.reason().contains("gateway timeout"), report.reason());
    }

    @Test
    void noModelConfiguredSaysSoInsteadOfTouchingTheDevice() {
        model.available = false;

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.MODEL_UNAVAILABLE, report.outcome());
        assertTrue(device.taps.isEmpty());
    }

    @Test
    void stuckIsRecordedAsTheModelsOwnReasonRatherThanAsAnError() {
        model.say("{\"action\":\"STUCK\",\"reasoning\":\"the rewards sheet never opens\"}");

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
        assertEquals("the rewards sheet never opens", report.reason());
        assertFalse(report.isSuccess());
    }

    @Test
    void lowConfidenceCanBeMadeToStopTheRunButDoesNotByDefault() {
        String unsure = "{\"action\":\"TAP\",\"nodeId\":2,\"label\":\"next cta\","
                + "\"reasoning\":\"might be right\",\"confidence\":\"LOW\"}";

        model.say(unsure, "{\"action\":\"DONE\",\"reasoning\":\"done\"}");
        assertTrue(runner().run(testCase, settings).isSuccess(), "a first run should be watched, not blocked");

        setUp();
        settings.setStopOnLowConfidence(true);
        model.say(unsure);
        var report = runner().run(testCase, settings);
        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
    }

    @Test
    void theModelIsToldWhatItHasAlreadyDone() {
        model.say(tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"done\"}");
        runner().run(testCase, settings);

        String secondTurn = model.seen.get(1).get(model.seen.get(1).size() - 1).text();
        assertTrue(secondTurn.contains("Done so far"), secondTurn);
        assertTrue(secondTurn.contains("step 1"), secondTurn);
        // And the test case, every turn, so it never loses the plot.
        assertTrue(secondTurn.contains("Tap Next"), secondTurn);
    }

    @Test
    void anInputTypesIntoTheFieldTheModelNamed() {
        model.say("{\"action\":\"INPUT\",\"nodeId\":3,\"label\":\"amount field\",\"value\":\"500\","
                        + "\"reasoning\":\"step 1 says enter 500\"}",
                "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        assertEquals(1, report.stepsRecorded());
        // Bounds [40,300][1040,400] — the centre, read from the element, not from the model.
        assertEquals(List.of("type \"500\" into amount field@540,350"), device.taps);
        assertEquals("500", recorder.steps.get(0).getInputValue());
    }

    @Test
    void backIsRecordedAsTheReposOwnHelperRatherThanARawDriverCall() {
        model.say("{\"action\":\"BACK\",\"reasoning\":\"leave the sheet\"}",
                "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        // Generated code then reads ActionUtils.navigateBack(), which is what the repo already
        // does by hand everywhere else.
        assertEquals(RecordedStep.ActionType.UTILITY_CALL, recorder.steps.get(0).getActionType());
        assertEquals("NAVIGATE_BACK", recorder.steps.get(0).getUtilityMethodKind());
    }

    @Test
    void aCheckOnTheElementJustActedOnFoldsIntoThatStep() {
        model.say(tapNext(),
                "{\"action\":\"ASSERT\",\"nodeId\":2,\"assertKind\":\"TEXT_CONTAINS\","
                        + "\"expected\":\"Next\",\"reasoning\":\"the cta should still read Next\"}",
                "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        // "Tap it, then verify it" — a step of its own here would read as noise.
        assertEquals(1, recorder.steps.size());
        var assertion = recorder.steps.get(0).getAssertion();
        assertNotNull(assertion);
        assertEquals(StepAssertion.Kind.TEXT_CONTAINS, assertion.getKind());
        assertEquals("Next", assertion.getExpected());
        // No message: codegen writes one from the element and the kind. The model's reasoning
        // is narration about its turn and reads as nonsense in a CI failure report.
        assertNull(assertion.getMessage());
        assertEquals(1, report.stepsRecorded(), "the check folded in, so it adds no step");
    }

    @Test
    void aCheckOnADifferentElementBecomesItsOwnStepAgainstThatElement() {
        // The case that matters, and the one that was wrong: you tap a tab and verify a title
        // appeared. Hanging that check on the tap generates an assertion against the tab.
        model.say(tapNext(),
                "{\"action\":\"ASSERT\",\"nodeId\":3,\"label\":\"screen title\","
                        + "\"assertKind\":\"VISIBLE\",\"reasoning\":\"the next screen is up\"}",
                "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        assertEquals(2, recorder.steps.size(), "the check needs its own element, so its own step");
        RecordedStep check = recorder.steps.get(1);
        assertEquals(RecordedStep.ActionType.CHECK, check.getActionType());
        assertEquals("screen title", check.getActionLabel());
        assertNull(recorder.steps.get(0).getAssertion(), "the tap must not carry the check");
        // Element #3 is the EditText at [40,300][1040,400]; the check went to its centre.
        assertEquals(List.of("540,350"), recorder.checkedAt);
        assertEquals(2, report.stepsRecorded());
    }

    @Test
    void aCheckBeforeAnythingHasHappenedIsRecordedRatherThanRefused() {
        // There is nothing to fold into, so it simply becomes the first step. A test that
        // opens by verifying the screen it landed on is perfectly ordinary.
        model.say("{\"action\":\"ASSERT\",\"nodeId\":2,\"label\":\"next cta\","
                        + "\"assertKind\":\"VISIBLE\",\"reasoning\":\"we start here\"}",
                tapNext(), "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        assertEquals(RecordedStep.ActionType.CHECK, recorder.steps.get(0).getActionType());
        assertEquals(2, report.stepsRecorded());
    }

    @Test
    void anAssertionDoesNotLookLikeAStalledDeviceToTheNoProgressCheck() {
        // Two assertions running leave the screen byte-identical, which is the whole point of
        // an assertion and must not be read as the device having gone inert.
        model.say(tapNext(),
                "{\"action\":\"ASSERT\",\"nodeId\":2,\"label\":\"cta\",\"assertKind\":\"VISIBLE\",\"reasoning\":\"a\"}",
                "{\"action\":\"ASSERT\",\"nodeId\":2,\"label\":\"cta\",\"assertKind\":\"ENABLED\",\"reasoning\":\"b\"}",
                "{\"action\":\"DONE\",\"reasoning\":\"done\"}");

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
    }
}