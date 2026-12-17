package com.jar.flowcapture.autonomous;

import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

/**
 * A phone screenshot made small enough to send on every turn.
 *
 * A full one is about 2 MB and is priced by its pixels. The words on the screen go along as
 * text, so the picture only has to show layout, icons and what is selected.
 */
@Slf4j
final class ModelPicture {

    static final int LONGEST_SIDE = 1280;

    private ModelPicture() {
    }

    /** The picture as a smaller JPEG, or as it came when it cannot be read. */
    static String of(String base64) {
        if (base64 == null) return null;
        try {
            BufferedImage full = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64)));
            if (full == null) return base64;
            double scale = Math.min(1.0, (double) LONGEST_SIDE / Math.max(full.getWidth(), full.getHeight()));
            int width = Math.max(1, (int) Math.round(full.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(full.getHeight() * scale));
            BufferedImage small = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = small.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(full, 0, 0, width, height, Color.WHITE, null);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return ImageIO.write(small, "jpg", out) ? Base64.getEncoder().encodeToString(out.toByteArray()) : base64;
        } catch (Exception e) {
            log.debug("Sending the screenshot as it is: {}", e.getMessage());
            return base64;
        }
    }
}
