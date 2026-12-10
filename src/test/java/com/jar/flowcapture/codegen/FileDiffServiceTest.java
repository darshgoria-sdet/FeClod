package com.jar.flowcapture.codegen;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** What finishing a flow would actually change on disk. */
class FileDiffServiceTest {

    private final FileDiffService diffs = new FileDiffService();

    @TempDir
    Path tempDir;

    @Test
    void aFileThatIsNotThereYetIsAllNew() {
        Path target = tempDir.resolve("NewPage.java");
        var diff = diffs.diff("Page", target.toString(), "line one\nline two");

        assertTrue(diff.isNewFile());
        assertFalse(diff.isIdentical());
        assertEquals(2, diff.getAdded());
        assertEquals(0, diff.getRemoved());
    }

    @Test
    void generatingTheSameFileTwiceShowsNoChange() throws Exception {
        Path target = tempDir.resolve("Same.java");
        Files.writeString(target, "public class Same {}\n");
        var diff = diffs.diff("Page", target.toString(), "public class Same {}\n");

        assertTrue(diff.isIdentical());
        assertEquals(0, diff.getAdded());
        assertEquals(0, diff.getRemoved());
    }

    @Test
    void aChangedLineReadsAsOneRemovalAndOneAddition() throws Exception {
        Path target = tempDir.resolve("Edited.java");
        Files.writeString(target, "one\ntwo\nthree\n");
        var diff = diffs.diff("Page", target.toString(), "one\nTWO\nthree\n");

        assertEquals(1, diff.getAdded());
        assertEquals(1, diff.getRemoved());
        // The lines somebody would be replacing, named rather than summarised.
        assertTrue(diff.getLines().stream().anyMatch(line ->
                line.getType() == FileDiffService.ChangeType.REMOVED && line.getText().equals("two")));
        assertTrue(diff.getLines().stream().anyMatch(line ->
                line.getType() == FileDiffService.ChangeType.ADDED && line.getText().equals("TWO")));
        // Everything else stays, so the change can be read in its context.
        assertEquals(2, diff.getLines().stream()
                .filter(line -> line.getType() == FileDiffService.ChangeType.UNCHANGED
                        && !line.getText().isEmpty())
                .count());
    }

    @Test
    void anInsertedLineDoesNotShowAsEverythingBelowItChanging() throws Exception {
        Path target = tempDir.resolve("Inserted.java");
        Files.writeString(target, "a\nb\nc\nd\n");
        var diff = diffs.diff("Page", target.toString(), "a\nb\nNEW\nc\nd\n");

        // The point of a real diff rather than a line-by-line comparison: one line moved in,
        // not three lines rewritten.
        assertEquals(1, diff.getAdded());
        assertEquals(0, diff.getRemoved());
    }
}
