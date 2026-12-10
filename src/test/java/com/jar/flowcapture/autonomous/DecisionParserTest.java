package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.inspect.PageSourceTreeService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the runner accepts from the model, and what it says back when it will not.
 *
 * Every rejection here is phrased as something the model can act on, because a rejection is
 * the next turn of the conversation rather than the end of the run.
 */
class DecisionParserTest {

    private final DecisionParser parser = new DecisionParser();

    /** #3 title (text), #4 rewards_tab (tappable), #6 amount (input), #7 proceed (disabled). */
    private final ScreenDigest screen = new ScreenDigestService().digest(
            new PageSourceTreeService().build("""
                    <hierarchy>
                      <android.view.ViewGroup class="android.view.ViewGroup" resource-id="com.jar.app:id/root"
                          content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                        <android.widget.TextView class="android.widget.TextView" resource-id="com.jar.app:id/title"
                            content-desc="" text="Jar Rewards" bounds="[48,200][600,280]" clickable="false" enabled="true"/>
                        <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id="com.jar.app:id/rewards_tab"
                            content-desc="" text="" bounds="[0,2100][360,2322]" clickable="true" enabled="true">
                          <android.widget.TextView class="android.widget.TextView" resource-id=""
                              content-desc="" text="Rewards" bounds="[80,2200][280,2260]" clickable="false" enabled="true"/>
                        </android.widget.FrameLayout>
                        <android.widget.EditText class="android.widget.EditText" resource-id="com.jar.app:id/amount"
                            content-desc="" text="" bounds="[48,900][1032,1000]" clickable="true" enabled="true"/>
                        <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/proceed"
                            content-desc="Proceed" text="" bounds="[48,1200][1032,1320]" clickable="true" enabled="false"/>
                      </android.view.ViewGroup>
                    </hierarchy>
                    """, null, null));

    private int idOf(String resourceIdSuffix) {
        return screen.elements().stream()
                .filter(e -> e.resourceId().endsWith(resourceIdSuffix))
                .findFirst().orElseThrow().id();
    }

    private RunnerDecision accept(String reply) {
        DecisionParser.Result result = parser.parse(reply, screen);
        assertInstanceOf(DecisionParser.Result.Accepted.class, result,
                () -> "expected acceptance, got: " + result);
        return ((DecisionParser.Result.Accepted) result).decision();
    }

    private String reject(String reply) {
        DecisionParser.Result result = parser.parse(reply, screen);
        assertInstanceOf(DecisionParser.Result.Rejected.class, result,
                () -> "expected rejection, got: " + result);
        return ((DecisionParser.Result.Rejected) result).feedback();
    }

    @Test
    void aWellFormedTapIsAccepted() {
        RunnerDecision decision = accept("""
                {"reasoning":"The rewards tab is at the bottom","action":"TAP","nodeId":%d,
                 "label":"rewards tab","testCaseStep":1,"confidence":"HIGH"}
                """.formatted(idOf("id/rewards_tab")));

        assertEquals(RunnerDecision.Action.TAP, decision.action());
        assertEquals("rewards tab", decision.label());
        assertEquals(1, decision.testCaseStep());
        assertEquals(RunnerDecision.Confidence.HIGH, decision.confidence());
        assertTrue(decision.touchesTheDevice());
        assertFalse(decision.endsTheRun());
    }

    @Test
    void jsonWrappedInProseOrAFenceIsStillRead() {
        // The prompt says not to, and models do it anyway. Failing a turn over punctuation
        // wastes a round trip on something trivially recoverable.
        RunnerDecision fenced = accept("""
                Sure, here is my decision:
                ```json
                {"reasoning":"tap it","action":"TAP","nodeId":%d,"label":"rewards tab"}
                ```
                """.formatted(idOf("id/rewards_tab")));
        assertEquals(RunnerDecision.Action.TAP, fenced.action());
    }

    @Test
    void aBraceInsideAStringDoesNotEndTheObject() {
        RunnerDecision decision = accept("""
                {"reasoning":"the label reads {Rewards} oddly","action":"TAP","nodeId":%d,"label":"rewards tab"}
                """.formatted(idOf("id/rewards_tab")));
        assertEquals("the label reads {Rewards} oddly", decision.reasoning());
    }

    @Test
    void aReplyWithNoJsonAtAllIsSentBack() {
        assertTrue(reject("I think you should tap the rewards tab.").contains("one JSON object"));
    }

    @Test
    void anUnknownActionNamesTheOnesThatExist() {
        String feedback = reject("""
                {"action":"SWIPE_LEFT","reasoning":"why not"}
                """);
        assertTrue(feedback.contains("TAP"), feedback);
        assertTrue(feedback.contains("STUCK"), feedback);
    }

    @Test
    void anInventedNodeIdIsRefusedRatherThanNudgedToTheNearestOne() {
        String feedback = reject("""
                {"action":"TAP","nodeId":500,"label":"something","reasoning":"guessing"}
                """);
        // Never corrected to the closest id: a runner that fixes the model's aim is a runner
        // nobody can debug.
        assertTrue(feedback.contains("#500"), feedback);
        assertTrue(feedback.contains("SCROLL"), feedback);
    }

    @Test
    void tappingADisabledControlIsRefused() {
        String feedback = reject("""
                {"action":"TAP","nodeId":%d,"label":"proceed","reasoning":"carry on"}
                """.formatted(idOf("id/proceed")));
        // The failure that looks like success: nothing happens and the flow records a step
        // that does nothing.
        assertTrue(feedback.contains("disabled"), feedback);
    }

    @Test
    void typingIntoSomethingThatIsNotAFieldIsRefused() {
        String feedback = reject("""
                {"action":"INPUT","nodeId":%d,"label":"title","value":"500","reasoning":"type here"}
                """.formatted(idOf("id/title")));
        assertTrue(feedback.contains("not a text field"), feedback);
    }

    @Test
    void aGoodInputIsAccepted() {
        RunnerDecision decision = accept("""
                {"action":"INPUT","nodeId":%d,"label":"amount field","value":"500",
                 "reasoning":"step 2 says enter 500","confidence":"MEDIUM"}
                """.formatted(idOf("id/amount")));

        assertEquals("500", decision.value());
        assertEquals("amount field", decision.label());
        assertEquals(RunnerDecision.Confidence.MEDIUM, decision.confidence());
    }

    @Test
    void aTapOrInputWithNoLabelIsRefusedBecauseTheLabelBecomesAVariableName() {
        assertTrue(reject("""
                {"action":"TAP","nodeId":%d,"reasoning":"tap"}
                """.formatted(idOf("id/rewards_tab"))).contains("label"));

        assertTrue(reject("""
                {"action":"INPUT","nodeId":%d,"label":"amount","reasoning":"type"}
                """.formatted(idOf("id/amount"))).contains("value"));
    }

    @Test
    void scrollNeedsADirectionItCanActuallyGo() {
        assertEquals(RunnerDecision.Direction.DOWN,
                accept("{\"action\":\"SCROLL\",\"direction\":\"down\",\"reasoning\":\"look lower\"}").direction());

        assertTrue(reject("{\"action\":\"SCROLL\",\"direction\":\"sideways\",\"reasoning\":\"x\"}")
                .contains("UP or DOWN"));
    }

    @Test
    void anAssertionNeedsItsKindAndItsExpectedText() {
        RunnerDecision decision = accept("""
                {"action":"ASSERT","nodeId":%d,"assertKind":"TEXT_CONTAINS","expected":"Rewards",
                 "reasoning":"step 3 says the title should say Rewards"}
                """.formatted(idOf("id/title")));
        assertEquals(RunnerDecision.AssertKind.TEXT_CONTAINS, decision.assertKind());
        assertEquals("Rewards", decision.expected());
        assertFalse(decision.touchesTheDevice());

        assertTrue(reject("""
                {"action":"ASSERT","nodeId":%d,"assertKind":"TEXT_EQUALS","reasoning":"x"}
                """.formatted(idOf("id/title"))).contains("expected"));

        assertTrue(reject("""
                {"action":"ASSERT","nodeId":%d,"assertKind":"LOOKS_NICE","reasoning":"x"}
                """.formatted(idOf("id/title"))).contains("VISIBLE"));
    }

    @Test
    void backNeedsNothingElse() {
        RunnerDecision decision = accept("{\"action\":\"BACK\",\"reasoning\":\"leave this screen\"}");
        assertEquals(RunnerDecision.Action.BACK, decision.action());
        assertTrue(decision.touchesTheDevice());
    }

    @Test
    void doneAndStuckEndTheRunAndMustSayWhy() {
        assertTrue(accept("{\"action\":\"DONE\",\"reasoning\":\"every step carried out\"}").endsTheRun());
        assertTrue(accept("{\"action\":\"STUCK\",\"reasoning\":\"no way to reach the sheet\"}").endsTheRun());

        // A run that stops without saying why leaves a human to reconstruct it from a
        // half-finished flow.
        assertTrue(reject("{\"action\":\"STUCK\"}").contains("reasoning"));
    }

    @Test
    void anUnreadableConfidenceIsTreatedAsLow() {
        // Only ever makes the runner more careful.
        assertEquals(RunnerDecision.Confidence.LOW, accept("""
                {"action":"TAP","nodeId":%d,"label":"rewards tab","reasoning":"x","confidence":"pretty sure"}
                """.formatted(idOf("id/rewards_tab"))).confidence());
    }

    @Test
    void theSchemaTheModelIsToldAboutNamesEveryActionTheParserAccepts() {
        // These two drift apart silently, so they live in one file and are checked together.
        for (RunnerDecision.Action action : RunnerDecision.Action.values()) {
            assertTrue(DecisionParser.SCHEMA_INSTRUCTIONS.contains(action.name()),
                    action + " is accepted by the parser but never offered to the model");
        }
        for (RunnerDecision.AssertKind kind : RunnerDecision.AssertKind.values()) {
            assertTrue(DecisionParser.SCHEMA_INSTRUCTIONS.contains(kind.name()), kind + " is not in the schema");
        }
    }
}
