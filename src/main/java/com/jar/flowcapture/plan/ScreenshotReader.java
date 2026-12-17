package com.jar.flowcapture.plan;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import javax.imageio.IIOImage;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;

/**
 * Turns uploaded pictures of a design into what a model can read: for a tester whose Figma
 * token cannot read the file, or who has no token at all.
 *
 * A picture is scaled down before a model sees it, which is harmless for one phone screen and
 * makes the copy unreadable in a wide shot of a whole board. So a wide one is also cut into
 * overlapping parts that each keep their detail.
 */
@Service
public class ScreenshotReader {

    public static final int MAX_SCREENSHOTS = 30;
    /** Models shrink anything longer than this themselves. */
    static final int MAX_SIDE = 1568;
    /** Enough that a line cut at the edge of one part is whole in the next. */
    private static final int OVERLAP = 120;
    /** A decoded picture costs four bytes a pixel whatever its file size. */
    private static final long MAX_PIXELS = 60_000_000L;

    public record Upload(String name, byte[] bytes) {}

    /**
     * @param image a JPEG of all of it, base64: a tenth of a PNG's size, so thirty fit in one call
     * @param parts the same picture cut up at readable size, or empty when the whole one is readable
     */
    public record Screenshot(String name, String image, List<String> parts) {}

    public List<Screenshot> read(List<Upload> uploads) {
        List<Screenshot> out = new ArrayList<>();
        for (Upload upload : uploads == null ? List.<Upload>of() : uploads) {
            try {
                if (upload.name().toLowerCase().endsWith(".pdf")) {
                    readPdf(upload, out);
                } else {
                    out.add(prepare(upload.name(), decode(upload)));
                }
            } catch (IOException e) {
                throw new IllegalArgumentException(upload.name() + " could not be read: " + e.getMessage(), e);
            }
            requireRoom(out.size());
        }
        return out;
    }

    private static void requireRoom(int count) {
        if (count > MAX_SCREENSHOTS) {
            throw new IllegalArgumentException("That is more than " + MAX_SCREENSHOTS
                    + " design screenshots. Keep the ones this feature needs.");
        }
    }

    private static void readPdf(Upload upload, List<Screenshot> out) throws IOException {
        try (PDDocument document = Loader.loadPDF(upload.bytes())) {
            int pages = document.getNumberOfPages();
            requireRoom(out.size() + pages);
            PDFRenderer renderer = new PDFRenderer(document);
            for (int i = 0; i < pages; i++) {
                var box = document.getPage(i).getCropBox();
                float longest = Math.max(box.getWidth(), box.getHeight());
                // Twice the model's limit, so a wide page still has detail to cut into parts.
                float scale = Math.min(3f, 2f * MAX_SIDE / Math.max(1f, longest));
                out.add(prepare(upload.name() + (pages > 1 ? " page " + (i + 1) : ""),
                        renderer.renderImage(i, scale, ImageType.RGB)));
            }
        }
    }

    private static BufferedImage decode(Upload upload) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(upload.bytes()))) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                throw new IllegalArgumentException(upload.name() + " is not a picture this can read. Upload PNG, JPG or PDF.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_PIXELS) {
                    throw new IllegalArgumentException(upload.name() + " is too large. Take it in two or three screenshots.");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    static Screenshot prepare(String name, BufferedImage picture) throws IOException {
        String whole = jpeg(scaled(picture, MAX_SIDE));
        int w = picture.getWidth(), h = picture.getHeight();
        // One phone screen: portrait, no taller than a phone, so shrinking leaves it readable.
        boolean onePhone = h >= w * 1.4 && h <= w * 2.6;
        if (onePhone || Math.max(w, h) <= MAX_SIDE) return new Screenshot(name, whole, List.of());

        BufferedImage detailed = scaled(picture, 2 * MAX_SIDE);
        List<String> parts = new ArrayList<>();
        for (int[] row : cuts(detailed.getHeight())) {
            for (int[] column : cuts(detailed.getWidth())) {
                parts.add(jpeg(detailed.getSubimage(column[0], row[0], column[1], row[1])));
            }
        }
        return new Screenshot(name, whole, parts);
    }

    /** Start and length of each piece along one side; overlapping when there are two or more. */
    static List<int[]> cuts(int length) {
        if (length <= MAX_SIDE) return List.of(new int[]{0, length});
        int count = (int) Math.ceil((length - OVERLAP) / (double) (MAX_SIDE - OVERLAP));
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int start = (int) ((long) (length - MAX_SIDE) * i / (count - 1));
            out.add(new int[]{start, MAX_SIDE});
        }
        return out;
    }

    /** On white, so a transparent export does not come out black. */
    private static BufferedImage scaled(BufferedImage in, int maxSide) {
        double scale = Math.min(1.0, maxSide / (double) Math.max(in.getWidth(), in.getHeight()));
        int w = Math.max(1, (int) Math.round(in.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(in.getHeight() * scale));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(in, 0, 0, w, h, Color.WHITE, null);
        g.dispose();
        return out;
    }

    private static String jpeg(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            ImageWriteParam quality = writer.getDefaultWriteParam();
            quality.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            quality.setCompressionQuality(0.9f);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, null), quality);
        } finally {
            writer.dispose();
        }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
