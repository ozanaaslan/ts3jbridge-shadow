package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/** Small pictures for TeamSpeak's window. What strangers sent is read with Java and written anew. */
final class Pictures {

    private static final long MOST_PIXELS = 60_000_000;

    private Pictures() {}

    static boolean is(String name) {
        return name.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|gif|bmp)");
    }

    /** At most this large, as PNG, or as JPEG if that is needed for the number of bytes. Of a GIF it is the first picture. */
    static Path small(Path from, Path to, int wide, int high, long bytes) throws IOException {
        BufferedImage p = read(from);
        double scale = Math.min(1, Math.min((double) wide / p.getWidth(), (double) high / p.getHeight()));
        while (p.getWidth() * scale * 2 < p.getWidth() / 2.0) { // in halves, so that thin lines do not get lost
            p = draw(p, p.getWidth() / 2, p.getHeight() / 2, true);
            scale *= 2;
        }
        int w = Math.max(1, (int) Math.round(p.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(p.getHeight() * scale));
        ImageIO.write(draw(p, w, h, true), "png", to.toFile());
        if (Files.size(to) > bytes) {
            ImageIO.write(draw(p, w, h, false), "jpg", to.toFile());
        }
        if (Files.size(to) > bytes) {
            throw new IOException("The picture could not be made small enough.");
        }
        return to;
    }

    private static BufferedImage draw(BufferedImage p, int w, int h, boolean clear) {
        BufferedImage out = new BufferedImage(w, h, clear && p.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(p, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static BufferedImage read(Path file) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(file.toFile())) {
            Iterator<ImageReader> readers = in == null ? java.util.Collections.emptyIterator() : ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("This is no picture that can be read.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MOST_PIXELS) {
                    throw new IOException("The picture is too large.");
                }
                return reader.read(0);
            } catch (RuntimeException e) {
                throw new IOException("The picture is damaged.", e);
            } finally {
                reader.dispose();
            }
        }
    }
}
