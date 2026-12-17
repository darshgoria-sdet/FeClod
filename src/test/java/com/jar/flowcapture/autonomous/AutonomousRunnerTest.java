package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.StepRecordingService;
import com.jar.flowcapture.capture.UtilityArgs;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.ReusableMethod;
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
        /** Reads it takes for a touch to show on screen — a network call, an animation. */
        int lag;
        private int pendingReads;
        /** Reads that come back blank first — a screen still loading in. */
        int blankReads;
        /** When true, scrolling moves nothing: the list has run out. */
        boolean listEnd;

        /** True while the driver is in the WebView context. */
        boolean web;
        /** When true, the native screen carries a WebView. */
        boolean showsWebView;
        /** When true, reading the WebView fails, as it does when its page goes away. */
        boolean webBreaks;
        int webScrolls;
        /** What appears when the screen is scrolled down: a list that continues below the fold. */
        String belowTheFold;
        /** 0 at the top; each scroll down moves one screen, up to 1. */
        int scrolledTo;
        final List<String> searchScrolls = new ArrayList<>();

        @Override
        public synchronized void scrollDown() {
            searchScrolls.add("down");
            if (belowTheFold != null && scrolledTo < 1) scrolledTo++;
        }

        @Override
        public synchronized void scrollUp() {
            searchScrolls.add("up");
            if (scrolledTo > 0) scrolledTo--;
        }

        FakeDevice() {
            super(new FlowCaptureProperties());
        }

        @Override
        public boolean isInWebView() {
            return web;
        }

        @Override
        public synchronized void switchToNative() {
            web = false;
        }

        @Override
        public synchronized String webSnapshot() {
            if (webBreaks) throw new IllegalStateException("chromedriver went away");
            // y moves with every touch, so the page reads as changed after an action.
            return ("[{\"tag\":\"button\",\"id\":\"homescreen-one-time-buy-button\",\"text\":\"Buy once\","
                    + "\"clickable\":true,\"enabled\":true,\"x\":10,\"y\":%d,\"w\":200,\"h\":40},"
                    + "{\"tag\":\"input\",\"testAttr\":\"data-testid\",\"testValue\":\"amount\","
                    + "\"labelAttr\":\"placeholder\",\"label\":\"Amount\",\"editable\":true,\"enabled\":true,"
                    + "\"x\":10,\"y\":300,\"w\":300,\"h\":40}]").formatted(100 + version);
        }

        @Override
        public synchronized void scrollWebPage(boolean down) {
            webScrolls++;
            touched();
        }

        @Override
        public synchronized String capturePageSource() {
            if (blankReads > 0) {
                blankReads--;
                return """
                        <hierarchy>
                          <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id=""
                              content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true"/>
                        </hierarchy>
                        """;
            }
            if (pendingReads > 0 && --pendingReads == 0) version++;
            return """
                    <hierarchy>
                      <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id="com.jar.app:id/screen%d"
                          content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                        <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/next"
                            content-desc="" text="Next" bounds="[40,100][1040,220]" clickable="true" enabled="true"/>
                        <android.widget.EditText class="android.widget.EditText" resource-id="com.jar.app:id/amount"
                            content-desc="" text="" bounds="[40,300][1040,400]" clickable="true" enabled="true"/>
                        %s
                      </android.widget.FrameLayout>
                    </hierarchy>
                    """.formatted(version, (showsWebView
                    ? "<android.webkit.WebView class=\"android.webkit.WebView\" resource-id=\"\" content-desc=\"\" text=\"\" "
                      + "bounds=\"[0,500][1080,2400]\" clickable=\"false\" enabled=\"true\"/>"
                    : "") + (scrolledTo > 0 && belowTheFold != null
                    ? "<android.widget.TextView class=\"android.widget.TextView\" resource-id=\"\" content-desc=\"\" text=\""
                      + belowTheFold + "\" bounds=\"[40,1800][1040,1900]\" clickable=\"true\" enabled=\"true\"/>"
                    : ""));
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
            if (frozen) return;
            if (lag > 0) pendingReads = lag;
            else version++;
        }
    }

    /** Records steps into a list instead of into a persisted flow. */
    private static class FakeRecorder extends StepRecordingService {
        final FakeDevice device;
        final List<RecordedStep> steps = new ArrayList<>();
        final List<String> checkedAt = new ArrayList<>();
        boolean ambiguous;
        /** What a helper throws, standing in for the executor's "could not". */
        String utilityFailure;
        /** RETURN_TO_HOME calls that succeed before the rest throw "never got home". */
        int homeCallsThatWork = Integer.MAX_VALUE;
        /** When true, a helper leaves the screen as it was — its target was already there. */
        boolean utilityMovesNothing;
        final List<UtilityArgs> utilityArgs = new ArrayList<>();
        final List<String> resolvedAt = new ArrayList<>();

        FakeRecorder(FakeDevice device) {
            super(device, null, null, null, null);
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
        public List<CandidateLocator> candidatesAt(int x, int y) {
            resolvedAt.add(x + "," + y);
            return List.of(new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/next", "Button"));
        }

        final List<List<CandidateLocator>> webTaps = new ArrayList<>();

        private Recorded webStep(RecordedStep.ActionType type, String label, List<CandidateLocator> candidates) {
            if (candidates.isEmpty()) throw new IllegalArgumentException("nothing to find it by");
            device.touched();
            RecordedStep step = new RecordedStep();
            step.setActionType(type);
            step.setActionLabel(label);
            step.setCandidateLocators(candidates);
            steps.add(step);
            return new Recorded(step, candidates);
        }

        @Override
        public Recorded recordWebTap(List<CandidateLocator> candidates, String label) {
            webTaps.add(candidates);
            return webStep(RecordedStep.ActionType.TAP, label, candidates);
        }

        @Override
        public Recorded recordWebInput(List<CandidateLocator> candidates, String label, String value) {
            Recorded recorded = webStep(RecordedStep.ActionType.INPUT, label, candidates);
            recorded.step().setInputValue(value);
            return recorded;
        }

        @Override
        public Recorded recordWebCheck(List<CandidateLocator> candidates, String label, StepAssertion assertion) {
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.CHECK);
            step.setCandidateLocators(candidates);
            step.setAssertion(assertion);
            steps.add(step);
            return new Recorded(step, candidates);
        }

        @Override
        public Recorded recordUtility(ReusableMethod method, UtilityArgs args) {
            if (utilityFailure != null) throw new IllegalArgumentException(utilityFailure);
            if (method.getKind() == ReusableMethod.Kind.RETURN_TO_HOME && homeCallsThatWork-- <= 0) {
                throw new IllegalArgumentException("the profile icon never appeared");
            }
            // The real executor switches the driver's context; so does this.
            if (method.getKind() == ReusableMethod.Kind.SWITCH_TO_WEBVIEW) device.web = true;
            if (method.getKind() == ReusableMethod.Kind.SWITCH_TO_NATIVE) device.web = false;
            device.taps.add("utility " + method.getKind());
            if (!utilityMovesNothing) device.touched();
            utilityArgs.add(args);
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.UTILITY_CALL);
            step.setActionLabel(method.getHumanDescription());
            step.setUtilityMethodKind(method.getKind().name());
            step.setUtilityArgs(args);
            steps.add(step);
            return new Recorded(step, List.of());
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
            if (!device.listEnd) device.touched();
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
        String systemContext;

        ScriptedModel say(String... lines) {
            for (String line : lines) replies.add(line);
            return this;
        }

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            if (throwThis != null) throw throwThis;
            seen.add(List.copyOf(conversation));
            this.systemContext = systemContext;
            return replies.isEmpty() ? last : replies.poll();
        }

        /** Null means there is no cheaper model. */
        Deque<String> quickReplies;
        int quickAsked;
        RuntimeException quickThrows;

        @Override
        public boolean hasQuick() {
            return quickReplies != null;
        }

        @Override
        public String respondQuickly(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            quickAsked++;
            if (quickThrows != null) throw quickThrows;
            return quickReplies.poll();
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
        // Real runs give the device five seconds to respond. Here a frozen device would cost
        // that on every turn, so the wait is cut down; tests about waiting set their own.
        settings.setSettleTimeoutMs(30);
        settings.setSettlePollMs(1);
        // The tests below are about the turns between; home-to-home has its own tests.
        settings.setHomeToHome(false);
        settings.setSearchBeforeFail(false);
    }

    private static String scroll(String direction) {
        return "{\"action\":\"SCROLL\",\"direction\":\"" + direction + "\",\"reasoning\":\"look further\"}";
    }

    private static final String DONE = "{\"action\":\"DONE\",\"reasoning\":\"done\"}";

    private AutonomousRunner runner() {
        return new AutonomousRunner(device, new PageSourceTreeService(), new ScreenDigestService(),
                new DecisionParser(new MethodCatalogService()), model, recorder);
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

    // ---- scrolling ------------------------------------------------------------------------

    @Test
    void readingALongListIsNotALoop() {
        // The bug this guards: every scroll used to share the fingerprint "SCROLL:null" in a
        // count that ran for the whole run, so the third scroll anywhere ended it as LOOPING.
        model.say(scroll("DOWN"), scroll("DOWN"), scroll("DOWN"), scroll("DOWN"), scroll("DOWN"), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        assertEquals(5, report.stepsRecorded());
    }

    @Test
    void aRepeatedTapWithOtherActionsBetweenIsNotALoop() {
        // Same cause, other shape: three taps on #2 across a run, never twice running, were
        // counted together. A loop is the same thing again with nothing in between.
        model.say(tapNext(), scroll("DOWN"), tapNext(), scroll("UP"), tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
    }

    @Test
    void scrollingOneWayWithoutEndIsStillStopped() {
        // An endless feed keeps changing, so the end-of-list check never fires. The longer
        // scroll leash still has an end.
        for (int i = 0; i < AutonomousRunner.MAX_SCROLLS_IN_A_ROW; i++) model.say(scroll("DOWN"));

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.LOOPING, report.outcome());
        assertTrue(report.reason().contains("SCROLL:DOWN"), report.reason());
        assertEquals(AutonomousRunner.MAX_SCROLLS_IN_A_ROW - 1, report.stepsRecorded(),
                "the scroll that tripped the check must not have been performed");
    }

    @Test
    void theEndOfAListIsToldToTheModelRatherThanCalledAStall() {
        device.listEnd = true;
        model.say(scroll("DOWN"), tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        String afterScroll = model.seen.get(1).get(0).text();
        assertTrue(afterScroll.contains("at the bottom"), afterScroll);
        assertFalse(afterScroll.contains("Whatever you pressed did nothing"), afterScroll);
    }

    @Test
    void scrollingIntoTheSameEndAgainIsAStall() {
        // Told once that the list has run out, scrolling on into it is pressing something inert.
        device.listEnd = true;
        model.say(scroll("DOWN"), scroll("DOWN"), scroll("DOWN"));

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.NO_PROGRESS, report.outcome());
        assertTrue(report.reason().contains("scroll down"), report.reason());
    }

    // ---- waiting for the device ----------------------------------------------------------

    @Test
    void aSlowScreenIsWaitedForRatherThanCalledStuck() {
        // Each action takes three reads to show. Judged the instant after, both look like
        // nothing happened — two of those and a working run used to end as NO_PROGRESS.
        settings.setSettleTimeoutMs(2_000);
        device.lag = 3;
        model.say(tapNext(),
                "{\"action\":\"INPUT\",\"nodeId\":3,\"label\":\"amount field\",\"value\":\"500\","
                        + "\"reasoning\":\"step 2\"}",
                DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        assertTrue(model.seen.stream().noneMatch(call -> call.get(0).text().contains("did not change")),
                "a slow screen must not be reported to the model as unchanged");
    }

    @Test
    void aScreenThatNeverRespondsSaysHowLongItWasGiven() {
        device.frozen = true;
        settings.setSettleTimeoutMs(40);
        model.say(tapNext(), tapNext());

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.NO_PROGRESS, report.outcome());
        // A reviewer reading the stop reason should not have to guess whether it waited.
        assertTrue(report.reason().contains("for 40ms after each of the last 2 actions"), report.reason());
        assertTrue(report.reason().contains("tap \"next cta\""), report.reason());
    }

    @Test
    void aBlankLoadingScreenIsWaitedOutBeforeTheModelIsAsked() {
        device.blankReads = 2;
        model.say(tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        // No vision call was spent discovering that the screen was blank.
        assertEquals(2, model.seen.size());
        String first = model.seen.get(0).get(0).text();
        assertFalse(first.contains("probably still loading"), first);
        assertTrue(first.contains("text=\"Next\""), first);
    }

    // ---- what each call costs ------------------------------------------------------------

    @Test
    void eachCallCarriesOnlyTheScreenInFrontOfTheModel() {
        // Resending the conversation meant one screenshot per past turn on every turn: a cost
        // that grows with the square of the run. Each call is now one message, one image.
        model.say(tapNext(), scroll("DOWN"), DONE);

        runner().run(testCase, settings);

        assertEquals(3, model.seen.size());
        for (var call : model.seen) {
            assertEquals(1, call.size(), "one message per call, not the whole conversation");
            assertEquals(BifrostClient.Role.USER, call.get(0).role());
            assertTrue(call.get(0).hasImage(), "the current screen still goes with it");
        }
        // Nothing the model needs was lost: the history is in the prompt, in words.
        String third = model.seen.get(2).get(0).text();
        assertTrue(third.contains("Done so far"), third);
        assertTrue(third.contains("step 1"), third);
        assertTrue(third.contains("look further"), third);
    }

    private static String utility(String method, String args) {
        return "{\"action\":\"UTILITY\",\"method\":\"" + method + "\",\"args\":" + args
                + ",\"reasoning\":\"use the repo helper\"}";
    }

    @Test
    void aHelperIsCalledWithTheWordsOfAnElementNotOnScreenYet() {
        model.say(utility("SCROLL_DOWN_UNTIL_VISIBLE", "{\"element\":\"Gold SIP\"}"), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals(1, recorder.steps.size());
        RecordedStep step = recorder.steps.get(0);
        assertEquals(RecordedStep.ActionType.UTILITY_CALL, step.getActionType());
        assertEquals("SCROLL_DOWN_UNTIL_VISIBLE", step.getUtilityMethodKind());
        UtilityArgs.ElementTarget target = step.getUtilityArgs().elementsFor("element").get(0);
        assertEquals("goldSIP", target.getFieldName(), "named from the words, by NameUtils' own rules");
        // The same candidates the dashboard's "describe it" box builds, best first.
        assertEquals("//*[@text=\"Gold SIP\"]", target.getCandidateLocators().get(0).getValue());
        assertTrue(target.getCandidateLocators().size() > 1, "every way the words might match is tried");
    }

    @Test
    void anOnScreenArgumentIsResolvedFromWhereThatElementIs() {
        // #2 is the Next button at [40,100][1040,220].
        model.say(utility("HOLD_AND_DRAG", "{\"element\":2}"), DONE);

        runner().run(testCase, settings);

        assertEquals(List.of("540,160"), recorder.resolvedAt, "resolved at the element's centre, as a tap is");
        UtilityArgs.ElementTarget target = recorder.utilityArgs.get(0).elementsFor("element").get(0);
        assertEquals("next", target.getFieldName(), "named from what is on the element");
        assertEquals("com.jar.app:id/next", target.getCandidateLocators().get(0).getValue());
    }

    @Test
    void aHelperThatFindsItsTargetWithoutMovingTheScreenHasNotStalled() {
        // Scrolling to something already on screen moves nothing, and that is success. Three
        // of these in a row would otherwise read as a frozen device.
        recorder.utilityMovesNothing = true;
        model.say(utility("SCROLL_DOWN_UNTIL_VISIBLE", "{\"element\":\"Gold SIP\"}"),
                utility("SCROLL_DOWN_UNTIL_VISIBLE", "{\"element\":\"Daily Savings\"}"),
                utility("WAIT_FOR_VISIBILITY", "{\"element\":2}"),
                DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        assertEquals(3, recorder.steps.size());
        for (var call : model.seen.subList(1, model.seen.size())) {
            assertFalse(call.get(0).text().contains("did not change"), call.get(0).text());
        }
    }

    @Test
    void aHelperThatCannotDoItIsToldToTheModelAndRecordsNothing() {
        recorder.utilityFailure = "Not found after 6 downward scrolls";
        model.say(utility("SCROLL_DOWN_UNTIL_VISIBLE", "{\"element\":\"Gold SIP\"}"), DONE);

        runner().run(testCase, settings);

        assertTrue(recorder.steps.isEmpty(), "a helper that failed leaves no step behind");
        String second = model.seen.get(1).get(0).text();
        assertTrue(second.contains("SCROLL_DOWN_UNTIL_VISIBLE did not work: Not found after 6 downward scrolls"), second);
    }

    @Test
    void theModelIsToldWhichHelpersItMayCallAndHowToNameTheirArguments() {
        model.say(DONE);

        runner().run(testCase, settings);

        String system = model.systemContext;
        assertTrue(system.contains("- SCROLL_DOWN_UNTIL_VISIBLE(element: \"visible text\")"), system);
        assertTrue(system.contains("- HOLD_AND_DRAG(element: #id)"), system);
        assertTrue(system.contains("- RETURN_TO_HOME()"), system);
        assertTrue(system.contains("- SWITCH_TO_WEBVIEW()"), system);
        // Nothing this tool cannot do on its own, and nothing that would end the run.
        assertFalse(system.contains("COMPLETE_PHONEPE_PAYMENT"), system);
        assertTrue(system.contains("- CLOSE_APP() — Closes the app and opens it again"), system);
        assertFalse(system.contains("OPEN_APP"), system);
    }

    @Test
    void theSameHelperOnTheSameTargetThreeTimesIsALoop() {
        model.say(utility("HOLD_AND_DRAG", "{\"element\":2}"),
                utility("HOLD_AND_DRAG", "{\"element\":2}"),
                utility("HOLD_AND_DRAG", "{\"element\":2}"),
                DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.LOOPING, report.outcome());
        assertTrue(report.reason().contains("UTILITY:HOLD_AND_DRAG"), report.reason());
    }

    // --- expected results ---------------------------------------------------------------

    /** Step 1 taps Next; step 2 expects the Next button to read "Next". */
    private final RunnerTestCase withExpectation = new RunnerTestCase("Next Flow", List.of(),
            List.of("Tap Next", "Look at the button"), List.of("", "The button reads Next"));

    private static String check(String kind, String expected, Integer step) {
        return "{\"action\":\"ASSERT\",\"nodeId\":2,\"label\":\"next cta\",\"assertKind\":\"" + kind + "\""
                + (expected == null ? "" : ",\"expected\":\"" + expected + "\"")
                + (step == null ? "" : ",\"testCaseStep\":" + step)
                + ",\"reasoning\":\"check it\"}";
    }

    @Test
    void doneIsRefusedUntilEveryExpectedResultIsChecked() {
        model.say(tapNext(), DONE, check("TEXT_EQUALS", "Next", 2), DONE);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertTrue(report.reason().contains("the expected result was checked on screen"), report.reason());
        String afterRefusal = model.seen.get(2).get(0).text();
        assertTrue(afterRefusal.contains("Not done: step 2 expects \"The button reads Next\""), afterRefusal);
        assertEquals(3, model.seen.size(), "all done and checked: there is nothing left to ask");
        assertEquals(3, report.modelCalls());
    }

    /**
     * Case C1 on the phone: expected 'The "Instant Save" header is visible', the app shows
     * "INSTANT SAVING", and the run passed. A check on an element that does not show the
     * quoted copy no longer counts; the model is told what the element really says.
     */
    @Test
    void aCheckOnAnElementThatDoesNotShowTheQuotedCopyIsRefused() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"Continue\" button is visible"));
        String fail = "{\"action\":\"FAIL\",\"testCaseStep\":2,\"reasoning\":\"there is no Continue button\"}";
        model.say(tapNext(), check("VISIBLE", null, 2), DONE, fail);

        var report = runner().run(quoted, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome(), report.reason());
        String feedback = model.seen.get(2).get(0).text();
        assertTrue(feedback.contains("Step 2 expects \"Continue\" on screen, and #2 reads \"Next\""), feedback);
        String afterDone = model.seen.get(3).get(0).text();
        assertTrue(afterDone.contains("Not done: step 2"), "the refused check did not count: " + afterDone);
    }

    /** C1 again: the header is there and says nearly the same thing, so the case carries on and passes softly. */
    @Test
    void aCopyDifferenceIsASoftFailureNotAFail() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"Next Step\" button is visible"));
        model.say(tapNext(), check("VISIBLE", null, 2), DONE);

        var report = runner().run(quoted, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        assertEquals(List.of("step 2: expected \"Next Step\", the screen shows \"Next\""), report.softFailures());
        assertTrue(report.reason().contains("Copy differs from the test case"), report.reason());
        assertTrue(report.turns().get(1).note().contains("soft failure"), report.turns().toString());
    }

    /** The model checks the text itself: "Next Step" expected, "Next" on screen. */
    @Test
    void aTextCheckThatDiffersOnlyInCopyIsRecordedAgainstTheScreenAndPasses() {
        RunnerTestCase plain = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The button reads Next Step"));
        model.say(tapNext(), check("TEXT_EQUALS", "Next Step", 2), DONE);

        var report = runner().run(plain, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        assertEquals(List.of("step 2: expected \"Next Step\", the screen shows \"Next\""), report.softFailures());
        RecordedStep checked = recorder.steps.stream().filter(st -> st.getAssertion() != null).reduce((a, b) -> b).orElseThrow();
        assertEquals("Next", checked.getAssertion().getExpected(), "the generated test checks what is there");
    }

    @Test
    void aDifferentNumberIsStillAFailureNotACopyIssue() {
        RunnerTestCase plain = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The button reads Next 2"));
        model.say(tapNext(), check("TEXT_EQUALS", "Next 2", 2), DONE, DONE, DONE);

        var report = runner().run(plain, settings);

        assertNotEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals(List.of(), report.softFailures());
    }

    /**
     * C19 on the phone: the expected result quotes the copy and the model checks the text.
     * The check was refused, twice, and the case FAILED on wording alone.
     */
    @Test
    void aTextCheckOnQuotedCopyThatDiffersIsASoftFailureAndPasses() {
        for (String kind : List.of("TEXT_EQUALS", "TEXT_CONTAINS")) {
            setUp();
            RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                    List.of("Tap Next", "Look at the button"), List.of("", "The \"Next Step\" button is visible"));
            model.say(tapNext(), check(kind, "Next Step", 2), DONE);

            var report = runner().run(quoted, settings);

            assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), kind + ": " + report.reason());
            assertEquals(List.of("step 2: expected \"Next Step\", the screen shows \"Next\""), report.softFailures(), kind);
            assertTrue(report.turns().get(1).note().contains("soft failure"), kind);
        }
    }

    @Test
    void aFailOverWordingAloneIsTurnedBackIntoASoftCheck() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"Next Step\" button is visible"));
        String fail = "{\"action\":\"FAIL\",\"testCaseStep\":2,\"reasoning\":\"it reads Next, not Next Step\"}";
        model.say(tapNext(), fail, check("VISIBLE", null, 2), DONE);

        var report = runner().run(quoted, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        String told = model.seen.get(2).get(0).text();
        assertTrue(told.contains("Not a FAIL: step 2 differs only in copy"), told);
        assertEquals(1, report.softFailures().size());
    }

    @Test
    void aRealFailIsStillAFail() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"Continue\" button is visible"));
        String fail = "{\"action\":\"FAIL\",\"testCaseStep\":2,\"reasoning\":\"there is no Continue button\"}";
        model.say(tapNext(), fail);

        var report = runner().run(quoted, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome());
    }

    // --- search before a FAIL ---

    private static final String FAIL_STEP_2 =
            "{\"action\":\"FAIL\",\"testCaseStep\":2,\"reasoning\":\"no locked coupon on screen\"}";

    /** C35: the locked coupon was below the fold of an expanded list the run never scrolled. */
    @Test
    void aFailFirstSearchesTheScreenDownAndUpAndSaysWhatIsBelow() {
        settings.setSearchBeforeFail(true);
        device.belowTheFold = "Apply locked coupon";
        RunnerTestCase coupon = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Tap Apply on a greyed-out coupon"), List.of("", "The \"Apply locked coupon\" card is visible"));
        model.say(tapNext(), FAIL_STEP_2, FAIL_STEP_2);

        var report = runner().run(coupon, settings);

        String told = model.seen.get(2).get(0).text();
        assertTrue(told.contains("Before a FAIL or STUCK the whole screen is searched"), told);
        assertTrue(told.contains("Further down: \"Apply locked coupon\""), told);
        assertTrue(told.contains("is down there"), told);
        assertEquals("down", device.searchScrolls.get(0));
        assertTrue(device.searchScrolls.contains("up"), "and back to the top: " + device.searchScrolls);
        assertEquals(0, device.scrolledTo, "the screen is left as it was");
        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome(), "the second FAIL, after the search, stands");
    }

    @Test
    void aSecondFailOnTheSameScreenIsNotSearchedAgain() {
        settings.setSearchBeforeFail(true);
        model.say(tapNext(), FAIL_STEP_2, FAIL_STEP_2);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome());
        String told = model.seen.get(2).get(0).text();
        assertTrue(told.contains("Nothing new was further down"), told);
        assertEquals(3, model.seen.size(), "one search, then the FAIL ended it");
    }

    @Test
    void afterTheModelActsTheNextFailIsSearchedAgain() {
        settings.setSearchBeforeFail(true);
        model.say(tapNext(), FAIL_STEP_2, tapNext(), FAIL_STEP_2, FAIL_STEP_2);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome());
        String last = model.seen.get(model.seen.size() - 1).get(0).text();
        int searches = last.split("Before a FAIL or STUCK the whole screen is searched", -1).length - 1;
        assertEquals(2, searches, "a new screen is a new search: " + last);
    }

    /** C35 again: the model gave up as STUCK instead, and skipped the search. */
    @Test
    void givingUpAsStuckIsSearchedFirstToo() {
        settings.setSearchBeforeFail(true);
        device.belowTheFold = "View all offers";
        String stuck = "{\"action\":\"STUCK\",\"reasoning\":\"cannot find the offers\"}";
        model.say(tapNext(), stuck, stuck);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
        String told = model.seen.get(2).get(0).text();
        assertTrue(told.contains("Further down: \"View all offers\""), told);
    }

    @Test
    void searchingIsOnByDefault() {
        assertTrue(new AutonomousRunner.Settings().isSearchBeforeFail());
    }

    @Test
    void softFailuresDoNotLeakIntoTheNextRun() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"Next Step\" button is visible"));
        model.say(tapNext(), check("VISIBLE", null, 2), DONE, tapNext(), DONE);
        AutonomousRunner runner = runner();
        runner.run(quoted, settings);

        var second = runner.run(testCase, settings);

        assertEquals(List.of(), second.softFailures());
    }

    @Test
    void quotedCopyMatchesWhateverTheCapitals() {
        RunnerTestCase quoted = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next", "Look at the button"), List.of("", "The \"NEXT\" button is visible"));
        model.say(tapNext(), check("VISIBLE", null, 2), DONE);

        var report = runner().run(quoted, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
    }

    @Test
    void aCheckWithoutAStepNumberDoesNotCountForAnExpectation() {
        model.say(tapNext(), check("VISIBLE", null, null), DONE, DONE, DONE);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome(), "never verified, so never passed");
        assertTrue(report.reason().contains("without checking what it expects"), report.reason());
    }

    @Test
    void aCaseWithNoExpectationsFinishesAsBefore() {
        model.say(tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals("done", report.reason(), "nothing about checks when there were none to make");
    }

    @Test
    void aTextCheckThatDoesNotHoldIsRefusedWithWhatTheScreenSays() {
        model.say(tapNext(), check("TEXT_EQUALS", "Continue", 2), DONE);

        var report = runner().run(withExpectation, settings);

        assertNotEquals(AutonomousRunner.Outcome.DONE, report.outcome(),
                "a refused check verified nothing, so the case cannot pass on it");
        assertTrue(recorder.steps.stream().noneMatch(st -> st.getAssertion() != null),
                "a check that is false on screen would only fail later, in CI");
        String feedback = model.seen.get(2).get(0).text();
        assertTrue(feedback.contains("#2 reads \"Next\", so that check does not hold"), feedback);
    }

    @Test
    void textIsComparedExactlyAsTheGeneratedTestWill() {
        // getText() equality is case-sensitive, so "next" would fail in CI: the check is recorded
        // against the exact "Next" on screen. Capitals are styling, so that is no soft failure.
        model.say(tapNext(), check("TEXT_EQUALS", "next", 2), DONE);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals("Next", recorder.steps.get(0).getAssertion().getExpected());
        assertEquals(List.of(), report.softFailures());
    }

    @Test
    void textThatIsNotThereAtAllIsStillRefused() {
        model.say(tapNext(), check("TEXT_EQUALS", "Retry", 2), check("TEXT_CONTAINS", "ex", 2), DONE);

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        String afterWrong = model.seen.get(2).get(0).text();
        assertTrue(afterWrong.contains("#2 reads \"Next\", so that check does not hold (it must match exactly)"), afterWrong);
        assertEquals("ex", recorder.steps.get(0).getAssertion().getExpected(), "only the check that held");
    }

    @Test
    void failIsTheAppBeingWrongNotTheRunGettingLost() {
        model.say(tapNext(), "{\"action\":\"FAIL\",\"testCaseStep\":2,"
                + "\"reasoning\":\"expected the button to read Next, it reads Retry\"}");

        var report = runner().run(withExpectation, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome());
        assertFalse(report.isSuccess());
        assertEquals("Step 2: expected the button to read Next, it reads Retry", report.reason());
    }

    @Test
    void preconditionsAndExpectationsAreInEveryPrompt() {
        RunnerTestCase given = new RunnerTestCase("Next Flow", List.of("Logged in with a gold balance"),
                List.of("Tap Next"), List.of("The amount field is shown"));
        model.say(DONE);

        runner().run(given, settings);

        String first = model.seen.get(0).get(0).text();
        assertTrue(first.contains("- Logged in with a gold balance"), first);
        assertTrue(first.contains("   Expected: The amount field is shown\n"), first);
        assertTrue(model.systemContext.contains("FAIL"), "the model is told FAIL exists");
    }

    // --- inside a WebView ---------------------------------------------------------------

    private static final String INTO_WEB = utility("SWITCH_TO_WEBVIEW", "{}");

    private static String tapWeb(int id) {
        return "{\"action\":\"TAP\",\"nodeId\":" + id + ",\"label\":\"one time buy\",\"reasoning\":\"buy\"}";
    }

    @Test
    void aNativeScreenWithAWebViewSaysHowToGetInside() {
        device.showsWebView = true;
        model.say(DONE);

        runner().run(testCase, settings);

        String first = model.seen.get(0).get(0).text();
        assertTrue(first.contains("[webview]"), first);
        assertTrue(first.contains("call UTILITY SWITCH_TO_WEBVIEW first"), first);
    }

    @Test
    void insideTheWebViewThePageIsListedAndTappedByItsHtmlId() {
        model.say(INTO_WEB, tapWeb(1), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        String inside = model.seen.get(1).get(0).text();
        assertTrue(inside.contains("You are inside the app's WebView"), inside);
        assertTrue(inside.contains("#1 [tappable] button id=homescreen-one-time-buy-button text=\"Buy once\""), inside);

        var locators = recorder.webTaps.get(0);
        assertEquals(CandidateLocator.Strategy.WEB_ID, locators.get(0).getStrategy());
        assertEquals("homescreen-one-time-buy-button", locators.get(0).getValue());
        assertEquals("//button[normalize-space()=\"Buy once\"]", locators.get(1).getValue());
    }

    @Test
    void aFinishedCaseEndsBackInTheNativeAppAndSaysSoInTheFlow() {
        model.say(INTO_WEB, tapWeb(1), DONE);

        var report = runner().run(testCase, settings);

        assertFalse(device.web, "the next case and home recovery need the native app");
        var kinds = recorder.steps.stream().map(RecordedStep::getUtilityMethodKind).toList();
        assertEquals("SWITCH_TO_WEBVIEW", kinds.get(0));
        assertEquals("SWITCH_TO_NATIVE", kinds.get(kinds.size() - 1),
                "the generated test leaves the driver where it found it");
        assertEquals(3, report.stepsRecorded());
    }

    @Test
    void aCaseThatStopsInsideTheWebViewLeavesItWithoutRecordingTheSwitch() {
        model.say(INTO_WEB, "{\"action\":\"STUCK\",\"reasoning\":\"lost\"}");

        runner().run(testCase, settings);

        assertFalse(device.web);
        assertEquals(List.of("SWITCH_TO_WEBVIEW"),
                recorder.steps.stream().map(RecordedStep::getUtilityMethodKind).toList());
    }

    @Test
    void typingAndCheckingUseTheWebLocatorsToo() {
        model.say(INTO_WEB,
                "{\"action\":\"INPUT\",\"nodeId\":2,\"label\":\"amount\",\"value\":\"500\",\"reasoning\":\"type\"}",
                "{\"action\":\"ASSERT\",\"nodeId\":1,\"assertKind\":\"TEXT_EQUALS\",\"expected\":\"Buy once\",\"reasoning\":\"c\"}",
                DONE);

        runner().run(testCase, settings);

        RecordedStep input = recorder.steps.get(1);
        assertEquals("500", input.getInputValue());
        assertEquals("[data-testid=\"amount\"]", input.getCandidateLocators().get(0).getValue(),
                "no text locator for a field: what is typed in it is not what identifies it");
        RecordedStep check = recorder.steps.get(2);
        assertEquals("Buy once", check.getAssertion().getExpected());
        assertEquals("homescreen-one-time-buy-button", check.getCandidateLocators().get(0).getValue());
    }

    @Test
    void scrollingAWebPageIsDoneButNotRecorded() {
        model.say(INTO_WEB, scroll("DOWN"), DONE);

        runner().run(testCase, settings);

        assertEquals(1, device.webScrolls);
        assertTrue(recorder.steps.stream().noneMatch(st -> st.getActionType() == RecordedStep.ActionType.SCROLL_DOWN));
        assertTrue(model.seen.get(2).get(0).text().contains("Inside a WebView this is not recorded"));
    }

    @Test
    void nativeHelpersAreRefusedInsideTheWebView() {
        model.say(INTO_WEB, utility("HOLD_AND_DRAG", "{\"element\":1}"), DONE);

        runner().run(testCase, settings);

        assertTrue(model.seen.get(2).get(0).text().contains("the only helper that applies is SWITCH_TO_NATIVE"));
    }

    @Test
    void aWebViewThatCannotBeReadDropsBackToTheNativeApp() {
        device.webBreaks = true;
        model.say(INTO_WEB, DONE);

        var report = runner().run(testCase, settings);

        assertFalse(device.web);
        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        String after = model.seen.get(1).get(0).text();
        assertFalse(after.contains("You are inside the app's WebView"), after);
        assertTrue(after.contains("id=next"), "the native screen is what the model sees again");
    }

    @Test
    void switchingBackOutWhenAlreadyNativeIsRefused() {
        model.say(utility("SWITCH_TO_NATIVE", "{}"), DONE);

        runner().run(testCase, settings);

        assertTrue(recorder.steps.isEmpty());
        assertTrue(model.seen.get(1).get(0).text().contains("already in the native app"));
    }

    @Test
    void closingTheAppOpensItAgainAndWaitsSoTheGeneratedTestDoesToo() {
        model.say(utility("CLOSE_APP", "{}"), DONE);

        runner().run(testCase, settings);

        assertEquals(List.of("CLOSE_APP", "OPEN_APP", "WAIT_FOR_SECONDS"), kinds());
    }

    // --- staging payment mock -------------------------------------------------------------

    private RunnerTestCase paying() {
        return new RunnerTestCase("Buy Gold", List.of(), List.of("Tap Buy Now"), List.of(""),
                new RunnerTestCase.PaymentMock("SUCCESS", "FAILED"));
    }

    // --- home to home ----------------------------------------------------------------------

    private List<String> kinds() {
        return recorder.steps.stream().map(st -> st.getUtilityMethodKind() == null
                ? st.getActionType().name() : st.getUtilityMethodKind()).toList();
    }

    @Test
    void aCaseIsRecordedBetweenTwoTripsHome() {
        settings.setHomeToHome(true);
        model.say(tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome(), report.reason());
        List<String> kinds = kinds();
        assertEquals("RETURN_TO_HOME", kinds.get(0), "proves where it started: " + kinds);
        assertEquals("RETURN_TO_HOME", kinds.get(kinds.size() - 1), "and goes back there: " + kinds);
        assertEquals(3, report.stepsRecorded());
    }

    @Test
    void aCaseThatIsNotOnTheHomeFeedDoesNotStart() {
        settings.setHomeToHome(true);
        recorder.homeCallsThatWork = 0;
        model.say(tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
        assertTrue(report.reason().startsWith("Not run: the case must start on the home feed"), report.reason());
        assertTrue(model.seen.isEmpty(), "the model was never asked");
        assertTrue(device.taps.stream().noneMatch(t -> t.startsWith("next")), "nothing was tapped");
    }

    @Test
    void aCaseThatCannotGetBackHomeHasNotPassed() {
        settings.setHomeToHome(true);
        recorder.homeCallsThatWork = 1;
        model.say(tapNext(), DONE);

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
        assertTrue(report.reason().contains("must end on the home feed"), report.reason());
    }

    @Test
    void aFailedCaseStillGoesHomeAndKeepsItsFailure() {
        settings.setHomeToHome(true);
        model.say(tapNext(), "{\"action\":\"FAIL\",\"testCaseStep\":1,\"reasoning\":\"wrong screen\"}");

        var report = runner().run(testCase, settings);

        assertEquals(AutonomousRunner.Outcome.FAILED, report.outcome());
        assertEquals("RETURN_TO_HOME", kinds().get(kinds().size() - 1));
    }

    @Test
    void homeIsOnByDefault() {
        assertTrue(new AutonomousRunner.Settings().isHomeToHome());
    }

    @Test
    void thePaymentMockIsSetAndRecordedBeforeTheFirstTurn() {
        model.say(DONE);

        var report = runner().run(paying(), settings);

        assertEquals(AutonomousRunner.Outcome.DONE, report.outcome());
        assertEquals("CHANGE_PAYMENT_STATUS", recorder.steps.get(0).getUtilityMethodKind(),
                "the generated test sets it too");
        assertEquals("SUCCESS", recorder.utilityArgs.get(0).scalarFor("autoPayStatus"));
        assertEquals("FAILED", recorder.utilityArgs.get(0).scalarFor("manualPayStatus"));
        String first = model.seen.get(0).get(0).text();
        assertTrue(first.contains("Payments are mocked for this case (autopay SUCCESS, manual pay FAILED)"), first);
        assertTrue(report.stepsRecorded() >= 1);
    }

    @Test
    void aMockThatCouldNotBeSetStopsTheCaseBeforeAnyTap() {
        recorder.utilityFailure = "Payment Mocking was not on screen";
        model.say(tapWeb(1));

        var report = runner().run(paying(), settings);

        assertEquals(AutonomousRunner.Outcome.STUCK, report.outcome());
        assertTrue(report.reason().contains("Could not set the payment mock"), report.reason());
        assertTrue(model.seen.isEmpty(), "the model is never asked, so nothing is tapped");
    }

    @Test
    void aCaseWithoutAMockSetsNothing() {
        model.say(DONE);

        runner().run(testCase, settings);

        assertTrue(recorder.steps.stream().noneMatch(st -> "CHANGE_PAYMENT_STATUS".equals(st.getUtilityMethodKind())));
        assertFalse(model.seen.get(0).get(0).text().contains("Payments are mocked"));
    }

    // --- doing without the model ----------------------------------------------------------

    @Test
    void theSameCaseRunAgainAsksTheModelNothing() {
        RunnerTestCase plain = new RunnerTestCase("Next Flow", List.of(),
                List.of("Tap Next"), List.of("The \"Next\" button is visible"));
        String tap = "{\"action\":\"TAP\",\"nodeId\":2,\"label\":\"next cta\",\"reasoning\":\"r\",\"testCaseStep\":1,\"stepDone\":true}";
        model.say(tap);
        AutonomousRunner runner = runner();

        var first = runner.run(plain, settings);
        assertEquals(AutonomousRunner.Outcome.DONE, first.outcome(), first.reason());
        assertEquals(1, first.modelCalls(), "the check and the end needed no model");

        var second = runner.run(plain, settings);
        assertEquals(AutonomousRunner.Outcome.DONE, second.outcome(), second.reason());
        assertEquals(0, second.modelCalls());
        assertEquals(2, second.remembered(), "the tap and the check");
        assertEquals(2, second.stepsRecorded() + first.stepsRecorded(), "both runs record the tap, so a test can be generated from either");
        assertEquals(List.of("next cta@540,160", "next cta@540,160"), device.taps);
    }

    @Test
    void aResultAlreadyOnScreenDoesNotEndACaseWhoseStepsAreNotDone() {
        RunnerTestCase two = new RunnerTestCase("Next Flow", List.of(),
                List.of("Enter 500 in the amount field", "Tap Next"), List.of("", "The button reads Next"));
        model.say(check("VISIBLE", null, 2), "{\"action\":\"STUCK\",\"reasoning\":\"no\"}");

        assertEquals(AutonomousRunner.Outcome.STUCK, runner().run(two, settings).outcome());
    }

    @Test
    void aRefusedKeyIsItsOwnEndingSoABatchCanStop() {
        model.throwThis = new BifrostClient.RefusedException("The AI budget of your Bifrost key is used up", null);
        var report = runner().run(testCase, settings);
        assertEquals(AutonomousRunner.Outcome.MODEL_REFUSED, report.outcome());
        assertTrue(report.reason().contains("budget"), report.reason());
    }

    /** The Pause page's video clock and the live gold price: still screens with a digit ticking. */
    @Test
    void aTickingClockDoesNotHoldUpTheRun() {
        settings.setSettleTimeoutMs(4_000);
        settings.setSettlePollMs(5);
        FakeDevice ticking = new FakeDevice() {
            private int reads;

            @Override
            public synchronized String capturePageSource() {
                return super.capturePageSource().replace("text=\"Next\"", "text=\"Next 0:" + (10 + reads++) + "\"");
            }
        };
        device = ticking;
        recorder = new FakeRecorder(ticking);
        model.say(tapNext(), DONE);

        long started = System.currentTimeMillis();
        assertTrue(runner().run(testCase, settings).isSuccess());
        assertTrue(System.currentTimeMillis() - started < 2_000, "it waited for the clock to stop");
    }

    @Test
    void thePictureForTheModelIsMadeSmall() throws Exception {
        var full = new java.awt.image.BufferedImage(1200, 2670, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(full, "png", out);

        String small = ModelPicture.of(java.util.Base64.getEncoder().encodeToString(out.toByteArray()));

        var read = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(small)));
        assertEquals(1280, read.getHeight());
        assertEquals(575, read.getWidth());
        assertTrue(small.startsWith("/9j/"), "a JPEG");
        assertEquals("not a picture", ModelPicture.of("not a picture"));
        assertNull(ModelPicture.of(null));
    }

    // --- the cheaper model ------------------------------------------------------------------

    private void quickSays(String... replies) {
        settings.setCheaperFirst(true);
        model.quickReplies = new ArrayDeque<>(List.of(replies));
    }

    @Test
    void simpleStepsAreLeftToTheCheaperModelAndTheEndIsNot() {
        quickSays(tapNext(), DONE);
        model.say(DONE);

        var report = runner().run(testCase, settings);

        assertTrue(report.isSuccess(), report.reason());
        assertEquals(1, model.seen.size(), "only the end was asked of the usual model");
        assertEquals(1, report.quickCalls());
        assertEquals(3, report.modelCalls());
    }

    @Test
    void aFailIsTheUsualModelsWordOnly() {
        quickSays("{\"action\":\"FAIL\",\"testCaseStep\":1,\"reasoning\":\"looks broken\"}", DONE);
        model.say(tapNext(), DONE);

        assertTrue(runner().run(testCase, settings).isSuccess(), "the cheaper model's FAIL was not taken");
    }

    @Test
    void aCheckThatNeedsJudgementIsTheUsualModelsAndQuotedCopyIsNot() {
        RunnerTestCase judged = new RunnerTestCase("Next Flow", List.of(), List.of("Look"), List.of("The button is disabled"));
        quickSays(check("VISIBLE", null, 1));
        model.say("{\"action\":\"FAIL\",\"testCaseStep\":1,\"reasoning\":\"it is enabled\"}");
        settings.setSearchBeforeFail(false);
        assertEquals(AutonomousRunner.Outcome.FAILED, runner().run(judged, settings).outcome());

        setUp();
        RunnerTestCase wrongCopy = new RunnerTestCase("Next Flow", List.of(), List.of("Look"), List.of("\"Next Step\" is visible"));
        quickSays(check("VISIBLE", null, 1));
        runner().run(wrongCopy, settings);
        assertFalse(model.seen.isEmpty(), "the element does not show the copy, so the usual model decides");
    }

    @Test
    void theCheaperModelIsNotUsedUnlessAskedFor() {
        quickSays(tapNext());
        settings.setCheaperFirst(false);
        model.say(tapNext(), DONE);

        assertTrue(runner().run(testCase, settings).isSuccess());
        assertEquals(0, model.quickAsked);
    }

    @Test
    void aCheaperModelThatDoesNotAnswerIsTriedOnceAndCostsNothingElse() {
        quickSays();
        model.quickThrows = new IllegalStateException("no such model");
        model.say(tapNext(), DONE);

        assertTrue(runner().run(testCase, settings).isSuccess());
        assertEquals(1, model.quickAsked);
    }
}
