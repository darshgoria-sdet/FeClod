package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.MethodParam;
import com.jar.flowcapture.catalog.ReusableMethod;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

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
              "action": "TAP" | "INPUT" | "SCROLL" | "BACK" | "ASSERT" | "UTILITY" | "DONE" | "FAIL" | "STUCK",
              "nodeId": <the #id from the element list, for TAP, INPUT and ASSERT>,
              "label": "<short human name for the element, for TAP, INPUT and ASSERT>",
              "value": "<text to type, for INPUT>",
              "direction": "UP" | "DOWN"   (for SCROLL),
              "assertKind": "VISIBLE" | "TEXT_EQUALS" | "TEXT_CONTAINS" | "ENABLED"  (for ASSERT),
              "expected": "<expected text, for TEXT_EQUALS and TEXT_CONTAINS>",
              "method": "<a reusable method's name from the list below, for UTILITY>",
              "args": { "<argument>": <#id, or "visible text" for an element not on screen yet> }  (for UTILITY),
              "testCaseStep": <which numbered test case step this works on; always set it>,
              "stepDone": true | false   (true when this action is the last one that step needs),
              "confidence": "HIGH" | "MEDIUM" | "LOW"
            }

            Rules:
            - One action per reply. You will see the screen again before the next one.
            - Refer to elements only by the #id shown in the element list. Never invent coordinates.
            - "label" becomes a variable name in generated code, so make it short and descriptive
              of the element, not of the action: "rewards tab", not "tap rewards".
            - If an element you need is not in the list, it may be off screen. If you know its text,
              UTILITY SCROLL_DOWN_UNTIL_VISIBLE finds it in one action; otherwise SCROLL to look.
              The list only holds what is on screen now.
            - If you cannot see a way forward, answer STUCK with a reason. A wrong guess is worse
              than stopping: it produces a test that looks right and checks nothing.
            - When a step has an "Expected:" result, check it with ASSERT as soon as that step is
              done, on the element that shows it, with "testCaseStep" set to that step. Use
              TEXT_EQUALS or TEXT_CONTAINS only for the element's own text; for words that are
              not its text, ASSERT VISIBLE on the element that carries them.
            - Text in quotes in an expected result is the copy the screen should show (capitals
              aside): check the element that shows it. When the app shows the same thing in
              slightly different words ("INSTANT SAVING" where "Instant Save" is expected), still
              ASSERT on that element: it is recorded as a soft failure (a copy difference) and
              you carry on. Do not answer FAIL for wording alone. A wrong number or a missing
              element is not wording: that is FAIL.
            - Answer DONE only when every step has actually been carried out and every expected
              result is marked [checked]. DONE is refused while any is unchecked.
            - Answer FAIL, with "testCaseStep" and a "reasoning" saying what was expected and what
              the screen shows instead, when you reached a step and the app visibly did not do
              what it expects. That is the result the test exists to find, not a failure of
              yours. STUCK is for when you cannot find the way; FAIL is for when the app is wrong.
            - Something not on screen may be below or above it. Before a FAIL is accepted, the
              screen is scrolled down to the end and back up for you, and you are told what was
              further down; if what you need is there, scroll to it and carry on.
            """;

    private final MethodCatalogService catalog;

    public DecisionParser(MethodCatalogService catalog) {
        this.catalog = catalog;
    }

    /**
     * The methods the model may call, rendered for the system prompt.
     *
     * Beside the parser for the same reason SCHEMA_INSTRUCTIONS is: what the model is told it
     * may call and what the parser accepts come from one list, so they cannot drift apart.
     */
    public String utilityInstructions() {
        StringBuilder out = new StringBuilder("""
                Reusable methods, for "action": "UTILITY". These are the repo's own helpers: a step
                recorded with one makes the generated test call that helper instead of repeating its
                logic, so use one whenever it fits. Arguments marked #id take an element from the
                list; arguments marked "visible text" take the words of an element not on screen yet.
                """);
        for (ReusableMethod method : catalog.forAutopilot()) {
            out.append("- ").append(method.getKind()).append("(")
                    .append(suppliedParams(method).stream()
                            .map(p -> p.getName() + (p.isOffScreen() ? ": \"visible text\"" : ": #id"))
                            .collect(Collectors.joining(", ")))
                    .append(") — ").append(descriptionOf(method)).append("\n");
        }
        return out.toString();
    }

    /** Called by the autopilot, closing the app is a restart: the runner opens it again itself. */
    private static String descriptionOf(ReusableMethod method) {
        return method.getKind() == ReusableMethod.Kind.CLOSE_APP
                ? "Closes the app and opens it again. Only for a step that says to restart, relaunch or kill the app"
                : method.getHumanDescription();
    }

    /** Any catalogued method, including the ones the model may not call itself. */
    public Optional<ReusableMethod> catalogMethod(ReusableMethod.Kind kind) {
        return catalog.byKind(kind.name());
    }

    public Optional<ReusableMethod> autopilotMethod(ReusableMethod.Kind kind) {
        return catalog.forAutopilot().stream().filter(m -> m.getKind() == kind).findFirst();
    }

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
                    + "Use one of " + Arrays.stream(RunnerDecision.Action.values()).map(Enum::name)
                    .collect(Collectors.joining(", ")) + ".");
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
            case UTILITY -> utility(digest, reasoning, testCaseStep, object);
            case DONE, STUCK, FAIL -> ending(action, reasoning, object, testCaseStep);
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

    /**
     * A call to one of the repo's helpers, with every argument checked before anything runs.
     *
     * An on-screen argument must name an element the model was actually shown, exactly as TAP's
     * nodeId must. An off-screen one is words to look for, because a target below the fold has
     * no #id — that is the whole reason scrollUntilElementFound exists. An argument the method
     * does not take is refused rather than ignored: a model sending one has misunderstood the
     * method, and saying so is cheaper than recording a call that does something else.
     */
    private Result utility(ScreenDigest digest, String reasoning, Integer testCaseStep, JSONObject object) {
        String name = object.optString("method", "").trim().toUpperCase(Locale.ROOT);
        if (name.isBlank()) return missing("method", "UTILITY");
        Optional<ReusableMethod> found = catalog.forAutopilot().stream()
                .filter(m -> m.getKind().name().equals(name)).findFirst();
        if (found.isEmpty()) {
            return new Result.Rejected("\"" + name + "\" is not a method you can call. Use one of: "
                    + catalog.forAutopilot().stream().map(m -> m.getKind().name())
                    .collect(Collectors.joining(", ")) + ".");
        }
        ReusableMethod method = found.get();
        JSONObject args = object.optJSONObject("args");
        if (args == null) args = new JSONObject();

        Map<String, Integer> onScreen = new LinkedHashMap<>();
        Map<String, String> offScreen = new LinkedHashMap<>();
        List<String> takes = new ArrayList<>();
        for (MethodParam param : suppliedParams(method)) {
            takes.add(param.getName());
            if (param.getKind() != MethodParam.Kind.ELEMENT) {
                // forAutopilot only lists element-taking methods; this is the guard for the day
                // someone adds one that is not, so it fails loudly instead of recording junk.
                return new Result.Rejected(name + " takes an argument the autopilot cannot supply yet.");
            }
            Object raw = args.opt(param.getName());
            if (param.isOffScreen()) {
                if (!(raw instanceof String text) || text.isBlank()) {
                    return new Result.Rejected(name + " needs \"args\": {\"" + param.getName()
                            + "\": \"<the visible text of the element to look for>\"}. It is not on "
                            + "screen yet, so it has no #id — name it by what it says.");
                }
                offScreen.put(param.getName(), text.trim());
            } else {
                Integer id = idOf(raw);
                if (id == null) {
                    return new Result.Rejected(name + " needs \"args\": {\"" + param.getName()
                            + "\": <the #id of that element in the list>}.");
                }
                if (elementOf(digest, id).isEmpty()) return notOnScreen(id, digest);
                onScreen.put(param.getName(), id);
            }
        }
        for (String key : args.keySet()) {
            if (!takes.contains(key)) {
                return new Result.Rejected(name + (takes.isEmpty() ? " takes no arguments" : " takes only " + takes)
                        + ", not \"" + key + "\".");
            }
        }

        var call = new RunnerDecision.UtilityCall(method,
                Collections.unmodifiableMap(onScreen), Collections.unmodifiableMap(offScreen),
                catalog.canLeaveTheScreenUnchanged(method.getKind()));
        return new Result.Accepted(decision(RunnerDecision.Action.UTILITY, reasoning, null, null, null,
                null, null, null, testCaseStep, object, call));
    }

    /** The arguments the model fills in: none, for a method whose argument the tool supplies itself. */
    private static List<MethodParam> suppliedParams(ReusableMethod method) {
        return method.isAutoResolvedArgs() || method.getParams() == null ? List.of() : method.getParams();
    }

    /** An element id as a number, or as "12" / "#12" — the list prints them with the hash. */
    private static Integer idOf(Object raw) {
        if (raw instanceof Number number) return number.intValue();
        if (raw instanceof String text && text.trim().matches("#?\\d+")) {
            return Integer.parseInt(text.trim().replace("#", ""));
        }
        return null;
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
        return decision(action, reasoning, nodeId, label, value, direction, assertKind, expected,
                testCaseStep, object, null);
    }

    private RunnerDecision decision(RunnerDecision.Action action, String reasoning, Integer nodeId,
                                    String label, String value, RunnerDecision.Direction direction,
                                    RunnerDecision.AssertKind assertKind, String expected,
                                    Integer testCaseStep, JSONObject object,
                                    RunnerDecision.UtilityCall utility) {
        return new RunnerDecision(action, reasoning, nodeId, label, value, direction, assertKind,
                expected, testCaseStep, confidenceOf(object), utility, object.optBoolean("stepDone", false));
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
