package com.github.ozanaaslan.ts3jbridge.shadow;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;

/** The symbols in our windows, drawn in a square of 32 by 32. */
enum Icons {
    KEY, WARNING, MESSAGE, PENCIL, PERSON;

    private static Path2D path(double... p) {
        Path2D x = new Path2D.Double();
        x.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) {
            x.lineTo(p[i], p[i + 1]);
        }
        x.closePath();
        return x;
    }

    private static Area all(Shape... parts) {
        Area a = new Area();
        for (Shape s : parts) {
            a.add(new Area(s));
        }
        return a;
    }

    private static Area without(Shape from, Shape... holes) {
        Area a = new Area(from);
        a.subtract(all(holes));
        return a;
    }

    Shape shape() {
        return switch (this) {
            case KEY -> all(without(new Ellipse2D.Double(3, 9.5, 13, 13), new Ellipse2D.Double(7, 13.5, 5, 5)), new Rectangle2D.Double(15, 14.3, 14, 3.4), new Rectangle2D.Double(21, 16, 3, 5.5),
                    new Rectangle2D.Double(26, 16, 3, 4.5));
            case WARNING -> without(path(16, 4, 29, 27, 3, 27), new Rectangle2D.Double(14.6, 12, 2.8, 7.5), new Rectangle2D.Double(14.6, 21.3, 2.8, 2.8));
            case MESSAGE -> all(new RoundRectangle2D.Double(3.5, 6, 25, 16.5, 7, 7), path(9, 21, 9, 28, 17, 21));
            case PENCIL -> AffineTransform.getRotateInstance(Math.PI / 4, 16, 16).createTransformedShape(all(new Rectangle2D.Double(12.8, 7, 6.4, 16), path(12.8, 24.2, 19.2, 24.2, 16, 30),
                    new RoundRectangle2D.Double(12.8, 2.5, 6.4, 3.4, 2, 2)));
            case PERSON -> all(new Ellipse2D.Double(10.5, 4, 11, 11), new RoundRectangle2D.Double(5, 17, 22, 18, 16, 16)).createTransformedArea(new AffineTransform());
        };
    }

    /** @param size of the whole square */
    void paint(Graphics2D g, double x, double y, double size, Color color) {
        AffineTransform t = AffineTransform.getTranslateInstance(x, y);
        t.scale(size / 32, size / 32);
        g.setColor(color);
        if (this == PERSON) {
            Area a = new Area(shape());
            a.intersect(new Area(new Rectangle2D.Double(0, 0, 32, 28)));
            g.fill(t.createTransformedShape(a));
        } else {
            g.fill(t.createTransformedShape(shape()));
        }
    }
}
