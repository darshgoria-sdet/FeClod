package com.jar.flowcapture.plan;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/** Text pages are read as text; pages that are mostly pictures are also sent as a picture. */
class PrdReaderTest {

    private final PrdReader reader = new PrdReader();

    private static byte[] pdf(String... pageTexts) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pageTexts) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                    content.newLineAtOffset(40, 740);
                    for (String line : text.split("\n")) {
                        content.showText(line);
                        content.newLineAtOffset(0, -14);
                    }
                    content.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void aPageOfRulesIsTextAndAPageOfMockupsIsAlsoAPicture() throws IOException {
        String rules = ("User enters an amount below 10: show an inline error and disable Buy Now.\n").repeat(6);
        var prd = reader.readPdf("Buy Gold.pdf", pdf(rules, "Coupon Pop up"));

        assertEquals(2, prd.pages().size());
        assertTrue(prd.pages().get(0).text().contains("disable Buy Now"));
        assertFalse(prd.pages().get(0).hasImage(), "text says enough; a picture would only cost tokens");
        assertEquals("Coupon Pop up", prd.pages().get(1).text());
        assertTrue(prd.pages().get(1).hasImage(), "a caption over a mock-up is not the content");
        assertEquals(1, prd.imageCount());
        assertTrue(prd.asText().startsWith("[page 1]\n"));
    }

    @Test
    void anEmptyPageIsNotSentAsAWhitePicture() throws IOException {
        var prd = reader.readPdf("x.pdf", pdf(("Rules. ").repeat(60), ""));

        assertFalse(prd.pages().get(1).hasImage());
        assertEquals(0, prd.imageCount());
    }

    @Test
    void anythingThatIsNotAPdfIsRefusedWithAReason() {
        var thrown = assertThrows(IllegalArgumentException.class, () -> reader.readPdf("x.pdf", "hello".getBytes()));
        assertTrue(thrown.getMessage().contains("could not be read as a PDF"));
        assertThrows(IllegalArgumentException.class, () -> reader.readPdf("x.pdf", new byte[0]));
    }

    @Test
    void pastedTextIsOnePageWithoutPictures() {
        var prd = reader.readText("Pasted", "Line one   \n\n\n\nLine two");

        assertEquals(1, prd.pages().size());
        assertEquals("Line one\n\nLine two", prd.pages().get(0).text());
        assertThrows(IllegalArgumentException.class, () -> reader.readText("Pasted", "  "));
    }
}
