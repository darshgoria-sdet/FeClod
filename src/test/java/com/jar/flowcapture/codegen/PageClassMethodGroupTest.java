package com.jar.flowcapture.codegen;

import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.MethodGroup;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.TryBlock;
import com.jar.flowcapture.catalog.MethodCatalogService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One recording, several named methods.
 *
 * The behaviour under test is the whole point of grouping: that a third of a recording becomes
 * something another test can call, instead of forty lines nobody can reuse a part of.
 */
class PageClassMethodGroupTest {

    private final PageClassGenerator generator = new PageClassGenerator(new MethodCatalogService());

    private RecordedStep tap(String label) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(label);
        step.setElementFieldName(NameUtils.toFieldName(label));
        step.setCandidateLocators(List.of(
                new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar:id/x", "android.view.View")));
        return step;
    }

    private RecordedFlow flowOf(RecordedStep... steps) {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("Rewards Walk");
        for (RecordedStep step : steps) flow.addStep(step);
        return flow;
    }

    private PageClassGenerator.Result generate(RecordedFlow flow) {
        return generator.generate(flow, "RewardsWalkLocators", "locaters.goldLocators", "pageObjectModel.gold");
    }

    private MethodGroup group(RecordedFlow flow, String name, RecordedStep... steps) {
        MethodGroup group = new MethodGroup();
        group.setName(name);
        return flow.assignToMethod(List.of(steps).stream().map(RecordedStep::getId).toList(), group);
    }

    @Test
    void eachNamedGroupBecomesItsOwnMethodAndTheFlowMethodCallsThem() {
        RecordedStep home = tap("rewards tab");
        RecordedStep spin = tap("spin button");
        RecordedFlow flow = flowOf(home, spin);
        group(flow, "redirection to rewards", home);
        group(flow, "coin swipe flow", spin);

        PageClassGenerator.Result result = generate(flow);
        String code = result.fileContent();

        assertTrue(code.contains("public void redirectionToRewards() {"), code);
        assertTrue(code.contains("public void coinSwipeFlow() {"), code);
        // The entry point still runs the whole flow, in order — nothing about how a test calls
        // this page changes just because the parts now have names.
        assertTrue(code.contains("public void rewardsWalkFlow() {"), code);
        int entry = code.indexOf("rewardsWalkFlow() {");
        assertTrue(code.indexOf("redirectionToRewards();", entry) > 0, code);
        assertTrue(code.indexOf("coinSwipeFlow();", entry)
                > code.indexOf("redirectionToRewards();", entry), code);
        assertEquals(List.of("redirectionToRewards", "coinSwipeFlow"), result.namedMethods());
        assertTrue(result.fullyGrouped());
    }

    @Test
    void stepsOutsideEveryGroupStayInlineInTheFlowMethod() {
        RecordedStep first = tap("rewards tab");
        RecordedStep loose = tap("close banner");
        RecordedFlow flow = flowOf(first, loose);
        group(flow, "redirection to rewards", first);

        PageClassGenerator.Result result = generate(flow);
        assertTrue(result.fileContent().contains("waitForClick(rewardsWalkLocators.getCloseBanner()).click();"),
                result.fileContent());
        // Not fully grouped: a loose step has no name a test could call, so the test has to go
        // through the entry point.
        assertFalse(result.fullyGrouped());
    }

    @Test
    void twoRunsOfOneGroupGenerateOneMethod() {
        RecordedStep a = tap("first");
        RecordedStep interrupting = tap("middle");
        RecordedStep b = tap("second");
        RecordedFlow flow = flowOf(a, interrupting, b);
        group(flow, "refer and earn", a, b);

        String code = generate(flow).fileContent();
        // Two methods with the same name would not compile, and generating "referAndEarn2"
        // would be a silent lie about the author's intent.
        assertEquals(1, code.split("public void referAndEarn\\(\\)", -1).length - 1, code);
        assertTrue(code.contains("getFirst()"), code);
        assertTrue(code.contains("getSecond()"), code);
    }

    @Test
    void twoGroupsWhoseNamesCollideStillCompile() {
        RecordedStep a = tap("one");
        RecordedStep b = tap("two");
        RecordedFlow flow = flowOf(a, b);
        group(flow, "Refer & Earn", a);
        group(flow, "refer and earn", b);

        String code = generate(flow).fileContent();
        assertTrue(code.contains("public void referEarn()") || code.contains("public void referAndEarn()"), code);
        assertTrue(code.contains("referAndEarn2()") || code.contains("referEarn()"), code);
    }

    @Test
    void aGroupNamedAfterTheFlowDoesNotCollideWithTheEntryPoint() {
        RecordedStep a = tap("one");
        RecordedFlow flow = flowOf(a);
        group(flow, "rewards walk flow", a);

        String code = generate(flow).fileContent();
        assertEquals(1, code.split("public void rewardsWalkFlow\\(\\)", -1).length - 1, code);
    }

    @Test
    void mutedStepsAreLeftOutOfTheGeneratedCode() {
        RecordedStep kept = tap("keep me");
        RecordedStep muted = tap("skip me");
        muted.setDisabled(true);
        String code = generate(flowOf(kept, muted)).fileContent();

        assertTrue(code.contains("getKeepMe()"), code);
        assertFalse(code.contains("getSkipMe()"), code);
    }

    @Test
    void aStepNoteBecomesACommentAboveIt() {
        RecordedStep step = tap("proceed");
        step.setNote("the sheet needs a moment here");
        String code = generate(flowOf(step)).fileContent();
        assertTrue(code.contains("// the sheet needs a moment here"), code);
    }

    @Test
    void aTryBlockInsideAGroupIsGeneratedInsideThatMethod() {
        RecordedStep wrapped = tap("maybe there");
        RecordedFlow flow = flowOf(wrapped);
        TryBlock block = new TryBlock();
        block.setNote("coupon sheet is optional");
        flow.wrapSteps(0, 0, block);
        group(flow, "dismiss coupon", wrapped);

        String code = generate(flow).fileContent();
        int method = code.indexOf("public void dismissCoupon()");
        assertTrue(method > 0, code);
        assertTrue(code.indexOf("try {", method) > method, code);
        assertTrue(code.indexOf("coupon sheet is optional", method) > method, code);
    }

    @Test
    void aTryBlockCannotBeSplitBetweenTwoMethods() {
        RecordedStep first = tap("first");
        RecordedStep second = tap("second");
        RecordedFlow flow = flowOf(first, second);
        flow.wrapSteps(0, 1, new TryBlock());

        MethodGroup group = new MethodGroup();
        group.setName("half of it");
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> flow.assignToMethod(List.of(first.getId()), group));
        assertTrue(thrown.getMessage().contains("split across two methods"), thrown.getMessage());
    }
}
