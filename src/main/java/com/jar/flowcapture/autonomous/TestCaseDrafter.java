package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.bifrost.BifrostClient;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Turns a ticket, a PRD paragraph or a sentence into test cases the runner can drive.
 *
 * This is the half of the job a person was still doing by hand. Writing "Open the Rewards tab
 * from the bottom navigation bar" is not hard, but doing it for every case in a release is
 * exactly the work that does not get done — which is why features ship untested rather than
 * badly tested.
 *
 * Deliberately produces several short cases rather than one long one. A twenty-step case that
 * fails at step nineteen tells you almost nothing; four five-step cases tell you which part
 * broke. It also matches how the runner behaves: a long case gives the guardrails more chances
 * to stop a run that was going fine.
 */
@Slf4j
@Service
public class TestCaseDrafter {

    /** Past this, a case has stopped being a test and become a session. */
    public static final int MAX_STEPS_PER_CASE = 12;
    public static final int MAX_CASES = 6;
    private static final int RESPONSE_TOKENS = 2000;

    private final ModelVoice model;

    public TestCaseDrafter(ModelVoice model) {
        this.model = model;
    }

    /**
     * @param name          becomes a Java class name, so it has to survive NameUtils
     * @param preconditions what must already be true, which the runner cannot arrange
     * @param steps         plain imperative sentences, in order
     * @param expected      one per step: what that step should leave on screen, or blank
     * @param covers        the part of the source text this case is for, so a person can check
     *                      the drafting rather than take it on faith
     */
    public record Draft(String name, List<String> preconditions, List<String> steps,
                        List<String> expected, String covers) {

        public RunnerTestCase toTestCase() {
            return new RunnerTestCase(name, preconditions, steps, expected);
        }
    }

    public sealed interface Result {
        record Drafted(List<Draft> cases) implements Result {}

        record Failed(String message) implements Result {}
    }

    public Result draft(String sourceText) {
        if (sourceText == null || sourceText.isBlank()) {
            return new Result.Failed("There is nothing to read — paste a ticket, a PRD section or a sentence.");
        }
        if (!model.isAvailable()) {
            return new Result.Failed("No model is configured — set flow-capture.bifrost.enabled and an API key.");
        }

        String reply;
        try {
            reply = model.respond(systemPrompt(),
                    List.of(BifrostClient.Message.user(userPrompt(sourceText))), RESPONSE_TOKENS);
        } catch (Exception e) {
            log.warn("Drafting test cases failed", e);
            return new Result.Failed("The model could not be reached: " + e.getMessage());
        }

        Optional<JSONObject> json = JsonReply.from(reply);
        if (json.isEmpty()) {
            return new Result.Failed("The model did not answer with JSON that could be read.");
        }
        return readCases(json.get());
    }

    private Result readCases(JSONObject object) {
        JSONArray array = object.optJSONArray("cases");
        if (array == null || array.isEmpty()) {
            // A model that read the text and found nothing testable says so, and that is a
            // real answer rather than a failure — a ticket can be a copy change.
            String why = object.optString("nothingToTest", "").trim();
            return new Result.Failed(why.isBlank()
                    ? "No test cases came back. The text may not describe anything a phone can do."
                    : why);
        }

        List<Draft> cases = new ArrayList<>();
        for (int i = 0; i < array.length() && cases.size() < MAX_CASES; i++) {
            JSONObject one = array.optJSONObject(i);
            if (one == null) continue;

            String name = one.optString("name", "").trim();
            String covers = one.optString("covers", "").trim();
            List<String> steps = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            JSONArray rawSteps = one.optJSONArray("steps");
            if (rawSteps != null) {
                for (int s = 0; s < rawSteps.length() && steps.size() < MAX_STEPS_PER_CASE; s++) {
                    // An object carries its expected result; a bare string is a step with none,
                    // which is how an older reply (or a terse model) writes them.
                    JSONObject structured = rawSteps.optJSONObject(s);
                    String step = structured != null
                            ? structured.optString("action", "").trim()
                            : rawSteps.optString(s, "").trim();
                    if (step.isBlank()) continue;
                    steps.add(step);
                    expected.add(structured != null ? structured.optString("expected", "").trim() : "");
                }
            }
            List<String> preconditions = new ArrayList<>();
            JSONArray rawPreconditions = one.optJSONArray("preconditions");
            if (rawPreconditions != null) {
                for (int s = 0; s < rawPreconditions.length(); s++) {
                    String precondition = rawPreconditions.optString(s, "").trim();
                    if (!precondition.isBlank()) preconditions.add(precondition);
                }
            }
            // Silently dropped rather than reported: one malformed case among five is not
            // worth making a person re-read a ticket, and the rest are still usable.
            if (name.isBlank() || steps.isEmpty()) continue;
            cases.add(new Draft(name, List.copyOf(preconditions), List.copyOf(steps),
                    List.copyOf(expected), covers));
        }

        return cases.isEmpty()
                ? new Result.Failed("The cases that came back had no usable name or steps.")
                : new Result.Drafted(cases);
    }

    private String systemPrompt() {
        return """
                You write test cases for the Jar Android app, a gold-savings app used in India.

                Each case is driven on a real phone by an agent that can only tap, type, scroll,
                press back and check that something is on screen. It starts from wherever the
                phone already is, usually the home screen.

                Write steps the way you would tell a new colleague what to do, one action each:
                  Open the Rewards tab from the bottom navigation bar
                  Enter 500 in the amount field
                  Tap Proceed

                Give a step an "expected" result when it should visibly change something, saying
                what will be on screen afterwards:
                  "The Rewards header is visible"
                  "The Proceed button is enabled"
                  "The amount field reads 500"
                The agent must check every expected result on screen before the case can pass,
                so each one is a real assertion. Leave "expected" empty for a step that only
                gets somewhere; do not invent one to fill the field.

                Rules:
                - Each step is one action. "Open rewards and collect the coin" is two steps.
                - Say what to look for, not what to click on screen coordinates. Never mention
                  resource ids, XPaths or pixel positions.
                - The last step of every case has an expected result, so a passing run means
                  something.
                - An expected result names one thing on one screen: a piece of text, a button, a
                  header. Never two things ("the sheet opens and shows the balance"), never a
                  feeling ("loads quickly"), never something off screen.
                - "preconditions" are what must already be true that the agent cannot arrange
                  itself: a logged-in account, a gold balance, a KYC status. Leave it empty when
                  starting from the home screen is enough.
                - Keep a case under %d steps. Split a longer journey into several cases: a case
                  that fails at step eleven tells nobody which part broke.
                - Write at most %d cases. Prefer the ones that would actually catch a regression
                  over exhaustive coverage of every path.
                - Only cases a phone can carry out alone. No cases needing a second device, a
                  support agent, a bank's OTP, or money actually leaving an account.
                - The agent has no memory of values and cannot do arithmetic. Never write a step
                  that notes a number and a later step that compares against it ("note the
                  balance" ... "check it is 10 lower"). Each check must be answerable by looking
                  at the screen in front of it: that something is visible, is enabled, or reads
                  a particular text. If a case only makes sense as a before-and-after
                  comparison, leave it out and cover what is checkable instead.
                - The "name" becomes a Java class name: short, PascalCase-able, no punctuation.

                Reply with one JSON object and nothing else:

                {
                  "cases": [
                    {
                      "name": "RewardsCoinCollect",
                      "preconditions": ["Logged in with at least one uncollected coin"],
                      "steps": [
                        {"action": "Open the Rewards tab from the bottom navigation bar",
                         "expected": "The Rewards header is visible"},
                        {"action": "Swipe the coin to collect it", "expected": "..."}
                      ],
                      "covers": "which part of the text this case is for"
                    }
                  ]
                }

                If the text describes nothing a phone can be driven through — a copy change, a
                backend fix, a design tweak — reply with {"cases": [], "nothingToTest": "why"}.
                """.formatted(MAX_STEPS_PER_CASE, MAX_CASES);
    }

    private String userPrompt(String sourceText) {
        return """
                Write test cases for this.

                ---
                %s
                ---
                """.formatted(sourceText.strip());
    }
}
