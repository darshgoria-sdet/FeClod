package com.jar.flowcapture.codegen;

import com.jar.flowcapture.capture.CandidateLocator;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Web elements written the way the repo's own web locators are (silverHomeScreen). */
class LocatorsClassGeneratorWebTest {

    private final LocatorsClassGenerator generator = new LocatorsClassGenerator();

    private static RecordedStep tap(String field, CandidateLocator locator) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setElementFieldName(field);
        step.setCandidateLocators(List.of(locator));
        return step;
    }

    @Test
    void webElementsBecomeFindByFieldsBesideTheNativeOnes() {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("Silver Buy");
        flow.addStep(tap("silverMenu", new CandidateLocator(
                CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/silver", "android.widget.TextView")));
        flow.addStep(tap("oneTimeBuy", new CandidateLocator(
                CandidateLocator.Strategy.WEB_ID, "homescreen-one-time-buy-button", "button")));
        flow.addStep(tap("amount", new CandidateLocator(
                CandidateLocator.Strategy.WEB_CSS, "[data-testid=\"amount\"]", "input")));
        flow.addStep(tap("saveDaily", new CandidateLocator(
                CandidateLocator.Strategy.WEB_XPATH, "//button[normalize-space()=\"Save daily\"]", "button")));

        String file = generator.generate(flow, "locaters.webLocators").fileContent();

        assertTrue(file.contains("import org.openqa.selenium.support.FindBy;"), file);
        assertTrue(file.contains("    @AndroidFindBy(id = \"com.jar.app:id/silver\")\n    private WebElement silverMenu;"), file);
        assertTrue(file.contains("    @FindBy(id = \"homescreen-one-time-buy-button\")\n    private WebElement oneTimeBuy;"), file);
        assertTrue(file.contains("    @FindBy(css = \"[data-testid=\\\"amount\\\"]\")"), file);
        assertTrue(file.contains("    @FindBy(xpath = \"//button[normalize-space()=\\\"Save daily\\\"]\")"), file);
    }

    @Test
    void aNativeOnlyClassDoesNotImportFindBy() {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("Native");
        flow.addStep(tap("pay", new CandidateLocator(
                CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/pay", "android.widget.Button")));

        String file = generator.generate(flow, "locaters.goldLocators").fileContent();

        assertFalse(file.contains("support.FindBy"), "an unused import is the first thing review flags");
    }
}
