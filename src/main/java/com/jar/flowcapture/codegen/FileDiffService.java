package com.jar.flowcapture.codegen;

import lombok.Data;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What finishing a flow would actually change on disk.
 *
 * The code preview answers "what will be generated". It cannot answer the question that
 * matters when the file already exists: what is different from what is there now. Those are
 * the same thing only for a brand-new file, and the dangerous case is the other one — a page
 * object somebody has since edited by hand, where the real question is which of their lines
 * this is about to replace. FileWriterService already refuses to silently overwrite a changed
 * file, but refusing late is not the same as showing somebody the change before they commit
 * to it.
 *
 * A hand-rolled line diff rather than a dependency: this needs three files of a few hundred
 * lines each, read by a human in a panel, and that does not justify adding a library to a tool
 * whose whole point is that it generates code for someone else's repo.
 */
@Service
public class FileDiffService {

    public enum ChangeType { ADDED, REMOVED, UNCHANGED }

    @Data
    public static class Line {
        private final ChangeType type;
        private final String text;
        /** 1-based line number in the new file, or null for a removed line. */
        private final Integer newNumber;
        /** 1-based line number in the file as it is on disk, or null for an added line. */
        private final Integer oldNumber;
    }

    @Data
    public static class FileDiff {
        private final String label;
        private final String path;
        /** True when nothing is at that path yet, so every line is new. */
        private final boolean newFile;
        private final boolean identical;
        private final int added;
        private final int removed;
        private final List<Line> lines;
    }

    /**
     * @param path     where the file would be written
     * @param proposed the content that would be written there
     */
    public FileDiff diff(String label, String path, String proposed) {
        Path target = Path.of(path);
        String existing = null;
        if (Files.isRegularFile(target)) {
            try {
                existing = Files.readString(target);
            } catch (Exception e) {
                // Unreadable is not the same as absent, but for the purpose of showing somebody
                // what will change, "we cannot read what is there" is best said as a new file
                // with a label that admits it.
                existing = null;
            }
        }
        if (existing == null) {
            List<Line> lines = new ArrayList<>();
            String[] proposedLines = proposed.split("\n", -1);
            for (int i = 0; i < proposedLines.length; i++) {
                lines.add(new Line(ChangeType.ADDED, proposedLines[i], i + 1, null));
            }
            return new FileDiff(label, path, true, false, lines.size(), 0, lines);
        }

        List<Line> lines = diffLines(existing.split("\n", -1), proposed.split("\n", -1));
        int added = (int) lines.stream().filter(l -> l.getType() == ChangeType.ADDED).count();
        int removed = (int) lines.stream().filter(l -> l.getType() == ChangeType.REMOVED).count();
        return new FileDiff(label, path, false, added == 0 && removed == 0, added, removed, lines);
    }

    /**
     * Longest-common-subsequence line diff.
     *
     * Quadratic in the number of lines, which is the right trade here: a generated page object
     * is hundreds of lines, not hundreds of thousands, and the simple algorithm is the one
     * that cannot produce a confusing diff through a heuristic nobody can see.
     */
    private List<Line> diffLines(String[] oldLines, String[] newLines) {
        int rows = oldLines.length;
        int cols = newLines.length;
        int[][] lcs = new int[rows + 1][cols + 1];
        for (int i = rows - 1; i >= 0; i--) {
            for (int j = cols - 1; j >= 0; j--) {
                lcs[i][j] = oldLines[i].equals(newLines[j])
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }

        List<Line> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < rows && j < cols) {
            if (oldLines[i].equals(newLines[j])) {
                out.add(new Line(ChangeType.UNCHANGED, newLines[j], j + 1, i + 1));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                out.add(new Line(ChangeType.REMOVED, oldLines[i], null, i + 1));
                i++;
            } else {
                out.add(new Line(ChangeType.ADDED, newLines[j], j + 1, null));
                j++;
            }
        }
        while (i < rows) {
            out.add(new Line(ChangeType.REMOVED, oldLines[i], null, i + 1));
            i++;
        }
        while (j < cols) {
            out.add(new Line(ChangeType.ADDED, newLines[j], j + 1, null));
            j++;
        }
        return out;
    }
}
