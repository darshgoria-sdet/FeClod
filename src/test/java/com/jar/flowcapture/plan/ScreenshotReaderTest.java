package com.jar.flowcapture.plan;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ScreenshotReaderTest {

    private final ScreenshotReader reader = new ScreenshotReader();

    private static ScreenshotReader.Upload picture(int w, int h) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB), "png", out);
        return new ScreenshotReader.Upload("a.png", out.toByteArray());
    }

    private static BufferedImage open(String base64) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64)));
    }

    @Test
    void aPhoneScreenIsOnePictureAndAWideBoardIsAlsoCutUp() throws IOException {
        var phone = reader.read(List.of(picture(1200, 2670))).get(0);
        assertEquals(List.of(), phone.parts());
        assertEquals(ScreenshotReader.MAX_SIDE, open(phone.image()).getHeight());
        assertEquals(0xFFFFFFFF, open(phone.image()).getRGB(5, 5), "a transparent export is shown on white");
        assertTrue(phone.image().startsWith("/9j/"), "how BifrostClient knows it is a JPEG");

        var board = reader.read(List.of(picture(3000, 1400))).get(0);
        assertEquals(2, board.parts().size());
        for (String part : board.parts()) assertTrue(open(part).getWidth() <= ScreenshotReader.MAX_SIDE);
    }

    @Test
    void theCutsCoverEverythingAndOverlap() {
        for (int length : new int[]{1568, 1569, 3000, 3136}) {
            int covered = 0;
            for (int[] cut : ScreenshotReader.cuts(length)) {
                assertTrue(cut[0] == 0 || cut[0] < covered, "no gap at " + length);
                covered = cut[0] + cut[1];
            }
            assertEquals(length, covered);
        }
    }

    @Test
    void whatIsNotAPictureAndTooManyAreRefused() throws IOException {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> reader.read(List.of(new ScreenshotReader.Upload("a.webp", new byte[]{1, 2, 3}))));
        assertTrue(thrown.getMessage().contains("a.webp"), thrown.getMessage());
        var many = Collections.nCopies(ScreenshotReader.MAX_SCREENSHOTS + 1, picture(10, 10));
        assertThrows(IllegalArgumentException.class, () -> reader.read(many));
    }
}
