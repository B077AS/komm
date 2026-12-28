package komm.utils;

import java.awt.Desktop;
import java.io.File;
import java.io.FileInputStream;
import java.net.URI;
import java.util.Base64;

import com.google.gson.JsonObject;
import javafx.scene.paint.Color;
import komm.Launcher;

public class KommUtils {

	// Opens a URL in the system browser off the FX thread. Desktop.browse()
	// relies on libgnome on Linux and is frequently unsupported/broken there,
	// so fall back to shelling out to the native URL handler when it fails.
	public static void openUrl(String url) {
		Thread.ofVirtual().start(() -> {
			try {
				if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
					Desktop.getDesktop().browse(new URI(url));
					return;
				}
			} catch (Exception ignored) {}
			try {
				ProcessBuilder pb = komm.platform.OS.isWindows()
						? new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url)
						: new ProcessBuilder("xdg-open", url);
				pb.start();
			} catch (Exception ignored) {}
		});
	}

	public static Color generateColorFromName(String name) {
		int hash = name.hashCode();
		double hue = Math.abs(hash % 360) / 360.0;
		return Color.hsb(hue * 360, 0.85, 0.9);
	}
	
	public static String toHexString(Color color) {
		return String.format("#%02X%02X%02X",
				(int) (color.getRed() * 255),
				(int) (color.getGreen() * 255),
				(int) (color.getBlue() * 255));
	}
	
    /** Removes the plain file earlier versions kept the refresh token in. */
    public static void deleteLegacyToken() {
        File tokenFile = new File(Launcher.getCredentialsFile().toString());
        if (tokenFile.exists() && !tokenFile.delete()) {
            tokenFile.deleteOnExit();
        }
    }

    public static String getStringOrNull(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }
}
