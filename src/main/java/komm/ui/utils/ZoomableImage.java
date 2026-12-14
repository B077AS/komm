package komm.ui.utils;

import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.geometry.Point2D;
import javafx.scene.Cursor;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import komm.App;
import komm.media.MediaImages;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Callable;

/**
 * The picture of a full-size viewer, with scroll wheel zoom (towards the pointer) and drag to pan.
 *
 * <p>The returned node fills the modal: the pane judges "outside" by its content's unzoomed size, so a
 * press on an enlarged picture would close it. Closing on a press beside the picture is done here instead.
 * The zoom sits on the picture and not on that node, which is left to the open and close animation.
 */
@Slf4j
public final class ZoomableImage {

    private static final double MAX_ZOOM = 6.0;
    /** Zoom factor of one wheel notch (a delta of 40). */
    private static final double NOTCH_FACTOR = 1.2;
    private static final double NOTCH_DELTA = 40.0;

    private final ImageView view;
    private final Callable<byte[]> original;
    private boolean sharpRequested;
    private double grabX, grabY;

    private ZoomableImage(ImageView view, Callable<byte[]> original) {
        this.view = view;
        this.original = original;
    }

    /**
     * @param view     the viewer's picture, already sized with fitWidth / fitHeight
     * @param original the file's bytes, decoded again at a higher resolution on the first zoom
     *                 (runs off the FX thread); null to keep the picture as it is (GIFs)
     */
    public static Region wrap(ImageView view, Callable<byte[]> original) {
        ZoomableImage zoom = new ZoomableImage(view, original);
        view.addEventHandler(MouseEvent.MOUSE_PRESSED, zoom::onPress);
        view.addEventHandler(MouseEvent.MOUSE_DRAGGED, zoom::onDrag);
        StackPane box = new StackPane(view);
        box.addEventHandler(ScrollEvent.SCROLL, zoom::onScroll);
        box.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
            if (e.getTarget() == box && e.getButton() == MouseButton.PRIMARY) App.getModalPane().hide();
        });
        return box;
    }

    private void onScroll(ScrollEvent e) {
        e.consume();
        double scale = view.getScaleX();
        double next = Math.max(1, Math.min(MAX_ZOOM, scale * Math.pow(NOTCH_FACTOR, e.getDeltaY() / NOTCH_DELTA)));
        if (next == scale) return;

        // Scaling is around the centre: shift so that the point under the pointer stays there.
        Point2D pointer = view.sceneToLocal(e.getSceneX(), e.getSceneY());
        double fromCentreX = pointer.getX() - view.getLayoutBounds().getCenterX();
        double fromCentreY = pointer.getY() - view.getLayoutBounds().getCenterY();
        view.setScaleX(next);
        view.setScaleY(next);
        pan(view.getTranslateX() + fromCentreX * (scale - next), view.getTranslateY() + fromCentreY * (scale - next));
        view.setCursor(next > 1 ? Cursor.MOVE : Cursor.DEFAULT);
        if (next > 1) sharpen();
    }

    private void onPress(MouseEvent e) {
        if (e.getButton() != MouseButton.PRIMARY) return;
        grabX = e.getSceneX() - view.getTranslateX();
        grabY = e.getSceneY() - view.getTranslateY();
    }

    private void onDrag(MouseEvent e) {
        if (!e.isPrimaryButtonDown() || view.getScaleX() <= 1) return;
        pan(e.getSceneX() - grabX, e.getSceneY() - grabY);
        e.consume();
    }

    /** Moves the picture, never further than its own edges: at no zoom it sits where it started. */
    private void pan(double x, double y) {
        double maxX = (view.getScaleX() - 1) * view.getLayoutBounds().getWidth() / 2;
        double maxY = (view.getScaleX() - 1) * view.getLayoutBounds().getHeight() / 2;
        view.setTranslateX(Math.max(-maxX, Math.min(maxX, x)));
        view.setTranslateY(Math.max(-maxY, Math.min(maxY, y)));
    }

    /** The viewer's picture is decoded at viewer size, which blurs when magnified: fetch more pixels once. */
    private void sharpen() {
        if (original == null || sharpRequested) return;
        sharpRequested = true;
        double w = view.getFitWidth() * 2, h = view.getFitHeight() * 2;
        MediaImages.LOADER.execute(() -> {
            try {
                Image sharp = MediaImages.decodeToFit(original.call(), w, h);
                Platform.runLater(() -> show(sharp));
            } catch (Exception ex) {
                log.debug("Could not decode a sharper picture: {}", ex.toString());
            }
        });
    }

    private void show(Image sharp) {
        if (view.getScene() == null || !App.getModalPane().isDisplay()) return;
        Image before = view.getImage();
        view.setImage(sharp);
        // The pane keeps its content after closing: don't leave the large picture in memory with it.
        App.getModalPane().displayProperty().addListener(new ChangeListener<>() {
            @Override
            public void changed(javafx.beans.value.ObservableValue<? extends Boolean> o, Boolean was, Boolean now) {
                if (now) return;
                view.setImage(before);
                App.getModalPane().displayProperty().removeListener(this);
            }
        });
    }
}
