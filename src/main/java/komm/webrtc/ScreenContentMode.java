package komm.webrtc;

import dev.onvoid.webrtc.media.video.VideoContentHint;
import lombok.Getter;

import java.util.Locale;

/**
 * What a screen share gives up first when bandwidth or CPU runs short, set as the video track's
 * content hint.
 */
@Getter
public enum ScreenContentMode {

    /** Keeps the resolution and lowers the frame rate: text, code, documents. WebRTC's own choice for screens. */
    CLARITY("Clarity", VideoContentHint.DEFAULT,
            "Keeps text sharp. On a slow connection or CPU the frame rate drops."),
    /** Keeps the frame rate and lowers the resolution: games, video, animation. */
    MOTION("Motion", VideoContentHint.MOTION,
            "Keeps games and video smooth. On a slow connection or CPU the picture gets less sharp.");

    private final String displayName;
    private final VideoContentHint contentHint;
    private final String description;

    ScreenContentMode(String displayName, VideoContentHint contentHint, String description) {
        this.displayName = displayName;
        this.contentHint = contentHint;
        this.description = description;
    }

    /** Parses a persisted value; unknown / missing values mean {@link #CLARITY}. */
    public static ScreenContentMode fromSetting(String value) {
        if (value == null || value.isBlank()) return CLARITY;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return CLARITY;
        }
    }
}
