package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;

/**
 * Turns the model's reply into an action, or into something to say back to it.
 *
 * <h2>Rejection is a conversational move, not an exception</h2>
 *
 * Every way this can fail — malformed JSON, an unknown action, a node id that is not on the
 * screen, typing into something that is not an input — is a thing the model can fix if it is
 * told. So the result is either an accepted decision or a {@link Rejected} carrying the
 * sentence to send as the next turn. Throwing would end a run that had one bad reply in it.
 *
 * The one thing never done here is guessing. A reply naming node #500 on a screen whose
 * highest id is #80 is not nudged to the nearest id; it is refused and explained. A runner
 * that corrects the model's aim is a runner nobody can debug.
 */
@Slf4j
@Service
public class DecisionParser {

    /**
     * The contract, written once and used twice: this text goes in the system prompt, and
     * everything below parses exactly what it describes. Keeping them in one file is what
     * stops the schema the model is told about drifting from the schema the code accepts.
     */
    public static final String SCHEMA_INSTRUCTIONS = """
            Reply with one JSON object and nothing else. No prose, no markdown fence.

            {
              "reasoning": "<one sentence on why this action, now>",
              "action": "TAP" | "INPUT" | "SCROLL" | "BACK" | "ASSERT" | "DONE" | "STUCK",
              "nodeId": <the #id from the element list, for TAP, INPUT and ASSERT>,
              "label": "<short human name for the element, for TAP, INPUT and ASSERT>",
              "value": "<text to type, for INPUT>",
              "direction": "UP" | "DOWN"   (for SCROLL),
              "assertKind": "VISIBLE" | "TEXT_EQUALS" | "TEXT_CONTAINS" | "ENABLED"  (for ASSERT),
              "expected": "<expected text, for TEXT_EQUALS and TEXT_CONTAINS>",
              "testCaseStep": <which numbered test case step this works on>,
              "confidence": "HIGH" | "MEDIUM" | "LOW"
            }

            Rules:
            - One action per reply. You will see the screen again before the next one.
            - Refer to elements only by the #id shown in the element list. Never invent coordinates.
            - "label" becomes a variable name in generated code, so make it short and descriptive
              of the element, not of the action: "rewards tab", not "tap rewards".
            - If an element you need is not in the list, SCROLL to look for it before concluding
              anything. The list only holds what is on screen now.
            - If you cannot see a way forward, answer STUCK with a reason. A wrong guess is worse
              than stopping: it produces a test that looks right and checks nothing.
            - Answer DONE only when every step of the test case has actually been carried out.
            """;

    /** Either an action to take, or a sentence to send back to the model. */
    public sealed interface Result {
        record Accepted(RunnerDecision decision) implements Result {}

        /** @param feedback said to the model as the next user turn, in the second person. */
        record Rejected(String feedback) implements Result {}
    }

    /**
     * @param digest the screen the reply was made about, so a node id can be checked against
     *               what the model was actually shown rather than against the live device,
     *               which may have moved on
     */
    public Result parse(String reply, ScreenDigest digest) {
        Optional<JSONObject> json = JsonReply.from(reply);
        if (json.isEmpty()) {
            return new Result.Rejected("That was not JSON I could read. Reply with one JSON "
                    + "object and nothing else — no prose and no markdown fence.");
        }
        JSONObject object = json.get();

        RunnerDecision.Action action;
        try {
            action = RunnerDecision.Action.valueOf(object.optString("action").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return new Result.Rejected("\"" + object.optString("action") + "\" is not an action I can take. "
                    + "Use one of TAP, INPUT, SCROLL, BACK, ASSERT, DONE, STUCK.");
        }

        String reasoning = object.optString("reasoning", "").trim();
        String label = object.optString("label", "").trim();
        String value = object.optString("value", "");
        String expected = object.optString("expected", "").trim();
        Integer nodeId = object.has("nodeId") && !object.isNull("nodeId") ? object.optInt("nodeId") : null;
        Integer testCaseStep = object.has("testCaseStep") && !object.isNull("testCaseStep")
                ? object.optInt("testCaseStep") : null;

        return switch (action) {
            case TAP -> tap(digest, reasoning, nodeId, label, testCaseStep, object);
            case INPUT -> input(digest, reasoning, nodeId, label, value, testCaseStep, object);
            case SCROLL -> scroll(reasoning, object, testCaseStep);
            case BACK -> new Result.Accepted(decision(RunnerDecision.Action.BACK, reasoning,
                    null, null, null, null, null, null, testCaseStep, object));
            case ASSERT -> assertion(digest, reasoning, nodeId, label, expected, testCaseStep, object);
            case DONE, STUCK -> ending(action, reasoning, object, testCaseStep);
        };
    }

    private Result tap(ScreenDigest digest, String reasoning, Integer nodeId, String label,
                       Integer testCaseStep, JSONObject object) {
        if (nodeId == null) return missing("nodeId", "TAP");
        Optional<ScreenElement> element = elementOf(digest, nodeId);
        if (element.isEmpty()) return notOnScreen(nodeId, digest);
        if (label.isBlank()) return missing("label", "TAP");
        if (!element.get().enabled()) {
            // Tapping a disabled control is the failure that looks like success: nothing
            // happens, and the flow records a step that does nothing.
            return new Result.Rejected("Element #" + nodeId + " is disabled, so tapping it will do "
                    + "nothing. Something else has to happen before it can be used.");
        }
        return new Result.Accepted(decision(RunnerDecision.Action.TAP, reasoning, nodeId, label,
                null, null, null, null, testCaseStep, object));
    }

    private Result input(ScreenDigest digest, String reasoning, Integer nodeId, String label,
                         String value, Integer testCaseStep, JSONObject object) {
        if (nodeId == null) return missing("nodeId", "INPUT");
        Optional<ScreenElement> element = elementOf(digest, nodeId);
        if (element.isEmpty()) return notOnScreen(nodeId, digest);
        if (label.isBlank()) return missing("label", "INPUT");
        if (value == null || value.isEmpty()) return missing("value", "INPUT");
        if (!element.get().editable()) {
            return new Result.Rejected("Element #" + nodeId + " is not a text field, so nothing can "
                    + "be typed into it. Fields are marked [input] in the element list.");
        }
        return new Result.Accepted(decision(RunnerDecision.Action.INPUT, reasoning, nodeId, label,
                value, null, null, null, testCaseStep, object));
    }

    private Result scroll(String reasoning, JSONObject object, Integer testCaseStep) {
        String raw = object.optString("direction", "").trim().toUpperCase(Locale.ROOT);
        RunnerDecision.Direction direction;
        try {
            direction = RunnerDecision.Direction.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return new Result.Rejected("SCROLL needs \"direction\" set to UP or DOWN.");
        }
        return new Result.Accepted(decision(RunnerDecision.Action.SCROLL, reasoning, null, null,
                null, direction, null, null, testCaseStep, object));
    }

    private Result assertion(ScreenDigest digest, String reasoning, Integer nodeId, String label,
                             String expected, Integer testCaseStep, JSONObject object) {
        if (nodeId == null) return missing("nodeId", "ASSERT");
        if (elementOf(digest, nodeId).isEmpty()) return notOnScreen(nodeId, digest);

        RunnerDecision.AssertKind kind;
        try {
            kind = RunnerDecision.AssertKind.valueOf(
                    object.optString("assertKind", "").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return new Result.Rejected("ASSERT needs \"assertKind\" set to VISIBLE, TEXT_EQUALS, "
                    + "TEXT_CONTAINS or ENABLED.");
        }
        boolean needsText = kind == RunnerDecision.AssertKind.TEXT_EQUALS
                || kind == RunnerDecision.AssertKind.TEXT_CONTAINS;
        if (needsText && expected.isBlank()) {
            return new Result.Rejected(kind + " needs \"expected\" set to the text you are checking for.");
        }
        // The label is carried for ASSERT too: a check on its own element becomes a field on
        // the generated Locators class, and the model names elements better than a fallback
        // built from whatever text happens to be on them.
        return new Result.Accepted(decision(RunnerDecision.Action.ASSERT, reasoning, nodeId, label,
                null, null, kind, expected, testCaseStep, object));
    }

    private Result ending(RunnerDecision.Action action, String reasoning,
                          JSONObject object, Integer testCaseStep) {
        if (reasoning.isBlank()) {
            // A run that stops without saying why leaves a human to reconstruct it from a
            // half-finished flow, which is the whole thing this is supposed to avoid.
            return new Result.Rejected(action + " needs \"reasoning\" saying why.");
        }
        return new Result.Accepted(decision(action, reasoning, null, null, null, null, null, null,
                testCaseStep, object));
    }

    private Result missing(String field, String action) {
        return new Result.Rejected(action + " needs \"" + field + "\". Send the whole object again with it.");
    }

    private Result notOnScreen(int nodeId, ScreenDigest digest) {
        String highest = digest.elements().isEmpty() ? "none"
                : "#" + digest.elements().get(digest.elements().size() - 1).id();
        return new Result.Rejected("There is no element #" + nodeId + " in the list I gave you "
                + "(the last one is " + highest + "). Pick an id from the list, or SCROLL if what "
                + "you need is not on screen yet.");
    }

    private Optional<ScreenElement> elementOf(ScreenDigest digest, int nodeId) {
        return digest.elements().stream().filter(e -> e.id() == nodeId).findFirst();
    }

    private RunnerDecision decision(RunnerDecision.Action action, String reasoning, Integer nodeId,
                                    String label, String value, RunnerDecision.Direction direction,
                                    RunnerDecision.AssertKind assertKind, String expected,
                                    Integer testCaseStep, JSONObject object) {
        return new RunnerDecision(action, reasoning, nodeId, label, value, direction, assertKind,
                expected, testCaseStep, confidenceOf(object));
    }

    /** An unreadable or absent confidence is treated as LOW, which only ever makes the runner more careful. */
    private RunnerDecision.Confidence confidenceOf(JSONObject object) {
        try {
            return RunnerDecision.Confidence.valueOf(
                    object.optString("confidence", "").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RunnerDecision.Confidence.LOW;
        }
    }

}
