package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.capture.CandidateLocator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A WebView's page, as the model reads it and as a test will find it again. */
class WebScreenTest {

    private static final String PAGE = """
            [{"tag":"button","id":"save-autopay-button","testAttr":"data-testid","testValue":"save",
              "text":"Save daily","labelAttr":"aria-label","label":"Save daily with autopay",
              "clickable":true,"enabled":false,"x":0,"y":10,"w":100,"h":40},
             {"tag":"h2","text":"Silver","x":0,"y":60,"w":300,"h":30},
             {"tag":"a","text":"Say \\"hi\\" it's","clickable":true,"x":0,"y":90,"w":50,"h":20},
             {"tag":"div","clickable":true,"x":0,"y":120,"w":50,"h":20}]
            """;

    @Test
    void htmlElementsReadLikeNativeOnes() {
        var screen = WebScreen.parse(PAGE);
        var first = screen.digest().elements().get(0);

        assertEquals(1, first.id());
        assertEquals("button", first.className());
        assertEquals("save-autopay-button", first.resourceId(), "the HTML id sits where a resource-id would");
        assertEquals("Save daily with autopay", first.contentDesc());
        assertFalse(first.enabled());
        assertEquals(4, screen.digest().elements().size());
        assertTrue(screen.digest().asPromptText().contains("#2 [text] h2 text=\"Silver\""));
    }

    @Test
    void locatorsComeBestFirstTheWayTheRepoWritesThem() {
        var node = WebScreen.parse(PAGE).nodes().get(1);

        var values = WebScreen.candidates(node).stream().map(CandidateLocator::getValue).toList();

        assertEquals(List.of("save-autopay-button", "[data-testid=\"save\"]",
                "//button[normalize-space()=\"Save daily\"]", "button[aria-label=\"Save daily with autopay\"]"), values);
        assertEquals(CandidateLocator.Strategy.WEB_ID, WebScreen.candidates(node).get(0).getStrategy());
    }

    @Test
    void textHoldingBothQuoteKindsGetsNoTextLocatorRatherThanABrokenOne() {
        var node = WebScreen.parse(PAGE).nodes().get(3);

        assertTrue(WebScreen.candidates(node).isEmpty(), "XPath 1.0 cannot quote it, so nothing is better than wrong");
    }

    @Test
    void anElementWithNothingToFindItByHasNoLocators() {
        assertTrue(WebScreen.candidates(WebScreen.parse(PAGE).nodes().get(4)).isEmpty());
    }

    @Test
    void anythingButTheScriptsJsonIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> WebScreen.parse("<html>"));
        assertTrue(WebScreen.parse(null).digest().elements().isEmpty());
    }
}
