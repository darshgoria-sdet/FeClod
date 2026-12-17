package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import com.jar.flowcapture.catalog.MethodCatalogService;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** What is done without the model, and what must still go to it. */
class CaseGuideTest {

    private final DecisionParser parser = new DecisionParser(new MethodCatalogService());
    private final StepMemory memory = new StepMemory(null);
    private final Set<Integer> checked = new HashSet<>();
    private final Map<Integer, Set<String>> found = new HashMap<>();

    private static ScreenElement element(int id, String resourceId, String text, boolean enabled) {
        return new ScreenElement(id, "android.view.View", resourceId, text, "", true, false, false, enabled,
                new int[]{0, id * 100, 100, id * 100 + 50});
    }

    private static ScreenDigest screen(ScreenElement... elements) {
        return new ScreenDigest(List.of(elements), elements.length, false);
    }

    private final ScreenDigest home = screen(element(3, "profile", "", true), element(4, "", "Buy Gold", true));
    private final ScreenDigest profile = screen(element(7, "", "Pause Savings", true), element(8, "", "Track Savings", true));
    private final ScreenDigest pause = screen(element(2, "", "Pause Daily Savings", true));

    private final RunnerTestCase pauseOpens = new RunnerTestCase("PauseOpens", List.of(),
            List.of("Tap Profile on the home screen", "Tap Pause Savings"),
            List.of("", "The \"Pause Daily Savings\" header is visible"));

    private RunnerDecision decide(String json, ScreenDigest digest) {
        return ((DecisionParser.Result.Accepted) parser.parse(json, digest)).decision();
    }

    private void modelTaps(CaseGuide guide, ScreenDigest digest, int id, int step) {
        guide.handOver();
        guide.performed(decide("{\"action\":\"TAP\",\"nodeId\":" + id + ",\"label\":\"it\",\"testCaseStep\":" + step
                + ",\"stepDone\":true}", digest), digest, true, false, false);
    }

    private JSONObject next(CaseGuide guide, ScreenDigest digest) {
        Optional<String> reply = guide.next(digest, checked, found);
        return reply.map(JSONObject::new).orElse(null);
    }

    private void act(CaseGuide guide, ScreenDigest digest) {
        guide.performed(decide(next(guide, digest).toString(), digest), digest, true, false, true);
    }

    private void check(CaseGuide guide, int step) {
        checked.add(step);
        guide.checked(step);
    }

    /** One run worked out by the model, with its check holding at the end. */
    private void learnTheWay() {
        CaseGuide first = new CaseGuide(pauseOpens, memory);
        assertNull(next(first, home), "nothing is known yet");
        modelTaps(first, home, 3, 1);
        modelTaps(first, profile, 7, 2);
        check(first, 2);
        checked.clear();
    }

    @Test
    void theSecondRunOfTheSameStepsNeedsNoModelAtAll() {
        learnTheWay();
        // The ids differ from screen to screen; the elements are the same ones.
        ScreenDigest homeAgain = screen(element(11, "", "Buy Gold", true), element(12, "profile", "", true));
        CaseGuide second = new CaseGuide(pauseOpens, memory);

        JSONObject tap = next(second, homeAgain);
        assertEquals("TAP", tap.getString("action"));
        assertEquals(12, tap.getInt("nodeId"));
        act(second, homeAgain);
        assertEquals(7, next(second, profile).getInt("nodeId"));
        act(second, profile);

        JSONObject check = next(second, pause);
        assertEquals("ASSERT", check.getString("action"));
        assertEquals(2, check.getInt("testCaseStep"));
        check(second, 2);
        assertEquals("DONE", next(second, pause).getString("action"));
    }

    @Test
    void nothingIsLearnedFromARunWhoseCheckNeverHeld() {
        CaseGuide guide = new CaseGuide(pauseOpens, memory);
        modelTaps(guide, home, 4, 1);
        guide.ended(AutonomousRunner.Outcome.STUCK);
        assertEquals(0, memory.size());
    }

    @Test
    void twoElementsThatLookAlikeAreTheModelsToTellApart() {
        learnTheWay();
        CaseGuide guide = new CaseGuide(pauseOpens, memory);
        assertNull(next(guide, screen(element(1, "profile", "", true), element(2, "profile", "", true))));
        assertNull(next(guide, screen(element(1, "profile", "", false))), "nor is a disabled one tapped");
        assertTrue(guide.anotherLook(), "it may still be loading");
    }

    @Test
    void aRememberedTapThatDoesNothingIsForgottenAndTheModelTakesOver() {
        learnTheWay();
        CaseGuide guide = new CaseGuide(pauseOpens, memory);
        act(guide, home);
        guide.nothingHappened();

        assertNull(next(guide, home));
        assertNull(memory.recall("Tap Profile on the home screen", home));
    }

    @Test
    void aWayThatKeepsEndingBadlyIsForgotten() {
        learnTheWay();
        for (int run = 0; run < StepMemory.MAX_FAILURES; run++) {
            CaseGuide guide = new CaseGuide(pauseOpens, memory);
            act(guide, home);
            guide.ended(AutonomousRunner.Outcome.STUCK);
        }
        assertNull(memory.recall("Tap Profile on the home screen", home));
    }

    @Test
    void aStepTheModelFinishesAfterMemoryStartedItIsNotLearnedInHalf() {
        RunnerTestCase two = new RunnerTestCase("Two", List.of(), List.of("Tap Profile and then Pause Savings"),
                List.of("\"Pause Daily Savings\" is visible"));
        memory.learn("Tap Profile and then Pause Savings", List.of(
                StepMemory.Move.of(decide("{\"action\":\"TAP\",\"nodeId\":3,\"label\":\"p\"}", home), home),
                StepMemory.Move.of(decide("{\"action\":\"TAP\",\"nodeId\":7,\"label\":\"q\"}", profile), profile)));
        CaseGuide guide = new CaseGuide(two, memory);
        act(guide, home);
        ScreenDigest renamed = screen(element(5, "", "Pause", true));
        assertNull(next(guide, renamed));
        modelTaps(guide, renamed, 5, 1);
        check(guide, 1);

        assertNull(memory.recall("Tap Profile and then Pause Savings", renamed), "\"Pause\" alone is not the whole step");
    }

    @Test
    void whatNeedsJudgementStillGoesToTheModel() {
        RunnerTestCase disabled = new RunnerTestCase("Disabled", List.of(), List.of("Check the button"),
                List.of("The \"Pause Daily Savings\" button is disabled"));
        assertNull(next(new CaseGuide(disabled, memory), pause));

        RunnerTestCase missing = new RunnerTestCase("Missing", List.of(), List.of("Check the header"),
                List.of("\"Resume Savings\" is visible"));
        CaseGuide guide = new CaseGuide(missing, memory);
        assertNull(next(guide, pause), "not on screen: the model says whether that is a failure");
        assertTrue(guide.anotherLook());
    }

    @Test
    void whatIsLearnedOutlivesTheStudio(@TempDir Path dir) {
        Path file = dir.resolve("step-memory.json");
        StepMemory kept = new StepMemory(file);
        kept.learn("Tap Profile on the home screen.", List.of(
                StepMemory.Move.of(decide("{\"action\":\"TAP\",\"nodeId\":3,\"label\":\"profile icon\"}", home), home)));

        StepMemory.Way way = new StepMemory(file).recall("tap  \"Profile\" on the home screen", home);
        assertNotNull(way);
        assertEquals("profile icon", way.getMoves().get(0).label());
    }

    /** "Pause Savings" on the phone: a bare clickable box with an icon's description and a label in it. */
    @Test
    void aButtonWithNoNameIsKnownByTheWordsInsideIt() {
        ScreenElement box = new ScreenElement(5, "android.view.View", "", "", "", true, false, false, true, new int[]{0, 0, 200, 100});
        ScreenElement icon = new ScreenElement(6, "android.view.View", "", "", "icon", false, false, false, true, new int[]{0, 0, 50, 50});
        ScreenElement twin = new ScreenElement(8, "android.view.View", "", "", "icon", false, false, false, true, new int[]{0, 300, 50, 350});
        ScreenElement label = new ScreenElement(7, "android.widget.TextView", "", "Pause Savings", "", false, false, false, true, new int[]{60, 20, 190, 80});
        ScreenDigest card = screen(box, icon, label, twin);

        var move = StepMemory.Move.of(decide("{\"action\":\"TAP\",\"nodeId\":5,\"label\":\"pause\"}", card), card);

        assertEquals("Pause Savings", move.target().text());
        assertEquals(7, move.reply(card).getInt("nodeId"));
        assertNull(StepMemory.Move.of(decide("{\"action\":\"TAP\",\"nodeId\":5,\"label\":\"x\"}", screen(box)), screen(box)));
    }
}
