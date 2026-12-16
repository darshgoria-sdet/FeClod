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
    void requirementsAreNumberedAndTheUntestableKeptButNotWrittenFor() {
        model.replies.add(READ);
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), design(), m -> {});

        assertEquals("Manual Buy Gold revamp", plan.getTitle());
        assertEquals(List.of("R1", "R2", "R3", "R4", "R5", "R6"), plan.getRequirements().stream().map(TestPlan.Requirement::getId).toList());
        assertFalse(plan.getRequirements().get(3).isTestable());
        assertEquals(List.of("Which languages does the alternate variant support?"), plan.getOpenQuestions());
        // Five testable requirements, four per pass: two writing calls after the reading one.
        assertEquals(3, model.messages.size());
        assertTrue(model.messages.get(1).text().contains("Write cases ONLY for these:\nR1:"));
        assertTrue(model.messages.get(2).text().contains("Write cases ONLY for these:\nR6:"));
        assertFalse(model.messages.get(2).text().contains("Write cases ONLY for these:\nR4"),
                "an analytics requirement gets no cases");
    }

    @Test
    void picturesGoOnlyIntoTheReadingPassEachWithItsCaption() {
        model.replies.add(READ);

        drafter.draft(new TestPlan(), prd(), design(), m -> {});

        var read = model.messages.get(0);
        assertEquals(List.of("PRD page 4", "Figma screen: Buy Gold"),
                read.attachments().stream().map(BifrostClient.Attachment::caption).toList(),
                "a page with text and a screen Figma could not render carry no picture");
        assertTrue(read.text().contains("[screen: Buy Gold]\n- Instant Save\n- Buy Now"));
        assertTrue(model.messages.get(1).attachments().isEmpty());
        assertTrue(model.messages.get(1).text().contains("You Pay"), "the copy is still there to quote");
    }

    @Test
    void theTestersDirectionsReachTheWritingPass() {
        model.replies.add(READ);
        TestPlan plan = new TestPlan();
        plan.setEntryPath("Home > Buy Gold");

        drafter.draft(plan, prd(), null, m -> {});

        assertTrue(model.messages.get(1).text().contains("How a tester reaches it from the home screen: Home > Buy Gold"));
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
        drafter.draft(plan, prd(), null, m -> {});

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

        new TestPlanDrafter(voice).draft(new TestPlan(), prd(), null, m -> {});

        assertEquals(List.of("medium", "medium"), efforts);
    }

    @Test
    void requirementsBeyondWhatAPlanKeepsAreNamedNotSilentlyDropped() {
        StringBuilder many = new StringBuilder("{\"requirements\":[");
        for (int i = 1; i <= TestPlanDrafter.KEEP_REQUIREMENTS + 3; i++) {
            many.append(i > 1 ? "," : "").append("{\"text\":\"Requirement ").append(i).append("\"}");
        }
        model.replies.add(many.append("]}").toString());
        TestPlan plan = new TestPlan();

        drafter.draft(plan, prd(), null, m -> {});

        assertEquals(TestPlanDrafter.KEEP_REQUIREMENTS, plan.getRequirements().size(), "a few over the asked-for limit are kept");
        assertTrue(plan.getNotes().get(0).contains("3 more requirement(s)"), plan.getNotes().toString());
    }

    @Test
    void anAnswerCutOffAtTheTokenLimitSaysSo() {
        model.replies.add("{\"title\":\"Buy Gold\",\"requirements\":[{\"text\":\"Amount below ₹10 shows an err");

        var thrown = assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), null, m -> {}));
        assertTrue(thrown.getMessage().contains("cut off"), thrown.getMessage());
    }

    @Test
    void theReadingPassIsToldTheRequirementLimit() {
        assertTrue(TestPlanDrafter.READ_SYSTEM.contains("at most " + TestPlanDrafter.MAX_REQUIREMENTS + " requirements"));
    }

    @Test
    void aPrdWithNoRequirementsIsAnErrorNotAnEmptyPlan() {
        model.replies.add("{\"requirements\":[]}");

        var thrown = assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), null, m -> {}));
        assertTrue(thrown.getMessage().contains("no requirements"));
    }

    @Test
    void withoutAModelNothingIsAsked() {
        model.available = false;

        assertThrows(IllegalStateException.class, () -> drafter.draft(new TestPlan(), prd(), null, m -> {}));
        assertTrue(model.messages.isEmpty());
    }

    @Test
    void theWritingRulesAskForThePaymentMockAndManualJudgement() {
        assertTrue(TestPlanDrafter.WRITE_SYSTEM.contains("MUST set\n  \"paymentMock\"")
                || TestPlanDrafter.WRITE_SYSTEM.replaceAll("\\s+", " ").contains("MUST set \"paymentMock\""));
        assertTrue(TestPlanDrafter.WRITE_SYSTEM.contains("Never write steps for setting the mock"));
        assertTrue(TestPlanDrafter.READ_SYSTEM.contains("never answer one yourself"));
    }
}
