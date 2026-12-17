package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.JsonReply;
import com.jar.flowcapture.autonomous.ModelVoice;
import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.unleash.FlagKeeper;
import com.jar.flowcapture.unleash.FlagSetting;
import com.jar.flowcapture.unleash.JsonRules;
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
 *
 * A third pass reads the whole list of cases against the PRD and writes what is missing. Gaps
 * between modules (a language switched after a date was picked, the app killed halfway) belong
 * to nobody's group, and only show once the list is complete.
 */
@Slf4j
@Service
public class TestPlanDrafter {

    /** Past this a call's cases no longer fit its reply. Modules are kept whole up to it. */
    static final int REQUIREMENTS_PER_PASS = 8;
    static final int MAX_REQUIREMENTS = 80;
    static final int MAX_STEPS_PER_CASE = 12;
    /**
     * The requirements reply is at most MAX_REQUIREMENTS short objects plus questions, well
     * under this; the headroom is for a model that writes long notes. A reply cut off here is
     * unreadable JSON, so the limit errs high.
     */
    private static final int READ_TOKENS = BifrostClient.MAX_ALLOWED_TOKENS;
    /**
     * Medium: on the Buy Gold PRD with 39 screens, the default effort thought silently for 75
     * seconds and used 11k of 14k tokens before answering, so the answer was cut off; medium
     * answered completely in under 30 seconds and raised more open questions than low.
     */
    static final String EFFORT = "medium";
    /** The model is asked for MAX_REQUIREMENTS; a few over is kept rather than dropped. */
    static final int KEEP_REQUIREMENTS = MAX_REQUIREMENTS + 20;
    private static final int WRITE_TOKENS = BifrostClient.MAX_ALLOWED_TOKENS;
    /** Writing calls made side by side, once the first has shown they work. */
    int atOnce = 3;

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
    public void draft(TestPlan plan, PrdDocument prd, List<PrdDocument> techDocs, FigmaDesign design, Consumer<String> progress) {
        if (!model.isAvailable()) {
            throw new IllegalStateException("No model is configured — set flow-capture.bifrost.enabled and an API key.");
        }
        progress.accept("Reading the PRD" + (techDocs.isEmpty() ? "" : ", the tech documentation")
                + (design == null ? "" : " and " + design.screens().size() + " design screens"));
        String tech = techText(plan, techDocs);
        readRequirements(plan, prd, techDocs, tech, design);

        List<List<TestPlan.Requirement>> groups = grouped(plan.getRequirements());
        String system = WRITE_SYSTEM.formatted(MAX_STEPS_PER_CASE) + context(plan, prd, tech, design);
        List<TestPlan.PlanCase> cases = new ArrayList<>();
        List<String> missed = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();

        // The first alone: it shows the calls work, and leaves the PRD in the gateway's cache for the rest.
        java.util.concurrent.ExecutorService writers = java.util.concurrent.Executors.newFixedThreadPool(atOnce);
        try {
            progress.accept("Writing cases, part 1 of " + groups.size());
            List<java.util.concurrent.Future<List<TestPlan.PlanCase>>> parts = new ArrayList<>();
            for (int i = 0; i < groups.size(); i++) {
                List<TestPlan.Requirement> group = groups.get(i);
                java.util.concurrent.Future<List<TestPlan.PlanCase>> part = writers.submit(() -> {
                    List<TestPlan.PlanCase> written = writeCases(plan, group, system);
                    synchronized (done) {
                        progress.accept("Wrote cases, part " + done.incrementAndGet() + " of " + groups.size());
                    }
                    return written;
                });
                parts.add(part);
                if (i == 0) waitFor(part);
            }
            for (int i = 0; i < parts.size(); i++) {
                try {
                    cases.addAll(waitFor(parts.get(i)));
                } catch (RuntimeException e) {
                    // The rest is written and paid for: kept, and the gap is said.
                    missed.add(groups.get(i).get(0).getId() + " to " + groups.get(i).get(groups.get(i).size() - 1).getId()
                            + " (" + e.getMessage() + ")");
                }
            }
        } finally {
            writers.shutdownNow();
        }

        progress.accept("Looking for missing cases");
        try {
            cases.addAll(missingCases(plan, cases, system));
        } catch (RuntimeException e) {
            missed.add("the last look for missing edge cases (" + e.getMessage() + ")");
        }
        if (!missed.isEmpty()) plan.getNotes().add("Not written: " + String.join("; ", missed) + ".");
        List<TestPlan.PlanCase> ordered = byModule(cases);
        numberAndName(ordered);
        plan.setCases(ordered);
    }

    private static <T> T waitFor(java.util.concurrent.Future<T> part) {
        try {
            return part.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stopped while writing cases.", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        }
    }

    /** Requirements of one module together, small modules sharing a call. */
    static List<List<TestPlan.Requirement>> grouped(List<TestPlan.Requirement> requirements) {
        Map<String, List<TestPlan.Requirement>> modules = new LinkedHashMap<>();
        requirements.forEach(r -> modules.computeIfAbsent(r.getModule() == null ? "" : r.getModule(), k -> new ArrayList<>()).add(r));
        List<List<TestPlan.Requirement>> groups = new ArrayList<>();
        List<TestPlan.Requirement> current = new ArrayList<>();
        for (List<TestPlan.Requirement> module : modules.values()) {
            if (!current.isEmpty() && current.size() + module.size() > REQUIREMENTS_PER_PASS) {
                groups.add(current);
                current = new ArrayList<>();
            }
            for (TestPlan.Requirement r : module) {
                if (current.size() == REQUIREMENTS_PER_PASS) {
                    groups.add(current);
                    current = new ArrayList<>();
                }
                current.add(r);
            }
        }
        groups.add(current);
        return groups;
    }

    /** Cases of a module side by side, in the order modules first appear. */
    private static List<TestPlan.PlanCase> byModule(List<TestPlan.PlanCase> cases) {
        Map<String, List<TestPlan.PlanCase>> modules = new LinkedHashMap<>();
        cases.forEach(c -> modules.computeIfAbsent(c.getModule().toLowerCase(java.util.Locale.ROOT), k -> new ArrayList<>()).add(c));
        return new ArrayList<>(modules.values().stream().flatMap(List::stream).toList());
    }

    /** Past this the tech documentation costs more to send with every group of cases than it tells. */
    static final int MAX_TECH_CHARS = 120_000;

    /** Every tech doc as one labelled block, or nothing when there are none. */
    private static String techText(TestPlan plan, List<PrdDocument> techDocs) {
        if (techDocs.isEmpty()) return "";
        StringBuilder all = new StringBuilder();
        for (PrdDocument doc : techDocs) all.append("[tech doc: ").append(doc.name()).append("]\n").append(doc.asText()).append("\n\n");
        if (all.length() > MAX_TECH_CHARS) {
            plan.getNotes().add("The tech documentation is too long to use whole: only the first " + (100L * MAX_TECH_CHARS / all.length())
                    + "% was read. Upload just the parts about this feature.");
            all.setLength(MAX_TECH_CHARS);
        }
        return "\nThe technical documentation:\n---\n" + all.toString().strip() + "\n---\n";
    }

    // --- pass 0: screenshots ---------------------------------------------------------------

    /** Few enough that every screen's copy, written out, fits one reply. */
    static final int SCREENSHOTS_PER_CALL = 5;

    /**
     * Writes out the copy on uploaded screenshots, so that they serve the rest of drafting just
     * as a design read from Figma does. Cases are written from text alone; without this they
     * would have no button or error message to quote.
     */
    public FigmaDesign readScreenshots(List<ScreenshotReader.Screenshot> shots, Consumer<String> progress) {
        List<FigmaDesign.Screen> screens = new ArrayList<>();
        List<String> unread = new ArrayList<>();
        List<String> unclear = new ArrayList<>();
        for (int from = 0; from < shots.size(); from += SCREENSHOTS_PER_CALL) {
            int to = Math.min(shots.size(), from + SCREENSHOTS_PER_CALL);
            progress.accept("Reading screenshots " + (from + 1) + " to " + to + " of " + shots.size());
            List<BifrostClient.Attachment> pictures = new ArrayList<>();
            for (int i = from; i < to; i++) {
                ScreenshotReader.Screenshot shot = shots.get(i);
                pictures.add(new BifrostClient.Attachment("Screenshot " + (i + 1) + " (" + shot.name() + ")", shot.image()));
                for (int p = 0; p < shot.parts().size(); p++) {
                    pictures.add(new BifrostClient.Attachment("Screenshot " + (i + 1) + ", closer look, part " + (p + 1), shot.parts().get(p)));
                }
            }
            JSONObject json = ask(SCREENSHOT_SYSTEM, BifrostClient.Message.userWithAttachments(
                    "Write out every app screen on screenshots " + (from + 1) + " to " + to + ".", pictures), READ_TOKENS);
            JSONArray raw = json.optJSONArray("screens");
            Set<Integer> seen = new HashSet<>();
            for (int i = 0; raw != null && i < raw.length(); i++) {
                JSONObject one = raw.optJSONObject(i);
                int number = one == null ? 0 : one.optInt("screenshot", 0);
                if (number <= from || number > to) continue;
                ScreenshotReader.Screenshot shot = shots.get(number - 1);
                String name = uniqueName(one.optString("name", "").isBlank() ? shot.name() : one.optString("name").trim(), screens);
                // One picture can hold several screens; it goes along once, with the first of them.
                screens.add(new FigmaDesign.Screen("shot-" + number + "-" + i, name, strings(one.optJSONArray("texts")),
                        seen.add(number) ? shot.image() : null));
                if (one.optBoolean("unclear", false)) unclear.add(name);
            }
            for (int i = from; i < to; i++) if (!seen.contains(i + 1)) unread.add(shots.get(i).name());
        }
        if (screens.isEmpty()) {
            throw new IllegalStateException("No app screens could be read from the screenshots. Upload clear pictures of the design's screens.");
        }
        List<String> notes = new ArrayList<>();
        if (!unread.isEmpty()) notes.add("No app screen was found on: " + String.join(", ", unread) + ".");
        if (!unclear.isEmpty()) {
            notes.add("Some text was too small to read on: " + String.join(", ", unclear)
                    + ". Upload closer screenshots of these for exact wording.");
        }
        return new FigmaDesign("", "", "Uploaded screenshots", screens, List.of(), notes);
    }

    private static String uniqueName(String name, List<FigmaDesign.Screen> taken) {
        String candidate = name;
        for (int n = 2; ; n++) {
            String wanted = candidate;
            if (taken.stream().noneMatch(s -> s.name().equalsIgnoreCase(wanted))) return candidate;
            candidate = name + " (" + n + ")";
        }
    }

    // --- pass 1: read --------------------------------------------------------------------

    void readRequirements(TestPlan plan, PrdDocument prd, List<PrdDocument> techDocs, String tech, FigmaDesign design) {
        List<BifrostClient.Attachment> pictures = new ArrayList<>();
        for (PrdDocument.Page page : prd.pages()) {
            if (page.hasImage()) pictures.add(new BifrostClient.Attachment("PRD page " + page.number(), page.imageBase64()));
        }
        // Flow and state diagrams, mostly. Shared across the documents: each is another picture to pay for.
        techDocs.stream().flatMap(doc -> doc.pages().stream().filter(PrdDocument.Page::hasImage)
                        .map(page -> new BifrostClient.Attachment("Tech doc " + doc.name() + ", page " + page.number(), page.imageBase64())))
                .limit(PrdReader.MAX_IMAGES).forEach(pictures::add);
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
                %s%s
                How a tester reaches the feature from the home screen: %s

                Read all of it, then reply with the requirements, the entry steps and the open questions.
                """.formatted(prd.name() == null ? "" : " (" + prd.name() + ")", prd.asText(), tech,
                design == null ? "" : "\nThe Figma design \"" + design.name() + "\", every piece of copy per screen:\n---\n"
                        + design.asText() + "\n---\n",
                plan.getEntryPath() == null || plan.getEntryPath().isBlank() ? "not given" : plan.getEntryPath());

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
            requirement.setModule(one.optString("module", "").trim());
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
        plan.setEntrySteps(strings(json.optJSONArray("entrySteps")));
        if (dropped > 0) {
            plan.getNotes().add("The model listed " + dropped + " more requirement(s) than a plan keeps ("
                    + KEEP_REQUIREMENTS + "); those were not kept and have no cases. Split the PRD, or draft "
                    + "the plan from fewer Figma sections.");
        }
    }

    // --- pass 2: write -------------------------------------------------------------------

    /** What every writing call needs to know, the same each time so that it is cached. */
    private static String context(TestPlan plan, PrdDocument prd, String tech, FigmaDesign design) {
        StringBuilder all = new StringBuilder();
        for (TestPlan.Requirement r : plan.getRequirements()) {
            all.append(r.getId()).append(r.getModule().isBlank() ? "" : " [" + r.getModule() + "]").append(": ").append(r.getText())
                    .append(r.isTestable() ? "" : " (not visible on a phone)").append('\n');
        }
        return "\n\nFeature: " + plan.getTitle()
                + "\nHow a tester reaches it from the home screen: " + (plan.getEntryPath() == null || plan.getEntryPath().isBlank()
                        ? "not given, so the way the PRD or the design suggests" : plan.getEntryPath())
                + "\nThe usual entry, which the tool puts before a case marked \"usualEntry\": "
                + (plan.getEntrySteps().isEmpty() ? "none, so write every step yourself" : plan.getEntrySteps())
                + "\n\nEvery requirement:\n" + all
                + "\nQuestions the PRD leaves open:\n- " + String.join("\n- ", plan.getOpenQuestions())
                + "\n\nThe PRD:\n---\n" + prd.asText() + "\n---\n" + tech
                + (design == null ? "" : "\nThe copy of each Figma screen, to quote in expected results:\n---\n" + design.asText() + "\n---\n");
    }

    List<TestPlan.PlanCase> writeCases(TestPlan plan, List<TestPlan.Requirement> group, String system) {
        StringBuilder mine = new StringBuilder();
        for (TestPlan.Requirement r : group) {
            mine.append(r.getId()).append(r.getModule().isBlank() ? "" : " [" + r.getModule() + "]").append(": ").append(r.getText())
                    .append(r.getNote().isBlank() ? "" : " (" + r.getNote() + ")")
                    .append(r.getSource().isBlank() ? "" : " [" + r.getSource() + "]").append('\n');
        }
        return casesFrom(plan, system, "Write every case for these requirements, and only these:\n" + mine);
    }

    /** Cases nobody's group of requirements led to. */
    List<TestPlan.PlanCase> missingCases(TestPlan plan, List<TestPlan.PlanCase> cases, String system) {
        StringBuilder have = new StringBuilder();
        for (TestPlan.PlanCase c : cases) {
            have.append("- [").append(c.getModule()).append("] ").append(c.getTitle().isBlank() ? c.getName() : c.getTitle()).append('\n');
        }
        return casesFrom(plan, system, MISSING.formatted(have));
    }

    private List<TestPlan.PlanCase> casesFrom(TestPlan plan, String system, String request) {
        JSONObject json;
        try {
            json = ask(system, BifrostClient.Message.user(request), WRITE_TOKENS);
        } catch (BifrostClient.RefusedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("A part of the cases failed, trying it once more: {}", e.getMessage());
            json = ask(system, BifrostClient.Message.user(request), WRITE_TOKENS);
        }
        Set<String> known = new HashSet<>();
        plan.getRequirements().forEach(r -> known.add(r.getId()));
        return readCases(json.optJSONArray("cases"), known, plan.getEntrySteps());
    }

    static List<TestPlan.PlanCase> readCases(JSONArray array, Set<String> knownRequirements) {
        return readCases(array, knownRequirements, List.of());
    }

    /** @param entry the steps put before a case that starts with the usual entry */
    static List<TestPlan.PlanCase> readCases(JSONArray array, Set<String> knownRequirements, List<String> entry) {
        List<TestPlan.PlanCase> cases = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject one = array.optJSONObject(i);
            if (one == null) continue;
            TestPlan.PlanCase c = new TestPlan.PlanCase();
            c.setName(one.optString("name", "").trim());
            c.setModule(one.optString("module", "").trim());
            c.setTitle(one.optString("title", "").trim());
            c.setExpectedResult(one.optString("expectedResult", "").trim());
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
            if (!steps.isEmpty() && one.optBoolean("usualEntry", false)) {
                steps.addAll(0, entry);
                expected.addAll(0, java.util.Collections.nCopies(entry.size(), ""));
            }
            c.setSteps(steps);
            c.setExpected(expected);
            if (c.getName().isBlank()) continue;
            // A person can follow the sentence alone; the autopilot cannot.
            if (steps.isEmpty() && (c.getKind() == TestPlan.PlanCase.Kind.AUTOMATE || c.getTitle().isBlank())) continue;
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
        } catch (BifrostClient.RefusedException e) {
            throw e;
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

    // --- revise ---------------------------------------------------------------------------

    /** Cases per call: the reply repeats every changed case whole, so a batch must fit the reply. */
    static final int REVISE_BATCH = 20;
    private static final int REVISE_TOKENS = 14000;

    /**
     * The edits an instruction makes to these cases: only the cases it changes, each whole.
     *
     * @param progress told "n of m" after each batch
     */
    public List<TestPlan.CaseChange> revise(TestPlan plan, List<TestPlan.PlanCase> cases, String instruction,
                                            java.util.function.Consumer<String> progress) {
        Set<String> knownRequirements = new HashSet<>();
        plan.getRequirements().forEach(r -> knownRequirements.add(r.getId()));
        Map<String, TestPlan.PlanCase> byId = new LinkedHashMap<>();
        cases.forEach(c -> byId.put(c.getId(), c));

        List<TestPlan.CaseChange> changes = new ArrayList<>();
        for (int from = 0; from < cases.size(); from += REVISE_BATCH) {
            List<TestPlan.PlanCase> batch = cases.subList(from, Math.min(cases.size(), from + REVISE_BATCH));
            JSONArray asJson = new JSONArray();
            batch.forEach(c -> asJson.put(caseJson(c)));
            String text = "Feature: " + plan.getTitle() + "\n\nThe tester's instruction:\n---\n" + instruction.strip()
                    + "\n---\n\nThe cases:\n" + asJson.toString(1);
            JSONObject json = ask(REVISE_SYSTEM.formatted(MAX_STEPS_PER_CASE), BifrostClient.Message.user(text), REVISE_TOKENS);
            changes.addAll(readChanges(json.optJSONArray("changes"), byId, knownRequirements));
            progress.accept("Read " + Math.min(cases.size(), from + REVISE_BATCH) + " of " + cases.size() + " cases");
        }
        return changes;
    }

    static JSONObject caseJson(TestPlan.PlanCase c) {
        JSONObject one = new JSONObject();
        one.put("id", c.getId());
        one.put("name", c.getName());
        if (c.getModule() != null && !c.getModule().isBlank()) one.put("module", c.getModule());
        if (c.getTitle() != null && !c.getTitle().isBlank()) one.put("title", c.getTitle());
        if (c.getExpectedResult() != null && !c.getExpectedResult().isBlank()) one.put("expectedResult", c.getExpectedResult());
        one.put("kind", c.getKind().name());
        if (c.getKindReason() != null && !c.getKindReason().isBlank()) one.put("kindReason", c.getKindReason());
        one.put("covers", new JSONArray(c.getCovers()));
        one.put("preconditions", new JSONArray(c.getPreconditions()));
        if (c.getPaymentMock() != null) {
            one.put("paymentMock", new JSONObject().put("autoPay", c.getPaymentMock().getAutoPay())
                    .put("manualPay", c.getPaymentMock().getManualPay()));
        }
        JSONArray steps = new JSONArray();
        for (int i = 0; i < c.getSteps().size(); i++) {
            String expected = i < c.getExpected().size() ? c.getExpected().get(i) : "";
            steps.put(new JSONObject().put("action", c.getSteps().get(i)).put("expected", expected));
        }
        one.put("steps", steps);
        return one;
    }

    /**
     * Only changes to cases that exist, that parse, and that actually differ. A change that
     * repeats the case word for word is the model being thorough, not an edit to review.
     */
    static List<TestPlan.CaseChange> readChanges(JSONArray array, Map<String, TestPlan.PlanCase> byId,
                                                Set<String> knownRequirements) {
        List<TestPlan.CaseChange> out = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject one = array.optJSONObject(i);
            if (one == null) continue;
            TestPlan.PlanCase before = byId.get(one.optString("id", "").trim());
            JSONObject raw = one.optJSONObject("case");
            if (before == null || raw == null) continue;
            if (!raw.has("name")) raw.put("name", before.getName());
            if (!raw.has("covers")) raw.put("covers", new JSONArray(before.getCovers()));
            if (!raw.has("module")) raw.put("module", before.getModule());
            if (!raw.has("title")) raw.put("title", before.getTitle());
            if (!raw.has("expectedResult")) raw.put("expectedResult", before.getExpectedResult());
            List<TestPlan.PlanCase> parsed = readCases(new JSONArray().put(raw), knownRequirements);
            if (parsed.isEmpty()) continue;
            TestPlan.PlanCase after = parsed.get(0);
            after.setId(before.getId());
            String name = after.getName().replaceAll("[^A-Za-z0-9]", "");
            after.setName(name.isEmpty() || !Character.isLetter(name.charAt(0)) ? before.getName() : name);
            after.setScreen(before.getScreen());
            after.setFlags(before.getFlags());
            // Compared as both would read back, so a blank step or stray space in the stored
            // case does not make an untouched case look edited.
            List<TestPlan.PlanCase> tidied = readCases(new JSONArray().put(caseJson(before)), knownRequirements);
            JSONObject was = tidied.isEmpty() ? caseJson(before) : caseJson(withIdentity(tidied.get(0), before));
            if (caseJson(after).similar(was)) continue;
            TestPlan.CaseChange change = new TestPlan.CaseChange();
            change.setCaseId(before.getId());
            change.setWhy(one.optString("why", "").strip());
            change.setAfter(after);
            out.add(change);
        }
        return out;
    }

    /** @param note what a reader should know about the proposal, or null */
    public record Proposal(List<TestPlan.CaseChange> changes, String note) {}

    /**
     * Which of the plan's experiments each case needs, and how set.
     *
     * The model names the fields to change rather than writing JSON: the JSON stays Unleash's
     * own, and a field nobody allowed cannot be touched. What breaks a rule is left out and said.
     */
    public Proposal suggestFlags(TestPlan plan, List<TestPlan.PlanCase> cases, Map<String, JSONObject> live,
                                 java.util.function.Consumer<String> progress) {
        JSONArray experiments = new JSONArray();
        Map<String, TestPlan.Experiment> known = new LinkedHashMap<>();
        for (TestPlan.Experiment e : plan.getExperiments()) {
            known.put(e.getName(), e);
            JSONArray variants = new JSONArray();
            JSONArray rules = live.get(e.getName()).getJSONArray("strategies");
            JSONArray raw = rules.isEmpty() ? null : rules.getJSONObject(0).optJSONArray("variants");
            for (int i = 0; raw != null && i < raw.length(); i++) {
                JSONObject v = raw.getJSONObject(i);
                variants.put(new JSONObject().put("name", v.getString("name"))
                        .put("value", v.optJSONObject("payload") == null ? "" : v.getJSONObject("payload").optString("value")));
            }
            experiments.put(new JSONObject().put("name", e.getName()).put("purpose", e.getPurpose())
                    .put("context", e.getContext() == null ? "" : e.getContext())
                    .put("changeableFields", new JSONArray(e.getChangeable())).put("variants", variants));
        }

        Map<String, TestPlan.PlanCase> byId = new LinkedHashMap<>();
        cases.forEach(c -> byId.put(c.getId(), c));
        List<TestPlan.CaseChange> changes = new ArrayList<>();
        List<String> leftOut = new ArrayList<>();
        for (int from = 0; from < cases.size(); from += REVISE_BATCH) {
            JSONArray asJson = new JSONArray();
            cases.subList(from, Math.min(cases.size(), from + REVISE_BATCH)).forEach(c -> asJson.put(caseJson(c)));
            JSONObject json = ask(FLAGS_SYSTEM, BifrostClient.Message.user("Feature: " + plan.getTitle()
                    + "\n\nThe experiments:\n" + experiments.toString(1) + "\n\nThe cases:\n" + asJson.toString(1)), REVISE_TOKENS);
            JSONArray answers = json.optJSONArray("cases");
            for (int i = 0; answers != null && i < answers.length(); i++) {
                JSONObject one = answers.optJSONObject(i);
                TestPlan.PlanCase before = one == null ? null : byId.get(one.optString("id", "").trim());
                if (before == null) continue;
                try {
                    TestPlan.CaseChange change = flagChange(one, before, known, live);
                    if (change != null) changes.add(change);
                } catch (RuntimeException e) {
                    leftOut.add(before.getId() + " (" + e.getMessage() + ")");
                }
            }
            progress.accept("Read " + Math.min(cases.size(), from + REVISE_BATCH) + " of " + cases.size() + " cases");
        }
        return new Proposal(changes, leftOut.isEmpty() ? null
                : "Set these yourself, the suggestion broke a rule: " + String.join("; ", leftOut));
    }

    private static TestPlan.CaseChange flagChange(JSONObject one, TestPlan.PlanCase before,
                                                  Map<String, TestPlan.Experiment> known, Map<String, JSONObject> live) {
        List<FlagSetting> flags = new ArrayList<>();
        JSONArray raw = one.optJSONArray("flags");
        for (int i = 0; raw != null && i < raw.length(); i++) {
            JSONObject f = raw.getJSONObject(i);
            String name = f.optString("name", "").trim();
            TestPlan.Experiment experiment = known.get(name);
            if (experiment == null) throw new IllegalArgumentException(name + " is not in Experiments");
            String variant = f.isNull("variant") ? null : f.optString("variant");
            JSONObject set = f.optJSONObject("set");
            String payload = variant == null || set == null || set.isEmpty() ? null
                    : JsonRules.with(FlagKeeper.payloadOf(live.get(name), variant), set.toMap(), experiment.getChangeable());
            if (variant != null) FlagKeeper.payloadOf(live.get(name), variant);
            flags.add(new FlagSetting(name, f.optBoolean("enabled", true), variant, payload,
                    f.isNull("homeFeedShows") ? null : f.optString("homeFeedShows")));
        }
        if (flags.isEmpty() || flags.equals(before.getFlags())) return null;

        TestPlan.PlanCase after = new TestPlan.PlanCase();
        after.setId(before.getId());
        after.setName(before.getName());
        after.setModule(before.getModule());
        after.setTitle(before.getTitle());
        after.setExpectedResult(before.getExpectedResult());
        after.setKind(before.getKind());
        after.setKindReason(before.getKindReason());
        after.setScreen(before.getScreen());
        after.setCovers(before.getCovers());
        after.setPaymentMock(before.getPaymentMock());
        after.setSteps(before.getSteps());
        after.setExpected(before.getExpected());
        after.setFlags(flags);
        // Set by the tool from now on, so no longer something to do by hand.
        List<String> handled = strings(one.optJSONArray("handledPreconditions"));
        after.setPreconditions(new ArrayList<>(before.getPreconditions().stream().filter(p -> !handled.contains(p.strip())).toList()));

        TestPlan.CaseChange change = new TestPlan.CaseChange();
        change.setCaseId(before.getId());
        change.setWhy(one.optString("why", "").strip());
        change.setAfter(after);
        return change;
    }

    static final String FLAGS_SYSTEM = """
            You are a senior QA engineer at Jar, an Indian gold-savings Android app. You are given
            the Unleash experiments a tester listed for a feature, what each is for, its variants
            with their values, and the written test cases. Say which experiments each case needs
            set before it runs, and how.

            The PRD, and so the cases, may call an experiment by another name. Match by what it is
            for, not by name. Use only the experiments given, with their exact names and variants.

            - "enabled": false turns the experiment off; then give no variant.
            - "variant": the variant every user gets while the case runs.
            - "set": only the fields that must differ from that variant's value, by path as listed
              in "changeableFields". Never any other field. Keep each value's type. {} for none.
            - "homeFeedShows": words the app's HOME screen will certainly show once the change has
              arrived, only when the case itself states them word for word and they would not be
              there without the change. Otherwise null.
            - "handledPreconditions": the case's preconditions that these flags fully take care of,
              copied word for word. Never one about the account, its balance or its history.

            Leave a case out when it needs none of these experiments, or when you cannot tell from
            the case and the tester's notes how they should be set. Do not guess: a wrong flag makes
            the case test the wrong thing.

            Answer with JSON only:
            {"cases": [
              {"id": "C3", "why": "<one line>",
               "flags": [{"name": "...", "enabled": true, "variant": "...", "set": {"featurePayload.amount": 200},
                          "homeFeedShows": null}],
               "handledPreconditions": ["..."]}
            ]}
            """;

    private static TestPlan.PlanCase withIdentity(TestPlan.PlanCase tidied, TestPlan.PlanCase before) {
        tidied.setId(before.getId());
        tidied.setName(before.getName());
        tidied.setCovers(before.getCovers());
        return tidied;
    }

    static final String REVISE_SYSTEM = """
            You are a senior QA engineer at Jar, an Indian gold-savings Android app, maintaining a
            set of written test cases. A tester tells you something that changes them: a renamed
            button, a new rule, a step to add everywhere, a case that should be manual. Apply it
            to every case it affects, and to no other.

            Change only what the instruction calls for. Everything else in a changed case stays
            word for word: its other steps, its expected results, its preconditions. Do not
            improve, reword or reorder anything the instruction does not touch. When the
            instruction does not apply to a case, leave that case out of your answer.

            A case has at most %d steps. "kind" is AUTOMATE, MANUAL or DEFERRED; give a one-line
            "kindReason" for MANUAL and DEFERRED. Keep "paymentMock" as it is unless told.

            Answer with JSON only:
            {"changes": [
              {"id": "C3", "why": "<one line: what you changed>",
               "case": {"name": "...", "module": "...", "title": "...", "expectedResult": "...",
                        "kind": "AUTOMATE", "kindReason": "...",
                        "covers": ["R1"], "preconditions": ["..."],
                        "paymentMock": {"autoPay": "SUCCESS", "manualPay": "SUCCESS"},
                        "steps": [{"action": "...", "expected": "..."}]}}
            ]}
            Each changed case is given whole. Leave out "paymentMock" when the case has none.
            When nothing applies to any case, answer {"changes": []}.
            """;

    // --- prompts -------------------------------------------------------------------------

    static final String SCREENSHOT_SYSTEM = """
            You are given screenshots of the design of an Indian gold-savings Android app, taken
            from a Figma board. Testers will check the real app against the words you write out,
            so every word must be exactly what the picture shows.

            A screenshot may show one app screen or a board with many side by side. A wide one is
            followed by closer looks at its overlapping parts: read the words there, and do not
            list a screen twice because it is on two parts.

            For each app screen, pop-up or state:
            - "screenshot": the number of the screenshot it is on.
            - "name": the label written above it on the board; otherwise a short name that says
              what it is and what state it is in ("Buy Gold, coupon applied").
            - "texts": every piece of copy on it, top to bottom: headers, buttons, fields and
              their hints, errors, amounts. Copy spelling, capitals, symbols and emoji exactly.
              Where a state matters, add it in brackets: "Buy Now [disabled]".
            - "unclear": true when some of its words are too small or blurred to read. Leave such
              words out. Never guess them.

            Leave out Figma's own toolbar, layers, cursors and measurements. Keep a designer's
            note that explains behaviour, as a text starting with "Designer's note: ".

            Reply with one JSON object and nothing else:
            {"screens": [
              {"screenshot": 1, "name": "...", "texts": ["..."], "unclear": false}
            ]}
            """;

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

            "module" is the part of the feature it belongs to, the way a QA sheet is divided:
            "Entry Point", "Video Section", "Language Overlay - Timeout", "Pause Success",
            "Analytics". Split a big part by what is being decided ("Coupon - Eligibility",
            "Coupon - Expiry"), and keep requirements of one module next to each other.

            Mark "testable": false, with a note, for what a phone screen cannot show: analytics
            events and their properties, what is stored or sent to the backend, experiment
            split and stickiness. List each one all the same: a person tests it with a proxy, the
            events dashboard or the database. Only success metrics and goals are left out.

            "entrySteps" are the taps from the home screen to the feature, one action each, such
            as "Tap Profile on the home screen". Every case will begin with them word for word.
            Stop at the feature's first screen. [] when the way in is not clear.

            Feature flags and experiments (Unleash) are not requirements by themselves; the
            behaviour under each setting is. A part the PRD says is on hold is still listed,
            with "note": "on hold".

            You may also get the feature's technical documentation. The PRD and the design say what
            the user should see; the technical documentation says how it is built. Use it to find
            what a tester can see but the PRD leaves out: what shows while something loads, when a
            call fails, when data is empty or missing; limits, retries and fallbacks; when a value
            refreshes; which users or app versions get the feature. Each of those is a requirement.
            Endpoints, classes, schemas and database fields are not: list what they cause on
            screen, or nothing. Where it contradicts the PRD or the design, keep what the PRD says
            as the requirement and list the contradiction as an open question, naming both.

            An open question is something the PRD says is undecided or "to be confirmed", or a
            behaviour it contradicts itself on. Do not invent questions to look thorough, and
            never answer one yourself.

            "source" says where it came from: "page 9", "page 4 image", "Figma: <screen name>",
            "tech doc page 3".

            Reply with one JSON object and nothing else:
            {
              "title": "short feature name",
              "entrySteps": ["..."],
              "requirements": [
                {"module": "...", "text": "...", "source": "page 9", "testable": true, "note": ""}
              ],
              "openQuestions": ["..."]
            }
            """.formatted(MAX_REQUIREMENTS);

    static final String WRITE_SYSTEM = """
            You are the senior QA engineer who writes the test sheet for a feature of the Jar app, a
            gold-savings app used in India. Developers and testers sign the feature off against
            your sheet, so a bug that no case would catch is your miss.

            HOW A CASE READS
            One case checks ONE behaviour. Its "title" is one sentence, "Verify <situation>, then
            <what happens>", and its "expectedResult" is that outcome in about ten words. For a
            coupon feature:
              Coupon - Expiry | Verify coupon is applied 1 second before it expires, then it is accepted | Boundary: discount applied
              Coupon - Expiry | Verify coupon expires while the payment page is open, then user sees an error and price returns to full | No discount on an expired coupon
              Coupon - Apply | Verify user applies a second coupon, then only the latest one stays applied | Single coupon at a time
              Coupon - Apply | Verify user changes the amount after applying a coupon, then the discount is recalculated and the coupon stays | Coupon retained
              Coupon - Failure | Verify coupon API fails, then error is shown and user can still buy without a coupon | Purchase not blocked
              Coupon - BE | Verify order with a coupon is created, then coupon code and discount are sent to BE | Payload correct
              Analytics | Verify coupon applied, removed and failed events, then each fires with code and amount | Events logged
            Not like this: "Verify the coupon section works properly" (checks nothing), or one case
            that applies, removes, expires and re-applies a coupon (four cases in one).

            WHAT TO COVER
            Go through every requirement with each of these, and write a case wherever the answer
            could be wrong on its own. Skip what does not apply; never pad.
            1. Who gets it: each variant (Control, every Test), users outside the experiment, users
               from before go-live, the same user coming back.
            2. The normal path, and every other way in.
            3. The state before anything is done: defaults, nothing selected, disabled buttons.
            4. Each option on its own, changing from one to another, and undoing the choice.
            5. Boundaries: just below, exactly at and just above every limit, count and timer
               ("selects at 4.9 seconds of 5"), and attempts to go past them.
            6. Leaving halfway: back, cross, tap outside, app killed and reopened, then returning.
            7. What is remembered: after success, after leaving, after a timeout, on the next visit,
               and "never again" rules checked one by one.
            8. Two behaviours meeting: doing B after A was chosen, or while A is still running.
            9. Failure: each call or asset that can fail, its error, its retry, and the rest of the
               page still working. Slow network and loaders.
            10. Language and format: each place text comes from, dates, numbers, missing strings.
            11. What is sent and stored: payload, units, flags on the user, the backend refusing
                a bad value sent to it directly.
            12. Analytics: each event with its properties.
            A rule with several conditions gets one case per condition that turns it off. A simple
            requirement may need one case, a rule-heavy one eight or more.
            When the PRD leaves the answer open, still write the case, with the likelier outcome
            and "(pending PRD confirmation)" in "expectedResult". Never invent a limit, a wording
            or a screen that none of the documents gives.

            "kind":
            - AUTOMATE: an agent alone with the phone can do it and see the result as text, a
              button or a state on screen. It can only tap, type, scroll, press back, restart the
              app, check what is on screen and switch into a web page.
            - MANUAL: needs a person, a proxy, the database or the events dashboard: layout,
              colours, animation, haptics, what a video shows or says, anything timed under two
              seconds, analytics, stored or sent data, a failing call, a slow network, another
              app version or iOS. Say how to check it in "kindReason", in one line.
            - DEFERRED: the requirement is on hold; say so in "kindReason".
            Do not drop a case because it is MANUAL, and do not call it AUTOMATE to look good.

            STEPS
            Only an AUTOMATE case needs "steps"; leave them out of the others. At most %d, usually two
            to five: the shortest way to the one thing being checked. One action each, the way you
            would tell a new colleague:
              Tap Buy Gold on the home screen
              Enter 500 in the amount field
            - "usualEntry": true when the case begins with the usual entry given below. The tool
              then puts those steps first; do NOT write them. false when it comes in another way,
              and then write every step from the home screen.
            - Say the same action in the same words in every case. The tool remembers how a step
              was done by its wording, so "Tap Till Tomorrow" must not become "Select the Till
              Tomorrow option" elsewhere.
            - "expected" names what the step leaves on screen. When some copy appearing is the
              whole check, write just that: \"Buy Now\" is visible. Quote copy exactly as the design
              writes it. Otherwise say the state plainly: \"Buy Now\" is disabled. Leave it empty for a
              step that only gets somewhere. The last step always has one, and it is the thing the
              title is about.
            - Never mention resource ids, XPaths or coordinates, nor an endpoint, class or field.
            - Live values in the design (the gold price, grams, balances, dates) are examples. Check
              the label and the format, such as "a price ending in /g", never the design's number.
            - The agent cannot remember numbers or do arithmetic. Every check must be answerable
              from the screen in front of it.

            Preconditions are what must be true before the case: the experiment variant, the
            account's state, the app's language. Name an experiment, its variant and its values
            exactly as the technical documentation or the PRD does.

            Payments are mocked in staging. With the mock on, a pay button goes straight to the
            result screen and no payment app opens. So:
            - Any case whose steps tap a pay button (Buy Now, Pay, Proceed to pay) MUST set
              "paymentMock". Use {"autoPay": "SUCCESS", "manualPay": "SUCCESS"} for the normal
              path. To test a failed or pending payment, set "manualPay" (one-time purchases)
              or "autoPay" (recurring savings) to "FAILED", "FAILURE" or "PENDING".
            - Never write steps for setting the mock; the tool sets it before the case runs.
            - A case that does not reach a pay button has no "paymentMock".

            "covers" lists the ids of the requirements the case checks. Every requirement you are
            given gets at least one case. "name" becomes a Java class name: short, PascalCase, no
            punctuation, unique.

            Reply with one JSON object and nothing else. Leave out fields that are empty:
            {
              "cases": [
                {
                  "module": "Buy Gold - Amount",
                  "title": "Verify user enters an amount just below the minimum, then Buy Now stays disabled",
                  "expectedResult": "Boundary: amount not accepted",
                  "name": "BuyGoldJustBelowMinimum",
                  "covers": ["R3"],
                  "kind": "AUTOMATE",
                  "preconditions": ["Buy Gold revamp experiment: Test 1"],
                  "usualEntry": true,
                  "steps": [{"action": "Enter 9 in the amount field", "expected": "\\"Buy Now\\" is disabled"}]
                },
                {
                  "module": "Buy Gold - Failure",
                  "title": "Verify gold price call fails, then retry is shown and the page stays usable",
                  "expectedResult": "Retry visible, no crash",
                  "name": "BuyGoldPriceCallFails",
                  "covers": ["R7"],
                  "kind": "MANUAL",
                  "kindReason": "Block the price call in a proxy, then open the page"
                }
              ]
            }
            """;

    static final String MISSING = """
            These cases are written already:
            %s
            Read the PRD, the design and the technical documentation again as a reviewer who wants
            to find the bug this sheet would let through. Write ONLY the cases that are missing:
            - a rule, condition, screen or state with no case, or with only its normal path covered;
            - behaviours of different modules meeting;
            - and, where the list has none yet, these modules: "Existing Functionality" (what worked
              before still works, for Control and other variants too), "Analytics", "Network",
              "Platform" (Android and iOS, regional scripts) and "End-to-End" (two to four whole
              journeys, each a different path through the rules).
            Use the module names above where they fit. Do not repeat or reword a case that is there.
            When nothing is missing, answer {"cases": []}.
            """;
}
