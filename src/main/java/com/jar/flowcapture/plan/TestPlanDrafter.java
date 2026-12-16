package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.JsonReply;
import com.jar.flowcapture.autonomous.ModelVoice;
import com.jar.flowcapture.bifrost.BifrostClient;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Drafts a test plan from a PRD and its Figma design, in two passes.
 *
 * Reading first, writing second. The first pass looks at everything — the PRD's text, the
 * pages that are only pictures, every Figma screen — and returns a numbered list of
 * requirements and the questions the PRD leaves open. The second writes cases for a few
 * requirements at a time, from text only.
 *
 * Two passes because one cannot do both well: a single reply that has to hold every
 * requirement and twenty-odd cases runs out of room, and cases written in one breath quietly
 * skip whatever came last. Writing per group of requirements makes each requirement somebody's
 * job. The pictures go only into the first pass, where they are needed to see what exists;
 * the copy that cases quote is in the text the second pass gets.
 */
@Slf4j
@Service
public class TestPlanDrafter {

    static final int REQUIREMENTS_PER_PASS = 4;
    static final int MAX_REQUIREMENTS = 40;
    static final int MAX_STEPS_PER_CASE = 12;
    /**
     * The requirements reply is at most MAX_REQUIREMENTS short objects plus questions, well
     * under this; the headroom is for a model that writes long notes. A reply cut off here is
     * unreadable JSON, so the limit errs high.
     */
    private static final int READ_TOKENS = 14000;
    /**
     * Medium: on the Buy Gold PRD with 39 screens, the default effort thought silently for 75
     * seconds and used 11k of 14k tokens before answering, so the answer was cut off; medium
     * answered completely in under 30 seconds and raised more open questions than low.
     */
    static final String EFFORT = "medium";
    /** The model is asked for MAX_REQUIREMENTS; a few over is kept rather than dropped. */
    static final int KEEP_REQUIREMENTS = MAX_REQUIREMENTS + 20;
    private static final int WRITE_TOKENS = 10000;

    private final ModelVoice model;

    public TestPlanDrafter(ModelVoice model) {
        this.model = model;
    }

    public boolean isAvailable() {
        return model.isAvailable();
    }

    /**
     * Fills in the plan's requirements, open questions and cases.
     *
     * @param progress told what is happening, for a page that is polling
     * @throws IllegalStateException when the model cannot be reached or answers with nothing usable
     */
    public void draft(TestPlan plan, PrdDocument prd, FigmaDesign design, Consumer<String> progress) {
        if (!model.isAvailable()) {
            throw new IllegalStateException("No model is configured — set flow-capture.bifrost.enabled and an API key.");
        }
        progress.accept("Reading the PRD" + (design == null ? "" : " and " + design.screens().size() + " Figma screens"));
        readRequirements(plan, prd, design);

        List<TestPlan.Requirement> testable = plan.getRequirements().stream()
                .filter(TestPlan.Requirement::isTestable).toList();
        List<TestPlan.PlanCase> cases = new ArrayList<>();
        for (int from = 0; from < testable.size(); from += REQUIREMENTS_PER_PASS) {
            List<TestPlan.Requirement> group = testable.subList(from, Math.min(from + REQUIREMENTS_PER_PASS, testable.size()));
            progress.accept("Writing cases for " + group.stream().map(TestPlan.Requirement::getId).toList()
                    + " (" + Math.min(from + REQUIREMENTS_PER_PASS, testable.size()) + " of " + testable.size() + ")");
            cases.addAll(writeCases(plan, group, prd, design));
        }
        numberAndName(cases);
        plan.setCases(cases);
    }

    // --- pass 1: read --------------------------------------------------------------------

    void readRequirements(TestPlan plan, PrdDocument prd, FigmaDesign design) {
        List<BifrostClient.Attachment> pictures = new ArrayList<>();
        for (PrdDocument.Page page : prd.pages()) {
            if (page.hasImage()) pictures.add(new BifrostClient.Attachment("PRD page " + page.number(), page.imageBase64()));
        }
        if (design != null) {
            for (FigmaDesign.Screen screen : design.screens()) {
                if (screen.imageBase64() != null) {
                    pictures.add(new BifrostClient.Attachment("Figma screen: " + screen.name(), screen.imageBase64()));
                }
            }
        }
        String text = """
                The PRD%s:
                ---
                %s
                ---
                %s
                Read all of it, then reply with the requirements and open questions.
                """.formatted(prd.name() == null ? "" : " (" + prd.name() + ")", prd.asText(),
                design == null ? "" : "\nThe Figma design \"" + design.name() + "\", every piece of copy per screen:\n---\n"
                        + design.asText() + "\n---\n");

        JSONObject json = ask(READ_SYSTEM, BifrostClient.Message.userWithAttachments(text, pictures), READ_TOKENS);
        if (json.optString("title", "").isBlank() == false && (plan.getTitle() == null || plan.getTitle().isBlank())) {
            plan.setTitle(json.optString("title").trim());
        }
        List<TestPlan.Requirement> requirements = new ArrayList<>();
        JSONArray raw = json.optJSONArray("requirements");
        int dropped = 0;
        for (int i = 0; raw != null && i < raw.length(); i++) {
            JSONObject one = raw.optJSONObject(i);
            if (one == null || one.optString("text", "").isBlank()) continue;
            if (requirements.size() >= KEEP_REQUIREMENTS) {
                dropped++;
                continue;
            }
            TestPlan.Requirement requirement = new TestPlan.Requirement();
            requirement.setId("R" + (requirements.size() + 1));
            requirement.setText(one.optString("text").trim());
            requirement.setSource(one.optString("source", "").trim());
            requirement.setTestable(one.optBoolean("testable", true));
            requirement.setNote(one.optString("note", "").trim());
            requirements.add(requirement);
        }
        if (requirements.isEmpty()) {
            throw new IllegalStateException("The model found no requirements in that PRD.");
        }
        plan.setRequirements(requirements);
        plan.setOpenQuestions(strings(json.optJSONArray("openQuestions")));
        if (dropped > 0) {
            plan.getNotes().add("The model listed " + dropped + " more requirement(s) than a plan keeps ("
                    + KEEP_REQUIREMENTS + "); those were not kept and have no cases. Split the PRD, or draft "
                    + "the plan from fewer Figma sections.");
        }
    }

    // --- pass 2: write -------------------------------------------------------------------

    List<TestPlan.PlanCase> writeCases(TestPlan plan, List<TestPlan.Requirement> group, PrdDocument prd, FigmaDesign design) {
        StringBuilder all = new StringBuilder();
        for (TestPlan.Requirement r : plan.getRequirements()) {
            all.append(r.getId()).append(": ").append(r.getText()).append('\n');
        }
        StringBuilder mine = new StringBuilder();
        for (TestPlan.Requirement r : group) {
            mine.append(r.getId()).append(": ").append(r.getText())
                    .append(r.getSource().isBlank() ? "" : " [" + r.getSource() + "]").append('\n');
        }
        String text = """
                Feature: %s
                How a tester reaches it from the home screen: %s

                Every requirement in the plan, for context:
                %s
                Write cases ONLY for these:
                %s
                The PRD:
                ---
                %s
                ---
                %s""".formatted(plan.getTitle(),
                plan.getEntryPath() == null || plan.getEntryPath().isBlank()
                        ? "not given — start each case by opening the feature the way the PRD or the design suggests"
                        : plan.getEntryPath(),
                all, mine, prd.asText(),
                design == null ? "" : "The copy of each Figma screen, to quote in expected results:\n---\n"
                        + design.asText() + "\n---\n");

        JSONObject json = ask(WRITE_SYSTEM.formatted(MAX_STEPS_PER_CASE),
                BifrostClient.Message.user(text), WRITE_TOKENS);
        Set<String> allowed = new HashSet<>();
        group.forEach(r -> allowed.add(r.getId()));
        plan.getRequirements().forEach(r -> allowed.add(r.getId()));
        return readCases(json.optJSONArray("cases"), allowed);
    }

    static List<TestPlan.PlanCase> readCases(JSONArray array, Set<String> knownRequirements) {
        List<TestPlan.PlanCase> cases = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject one = array.optJSONObject(i);
            if (one == null) continue;
            TestPlan.PlanCase c = new TestPlan.PlanCase();
            c.setName(one.optString("name", "").trim());
            c.setScreen(one.optString("screen", "").trim());
            c.setKindReason(one.optString("kindReason", "").trim());
            try {
                c.setKind(TestPlan.PlanCase.Kind.valueOf(one.optString("kind", "AUTOMATE").trim().toUpperCase()));
            } catch (IllegalArgumentException e) {
                c.setKind(TestPlan.PlanCase.Kind.MANUAL);
                c.setKindReason("The draft gave no clear kind; marked manual until a person decides.");
            }
            // Only requirement ids that exist: a case "covering" R44 of a 12-requirement plan
            // would make the coverage view lie.
            c.setCovers(strings(one.optJSONArray("covers")).stream().filter(knownRequirements::contains).toList());
            c.setPreconditions(strings(one.optJSONArray("preconditions")));

            JSONObject mock = one.optJSONObject("paymentMock");
            if (mock != null) {
                TestPlan.PaymentMock parsed = TestPlan.PaymentMock.of(mock.optString("autoPay", null), mock.optString("manualPay", null));
                if (parsed == null) {
                    // A status the repo's enum does not have cannot be set; the case is kept for a
                    // person to fix rather than run against a real payment.
                    c.setKind(TestPlan.PlanCase.Kind.MANUAL);
                    c.setKindReason("Its payment mock status is not one of " + TestPlan.PaymentMock.STATUSES + ".");
                } else {
                    c.setPaymentMock(parsed);
                }
            }

            List<String> steps = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            JSONArray raw = one.optJSONArray("steps");
            for (int s = 0; raw != null && s < raw.length() && steps.size() < MAX_STEPS_PER_CASE; s++) {
                JSONObject step = raw.optJSONObject(s);
                String action = step != null ? step.optString("action", "").trim() : raw.optString(s, "").trim();
                if (action.isBlank()) continue;
                steps.add(action);
                expected.add(step != null ? step.optString("expected", "").trim() : "");
            }
            c.setSteps(steps);
            c.setExpected(expected);
            if (c.getName().isBlank() || steps.isEmpty()) continue;
            cases.add(c);
        }
        return cases;
    }

    /** C1, C2, ...; and names made unique, since each becomes a Java class. */
    static void numberAndName(List<TestPlan.PlanCase> cases) {
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            TestPlan.PlanCase c = cases.get(i);
            c.setId("C" + (i + 1));
            String base = c.getName().replaceAll("[^A-Za-z0-9]", "");
            if (base.isEmpty()) base = "Case";
            if (!Character.isLetter(base.charAt(0))) base = "Case" + base;
            int n = seen.merge(base.toLowerCase(), 1, Integer::sum);
            c.setName(n == 1 ? base : base + n);
        }
    }

    private JSONObject ask(String system, BifrostClient.Message message, int tokens) {
        String reply;
        try {
            reply = model.respond(system, List.of(message), tokens, EFFORT);
        } catch (Exception e) {
            log.warn("Test plan drafting call failed", e);
            throw new IllegalStateException("The model could not be reached: " + e.getMessage(), e);
        }
        return JsonReply.from(reply).orElseThrow(() -> {
            String text = reply == null ? "" : reply.strip();
            log.warn("Unreadable drafting reply ({} chars), ends with: {}", text.length(),
                    text.substring(Math.max(0, text.length() - 300)));
            // A reply that opens an object and never closes it was cut off at the token limit.
            boolean cutOff = text.contains("{") && !text.endsWith("}") && !text.endsWith("```");
            return new IllegalStateException(cutOff
                    ? "The model's answer was cut off before it finished (" + text.length() + " characters). "
                    + "The PRD and design together may be more than one plan can hold; try fewer Figma sections."
                    : "The model did not answer with JSON that could be read.");
        });
    }

    private static List<String> strings(JSONArray array) {
        List<String> out = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            String s = array.optString(i, "").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    // --- prompts -------------------------------------------------------------------------

    static final String READ_SYSTEM = """
            You are a senior QA engineer at Jar, an Indian gold-savings Android app. You are given
            a PRD (its text, and pictures of pages that are mostly images) and, often, the Figma
            screens for the feature. Turn them into a numbered list of requirements a tester can
            check, and the questions the PRD leaves open.

            List at most %d requirements. When the design shows the same state in two variants
            (Version A and Version B), that is one requirement unless the variants behave
            differently; say which variant in "source" if only one shows it.

            A requirement is one checkable behaviour: "An amount below ₹10 shows an inline error
            and disables Buy Now". Split compound sentences. Include the behaviours the pictures
            and Figma screens show that the text does not spell out (a coupon-applied state, an
            error message's wording). Include each row of an edge-case table. A table of values
            (like amount ranges and pill values) is ONE requirement that names the table.

            Mark "testable": false, with a note, for what a phone screen cannot show: analytics
            events and properties, success metrics, backend or experiment configuration. Keep
            them in the list: the plan must show they were seen and why they are not tested.

            Feature flags and experiments (Unleash) are not requirements by themselves; the
            behaviour under each setting is. A part the PRD says is on hold is still listed,
            with "note": "on hold".

            An open question is something the PRD says is undecided or "to be confirmed", or a
            behaviour it contradicts itself on. Do not invent questions to look thorough, and
            never answer one yourself.

            "source" says where it came from: "page 9", "page 4 image", "Figma: <screen name>".

            Reply with one JSON object and nothing else:
            {
              "title": "short feature name",
              "requirements": [
                {"text": "...", "source": "page 9", "testable": true, "note": ""}
              ],
              "openQuestions": ["..."]
            }
            """.formatted(MAX_REQUIREMENTS);

    static final String WRITE_SYSTEM = """
            You write test cases for the Jar Android app, a gold-savings app used in India, from
            requirements a senior QA engineer extracted from a PRD.

            Each AUTOMATE case is driven on a real phone, in the staging app, by an agent that can
            only tap, type, scroll, press back, check what is on screen, and switch into a web
            page. It starts on the home screen. So the first steps of every case get from home
            to the feature, the way the tester's directions say.

            Write steps the way you would tell a new colleague, one action each:
              Tap Buy Gold on the home screen
              Enter 500 in the amount field
              Tap Buy Now
            Give a step an "expected" result when it should visibly change something, naming one
            thing on screen: a text, a button, a header, a state ("Buy Now is disabled"). Quote
            the copy exactly as the Figma screens write it, in double quotes, wherever the
            design has it. Leave "expected" empty for a step that only gets somewhere. The last
            step always has one.

            Rules:
            - At most %d steps per case. Several short cases beat one long one.
            - Never mention resource ids, XPaths or coordinates.
            - The agent cannot remember numbers or do arithmetic. Every check must be answerable
              from the screen in front of it. Leave out before-and-after comparisons.
            - "covers" lists the requirement ids the case checks. Every requirement you were
              given gets at least one case, unless it truly cannot be tested; then still write
              one MANUAL case saying how a person checks it.
            - A table of values: write cases for its boundaries and two or three representative
              rows, not every row, and say which rows in "kindReason".

            "kind":
            - AUTOMATE: the agent can do it alone, checking text and states on screen.
            - MANUAL: a person must judge it: layout, spacing, dimensions, colours, animations,
              transitions, analytics, anything about how it looks rather than what it says.
            - DEFERRED: the requirement is on hold.
            Give a one-line "kindReason" for MANUAL and DEFERRED.

            Preconditions are what a person sets by hand before the run: Unleash experiment
            states ("Unleash: Buy Gold revamp ON"), the account's state ("user has a gold
            balance"), the app's language. Name the experiment as the PRD does. A case that
            depends on a variant says so here.

            Payments are mocked in staging. With the mock on, a pay button goes straight to the
            result screen and no payment app opens. So:
            - Any case whose steps tap a pay button (Buy Now, Pay, Proceed to pay) MUST set
              "paymentMock". Use {"autoPay": "SUCCESS", "manualPay": "SUCCESS"} for the normal
              path. To test a failed or pending payment, set "manualPay" (one-time purchases)
              or "autoPay" (recurring savings) to "FAILED", "FAILURE" or "PENDING".
            - Never write steps for setting the mock; the tool sets it before the case runs.
            - A case that does not reach a pay button has no "paymentMock".

            "name" becomes a Java class name: short, PascalCase, no punctuation, unique.

            Reply with one JSON object and nothing else:
            {
              "cases": [
                {
                  "name": "BuyGoldBelowMinimumAmount",
                  "covers": ["R3"],
                  "screen": "the Figma screen it is about, or empty",
                  "kind": "AUTOMATE",
                  "kindReason": "",
                  "preconditions": ["Unleash: Buy Gold revamp ON"],
                  "paymentMock": null,
                  "steps": [
                    {"action": "Tap Buy Gold on the home screen", "expected": "The \\"Instant Save\\" header is visible"},
                    {"action": "Enter 5 in the amount field", "expected": "Buy Now is disabled"}
                  ]
                }
              ]
            }
            """;
}
