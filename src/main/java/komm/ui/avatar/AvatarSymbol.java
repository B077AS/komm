package komm.ui.avatar;

import javafx.scene.shape.Shape;
import javafx.scene.shape.StrokeLineCap;
import lombok.Getter;

import java.util.List;
import java.util.function.Supplier;

import static komm.ui.avatar.AvatarShapes.*;

/**
 * The symbols a preset avatar can carry, drawn as vectors on a 100×100 canvas. Layers are painted in
 * list order. Every call to {@link #layers()} builds fresh nodes.
 */
@Getter
public enum AvatarSymbol {

    // ── Characters and nature ────────────────────────────────────────────────

    SPARK("Spark", () -> List.of(
            main("M50 17Q54 46 83 50Q54 54 50 83Q46 54 17 50Q46 46 50 17Z"))),

    CAT("Cat", () -> List.of(
            main("M25 24L41 36.5Q50 34.5 59 36.5L75 24L77 53C77 68 66 76 50 76C34 76 23 68 23 53Z"),
            cut(circle(39, 52, 4) + circle(61, 52, 4) + "M46 60H54L50 65Z"))),

    INVADER("Invader", () -> List.of(
            main(pixels(6,
                    "..X.....X..",
                    "...X...X...",
                    "..XXXXXXX..",
                    ".XX.XXX.XX.",
                    "XXXXXXXXXXX",
                    "X.XXXXXXX.X",
                    "X.X.....X.X",
                    "...XX.XX...")))),

    GHOST("Ghost", () -> List.of(
            main("M26 47A24 24 0 0 1 74 47V77L66 70L58 77L50 70L42 77L34 70L26 77Z"),
            cut(ellipse(41, 46, 4.5, 6.5) + ellipse(59, 46, 4.5, 6.5) + ellipse(50, 60, 5, 4)))),

    BOT("Bot", () -> List.of(
            soft(circle(50, 25, 5) + rect(48, 28, 4, 12) + pill(20.5, 51, 67, 5) + pill(79.5, 51, 67, 5)),
            main("M34 38H66Q74 38 74 46V72Q74 80 66 80H34Q26 80 26 72V46Q26 38 34 38Z"),
            cut(circle(40, 54, 6) + circle(60, 54, 6) + rect(40, 66, 20, 5)))),

    FOX("Fox", () -> List.of(
            main("M20 22L40 34Q50 31 60 34L80 22L78 48L50 78L22 48Z"),
            cut("M34 45L45 50L36 54ZM66 45L64 54L55 50Z" + circle(50, 67, 5)))),

    FROG("Frog", () -> List.of(
            main(circle(35, 35, 12) + circle(65, 35, 12) + ellipse(50, 56, 30, 21)),
            cut(circle(35, 34, 5) + circle(65, 34, 5) + "M34 59Q50 73 66 59Q50 66 34 59Z"))),

    BUNNY("Bunny", () -> List.of(
            soft(ellipse(38, 34, 7, 17) + ellipse(62, 34, 7, 17)),
            main(ellipse(50, 62, 25, 21)),
            cut(circle(41, 59, 3.5) + circle(59, 59, 3.5) + ellipse(50, 68, 4, 3)))),

    PLANET("Planet", AvatarSymbol::planet),

    MOON("Moon", () -> List.of(
            main(minus(path(circle(48.1, 50, 29)), path(circle(63.1, 40, 24)))),
            soft(circle(70.1, 32, 4) + circle(78.1, 51, 2.8)))),

    LEAF("Leaf", () -> List.of(
            main(line("M33.5 66.5L24.5 75.5", 5, StrokeLineCap.ROUND)),
            main("M30.5 69.5C20.5 41.5 42.5 20.5 78.5 21.5C79.5 57.5 58.5 79.5 30.5 69.5Z"),
            cut(line("M37.5 62.5L60.5 39.5", 3.5, StrokeLineCap.ROUND)))),

    PEAKS("Peaks", () -> List.of(
            soft("M42 70L63 37L84 70Z"),
            main("M16 70L39 30L62 70Z"))),

    WAVE("Wave", () -> List.of(
            main(line("M20 39Q27.5 30 35 39T50 39T65 39T80 39", 9, StrokeLineCap.ROUND)),
            soft(line("M20 61Q27.5 52 35 61T50 61T65 61T80 61", 9, StrokeLineCap.ROUND)))),

    BOLT("Bolt", () -> List.of(
            main("M57 16L28 55H47L43 84L72 45H53Z"))),

    // ── Objects and crests ───────────────────────────────────────────────────

    CUBE("Cube", AvatarSymbol::cube),

    HEX("Hex", () -> List.of(
            soft(polygon(50, 50, 33, 6)),
            main(polygon(50, 50, 18, 6)))),

    SHIELD("Shield", () -> List.of(
            main("M50 17.5L76 26.5V48.5Q75 69.5 50 82.5Q25 69.5 24 48.5V26.5Z"),
            cut(star(50, 48, 15, 6.4, 5)))),

    TOWER("Tower", () -> List.of(
            main(minus(
                    path(rect(27, 23, 10, 14) + rect(45, 23, 10, 14) + rect(63, 23, 10, 14)
                            + rect(27, 35, 46, 8) + "M33 43H67L70 77H30Z"),
                    path("M43 80V62A7 7 0 0 1 57 62V80Z"))))),

    ROCKET("Rocket", () -> List.of(
            soft("M41 42L25 63V71L41 62ZM59 42L75 63V71L59 62ZM42 66H58L50 84Z"),
            main("M50 15Q66 30 63 62H37Q34 30 50 15Z"),
            cut(circle(50, 39, 7)))),

    GAMEPAD("Gamepad", () -> List.of(
            main("M32 30H68C79 30 82 40 83 55C84 66 81 70 75 70C69 70 67 64 62 59.5H38"
                    + "C33 64 31 70 25 70C19 70 16 66 17 55C18 40 21 30 32 30Z"),
            cut("M31 36H37V42H43V48H37V54H31V48H25V42H31Z"
                    + circle(61.5, 49, 4.3) + circle(70.5, 41, 4.3)))),

    CODE("Code", () -> List.of(
            main(line("M36 35.5L21.5 50L36 64.5", 8, StrokeLineCap.BUTT)),
            main(line("M64 35.5L78.5 50L64 64.5", 8, StrokeLineCap.BUTT)),
            soft(line("M54.5 30L45.5 70", 6.5, StrokeLineCap.BUTT)))),

    MUSIC("Music", () -> List.of(
            main("M39 68V30L77 20.5V60H71V34L45 40.5V68Z" + circle(34, 68, 11) + circle(66, 60, 11)))),

    PALETTE("Palette", () -> List.of(
            main("M50 20C70 20 82 33 82 47C82 59 72 61 65 60C57 59 55 64 58 69C62 75 58 80 49 80"
                    + "C31 80 18 67 18 50C18 33 32 20 50 20Z"),
            cut(circle(36.2, 61.6, 5) + circle(32.3, 46.9, 5) + circle(41, 34.4, 5) + circle(56.2, 33.1, 5)))),

    FLAME("Flame", () -> List.of(
            main("M52 16Q56 32 66 41Q76 51 75 62Q73 83 50 84Q27 83 25 63Q24 50 36 39Q36 49 43 51"
                    + "Q38 31 52 16Z"),
            cut("M50 55Q62 65 60 73Q58 81 50 81Q42 81 40 73Q38 65 50 55Z"))),

    // Placed by visual weight: the cup sits near the middle and the light handle reaches further right.
    COFFEE("Coffee", () -> List.of(
            soft(line("M64.2 51H70.7A8.5 8.5 0 0 1 70.7 68H64.2", 6, StrokeLineCap.BUTT)),
            soft(pill(40.2, 21.5, 37.5, 5.5) + pill(52.2, 21.5, 37.5, 5.5)),
            main("M26.2 44H66.2V64Q66.2 78 52.2 78H40.2Q26.2 78 26.2 64Z"))),

    LIBRARY("Library", () -> List.of(
            main("M18 27.9Q34 20.9 48 30.9V74.9Q34 65.9 18 70.9Z"),
            soft("M82 27.9Q66 20.9 52 30.9V74.9Q66 65.9 82 70.9Z"))),

    LAB("Lab", () -> List.of(
            main("M40 19.5H60V25.5H57V40.5L74 69.5Q79 80.5 68 80.5H32Q21 80.5 26 69.5L43 40.5V25.5H40Z"),
            cut(circle(44, 67.5, 4.5) + circle(57, 60.5, 3) + circle(60, 71.5, 2.5)))),

    ANCHOR("Anchor", () -> List.of(
            main(minus(
                    path(circle(50, 25.5, 9) + rect(46, 32.5, 8, 45) + rect(35, 41.5, 30, 7)
                            + "M20 56.5H31Q35 71.5 50 72.5Q65 71.5 69 56.5H80Q75 83.5 50 83.5"
                            + "Q25 83.5 20 56.5Z"),
                    path(circle(50, 25.5, 3.5)))))),

    CROWN("Crown", () -> List.of(
            main("M22 65.5L18 30.5L36 44.5L50 22.5L64 44.5L82 30.5L78 65.5Z"),
            soft(rect(22, 69.5, 56, 8)))),

    // ── Shared ───────────────────────────────────────────────────────────────

    /** The five bars of the app icon, with the icon's proportions. */
    KOMM("Komm", () -> List.of(
            main(pill(24, 41, 59, 8) + pill(37, 33, 67, 8) + pill(50, 25, 75, 8)
                    + pill(63, 33, 67, 8) + pill(76, 41, 59, 8)))),

    /** First letter of the user or server name; drawn as text by {@link AvatarArt}. */
    MONOGRAM("Monogram", List::of);

    /** Which paint a layer takes: the symbol tone, the same tone faded, or the backdrop colour. */
    enum Role { MAIN, SOFT, CUT }

    record Layer(Role role, Shape shape) {}

    private final String label;
    @Getter(lombok.AccessLevel.NONE)
    private final Supplier<List<Layer>> geometry;

    AvatarSymbol(String label, Supplier<List<Layer>> geometry) {
        this.label = label;
        this.geometry = geometry;
    }

    List<Layer> layers() {
        return geometry.get();
    }

    private static Layer main(String d) { return main(path(d)); }
    private static Layer main(Shape s)  { return new Layer(Role.MAIN, s); }
    private static Layer soft(String d) { return soft(path(d)); }
    private static Layer soft(Shape s)  { return new Layer(Role.SOFT, s); }
    private static Layer cut(String d)  { return cut(path(d)); }
    private static Layer cut(Shape s)   { return new Layer(Role.CUT, s); }

    /** A tilted ringed planet: the ring passes behind the globe on top and in front of it below. */
    private static List<Layer> planet() {
        // Upper half of the globe's surroundings: where the back of the ring is hidden.
        Shape behind = Shape.intersect(path(circle(50, 50, 23)), path(rect(0, 0, 100, 50)));
        Shape ring = minus(path(ellipse(50, 50, 37, 12.5)), path(ellipse(50, 50, 29, 6.5)), behind);
        // A slightly wider copy of the ring's front half keeps a gap between it and the globe.
        Shape clearance = Shape.intersect(
                minus(path(ellipse(50, 50, 40, 15.5)), path(ellipse(50, 50, 26, 3.5))),
                path(rect(0, 50, 100, 50)));
        Shape globe = minus(path(circle(50, 50, 20)), clearance);
        return List.of(main(tilted(globe, -20)), soft(tilted(ring, -20)));
    }

    /** Isometric cube: three faces of one hexagon, separated by equally wide gaps. */
    private static List<Layer> cube() {
        double r = 32;
        double drop = 0.5; // the seam through the bottom corner trims it slightly
        double dx = r * Math.sqrt(3) / 2;
        double dy = r / 2;
        String top = String.format(java.util.Locale.ROOT, "M50 %.3fL%.3f %.3fL50 50L%.3f %.3fZ",
                50 - r, 50 + dx, 50 - dy, 50 - dx, 50 - dy);
        String left = String.format(java.util.Locale.ROOT, "M%.3f %.3fL50 50V%.3fL%.3f %.3fZ",
                50 - dx, 50 - dy, 50 + r, 50 - dx, 50 + dy);
        String right = String.format(java.util.Locale.ROOT, "M%.3f %.3fV%.3fL50 %.3fV50Z",
                50 + dx, 50 - dy, 50 + dy, 50 + r);
        return List.of(main(shiftedDown(minus(path(top), cubeSeams(dx, dy, r)), drop)),
                soft(shiftedDown(minus(path(left), cubeSeams(dx, dy, r)), drop)),
                soft(shiftedDown(minus(path(right), cubeSeams(dx, dy, r)), drop)));
    }

    private static Shape shiftedDown(Shape shape, double dy) {
        shape.setTranslateY(dy);
        return shape;
    }

    private static Shape cubeSeams(double dx, double dy, double r) {
        // Lines from the centre past the three shared corners.
        double k = 1.2;
        Shape seams = line(String.format(java.util.Locale.ROOT,
                "M50 50L%.3f %.3fM50 50L%.3f %.3fM50 50V%.3f",
                50 + dx * k, 50 - dy * k, 50 - dx * k, 50 - dy * k, 50 + r * k), 3.6, StrokeLineCap.ROUND);
        seams.setStroke(javafx.scene.paint.Color.BLACK);
        return seams;
    }
}
