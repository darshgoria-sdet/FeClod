package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.inspect.PageSourceTreeService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the model is shown of a screen.
 *
 * Everything here goes through the real PageSourceTreeService on real-shaped UiAutomator2
 * XML, because the thing being tested is a judgment about which nodes matter — and that
 * judgment is only meaningful against the scaffolding an actual Android screen carries.
 */
class ScreenDigestServiceTest {

    private final PageSourceTreeService trees = new PageSourceTreeService();
    private final ScreenDigestService digests = new ScreenDigestService();

    private ScreenDigestService.ScreenDigest digestOf(String xml) {
        return digests.digest(trees.build(xml, null, null));
    }

    private static final String REWARDS_SCREEN = """
            <hierarchy rotation="0">
              <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id=""
                  content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                <android.view.ViewGroup class="android.view.ViewGroup" resource-id="com.jar.app:id/root"
                    content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                  <android.widget.TextView class="android.widget.TextView" resource-id="com.jar.app:id/title"
                      content-desc="" text="Jar Rewards" bounds="[48,200][600,280]" clickable="false" enabled="true"/>
                  <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id="com.jar.app:id/rewards_tab"
                      content-desc="" text="" bounds="[0,2100][360,2322]" clickable="true" enabled="true">
                    <android.widget.TextView class="android.widget.TextView" resource-id=""
                        content-desc="" text="Rewards" bounds="[80,2200][280,2260]" clickable="false" enabled="true"/>
                  </android.widget.FrameLayout>
                  <android.widget.EditText class="android.widget.EditText" resource-id="com.jar.app:id/amount"
                      content-desc="" text="" bounds="[48,900][1032,1000]" clickable="true" enabled="true"/>
                  <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/proceed"
                      content-desc="Proceed to payment" text="" bounds="[48,1200][1032,1320]"
                      clickable="true" enabled="false"/>
                </android.view.ViewGroup>
              </android.widget.FrameLayout>
            </hierarchy>
            """;

    @Test
    void layoutScaffoldingIsLeftOut() {
        var digest = digestOf(REWARDS_SCREEN);

        // The two wrapping containers carry no words and nothing can be done to them.
        assertTrue(digest.elements().stream().noneMatch(e -> e.resourceId().endsWith("id/root")),
                digest.asPromptText());
        assertTrue(digest.totalNodes() > digest.elements().size(),
                "the digest should be smaller than the tree it came from");
    }

    @Test
    void aTappableContainerTakesTheLabelInsideItAsItsOwn() {
        var digest = digestOf(REWARDS_SCREEN);

        var tab = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/rewards_tab"))
                .findFirst().orElseThrow();
        // The thing to tap is the container; the thing that names it is the TextView. One line.
        assertEquals("Rewards", tab.text());
        assertTrue(tab.clickable());

        // And the label does not also appear on its own, or the model has two ids for one thing
        // and no way to tell which one a tap should use.
        assertEquals(1, digest.elements().stream()
                .filter(e -> "Rewards".equals(e.text())).count(), digest.asPromptText());
    }

    @Test
    void aStandaloneLabelIsStillReported() {
        var digest = digestOf(REWARDS_SCREEN);
        var title = digest.elements().stream()
                .filter(e -> "Jar Rewards".equals(e.text())).findFirst().orElseThrow();
        assertFalse(title.clickable());
    }

    @Test
    void anInputIsMarkedAsOneRatherThanAsSomethingToTap() {
        var digest = digestOf(REWARDS_SCREEN);
        var amount = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/amount")).findFirst().orElseThrow();

        assertTrue(amount.editable());
        assertTrue(digest.asPromptText().contains("[input]"), digest.asPromptText());
    }

    @Test
    void aDisabledControlSaysSo() {
        var digest = digestOf(REWARDS_SCREEN);
        var proceed = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/proceed")).findFirst().orElseThrow();

        assertFalse(proceed.enabled());
        // Without this the model taps it, nothing happens, and the flow records a step that
        // does nothing.
        assertTrue(digest.asPromptText().contains("disabled"), digest.asPromptText());
    }

    @Test
    void aRowWithSeveralLabelsKeepsThemAllRatherThanPickingOne() {
        var digest = digestOf("""
                <hierarchy>
                  <android.view.ViewGroup class="android.view.ViewGroup" resource-id="com.jar.app:id/card"
                      content-desc="" text="" bounds="[0,0][1080,300]" clickable="true" enabled="true">
                    <android.widget.TextView class="android.widget.TextView" resource-id=""
                        content-desc="" text="24K Gold" bounds="[20,20][500,80]" clickable="false" enabled="true"/>
                    <android.widget.TextView class="android.widget.TextView" resource-id=""
                        content-desc="" text="Rs 6,432/gm" bounds="[20,100][500,160]" clickable="false" enabled="true"/>
                  </android.view.ViewGroup>
                </hierarchy>
                """);

        // Choosing one of them would quietly misname the element, so the card keeps no text and
        // both labels are listed.
        var card = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/card")).findFirst().orElseThrow();
        assertEquals("", card.text());
        assertEquals(2, digest.elements().stream().filter(e -> !e.text().isBlank()).count());
    }

    @Test
    void aTappableThingInsideATappableThingKeepsItsOwnIdentity() {
        var digest = digestOf("""
                <hierarchy>
                  <android.view.ViewGroup class="android.view.ViewGroup" resource-id="com.jar.app:id/row"
                      content-desc="" text="" bounds="[0,0][1080,300]" clickable="true" enabled="true">
                    <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/close"
                        content-desc="" text="Close" bounds="[900,20][1060,180]" clickable="true" enabled="true"/>
                  </android.view.ViewGroup>
                </hierarchy>
                """);

        var row = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/row")).findFirst().orElseThrow();
        assertEquals("", row.text(), "the row must not claim the button's word");
        assertTrue(digest.elements().stream().anyMatch(e -> e.resourceId().endsWith("id/close")));
    }

    @Test
    void aZeroAreaNodeIsNotOffered() {
        var digest = digestOf("""
                <hierarchy>
                  <android.widget.TextView class="android.widget.TextView" resource-id="com.jar.app:id/ghost"
                      content-desc="" text="invisible" bounds="[0,0][0,0]" clickable="true" enabled="true"/>
                </hierarchy>
                """);

        // Common once allowInvisibleElements is on, which is exactly when this matters: it
        // cannot be tapped and cannot be read, whatever its attributes claim.
        assertTrue(digest.elements().isEmpty(), digest.asPromptText());
    }

    @Test
    void theTapPointIsTheCentreOfTheElement() {
        var digest = digestOf(REWARDS_SCREEN);
        var tab = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/rewards_tab")).findFirst().orElseThrow();

        assertArrayEquals(new int[]{180, 2211}, tab.centre());
    }

    @Test
    void thePromptTextNamesEachElementByTheIdTheRunnerWillUse() {
        var digest = digestOf(REWARDS_SCREEN);
        var tab = digest.elements().stream()
                .filter(e -> e.resourceId().endsWith("id/rewards_tab")).findFirst().orElseThrow();

        String prompt = digest.asPromptText();
        assertTrue(prompt.contains("#" + tab.id() + " "), prompt);
        // The package prefix is identical on every line and the full class name says nothing
        // the short one does not.
        assertTrue(prompt.contains("id=rewards_tab"), prompt);
        assertTrue(prompt.contains("FrameLayout"), prompt);
        assertFalse(prompt.contains("android.widget.FrameLayout"), prompt);
    }

    @Test
    void anEmptyScreenSaysSoRatherThanReturningNothing() {
        var digest = digestOf("""
                <hierarchy>
                  <android.widget.FrameLayout class="android.widget.FrameLayout" resource-id=""
                      content-desc="" text="" bounds="[0,0][1080,2400]" clickable="false" enabled="true"/>
                </hierarchy>
                """);

        assertTrue(digest.elements().isEmpty());
        assertTrue(digest.asPromptText().contains("probably still loading"), digest.asPromptText());
    }

    @Test
    void aVeryBusyScreenIsCappedAndSaysThatItWas() {
        StringBuilder xml = new StringBuilder("<hierarchy>");
        for (int i = 0; i < ScreenDigestService.MAX_ELEMENTS + 25; i++) {
            xml.append("<android.widget.Button class='android.widget.Button' resource-id='com.jar.app:id/b")
                    .append(i).append("' content-desc='' text='item ").append(i)
                    .append("' bounds='[0,").append(i * 10).append("][100,").append(i * 10 + 8)
                    .append("]' clickable='true' enabled='true'/>");
        }
        xml.append("</hierarchy>");

        var digest = digestOf(xml.toString());
        assertEquals(ScreenDigestService.MAX_ELEMENTS, digest.elements().size());
        assertTrue(digest.truncated());
        // Overflow is reported, not hidden: a model choosing from a silently cut list has no
        // way to know the thing it wants was dropped.
        assertTrue(digest.asPromptText().contains("truncated"), digest.asPromptText());
    }

    @Test
    void onlyAnElementWithNothingElseToGoByCarriesItsPosition() {
        var digest = digestOf("""
                <hierarchy>
                  <android.view.View class="android.view.View" resource-id=""
                      content-desc="" text="" bounds="[0,500][540,900]" clickable="true" enabled="true"/>
                  <android.widget.Button class="android.widget.Button" resource-id="com.jar.app:id/next"
                      content-desc="" text="Next" bounds="[40,100][1040,220]" clickable="true" enabled="true"/>
                </hierarchy>
                """);

        String[] lines = digest.asPromptText().split("\n");
        String named = java.util.Arrays.stream(lines).filter(l -> l.contains("id=next")).findFirst().orElseThrow();
        String bare = java.util.Arrays.stream(lines).filter(l -> l.contains(" View")).findFirst().orElseThrow();

        // A bare Compose card is told apart from its neighbours only by where it sits, so that
        // stays. A named element needs no position: the model never acts on coordinates.
        assertTrue(bare.contains("at=(270,700)"), bare);
        assertFalse(named.contains("at=("), named);
    }
}
