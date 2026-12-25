package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import javax.swing.JComponent;

/** The usual look, and the round pictures of ranks and people. */
final class Look extends com.github.ozanaaslan.ts3jbridge.api.ui.Look {

    private Look() {}

    /** A round picture: this one, or the shape, or else the first letter of the name. */
    static void badge(Graphics2D g2, double x, double y, double size, Color color, Icons shape, String name, java.awt.Image picture) {
        if (picture != null && shape == null) {
            java.awt.Shape old = g2.getClip();
            g2.clip(new Ellipse2D.Double(x, y, size, size));
            picture(g2, picture, x, y, size, false);
            g2.setClip(old);
            return;
        }
        g2.setColor(mix(card(), color, dark() ? 0.35 : 0.2));
        g2.fill(new Ellipse2D.Double(x, y, size, size));
        if (picture != null) {
            picture(g2, picture, x + size * 0.22, y + size * 0.22, size * 0.56, true);
            return;
        }
        Color front = dark() ? mix(color, Color.WHITE, 0.45) : mix(color, Color.BLACK, 0.15);
        if (shape != null) {
            shape.paint(g2, x + size * 0.24, y + size * 0.24, size * 0.52, front);
            return;
        }
        g2.setColor(front);
        g2.setFont(g2.getFont().deriveFont(Font.BOLD, (float) (size * 0.42)));
        java.awt.FontMetrics m = g2.getFontMetrics();
        String first = name.isEmpty() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(java.util.Locale.ROOT);
        g2.drawString(first, (float) (x + (size - m.stringWidth(first)) / 2), (float) (y + (size - m.getHeight()) / 2 + m.getAscent()));
    }

    /** @param whole all of it, or as much as fills the square */
    private static void picture(Graphics2D g2, java.awt.Image picture, double x, double y, double size, boolean whole) {
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        int w = picture.getWidth(null);
        int h = picture.getHeight(null);
        double scale = size / (whole ? Math.max(w, h) : Math.min(w, h));
        g2.drawImage(picture, (int) Math.round(x - (w * scale - size) / 2), (int) Math.round(y - (h * scale - size) / 2), (int) Math.ceil(w * scale), (int) Math.ceil(h * scale), null);
    }

    static final class Badge extends JComponent {
        private static final long serialVersionUID = 1L;
        private final Color color;
        private final Icons shape;
        private final String name;
        private final transient java.awt.Image picture;

        Badge(Color color, Icons shape, String name, java.awt.Image picture) {
            this.color = color;
            this.shape = shape;
            this.name = name;
            this.picture = picture;
            setPreferredSize(new Dimension(44, 44));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            g2.setFont(getFont());
            badge(g2, 0, (getHeight() - 44) / 2.0, 44, color, shape, name, picture);
            g2.dispose();
        }
    }
}
