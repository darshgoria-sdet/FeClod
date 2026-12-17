package com.jar.flowcapture.plan;

import com.jar.flowcapture.autonomous.ModelVoice;
import com.jar.flowcapture.bifrost.BifrostClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Reading requirements, then writing cases a few requirements at a time. */
class TestPlanDrafterTest {

    static class Scripted implements ModelVoice {
        final Deque<String> replies = new ArrayDeque<>();
        final List<String> systems = new ArrayList<>();
        final List<BifrostClient.Message> messages = new ArrayList<>();
        boolean available = true;

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            systems.add(systemContext);
            messages.add(conversation.get(0));
            return replies.isEmpty() ? "{\"cases\":[]}" : replies.poll();
        }

        @Override
        public boolean isAvailable() {
            return available;
        }
    }

    private final Scripted model = new Scripted();
    private final TestPlanDrafter drafter = new TestPlanDrafter(model);

    {
        drafter.atOnce = 1; // So the scripted replies are taken in order.
    }

    private static final String READ = """
            {"title":"Manual Buy Gold revamp","requirements":[
              {"text":"Amount below ₹10 shows an inline error and disables Buy Now","source":"page 9"},
              {"text":"Amount above ₹1,00,000 shows an inline error","source":"page 9"},
              {"text":"Tapping the gold price notch does nothing","source":"page 9"},
              {"text":"Shown_BuyGoldScreen carries a Variant property","source":"page 10","testable":false,"note":"analytics"},
              {"text":"Applying a coupon shows You Pay / You Get","source":"Figma: Coupon applied"},
              {"text":"Buying with a successful payment shows the success screen","source":"page 3"}
            ],"openQuestions":["Which languages does the alternate variant support?"]}
            """;

    private static PrdDocument prd() {
        return new PrdDocument("Buy Gold.pdf", List.of(
                new PrdDocument.Page(1, "Edge cases ...", null),
                new PrdDocument.Page(4, "Coupon Pop up", "UEFHRQ==")));
    }

    private static FigmaDesign design() {
        return new FigmaDesign("F", "1:1", "Manual Buy Flow", List.of(
                new FigmaDesign.Screen("1:2", "Buy Gold", List.of("Instant Save", "Buy Now"), "SU1H"),
                new FigmaDesign.Screen("1:3", "Coupon applied", List.of("You Pay"), null)), List.of());
    }

    @Test
    void everyRequirementIsNumberedAndWrittenForThenTheGapsAreLookedFor() {
        model.replies.add(READ);
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), List.of(), design(), m -> {});

        assertEquals("Manual Buy Gold revamp", plan.getTitle());
        assertEquals(List.of("R1", "R2", "R3", "R4", "R5", "R6"), plan.getRequirements().stream().map(TestPlan.Requirement::getId).toList());
        assertFalse(plan.getRequirements().get(3).isTestable());
        assertEquals(List.of("Which languages does the alternate variant support?"), plan.getOpenQuestions());
        // One call to read, one to write all six, one to look for what is missing.
        assertEquals(3, model.messages.size());
        String mine = model.messages.get(1).text();
        assertTrue(mine.contains("R1: Amount below") && mine.contains("R4: Shown_BuyGoldScreen"),
                "analytics is tested too, by a person: " + mine);
        assertTrue(model.messages.get(2).text().contains("cases that are missing"));
        assertEquals(model.systems.get(1), model.systems.get(2), "the same long part each time, so it is cached");
    }

    @Test
    void aSheetCaseKeepsItsModuleSentenceAndResultAndStartsWithTheSharedSteps() {
        model.replies.add("""
                {"title":"Pause","entrySteps":["Tap Profile on the home screen","Tap Pause Savings"],"requirements":[
                  {"module":"Pause Options","text":"The CTA is disabled until an option is selected"}]}""");
        model.replies.add("""
                {"cases":[
                  {"module":"Pause Options","title":"Verify CTA before any option is selected, then CTA is disabled",
                   "expectedResult":"CTA disabled with no selection","name":"CtaDisabledFirst","covers":["R1"],"kind":"AUTOMATE",
                   "usualEntry":true,"steps":[{"action":"Check the button","expected":"\\"Pause Daily Savings\\" is disabled"}]},
                  {"module":"Analytics","title":"Verify option selected event, then it fires with days","name":"OptionEvent","kind":"MANUAL",
                   "kindReason":"Check the events dashboard"},
                  {"module":"Pause Options","title":"Verify nothing","name":"NoSteps","kind":"AUTOMATE"}]}""");
        model.replies.add("""
                {"cases":[{"module":"pause options","title":"Verify user changes option, then only the latest stays selected",
                  "name":"OnlyLatest","kind":"AUTOMATE","steps":["Tap For 1 Week"]}]}""");
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), List.of(), null, m -> {});

        assertEquals(List.of("CtaDisabledFirst", "OnlyLatest", "OptionEvent"),
                plan.getCases().stream().map(TestPlan.PlanCase::getName).toList(), "found gaps join their module; an automated case without steps is dropped");
        TestPlan.PlanCase cta = plan.getCases().get(0);
        assertEquals("CTA disabled with no selection", cta.getExpectedResult());
        assertEquals(List.of("Tap Profile on the home screen", "Tap Pause Savings", "Check the button"), cta.getSteps());
        assertEquals(List.of("", "", "\"Pause Daily Savings\" is disabled"), cta.getExpected());
        assertEquals(List.of("Tap For 1 Week"), plan.getCases().get(1).getSteps(), "it did not ask for the usual entry");
        assertTrue(plan.getCases().get(2).getSteps().isEmpty(), "a person needs only the sentence");
    }

    @Test
    void modulesStayWholeAndOnePartFailingDoesNotLoseTheOthers() {
        StringBuilder read = new StringBuilder("{\"requirements\":[");
        for (int i = 0; i < 12; i++) read.append(i > 0 ? "," : "").append("{\"module\":\"").append(i < 5 ? "Video" : "Overlay").append("\",\"text\":\"r\"}");
        model.replies.add(read.append("]}").toString());
        model.replies.add("{\"cases\":[{\"name\":\"A\",\"title\":\"Verify a\",\"kind\":\"MANUAL\"}]}");
        model.replies.add("garbage");
        model.replies.add("garbage again");
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), List.of(), null, m -> {});

        assertTrue(model.messages.get(1).text().contains("R5 [Video]") && !model.messages.get(1).text().contains("R6"), model.messages.get(1).text());
        assertEquals(1, plan.getCases().size());
        assertTrue(plan.getNotes().get(0).startsWith("Not written: R6 to R12"), plan.getNotes().toString());
    }

    @Test
    void picturesGoOnlyIntoTheReadingPassEachWithItsCaption() {
        model.replies.add(READ);

        drafter.draft(new TestPlan(), prd(), List.of(), design(), m -> {});

        var read = model.messages.get(0);
        assertEquals(List.of("PRD page 4", "Figma screen: Buy Gold"),
                read.attachments().stream().map(BifrostClient.Attachment::caption).toList(),
                "a page with text and a screen Figma could not render carry no picture");
        assertTrue(read.text().contains("[screen: Buy Gold]\n- Instant Save\n- Buy Now"));
        assertTrue(model.messages.get(1).attachments().isEmpty());
        assertTrue(model.systems.get(1).contains("You Pay"), "the copy is still there to quote");
    }

    @Test
    void theTestersDirectionsReachTheWritingPass() {
        model.replies.add(READ);
        TestPlan plan = new TestPlan();
        plan.setEntryPath("Home > Buy Gold");

        drafter.draft(plan, prd(), List.of(), null, m -> {});

        assertTrue(model.systems.get(1).contains("How a tester reaches it from the home screen: Home > Buy Gold"));
    }

    @Test
    void casesAreCheckedBeforeTheyAreKept() {
        model.replies.add(READ);
        model.replies.add("""
                {"cases":[
                  {"name":"Buy Gold below minimum","covers":["R1","R44"],"kind":"AUTOMATE",
                   "preconditions":["Unleash: Buy Gold revamp ON"],
                   "steps":[{"action":"Tap Buy Gold","expected":""},{"action":"Enter 5","expected":"Buy Now is disabled"}]},
                  {"name":"BuyGoldSuccess","covers":["R6"],"kind":"AUTOMATE",
                   "paymentMock":{"autoPay":"SUCCESS","manualPay":"success"},
                   "steps":[{"action":"Tap Buy Now","expected":"Payment successful"}]},
                  {"name":"BuyGoldWeird","covers":["R6"],"kind":"AUTOMATE",
                   "paymentMock":{"autoPay":"SUCCESS","manualPay":"DECLINED"},
                   "steps":["Tap Buy Now"]},
                  {"name":"BuyGoldSuccess","covers":["R2"],"kind":"LATER","steps":["Enter 200000"]},
                  {"name":"","steps":["orphan"]}
                ]}""");

        TestPlan plan = new TestPlan();
        drafter.draft(plan, prd(), List.of(), null, m -> {});

        var cases = plan.getCases();
        assertEquals(List.of("C1", "C2", "C3", "C4"), cases.stream().map(TestPlan.PlanCase::getId).toList());
        assertEquals("BuyGoldbelowminimum", cases.get(0).getName(), "made a valid class name");
        assertEquals(List.of("R1"), cases.get(0).getCovers(), "R44 does not exist, so it cannot be claimed");
        assertEquals(List.of("Unleash: Buy Gold revamp ON"), cases.get(0).getPreconditions());
        assertEquals(List.of("", "Buy Now is disabled"), cases.get(0).getExpected());
        assertEquals("SUCCESS", cases.get(1).getPaymentMock().getManualPay());
        assertNull(cases.get(2).getPaymentMock());
        assertEquals(TestPlan.PlanCase.Kind.MANUAL, cases.get(2).getKind(),
                "a status the repo cannot set is never run against a real payment");
        assertEquals(TestPlan.PlanCase.Kind.MANUAL, cases.get(3).getKind());
        assertEquals("BuyGoldSuccess2", cases.get(3).getName(), "each case becomes its own class");
    }

    @Test
    void draftingAsksAtMediumEffortSoTheAnswerIsNotSpentOnThinking() {
        List<String> efforts = new ArrayList<>();
        ModelVoice voice = new ModelVoice() {
            @Override
            public String respond(String system, List<BifrostClient.Message> conversation, int maxTokens) {
                throw new AssertionError("the effort was dropped");
            }

            @Override
            public String respond(String system, List<BifrostClient.Message> conversation, int maxTokens, String effort) {
                efforts.add(effort);
                return efforts.size() == 1 ? "{\"requirements\":[{\"text\":\"Buy Now opens payment\"}]}" : "{\"cases\":[]}";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }
        };

        new TestPlanDrafter(voice).draft(new TestPlan(), prd(), List.of(), null, m -> {});

        assertEquals(List.of("medium", "medium", "medium"), efforts);
    }

    @Test
    void requirementsBeyondWhatAPlanKeepsAreNamedNotSilentlyDropped() {
        StringBuilder many = new StringBuilder("{\"requirements\":[");
        for (int i = 1; i <= TestPlanDrafter.KEEP_REQUIREMENTS + 3; i++) {
            many.append(i > 1 ? "," : "").append("{\"text\":\"Requirement ").append(i).append("\"}");
        }
        model.replies.add(many.append("]}").toString());
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), List.of(), null, m -> {});

        assertEquals(TestPlanDrafter.KEEP_REQUIREMENTS, plan.getRequirements().size(), "a few over the asked-for limit are kept");
        assertTrue(plan.getNotes().get(0).contains("3 more requirement(s)"), plan.getNotes().toString());
    }

    @Test
    void anAnswerCutOffAtTheTokenLimitSaysSo() {
        model.replies.add("{\"title\":\"Buy Gold\",\"requirements\":[{\"text\":\"Amount below ₹10 shows an err");

        var thrown = assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), List.of(), null, m -> {}));
        assertTrue(thrown.getMessage().contains("cut off"), thrown.getMessage());
    }

    @Test
    void theReadingPassIsToldTheRequirementLimit() {
        assertTrue(TestPlanDrafter.READ_SYSTEM.contains("at most " + TestPlanDrafter.MAX_REQUIREMENTS + " requirements"));
    }

    @Test
    void aPrdWithNoRequirementsIsAnErrorNotAnEmptyPlan() {
        model.replies.add("{\"requirements\":[]}");

        var thrown = assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), List.of(), null, m -> {}));
        assertTrue(thrown.getMessage().contains("no requirements"));
    }

    @Test
    void withoutAModelNothingIsAsked() {
        model.available = false;

        assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), List.of(), null, m -> {}));
        assertTrue(model.messages.isEmpty());
    }

    @Test
    void theWritingRulesAskForThePaymentMockAndManualJudgement() {
        assertTrue(TestPlanDrafter.WRITE_SYSTEM.contains("MUST set\n  \"paymentMock\"")
                || TestPlanDrafter.WRITE_SYSTEM.replaceAll("\\s+", " ").contains("MUST set \"paymentMock\""));
        assertTrue(TestPlanDrafter.WRITE_SYSTEM.contains("Never write steps for setting the mock"));
        assertTrue(TestPlanDrafter.READ_SYSTEM.contains("never answer one yourself"));
    }

    @Test
    void manyCasesAreRevisedInBatchesThatFitAReply() {
        List<TestPlan.PlanCase> cases = new ArrayList<>();
        for (int i = 1; i <= 45; i++) {
            TestPlan.PlanCase c = new TestPlan.PlanCase();
            c.setId("C" + i);
            c.setName("Case" + i);
            c.setSteps(new ArrayList<>(List.of("Tap Buy Gold")));
            c.setExpected(new ArrayList<>(List.of("")));
            cases.add(c);
        }
        List<String> progress = new ArrayList<>();

        drafter.revise(new TestPlan(), cases, "rename Buy Gold", progress::add);

        assertEquals(3, model.messages.size(), "45 cases, 20 a call");
        assertEquals(List.of("Read 20 of 45 cases", "Read 40 of 45 cases", "Read 45 of 45 cases"), progress);
        assertTrue(model.systems.get(0).contains("Change only what the instruction calls for"));
    }

    private static ScreenshotReader.Screenshot shot(String name, String... parts) {
        return new ScreenshotReader.Screenshot(name, "/9j/" + name, List.of(parts));
    }

    @Test
    void screenshotsBecomeScreensWithTheirCopyWrittenOut() {
        model.replies.add("""
                {"screens":[
                  {"screenshot":1,"name":"Pause page","texts":["Pause savings","Continue"]},
                  {"screenshot":1,"name":"Pause page","texts":["Paused"],"unclear":true},
                  {"screenshot":9,"name":"Made up","texts":["x"]}]}""");

        FigmaDesign design = drafter.readScreenshots(List.of(shot("board.png", "P1", "P2"), shot("blank.png")), m -> {});

        assertEquals(List.of("Screenshot 1 (board.png)", "Screenshot 1, closer look, part 1", "Screenshot 1, closer look, part 2",
                "Screenshot 2 (blank.png)"), model.messages.get(0).attachments().stream().map(BifrostClient.Attachment::caption).toList());
        assertEquals(List.of("Pause page", "Pause page (2)"), design.screens().stream().map(FigmaDesign.Screen::name).toList());
        assertNotNull(design.screens().get(0).imageBase64());
        assertNull(design.screens().get(1).imageBase64(), "the same picture is not sent twice");
        assertTrue(design.notes().toString().contains("blank.png") && design.notes().toString().contains("Pause page (2)"), design.notes().toString());
    }

    @Test
    void techDocumentationReachesBothPassesAndItsDiagramsTheFirst() {
        model.replies.add(READ);
        var tech = new PrdDocument("HLD.pdf", List.of(new PrdDocument.Page(1, "Retries 3 times", null), new PrdDocument.Page(2, "", "RElB")));

        drafter.draft(new TestPlan(), prd(), List.of(tech), null, m -> {});

        assertTrue(model.messages.get(0).text().contains("[tech doc: HLD.pdf]\n[page 1]\nRetries 3 times"));
        assertTrue(model.messages.get(0).attachments().stream().anyMatch(a -> a.caption().equals("Tech doc HLD.pdf, page 2")));
        assertTrue(model.systems.get(1).contains("Retries 3 times"));
    }

    @Test
    void tooMuchTechDocumentationIsCutAndSaid() {
        model.replies.add(READ);
        TestPlan plan = new TestPlan();
        var tech = new PrdDocument("HLD.pdf", List.of(new PrdDocument.Page(1, "x".repeat(2 * TestPlanDrafter.MAX_TECH_CHARS), null)));

        drafter.draft(plan, prd(), List.of(tech), null, m -> {});

        assertTrue(plan.getNotes().get(0).contains("49%"), plan.getNotes().toString());
    }

    /** The model copies the example's shape, so a broken example breaks its answers. */
    @Test
    void theExampleInTheWritingPromptIsItselfReadable() {
        String prompt = TestPlanDrafter.WRITE_SYSTEM.formatted(12);
        var example = new org.json.JSONObject(prompt.substring(prompt.lastIndexOf("Leave out fields that are empty:") + 32));
        var cases = TestPlanDrafter.readCases(example.getJSONArray("cases"), java.util.Set.of("R3", "R7"), List.of("Tap Buy Gold"));
        assertEquals(2, cases.size());
        assertEquals(List.of("", "\"Buy Now\" is disabled"), cases.get(0).getExpected());
    }
}
