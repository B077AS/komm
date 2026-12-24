import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Renders every UI sound of Komm into {@code src/main/resources/sounds}. From the repo root:
 *
 * <pre>java tools/sounds/GenerateSounds.java</pre>
 *
 * <p>The sounds are one family because they share everything but the notes: one instrument (a
 * soft tone that swells in instead of being struck), one key (D major pentatonic, so sounds that overlap
 * never clash), the same trace of space, one master chain, and a perceived loudness that is measured and matched instead of set by ear.</p>
 *
 * <p>The melody carries the meaning: rising = on / arrives, falling = off / leaves, and the two halves
 * of a pair mirror each other. More notes = a bigger event (deafen is mute plus one lower note).</p>
 *
 * <p>Output is deterministic: the same source gives the same bytes. {@code --measure a.wav [gain]}
 * prints the loudness of an existing 48 kHz file with the same meter.</p>
 */
public class GenerateSounds {

    static final int RATE = 48_000;

    // D major pentatonic
    static final double D4 = 293.66, E4 = 329.63, A4 = 440.00, B4 = 493.88, D5 = 587.33, E5 = 659.26,
            FS5 = 739.99, A5 = 880.00, B5 = 987.77, D6 = 1174.66;

    /** Loudness every sound is matched to (K-weighted, loudest 200 ms); each sound adds its own offset. */
    static final double TARGET_LUFS = -17.0;

    /** Files are never allowed above this, whatever the loudness match asks for. */
    static final double PEAK_CEILING_DB = -3.0;

    /**
     * @param at     start in ms
     * @param freq   pitch in Hz
     * @param level  relative level (1 = main note)
     * @param decay  time constant of the fundamental in ms: how long it rings
     */
    record Note(double at, double freq, double level, double decay) {}

    /**
     * @param bright 0..1, how much of the overtones is kept (off / leave sounds are darker)
     * @param air    amount of space, relative to {@link #AIR}
     * @param trimDb loudness relative to {@link #TARGET_LUFS}
     */
    record Patch(double bright, double air, double trimDb, Note... notes) {}

    static Map<String, Patch> patches() {
        Map<String, Patch> p = new LinkedHashMap<>();

        // Things you click: shortest and driest, a little under the notifications.
        p.put("mute",     toggle(0.55, n(0, D5, .85, 34), n(62, A4, 1, 48)));
        p.put("unmute",   toggle(0.85, n(0, A4, .85, 34), n(62, D5, 1, 48)));
        p.put("deafen",   toggle(0.45, n(0, D5, .80, 32), n(58, A4, .9, 36), n(116, D4, 1, 58)));
        p.put("undeafen", toggle(0.80, n(0, D4, .90, 32), n(58, A4, .9, 36), n(116, D5, 1, 52)));

        // Voice channel: rounder, with a bit of ring.
        p.put("voice-connect",    new Patch(0.80, 0.9, 0, n(0, A4, .75, 55), n(80, D5, .85, 60), n(160, FS5, 1, 88)));
        p.put("voice-disconnect", new Patch(0.50, 0.9, 0, n(0, FS5, .75, 55), n(80, D5, .85, 60), n(160, A4, 1, 88)));
        p.put("user-join",        new Patch(0.75, 0.9, -1, n(0, D5, .80, 58), n(90, FS5, 1, 82)));
        p.put("user-leave",       new Patch(0.45, 0.9, -1, n(0, FS5, .80, 58), n(90, D5, 1, 82)));

        // Screen share: open fifths and fourths, so it does not read as somebody joining.
        p.put("stream-start", new Patch(0.90, 1.0, -1, n(0, A4, .75, 50), n(70, E5, .85, 58), n(140, A5, 1, 88)));
        p.put("stream-stop",  new Patch(0.50, 1.0, -1, n(0, A5, .75, 50), n(70, E5, .85, 58), n(140, A4, 1, 88)));
        p.put("viewer-join",  new Patch(0.60, 0.8, -4, n(0, A5, .80, 38), n(58, B5, 1, 52)));
        p.put("viewer-leave", new Patch(0.35, 0.8, -4, n(0, B5, .80, 38), n(58, A5, 1, 52)));

        // Somebody wants you.
        p.put("message",         new Patch(0.70, 0.9, 0, n(0, FS5, .60, 42), n(55, B5, 1, 74)));
        p.put("mention",         new Patch(0.90, 1.0, 1, n(0, FS5, .70, 42), n(55, B5, .9, 52), n(130, D6, 1, 84)));
        p.put("friend-request",  new Patch(0.80, 1.0, 0, n(0, D5, .80, 70), n(90, FS5, .85, 74), n(180, A5, 1, 105)));
        p.put("friend-accepted", new Patch(0.90, 1.0, 0, n(0, D5, .75, 60), n(65, FS5, .8, 62), n(130, A5, .85, 68), n(195, D6, 1, 105)));
        p.put("poke",            new Patch(0.95, 0.8, 1, n(0, B4, .95, 34), n(95, B4, .95, 34), n(190, FS5, 1, 66)));

        // Refused: the same low note twice, dull.
        p.put("error", new Patch(0.40, 0.7, -1, n(0, E4, .95, 48), n(115, E4, 1, 70)));
        return p;
    }

    static Patch toggle(double bright, Note... notes) {
        return new Patch(bright, 0.55, -2, notes);
    }

    static Note n(double at, double freq, double level, double decay) {
        return new Note(at, freq, level, decay);
    }

    // ── Instrument ────────────────────────────────────────────────────────────

    /** Swell-in of a note. There is no strike: a sharp start is what makes a sound poke through. */
    static final double ATTACK = 0.016;

    /** The ears are tuned this far apart, each way, which makes the tone a little wide. */
    static final double DETUNE_CENTS = 2;

    /**
     * Adds one note for one ear. When the next note starts (at {@code nextAt} ms) this one is damped:
     * neighbouring pitches left ringing together beat against each other, which sounds rough.
     */
    static void tone(double[] out, Note note, double nextAt, Patch patch, boolean left) {
        double freq = note.freq() * Math.pow(2, (left ? -1 : 1) * DETUNE_CENTS / 1200);
        double decay = note.decay() / 1000;
        double dampFrom = (nextAt - note.at()) / 1000;
        int start = ms(note.at());
        for (int i = 0; start + i < out.length; i++) {
            double t = i / (double) RATE;
            double w = 2 * Math.PI * freq * t;
            // The octave below gives it body, the two overtones keep it audible on small speakers.
            double x = Math.exp(-t / decay) * (Math.sin(w) + 0.40 * Math.sin(w / 2)
                    + 0.22 * patch.bright() * Math.sin(2 * w) + 0.06 * patch.bright() * Math.sin(3 * w));
            double damp = t > dampFrom ? Math.exp(-(t - dampFrom) / 0.030) : 1;
            out[start + i] += note.level() * fadeIn(t, ATTACK) * damp * x;
        }
    }

    static double fadeIn(double t, double length) {
        return t >= length ? 1 : 0.5 - 0.5 * Math.cos(Math.PI * t / length);
    }

    // ── Space ─────────────────────────────────────────────────────────────────

    static final double AIR = 0.014;

    /**
     * Space without a pitch of its own: a thin cloud of echoes at random times, a different one per ear.
     * Never use a few evenly spaced short echoes instead: they resonate like a pipe, and the first version
     * of these sounds was rejected for exactly that "tube" tone.
     */
    static double[] withAir(double[] dry, double amount, boolean left) {
        Random random = new Random(left ? 77 : 78);
        double[] wet = new double[dry.length];
        int length = ms(190);
        for (double at = ms(4); at < length; at += 14 + random.nextInt(28)) {
            double gain = (random.nextBoolean() ? 1 : -1) * Math.exp(-at / ms(48));
            for (int i = (int) at; i < dry.length; i++) wet[i] += gain * dry[i - (int) at];
        }
        Biquad dark = Biquad.lowPass(3800);
        Biquad thin = Biquad.highPass(350);
        double[] out = new double[dry.length];
        for (int i = 0; i < dry.length; i++) out[i] = dry[i] + amount * thin.process(dark.process(wet[i]));
        return out;
    }

    // ── Rendering ─────────────────────────────────────────────────────────────

    static double[][] render(Patch patch) {
        double end = 0;
        for (Note note : patch.notes()) end = Math.max(end, note.at() + 5.2 * note.decay());
        int length = ms(end + 40);
        double[][] ears = new double[2][];
        for (int ear = 0; ear < 2; ear++) {
            double[] dry = new double[length];
            for (int i = 0; i < patch.notes().length; i++) {
                double nextAt = i + 1 < patch.notes().length ? patch.notes()[i + 1].at() : Double.POSITIVE_INFINITY;
                tone(dry, patch.notes()[i], nextAt, patch, ear == 0);
            }
            ears[ear] = withAir(dry, AIR * patch.air(), ear == 0);
        }
        int fade = ms(60);
        for (double[] ear : ears) {
            Biquad rumble = Biquad.highPass(130);
            Biquad soft = Biquad.lowPass(6500);
            for (int i = 0; i < ear.length; i++) {
                ear[i] = soft.process(rumble.process(ear[i]));
                int left = ear.length - 1 - i;
                if (left < fade) ear[i] *= 0.5 - 0.5 * Math.cos(Math.PI * left / fade);
            }
        }
        double gain = db(TARGET_LUFS + patch.trimDb() - loudness(ears));
        gain = Math.min(gain, db(PEAK_CEILING_DB) / peak(ears));
        for (double[] ear : ears) for (int i = 0; i < ear.length; i++) ear[i] *= gain;
        return ears;
    }

    // ── Meter ─────────────────────────────────────────────────────────────────

    /**
     * BS.1770 K-weighted loudness of the loudest 200 ms. The usual meters gate on 400 ms blocks and
     * misjudge clips this short; 200 ms is about how long the ear sums loudness.
     */
    static double loudness(double[][] ears) {
        int window = ms(200);
        double[] power = new double[ears[0].length + window];
        for (double[] ear : ears) {
            Biquad shelf = new Biquad(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585);
            Biquad high = new Biquad(1, -2, 1, -1.99004745483398, 0.99007225036621);
            for (int i = 0; i < ear.length; i++) {
                double y = high.process(shelf.process(ear[i]));
                power[i] += y * y;
            }
        }
        double sum = 0, max = 1e-12;
        for (int i = 0; i < power.length; i++) {
            sum += power[i];
            if (i >= window) sum -= power[i - window];
            max = Math.max(max, sum);
        }
        return -0.691 + 10 * Math.log10(max / window);
    }

    static double peak(double[][] ears) {
        double max = 1e-9;
        for (double[] ear : ears) for (double v : ear) max = Math.max(max, Math.abs(v));
        return max;
    }

    /** Milliseconds until the sound has dropped 30 dB below its peak for good. */
    static double audibleMs(double[][] ears) {
        double floor = peak(ears) * db(-30);
        for (int i = ears[0].length - 1; i >= 0; i--) {
            if (Math.abs(ears[0][i]) > floor || Math.abs(ears[1][i]) > floor) return i * 1000.0 / RATE;
        }
        return 0;
    }

    /** Energy-weighted mean frequency: how bright the sound is. */
    static double centroid(double[][] ears) {
        double[] x = ears[0];
        double weighted = 0, total = 0;
        for (double f = 100; f < 10_000; f *= 1.02) {
            double re = 0, im = 0, w = 2 * Math.PI * f / RATE;
            for (int i = 0; i < x.length; i++) {
                re += x[i] * Math.cos(w * i);
                im += x[i] * Math.sin(w * i);
            }
            double e = (re * re + im * im) * f; // log-spaced bins: weight by bin width
            weighted += e * f;
            total += e;
        }
        return weighted / total;
    }

    // ── Plumbing ──────────────────────────────────────────────────────────────

    static int ms(double ms) { return (int) Math.round(ms * RATE / 1000); }

    static double db(double db) { return Math.pow(10, db / 20); }

    static final class Biquad {
        private final double b0, b1, b2, a1, a2;
        private double x1, x2, y1, y2;

        Biquad(double b0, double b1, double b2, double a1, double a2) {
            this.b0 = b0; this.b1 = b1; this.b2 = b2; this.a1 = a1; this.a2 = a2;
        }

        static Biquad lowPass(double freq) {
            double w = 2 * Math.PI * freq / RATE, cos = Math.cos(w), alpha = Math.sin(w) / Math.sqrt(2), a0 = 1 + alpha;
            return new Biquad((1 - cos) / 2 / a0, (1 - cos) / a0, (1 - cos) / 2 / a0, -2 * cos / a0, (1 - alpha) / a0);
        }

        static Biquad highPass(double freq) {
            double w = 2 * Math.PI * freq / RATE, cos = Math.cos(w), alpha = Math.sin(w) / Math.sqrt(2), a0 = 1 + alpha;
            return new Biquad((1 + cos) / 2 / a0, -(1 + cos) / a0, (1 + cos) / 2 / a0, -2 * cos / a0, (1 - alpha) / a0);
        }

        double process(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
    }

    static void write(File file, double[][] ears) throws IOException {
        Random dither = new Random(1);
        byte[] pcm = new byte[ears[0].length * 4];
        for (int i = 0; i < ears[0].length; i++) {
            for (int c = 0; c < 2; c++) {
                double v = ears[c][i] * 32767;
                // Triangular dither keeps the quiet end of the tail smooth; the very ends stay digital zero.
                if (Math.abs(v) > 0.5) v += dither.nextDouble() - dither.nextDouble();
                int s = (int) Math.round(v);
                pcm[i * 4 + c * 2] = (byte) s;
                pcm[i * 4 + c * 2 + 1] = (byte) (s >> 8);
            }
        }
        AudioFormat format = new AudioFormat(RATE, 16, 2, true, false);
        try (AudioInputStream in = new AudioInputStream(new ByteArrayInputStream(pcm), format, ears[0].length)) {
            AudioSystem.write(in, AudioFileFormat.Type.WAVE, file);
        }
    }

    static double[][] read(File file) throws Exception {
        try (AudioInputStream in = AudioSystem.getAudioInputStream(file)) {
            byte[] b = in.readAllBytes();
            int channels = in.getFormat().getChannels();
            double[][] ears = new double[2][b.length / (2 * channels)];
            for (int i = 0; i < ears[0].length; i++) {
                for (int c = 0; c < 2; c++) {
                    int at = (i * channels + Math.min(c, channels - 1)) * 2;
                    ears[c][i] = (short) ((b[at] & 0xFF) | (b[at + 1] << 8)) / 32768.0;
                }
            }
            return ears;
        }
    }

    static String describe(String name, double[][] ears) {
        return String.format(Locale.ROOT, "%-18s %6.1f LUFS  peak %6.1f dB  audible %4.0f ms  file %4.0f ms  centre %5.0f Hz",
                name, loudness(ears), 20 * Math.log10(peak(ears)), audibleMs(ears), ears[0].length * 1000.0 / RATE, centroid(ears));
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--measure")) {
            double[][] ears = read(new File(args[1]));
            double gain = args.length > 2 ? Double.parseDouble(args[2]) : 1;
            for (double[] ear : ears) for (int i = 0; i < ear.length; i++) ear[i] *= gain;
            System.out.println(describe(new File(args[1]).getName(), ears));
            return;
        }
        File dir = new File(args.length > 0 ? args[0] : "src/main/resources/sounds");
        if (!dir.isDirectory()) throw new IOException("Not a directory: " + dir + " (run from the repo root)");
        List<String> report = new ArrayList<>();
        for (Map.Entry<String, Patch> e : patches().entrySet()) {
            double[][] ears = render(e.getValue());
            write(new File(dir, e.getKey() + ".wav"), ears);
            report.add(describe(e.getKey(), ears));
        }
        report.forEach(System.out::println);
    }
}
