package komm.ui.avatar;

import javafx.scene.shape.SVGPath;
import javafx.scene.shape.Shape;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.scene.transform.Rotate;

import java.util.Locale;

/**
 * Geometry helpers for the preset avatars. All coordinates live on a 100×100 canvas centred on (50, 50).
 * Closed shapes are all wound clockwise (on screen), so overlapping subpaths of one path merge under the
 * non-zero fill rule instead of punching holes into each other.
 */
final class AvatarShapes {

    private AvatarShapes() {}

    static SVGPath path(String d) {
        SVGPath path = new SVGPath();
        path.setContent(d);
        return path;
    }

    /** An open line drawn with a stroke; the renderer supplies the paint. */
    static SVGPath line(String d, double width, StrokeLineCap cap) {
        SVGPath path = path(d);
        path.setFill(null);
        path.setStrokeWidth(width);
        path.setStrokeLineCap(cap);
        path.setStrokeLineJoin(StrokeLineJoin.MITER);
        return path;
    }

    static String circle(double x, double y, double r) {
        return ellipse(x, y, r, r);
    }

    static String ellipse(double x, double y, double rx, double ry) {
        return fmt("M%.3f %.3fA%.3f %.3f 0 1 1 %.3f %.3fA%.3f %.3f 0 1 1 %.3f %.3fZ",
                x - rx, y, rx, ry, x + rx, y, rx, ry, x - rx, y);
    }

    static String rect(double x, double y, double w, double h) {
        return fmt("M%.3f %.3fH%.3fV%.3fH%.3fZ", x, y, x + w, y + h, x);
    }

    /** Vertical bar with fully rounded ends, spanning {@code top..bottom}. */
    static String pill(double centerX, double top, double bottom, double width) {
        double r = width / 2;
        return fmt("M%.3f %.3fA%.3f %.3f 0 0 1 %.3f %.3fV%.3fA%.3f %.3f 0 0 1 %.3f %.3fZ",
                centerX - r, top + r, r, r, centerX + r, top + r, bottom - r, r, r, centerX - r, bottom - r);
    }

    /** Polygon with {@code corners} evenly spaced vertices, the first one pointing up. */
    static String polygon(double x, double y, double radius, int corners) {
        return star(x, y, radius, radius * Math.cos(Math.PI / corners), corners, false);
    }

    static String star(double x, double y, double outer, double inner, int points) {
        return star(x, y, outer, inner, points, true);
    }

    private static String star(double x, double y, double outer, double inner, int points, boolean spiky) {
        StringBuilder d = new StringBuilder();
        int steps = spiky ? points * 2 : points;
        for (int i = 0; i < steps; i++) {
            double angle = -Math.PI / 2 + i * 2 * Math.PI / steps;
            double radius = spiky && i % 2 == 1 ? inner : outer;
            d.append(fmt("%s%.3f %.3f", i == 0 ? "M" : "L",
                    x + radius * Math.cos(angle), y + radius * Math.sin(angle)));
        }
        return d.append('Z').toString();
    }

    /**
     * Pixel art from a bitmap ('X' = filled), centred on the canvas. One path for the whole bitmap, so
     * neighbouring cells never show anti-aliasing seams.
     */
    static String pixels(double cell, String... rows) {
        double left = 50 - rows[0].length() * cell / 2;
        double top = 50 - rows.length * cell / 2;
        StringBuilder d = new StringBuilder();
        for (int row = 0; row < rows.length; row++) {
            int col = 0;
            while (col < rows[row].length()) {
                if (rows[row].charAt(col) != 'X') {
                    col++;
                    continue;
                }
                int start = col;
                while (col < rows[row].length() && rows[row].charAt(col) == 'X') col++;
                d.append(rect(left + start * cell, top + row * cell, (col - start) * cell, cell));
            }
        }
        return d.toString();
    }

    /** {@code base} minus every one of {@code holes}. */
    static Shape minus(Shape base, Shape... holes) {
        Shape result = base;
        for (Shape hole : holes) result = Shape.subtract(result, hole);
        return result;
    }

    static Shape tilted(Shape shape, double degrees) {
        shape.getTransforms().add(new Rotate(degrees, 50, 50));
        return shape;
    }

    private static String fmt(String pattern, Object... args) {
        return String.format(Locale.ROOT, pattern, args);
    }
}
