package com.jar.flowcapture.capture;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.config.FlowCaptureProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Recording inside a WebView: through locators, measured on the live page. */
class StepRecordingServiceWebTest {

    private final RecordedFlow flow = new RecordedFlow();
    private final Map<String, Integer> matches = new HashMap<>();
    private final List<String> clicked = new ArrayList<>();
    private boolean web = true;
    private StepRecordingService service;

    @BeforeEach
    void setUp() {
        flow.setFlowName("Silver");
        AppiumSessionService appium = new AppiumSessionService(new FlowCaptureProperties()) {
            @Override
            public boolean isInWebView() {
                return web;
            }

            @Override
            public synchronized int countMatches(By by) {
                return matches.getOrDefault(by.toString(), 0);
            }

            @Override
            public synchronized void clickResolved(By by) {
                clicked.add(by.toString());
            }

            @Override
            public synchronized String captureScreenshotBase64() {
                return null;
            }
        };
        FlowPersistenceService nothingSaved = new FlowPersistenceService() {
            @Override
            public RecordedFlow loadIfPresent() {
                return null;
            }
        };
        FlowSessionService session = new FlowSessionService(nothingSaved, null) {
            @Override
            public RecordedFlow requireCurrentFlow() {
                return flow;
            }

            @Override
            public void persistCurrentState() {
            }
        };
        service = new StepRecordingService(appium, null, session, null, null);
    }

    private static CandidateLocator web(CandidateLocator.Strategy strategy, String value) {
        return new CandidateLocator(strategy, value, "button");
    }

    @Test
    void theLocatorThatFindsExactlyOneElementIsTheOneUsed() {
        matches.put("By.id: buy", 0);                        // stale id: finds nothing
        matches.put("By.xpath: //button[normalize-space()=\"Buy\"]", 3);
        matches.put("By.cssSelector: [data-testid=\"buy\"]", 1);

        var recorded = service.recordWebTap(List.of(
                web(CandidateLocator.Strategy.WEB_ID, "buy"),
                web(CandidateLocator.Strategy.WEB_XPATH, "//button[normalize-space()=\"Buy\"]"),
                web(CandidateLocator.Strategy.WEB_CSS, "[data-testid=\"buy\"]")), "buy button");

        var kept = recorded.step().getCandidateLocators().stream().map(CandidateLocator::getValue).toList();
        assertEquals(List.of("[data-testid=\"buy\"]", "//button[normalize-space()=\"Buy\"]"), kept,
                "unique first, ambiguous kept behind it, the one that finds nothing dropped");
        assertEquals(List.of("By.cssSelector: [data-testid=\"buy\"]"), clicked);
        assertEquals(List.of(recorded.step()), flow.getSteps());
        assertEquals("buyButton", recorded.step().getElementFieldName());
    }

    @Test
    void anElementNoLocatorFindsIsNotRecorded() {
        var thrown = assertThrows(IllegalArgumentException.class, () ->
                service.recordWebTap(List.of(web(CandidateLocator.Strategy.WEB_ID, "gone")), "gone"));

        assertTrue(thrown.getMessage().contains("found it on the page"), thrown.getMessage());
        assertTrue(clicked.isEmpty());
        assertTrue(flow.getSteps().isEmpty());
    }

    @Test
    void anElementWithNoLocatorsAtAllIsNotRecorded() {
        assertThrows(IllegalArgumentException.class, () -> service.recordWebTap(List.of(), "bare div"));
        assertTrue(flow.getSteps().isEmpty());
    }

    @Test
    void pickingByScreenPositionIsRefusedInsideAWebView() {
        var thrown = assertThrows(IllegalStateException.class, () -> service.recordTap(10, 10, "x"));

        assertTrue(thrown.getMessage().contains("Switch back to native"), thrown.getMessage());
    }
}
