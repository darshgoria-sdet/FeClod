package com.jar.flowcapture.capture;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Typing into a field puts exactly the value there. On the Instant Save amount box (a Compose
 * EditText pre-filled with 2000) typing key by key gave 20005, so an "enter 5" step never
 * reached the under-minimum error and the run looped.
 */
class StepRecordingServiceInputTest {

    private static final String AMOUNT_BOX = """
            <hierarchy><android.widget.FrameLayout bounds="[0,0][1200,2670]">
              <android.widget.EditText text="2000" focused="true" class="android.widget.EditText"
                  resource-id="" content-desc="" clickable="true" bounds="[408,882][778,1046]"/>
            </android.widget.FrameLayout></hierarchy>""";

    private final RecordedFlow flow = new RecordedFlow();
    /** By.toString() of every locator that finds the field. */
    private final Set<String> findsTheField = new HashSet<>();
    private final List<String> replaced = new ArrayList<>();
    private final List<String> typed = new ArrayList<>();
    private StepRecordingService service;

    @BeforeEach
    void setUp() {
        flow.setFlowName("InstantSave");
        AppiumSessionService appium = new AppiumSessionService(new FlowCaptureProperties()) {
            @Override
            public boolean isInWebView() {
                return false;
            }

            @Override
            public synchronized String capturePageSource() {
                return AMOUNT_BOX;
            }

            @Override
            public synchronized void tap(int x, int y) {
            }

            @Override
            public synchronized boolean replaceText(By by, String text) {
                if (!findsTheField.contains(by.toString())) return false;
                replaced.add(by + " <- " + text);
                return true;
            }

            @Override
            public synchronized void typeText(String text) {
                typed.add(text);
            }

            @Override
            public synchronized String captureScreenshotBase64() {
                return null;
            }
        };
        FlowSessionService session = new FlowSessionService(new FlowPersistenceService() {
            @Override
            public RecordedFlow loadIfPresent() {
                return null;
            }
        }, null) {
            @Override
            public RecordedFlow requireCurrentFlow() {
                return flow;
            }

            @Override
            public void persistCurrentState() {
            }
        };
        service = new StepRecordingService(appium, new ClickResolverService(), session, null, null);
    }

    @Test
    void theFieldFoundByItsOwnLocatorHasItsTextReplaced() {
        var recorded = service.recordInput(590, 963, "amount", "5");
        findsTheField.add(LocatorBy.firstExecutable(recorded.candidates()).toString());
        replaced.clear();

        service.recordInput(590, 963, "amount", "5");

        assertEquals(1, replaced.size(), replaced.toString());
        assertTrue(replaced.get(0).endsWith("<- 5"));
        assertTrue(typed.size() == 1, "only the first call, which found nothing, typed");
    }

    @Test
    void whenItsOwnLocatorFindsNothingTheFocusedFieldIsReplaced() {
        findsTheField.add(StepRecordingService.FOCUSED_FIELD.toString());

        service.recordInput(590, 963, "amount", "5");

        assertEquals(List.of(StepRecordingService.FOCUSED_FIELD + " <- 5"), replaced);
        assertTrue(typed.isEmpty(), "nothing typed key by key on top of the old value");
    }

    @Test
    void onlyAFieldThatCannotBeFoundAtAllIsTypedIntoKeyByKey() {
        var recorded = service.recordInput(590, 963, "amount", "5");

        assertEquals(List.of("5"), typed);
        assertEquals("5", recorded.step().getInputValue());
    }
}
