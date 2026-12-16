package com.jar.flowcapture.plan;

import java.util.List;

/**
 * A PRD as the drafter reads it: the text of each page, and a picture of the pages whose
 * content is mostly images.
 *
 * Both, because PRDs are written in Confluence and Google Docs and then exported: the rules
 * are in the text, but the mock-ups, the coupon states and the flow diagrams are pasted in as
 * images, and a text extractor returns nothing for those pages at all. A drafter reading only
 * the text would not know those screens exist.
 */
public record PrdDocument(String name, List<Page> pages) {

    /**
     * @param imageBase64 a PNG of the page, or null when its text says enough
     */
    public record Page(int number, String text, String imageBase64) {
        public boolean hasImage() {
            return imageBase64 != null && !imageBase64.isBlank();
        }
    }

    public PrdDocument {
        pages = pages == null ? List.of() : List.copyOf(pages);
    }

    /** All the text, page by page, marked so the model can say where a requirement came from. */
    public String asText() {
        StringBuilder out = new StringBuilder();
        for (Page page : pages) {
            out.append("[page ").append(page.number()).append("]\n");
            out.append(page.text().isBlank() ? "(no text on this page; see its image)" : page.text().strip());
            out.append("\n\n");
        }
        return out.toString().strip();
    }

    public long imageCount() {
        return pages.stream().filter(Page::hasImage).count();
    }

    public boolean isEmpty() {
        return pages.stream().allMatch(p -> p.text().isBlank() && !p.hasImage());
    }
}
