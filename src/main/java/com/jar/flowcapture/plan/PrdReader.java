package com.jar.flowcapture.plan;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Turns an uploaded PRD into {@link PrdDocument}.
 *
 * PDF because that is what both of the places PRDs are written in — Confluence and Google
 * Docs — export to, so one reader covers both until there is a direct link to either.
 */
@Slf4j
@Service
public class PrdReader {

    /** Past this many pages a "PRD" is a spec book, and the cost of reading it is a surprise. */
    public static final int MAX_PAGES = 40;
    /** Pictures are the expensive part of a model call; this many is plenty for one feature. */
    public static final int MAX_IMAGES = 8;
    /**
     * A page with less text than this is mostly picture. The sample Buy Gold PRD's mock-up
     * pages carry a caption or two ("Coupon Pop up", "Minimum Value Restriction case:") —
     * well under this — while its text pages run to several hundred characters.
     */
    static final int IMAGE_PAGE_TEXT_LIMIT = 250;
    /** 1.0 is 72 dpi: readable for the model, and a page stays a few hundred KB. */
    private static final float RENDER_SCALE = 1.25f;

    public PrdDocument readPdf(String name, byte[] pdf) {
        if (pdf == null || pdf.length == 0) {
            throw new IllegalArgumentException("The PRD file is empty");
        }
        try (PDDocument document = Loader.loadPDF(pdf)) {
            int pageCount = document.getNumberOfPages();
            if (pageCount > MAX_PAGES) {
                throw new IllegalArgumentException("The PRD has " + pageCount + " pages; the limit is " + MAX_PAGES
                        + ". Export only the feature's section.");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            PDFRenderer renderer = new PDFRenderer(document);
            List<PrdDocument.Page> pages = new ArrayList<>();
            int images = 0;
            for (int i = 0; i < pageCount; i++) {
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                String text = clean(stripper.getText(document));
                String image = null;
                if (text.length() < IMAGE_PAGE_TEXT_LIMIT && images < MAX_IMAGES) {
                    BufferedImage rendered = renderer.renderImage(i, RENDER_SCALE, ImageType.RGB);
                    // An export often ends on an empty page; a white picture tells the model nothing.
                    if (!isBlank(rendered)) {
                        image = png(rendered);
                        images++;
                    }
                }
                pages.add(new PrdDocument.Page(i + 1, text, image));
            }
            PrdDocument read = new PrdDocument(name, pages);
            log.info("Read PRD {}: {} pages, {} as images", name, pageCount, read.imageCount());
            return read;
        } catch (IOException e) {
            throw new IllegalArgumentException("That file could not be read as a PDF: " + e.getMessage(), e);
        }
    }

    /** Pasted text: one page, no pictures. */
    public PrdDocument readText(String name, String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("The PRD text is empty");
        }
        return new PrdDocument(name, List.of(new PrdDocument.Page(1, clean(text), null)));
    }

    /**
     * Exported PDFs break words where a style changed mid-word ("b elow", "O bjective") and
     * hard-wrap every line. The model reads through that; what is worth fixing is the noise
     * that costs tokens — runs of blank lines and trailing spaces.
     */
    static String clean(String text) {
        if (text == null) return "";
        return text.replace("\r", "")
                .replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .strip();
    }

    /** Every sampled pixel near white. Sampled, because a page is a million pixels. */
    static boolean isBlank(BufferedImage image) {
        for (int y = 0; y < image.getHeight(); y += 4) {
            for (int x = 0; x < image.getWidth(); x += 4) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
                if (r < 240 || g < 240 || b < 240) return false;
            }
        }
        return true;
    }

    private static String png(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
