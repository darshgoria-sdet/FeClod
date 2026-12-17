package com.jar.flowcapture.plan;

import java.util.List;

/**
 * The screens of a design, as the drafter reads them: each screen's name, every piece of copy
 * on it, and a picture.
 *
 * The copy is the valuable part for testing. "Buy Now", "Minimum amount is ₹10", "You Pay" —
 * these become the expected results a case checks, taken from the design rather than guessed.
 *
 * @param skipped screens beyond the limit, named so the plan can say what it did not read
 * @param notes   what a reader of the plan should know about how the design was read: an
 *                old saved copy used because Figma refused, screens without pictures
 */
public record FigmaDesign(String fileKey, String nodeId, String name, List<Screen> screens, List<String> skipped,
                          List<String> notes) {

    public FigmaDesign(String fileKey, String nodeId, String name, List<Screen> screens, List<String> skipped) {
        this(fileKey, nodeId, name, screens, skipped, List.of());
    }

    /**
     * @param texts       the copy, top to bottom, as the designer wrote it
     * @param imageBase64 a PNG of the screen, or null if Figma could not render it
     */
    public record Screen(String id, String name, List<String> texts, String imageBase64) {
        public Screen {
            texts = texts == null ? List.of() : List.copyOf(texts);
        }
    }

    public FigmaDesign {
        screens = screens == null ? List.of() : List.copyOf(screens);
        skipped = skipped == null ? List.of() : List.copyOf(skipped);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    /** This design with another's screens after its own. */
    public FigmaDesign plus(FigmaDesign other) {
        return new FigmaDesign(fileKey, nodeId, name, joined(screens, other.screens), joined(skipped, other.skipped),
                joined(notes, other.notes));
    }

    private static <T> List<T> joined(List<T> a, List<T> b) {
        return java.util.stream.Stream.concat(a.stream(), b.stream()).toList();
    }

    /** The copy of every screen, labelled, for the parts of drafting that do not need pictures. */
    public String asText() {
        StringBuilder out = new StringBuilder();
        for (Screen screen : screens) {
            out.append("[screen: ").append(screen.name()).append("]\n");
            for (String text : screen.texts()) out.append("- ").append(text).append('\n');
            out.append('\n');
        }
        return out.toString().strip();
    }
}
