package komm.ui.avatar;

import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Bounds;
import javafx.geometry.Rectangle2D;
import javafx.scene.Group;
import javafx.scene.SnapshotParameters;
import javafx.scene.image.Image;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.Shape;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.text.TextBoundsType;
import javafx.scene.transform.Scale;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

import static komm.ui.avatar.AvatarShapes.*;

/** Turns an {@link AvatarDesign} into a live vector node or a PNG. FX application thread only. */
public final class AvatarArt {

    /** Side length of the picture uploaded for a preset. */
    public static final int EXPORT_SIZE = 256;

    private static final double CANVAS = 100;
    private static final double SOFT_OPACITY = 0.62;
    /** Dark ink looks see-through at the normal soft opacity. */
    private static final double INK_SOFT_OPACITY = 0.8;
    private static final double BACKDROP_OPACITY = 0.13;

    private AvatarArt() {}

    /** A circular vector avatar of the given diameter. {@code name} only matters for the monogram. */
    public static Region view(AvatarDesign design, String name, double size) {
        return circular(art(design, name), size);
    }

    /** Just the gradient and the pattern, without a symbol. */
    public static Region backdropView(AvatarDesign.Palette palette, AvatarDesign.Backdrop backdrop, double size) {
        return circular(background(palette, backdrop), size);
    }

    private static Region circular(Group art, double size) {
        art.getTransforms().add(new Scale(size / CANVAS, size / CANVAS));
        Pane pane = new Pane(art);
        pane.setMinSize(size, size);
        pane.setPrefSize(size, size);
        pane.setMaxSize(size, size);
        pane.setClip(new Circle(size / 2, size / 2, size / 2));
        return pane;
    }

    /** A square picture; the app clips avatars to a circle wherever it shows them. */
    public static Image image(AvatarDesign design, String name, int size) {
        Group art = art(design, name);
        art.getTransforms().add(new Scale(size / CANVAS, size / CANVAS));
        SnapshotParameters params = new SnapshotParameters();
        params.setFill(Color.TRANSPARENT);
        params.setViewport(new Rectangle2D(0, 0, size, size));
        return art.snapshot(params, null);
    }

    public static BufferedImage bufferedImage(AvatarDesign design, String name, int size) {
        return SwingFXUtils.fromFXImage(image(design, name, size), null);
    }

    public static byte[] png(AvatarDesign design, String name) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(bufferedImage(design, name, EXPORT_SIZE), "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to encode avatar image", e);
        }
    }

    private static Group art(AvatarDesign design, String name) {
        Color from = Color.web(design.palette().getFrom());
        Color to = Color.web(design.palette().getTo());
        Color tone = Color.web(design.tone().getColor());
        // Details are cut in the background colour that contrasts with the symbol.
        Color cut = design.tone() == AvatarDesign.Tone.INK ? to : from;

        Group art = background(design.palette(), design.backdrop());

        if (design.symbol() == AvatarSymbol.MONOGRAM) {
            art.getChildren().add(monogram(name, tone));
        } else {
            for (AvatarSymbol.Layer layer : design.symbol().layers()) {
                Shape shape = layer.shape();
                Color paint = layer.role() == AvatarSymbol.Role.CUT ? cut : tone;
                // A shape with a stroke width but no fill is an open line.
                if (shape.getFill() == null) shape.setStroke(paint);
                else shape.setFill(paint);
                // Main and cut layers stay opaque, so a faded layer underneath never shines through them.
                if (layer.role() == AvatarSymbol.Role.SOFT) shape.setOpacity(design.tone() == AvatarDesign.Tone.INK ? INK_SOFT_OPACITY : SOFT_OPACITY);
                art.getChildren().add(shape);
            }
        }
        return art;
    }

    private static Group background(AvatarDesign.Palette palette, AvatarDesign.Backdrop pattern) {
        Rectangle fill = new Rectangle(CANVAS, CANVAS);
        fill.setFill(new LinearGradient(0, 0, 1, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0, Color.web(palette.getFrom())), new Stop(1, Color.web(palette.getTo()))));
        Group art = new Group(fill);

        Shape shape = backdrop(pattern);
        if (shape != null) {
            shape.setFill(Color.WHITE);
            shape.setOpacity(BACKDROP_OPACITY);
            art.getChildren().add(shape);
        }
        // Some patterns reach past the canvas; keep the node's bounds exactly 100×100.
        art.setClip(new Rectangle(CANVAS, CANVAS));
        return art;
    }

    private static Text monogram(String name, Color tone) {
        Text text = new Text(initial(name));
        text.setFont(Font.font("System", FontWeight.BOLD, 44));
        text.setFill(tone);
        // Centre on the inked area, not on the line box, which sits visibly low.
        text.setBoundsType(TextBoundsType.VISUAL);
        Bounds ink = text.getLayoutBounds();
        text.setTranslateX(CANVAS / 2 - ink.getCenterX());
        text.setTranslateY(CANVAS / 2 - ink.getCenterY());
        return text;
    }

    static String initial(String name) {
        if (name == null) return "?";
        return name.codePoints()
                .filter(Character::isLetterOrDigit)
                .mapToObj(c -> Character.toString(c).toUpperCase())
                .findFirst()
                .orElse("?");
    }

    private static Shape backdrop(AvatarDesign.Backdrop backdrop) {
        return switch (backdrop) {
            case NONE -> null;
            case SHEEN -> path(circle(76, 22, 40));
            case RINGS -> minus(path(circle(50, 50, 46)), path(circle(50, 50, 38)));
            case SPLIT -> path("M100 0V100H0Z");
            case STRIPES -> {
                // 45° bands, each described by the x + y range it covers.
                StringBuilder bands = new StringBuilder();
                for (int start = 28; start <= 148; start += 40) {
                    bands.append("M").append(start).append(" 0H").append(start + 18)
                            .append("L").append(start - 82).append(" 100H").append(start - 100).append("Z");
                }
                yield path(bands.toString());
            }
            case HORIZON -> path("M0 66Q50 50 100 66V100H0Z");
        };
    }
}
