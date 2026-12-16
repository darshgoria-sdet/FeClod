package com.jar.flowcapture.codegen;

import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.LoopBlock;
import com.jar.flowcapture.capture.MethodGroup;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.TryBlock;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Loops, per-step checks and data-driven runs, as they reach the generated files. */
class LoopsAssertionsAndDataTest {

    private final PageClassGenerator pages = new PageClassGenerator(new MethodCatalogService());
    private final TestClassGenerator tests =
            new TestClassGenerator(new AssertionPlanner(), new FlowCaptureProperties());

    private RecordedStep tap(String label) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(label);
        step.setElementFieldName(NameUtils.toFieldName(label));
        step.setCandidateLocators(List.of(
                new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar:id/x", "android.view.View")));
        return step;
    }

    private RecordedStep input(String label, String value) {
        RecordedStep step = tap(label);
        step.setActionType(RecordedStep.ActionType.INPUT);
        step.setInputValue(value);
        return step;
    }

    private RecordedFlow flowOf(RecordedStep... steps) {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("Coin Swipe");
        for (RecordedStep step : steps) flow.addStep(step);
        return flow;
    }

    private String page(RecordedFlow flow) {
        return pages.generate(flow, "CoinSwipeLocators", "locaters.goldLocators", "pageObjectModel.gold")
                .fileContent();
    }

    private String test(RecordedFlow flow) {
        var result = pages.generate(flow, "CoinSwipeLocators", "locaters.goldLocators", "pageObjectModel.gold");
        return tests.generate(flow, result.className(), "pageObjectModel.gold",
                "com.jar.testCases.goldTestCase", result).fileContent();
    }

    @Test
    void repeatedStepsBecomeALoopRatherThanFiveCopies() {
        RecordedStep swipe = tap("coin");
        RecordedFlow flow = flowOf(swipe);
        LoopBlock loop = new LoopBlock();
        loop.setTimes(5);
        loop.setNote("five coins to fill the bar");
        flow.repeat(List.of(swipe.getId()), loop);

        String code = page(flow);
        assertTrue(code.contains("// five coins to fill the bar"), code);
        assertTrue(code.contains("for (int i = 1; i <= 5; i++) {"), code);
        // One copy of the step, inside the loop — the whole point.
        assertEquals(1, code.split("getCoin\\(\\)", -1).length - 1, code);
    }

    @Test
    void aLoopWrapsATryBlockRatherThanTheOtherWayRound() {
        RecordedStep step = tap("maybe");
        RecordedFlow flow = flowOf(step);
        flow.wrapSteps(0, 0, new TryBlock());
        LoopBlock loop = new LoopBlock();
        loop.setTimes(3);
        flow.repeat(List.of(step.getId()), loop);

        String code = page(flow);
        assertTrue(code.indexOf("for (int i") < code.indexOf("try {"), code);
        // Indentation is what tells a reader which block is inside which.
        assertTrue(code.contains("            try {"), code);
    }

    @Test
    void aLoopCannotCutATryBlockInHalf() {
        RecordedStep first = tap("first");
        RecordedStep second = tap("second");
        RecordedFlow flow = flowOf(first, second);
        flow.wrapSteps(0, 1, new TryBlock());

        LoopBlock loop = new LoopBlock();
        loop.setTimes(2);
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> flow.repeat(List.of(first.getId()), loop));
        assertTrue(thrown.getMessage().contains("cut a try/catch in half"), thrown.getMessage());
    }

    @Test
    void aLoopThatRunsOnceIsRefused() {
        RecordedStep step = tap("once");
        RecordedFlow flow = flowOf(step);
        LoopBlock loop = new LoopBlock();
        loop.setTimes(1);
        assertThrows(IllegalArgumentException.class, () -> flow.repeat(List.of(step.getId()), loop));
    }

    @Test
    void aPerStepCheckIsWrittenRightAfterTheStep() {
        RecordedStep step = tap("deposit");
        StepAssertion assertion = new StepAssertion();
        assertion.setKind(StepAssertion.Kind.TEXT_EQUALS);
        assertion.setExpected("₹500");
        assertion.setMessage("balance did not update");
        step.setAssertion(assertion);

        String code = page(flowOf(step));
        assertTrue(code.contains("import org.testng.Assert;"), code);
        assertTrue(code.contains(
                "Assert.assertEquals(coinSwipeLocators.getDeposit().getText(), \"₹500\", \"balance did not update\");"),
                code);
        assertTrue(code.indexOf("waitForClick") < code.indexOf("assertEquals"), code);
    }

    @Test
    void aVisibilityCheckUsesTheRepoWaitHelper() {
        RecordedStep step = tap("sheet");
        StepAssertion assertion = new StepAssertion();
        assertion.setKind(StepAssertion.Kind.VISIBLE);
        step.setAssertion(assertion);

        String code = page(flowOf(step));
        assertTrue(code.contains("Assert.assertTrue(WaitUtils.isVisible(10, coinSwipeLocators.getSheet())"), code);
        // A failure with no message tells a reviewer "expected true", which tells them nothing.
        assertTrue(code.contains("\"sheet was not visible\""), code);
    }

    @Test
    void aParameterisedInputTakesItsValueFromTheMethodArgument() {
        RecordedStep amount = input("amount field", "500");
        amount.setParameterName("amount");
        RecordedFlow flow = flowOf(amount);

        String code = page(flow);
        assertTrue(code.contains("public void coinSwipeFlow(String amount) {"), code);
        assertTrue(code.contains("\"text\", amount));"), code);
        assertFalse(code.contains("\"500\""), code);
    }

    /**
     * A native field gets exactly the value: sendKeys added "5" to the pre-filled 2000 on the
     * Instant Save amount box (20005), and clear() did nothing there.
     */
    @Test
    void aNativeInputReplacesWhatTheFieldHolds() {
        String code = page(flowOf(input("amount field", "5")));

        assertTrue(code.contains("DriverFactory.driver.executeScript(\"mobile: replaceElementValue\", Map.of(\n"
                + "                \"elementId\", ((RemoteWebElement) waitForClick(coinSwipeLocators.getAmountField())).getId(), "
                + "\"text\", \"5\"));"), code);
        assertFalse(code.contains("sendKeys"), code);
        assertTrue(code.contains("import basePackage.DriverFactory;"), code);
        assertTrue(code.contains("import java.util.Map;"), code);
        assertTrue(code.contains("import org.openqa.selenium.remote.RemoteWebElement;"), code);
    }

    /** Inside the WebView chromedriver types as a browser does, and has no replaceElementValue. */
    @Test
    void aWebViewInputStillUsesSendKeys() {
        RecordedStep field = input("upi id", "a@b");
        field.setCandidateLocators(List.of(new CandidateLocator(CandidateLocator.Strategy.WEB_ID, "upi", "input")));

        String code = page(flowOf(field));

        assertTrue(code.contains(".sendKeys(\"a@b\");"), code);
        assertFalse(code.contains("replaceElementValue"), code);
    }

    @Test
    void dataRowsBecomeADataProviderOnTheTest() {
        RecordedStep amount = input("amount field", "500");
        amount.setParameterName("amount");
        RecordedFlow flow = flowOf(amount);
        LinkedHashMap<String, String> first = new LinkedHashMap<>();
        first.put("amount", "500");
        LinkedHashMap<String, String> second = new LinkedHashMap<>();
        second.put("amount", "10");
        flow.setDataRows(List.of(first, second));

        String code = test(flow);
        assertTrue(code.contains("import org.testng.annotations.DataProvider;"), code);
        assertTrue(code.contains("@DataProvider(name = \"coinSwipeData\")"), code);
        assertTrue(code.contains("{ \"500\" },"), code);
        assertTrue(code.contains("{ \"10\" },"), code);
        assertTrue(code.contains("@Test(dataProvider = \"coinSwipeData\""), code);
        assertTrue(code.contains("public void coinSwipeTest(String amount) {"), code);
        assertTrue(code.contains("coinSwipePage.coinSwipeFlow(amount);"), code);
    }

    @Test
    void aFlowWithNoDataRowsStaysAnOrdinaryTest() {
        RecordedStep amount = input("amount field", "500");
        String code = test(flowOf(amount));
        assertFalse(code.contains("DataProvider"), code);
        assertTrue(code.contains("public void coinSwipeTest() {"), code);
    }

    @Test
    void aMethodTakesOnlyTheParametersItsOwnStepsNeed() {
        RecordedStep amount = input("amount field", "500");
        amount.setParameterName("amount");
        RecordedStep confirm = tap("confirm");
        RecordedFlow flow = flowOf(amount, confirm);

        MethodGroup typing = new MethodGroup();
        typing.setName("enter the amount");
        flow.assignToMethod(List.of(amount.getId()), typing);
        MethodGroup confirming = new MethodGroup();
        confirming.setName("confirm it");
        flow.assignToMethod(List.of(confirm.getId()), confirming);

        String code = page(flow);
        assertTrue(code.contains("public void enterTheAmount(String amount) {"), code);
        // confirmIt types nothing, so an amount parameter there would be one nobody could fill.
        assertTrue(code.contains("public void confirmIt() {"), code);
        assertTrue(code.contains("enterTheAmount(amount);"), code);
        assertTrue(code.contains("confirmIt();"), code);
    }
}
