package com.jar.flowcapture.plan;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FigmaLinkTest {

    @Test
    void readsTheFileAndNodeFromABrowserLink() {
        var link = FigmaLink.parse("https://www.figma.com/design/efrjJvUdrv9kF5smmToF6y/Manual-Buy-Flow?node-id=6221-140727&t=8IeMDIqZKs8A4Fkt-0");

        assertEquals("efrjJvUdrv9kF5smmToF6y", link.fileKey());
        assertEquals("6221:140727", link.nodeId(), "the API writes node ids with a colon");
    }

    @Test
    void readsOlderFileLinksAndEncodedIds() {
        var link = FigmaLink.parse("https://www.figma.com/file/AbC123/Name?type=design&node-id=12%3A34");

        assertEquals("AbC123", link.fileKey());
        assertEquals("12:34", link.nodeId());
    }

    @Test
    void aLinkToTheWholeFileIsRefusedWithHowToGetTheRightOne() {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> FigmaLink.parse("https://www.figma.com/design/efrjJvUdrv9kF5smmToF6y/Manual-Buy-Flow"));

        assertTrue(thrown.getMessage().contains("Copy link to selection"), thrown.getMessage());
    }

    @Test
    void somethingThatIsNotFigmaIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> FigmaLink.parse("https://example.com/design/x?node-id=1-2"));
        assertThrows(IllegalArgumentException.class, () -> FigmaLink.parse(" "));
    }

    @Test
    void severalLinksOnePerLineWithRepeatsDropped() {
        var links = FigmaLink.parseAll("""
                https://www.figma.com/design/K/N?node-id=1-2
                https://www.figma.com/design/K/N?node-id=3-4  https://www.figma.com/design/K/N?node-id=1-2
                """);

        assertEquals(List.of(new FigmaLink("K", "1:2"), new FigmaLink("K", "3:4")), links);
        assertTrue(FigmaLink.parseAll("  ").isEmpty());
    }
}
