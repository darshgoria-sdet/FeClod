package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.bifrost.BifrostClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reading what the model sends back about a ticket.
 *
 * The prompt is not tested here — a prompt is tested by running it. What is tested is that
 * nothing the model can plausibly send back produces a case the runner would choke on.
 */
class TestCaseDrafterTest {

    private static class Canned implements ModelVoice {
        String reply = "{}";
        boolean available = true;
        RuntimeException throwThis;
        String sawSystem;
        String sawUser;

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            if (throwThis != null) throw throwThis;
            sawSystem = systemContext;
            sawUser = conversation.get(0).text();
            return reply;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }
    }

    private final Canned model = new Canned();
    private final TestCaseDrafter drafter = new TestCaseDrafter(model);

    private List<TestCaseDrafter.Draft> draftOk(String ticket) {
        var result = drafter.draft(ticket);
        assertInstanceOf(TestCaseDrafter.Result.Drafted.class, result,
                result instanceof TestCaseDrafter.Result.Failed f ? f.message() : "");
        return ((TestCaseDrafter.Result.Drafted) result).cases();
    }

    private String failure(String ticket) {
        var result = drafter.draft(ticket);
        assertInstanceOf(TestCaseDrafter.Result.Failed.class, result);
        return ((TestCaseDrafter.Result.Failed) result).message();
    }

    @Test
    void aWellFormedReplyBecomesCasesTheRunnerCanDrive() {
        model.reply = """
                {"cases": [
                  {"name": "RewardsCoinCollect",
                   "steps": ["Open the Rewards tab", "Swipe the coin", "Check the sheet appears"],
                   "covers": "the collect flow"}
                ]}""";

        var cases = draftOk("Users can collect a daily coin on the Rewards screen.");

        assertEquals(1, cases.size());
        assertEquals("RewardsCoinCollect", cases.get(0).name());
        assertEquals(3, cases.get(0).steps().size());
        assertEquals("the collect flow", cases.get(0).covers());
        // Straight into a RunnerTestCase with no further massaging.
        assertEquals(3, new RunnerTestCase(cases.get(0).name(), cases.get(0).steps()).steps().size());
    }

    @Test
    void proseAroundTheJsonIsToleratedRatherThanFatal() {
        model.reply = """
                Sure! Here are the cases:
                ```json
                {"cases": [{"name": "A", "steps": ["Do the thing"]}]}
                ```
                Let me know if you want more.""";

        assertEquals(1, draftOk("something").size());
    }

    @Test
    void aTicketWithNothingToDriveComesBackAsAnAnswerNotAnError() {
        model.reply = """
                {"cases": [], "nothingToTest": "This is a copy change with no new behaviour."}""";

        // A real answer to a real ticket, so the reason is passed through rather than replaced
        // with a generic failure.
        assertEquals("This is a copy change with no new behaviour.", failure("Change the button text"));
    }

    @Test
    void aCaseMissingItsNameOrStepsIsDroppedAndTheRestKept() {
        model.reply = """
                {"cases": [
                  {"name": "", "steps": ["orphan step"]},
                  {"name": "NoSteps", "steps": []},
                  {"name": "Good", "steps": ["Open the app"]}
                ]}""";

        // One malformed case among several is not worth making anybody re-read a ticket.
        var cases = draftOk("something");
        assertEquals(1, cases.size());
        assertEquals("Good", cases.get(0).name());
    }

    @Test
    void anOverlongCaseIsTrimmedRatherThanLetThrough() {
        StringBuilder steps = new StringBuilder();
        for (int i = 0; i < 30; i++) steps.append(i == 0 ? "" : ",").append("\"step ").append(i).append("\"");
        model.reply = "{\"cases\": [{\"name\": \"Long\", \"steps\": [" + steps + "]}]}";

        // A case this long is a session, not a test, and gives the runner's guardrails thirty
        // chances to stop a run that was going fine.
        assertEquals(TestCaseDrafter.MAX_STEPS_PER_CASE, draftOk("something").get(0).steps().size());
    }

    @Test
    void moreCasesThanAskedForAreCapped() {
        StringBuilder cases = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            cases.append(i == 0 ? "" : ",")
                 .append("{\"name\": \"C").append(i).append("\", \"steps\": [\"do it\"]}");
        }
        model.reply = "{\"cases\": [" + cases + "]}";

        assertEquals(TestCaseDrafter.MAX_CASES, draftOk("something").size());
    }

    @Test
    void blankStepsInsideACaseAreDropped() {
        model.reply = """
                {"cases": [{"name": "A", "steps": ["Open the app", "   ", "", "Check the title"]}]}""";

        assertEquals(List.of("Open the app", "Check the title"), draftOk("something").get(0).steps());
    }

    @Test
    void nothingPastedIsRefusedWithoutSpendingACall() {
        assertTrue(failure("   ").contains("nothing to read"));
        assertNull(model.sawUser, "the model should not have been called at all");
    }

    @Test
    void noModelConfiguredSaysSoRatherThanFailingObscurely() {
        model.available = false;
        assertTrue(failure("a ticket").contains("No model is configured"));
    }

    @Test
    void anUnreachableModelReportsWhyRatherThanPretendingThereIsNothingToTest() {
        model.throwThis = new IllegalStateException("gateway down");
        assertTrue(failure("a ticket").contains("gateway down"));
    }

    @Test
    void unreadableJsonIsReportedPlainly() {
        model.reply = "I'd rather describe them in prose.";
        assertTrue(failure("a ticket").contains("JSON"));
    }

    @Test
    void theTicketIsPassedThroughAndTheRulesAreInTheSystemPrompt() {
        model.reply = "{\"cases\": [{\"name\": \"A\", \"steps\": [\"do it\"]}]}";
        draftOk("Rewards: users collect a coin daily.");

        assertTrue(model.sawUser.contains("Rewards: users collect a coin daily."));
        // The limits the reader enforces must also be stated to the writer, or every reply
        // gets silently trimmed.
        assertTrue(model.sawSystem.contains(String.valueOf(TestCaseDrafter.MAX_STEPS_PER_CASE)));
        assertTrue(model.sawSystem.contains(String.valueOf(TestCaseDrafter.MAX_CASES)));
        assertTrue(model.sawSystem.contains("nothingToTest"));
    }

    @Test
    void stepsCarryTheirExpectedResultsAndCasesTheirPreconditions() {
        model.reply = """
                {"cases": [
                  {"name": "RewardsCoinCollect",
                   "preconditions": ["Logged in with an uncollected coin", " "],
                   "steps": [
                     {"action": "Open the Rewards tab", "expected": "The Rewards header is visible"},
                     {"action": "Swipe the coin"},
                     {"action": "  ", "expected": "dropped with its blank step"},
                     "Tap Collect"
                   ]}
                ]}""";

        var draft = draftOk("ticket").get(0);

        assertEquals(List.of("Logged in with an uncollected coin"), draft.preconditions());
        assertEquals(List.of("Open the Rewards tab", "Swipe the coin", "Tap Collect"), draft.steps());
        assertEquals(List.of("The Rewards header is visible", "", ""), draft.expected());
        assertEquals(List.of(1), draft.toTestCase().stepsWithExpectations());
    }

    @Test
    void theDrafterIsToldExpectedResultsAreRealChecks() {
        model.reply = "{\"cases\": [{\"name\": \"A\", \"steps\": [\"Open the app\"]}]}";

        draftOk("ticket");

        assertTrue(model.sawSystem.contains("\"expected\""), model.sawSystem);
        assertTrue(model.sawSystem.contains("\"preconditions\""), model.sawSystem);
        assertTrue(model.sawSystem.contains("do not invent one"), model.sawSystem);
    }
}
