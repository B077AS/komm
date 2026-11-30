package komm.webrtc.e2ee;

import dev.onvoid.webrtc.RTCEncodedFrame;
import dev.onvoid.webrtc.RTCEncodedFrameTransformer;
import dev.onvoid.webrtc.RTCEncodedVideoFrame;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.HKDFParameterSpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end encryption of H.264 video, which webrtc-java's SFrame format doesn't cover: WebRTC's
 * H.264 packetizer cuts a frame at its start codes and reads the NAL headers, and the SFU finds key
 * frames the same way, so a frame encrypted whole can't be sent. Here those parts stay readable and
 * everything after them is encrypted ({@link H264Framing}):
 *
 * <pre>
 *   [SPS / PPS / SEI …][start code][slice NAL header + slice header up to pps_id]     readable
 *   [escaped( participant(4) | generation(1) | counter(8) | ciphertext | tag(16) )][0x81]
 *
 *   key   = HKDF-SHA256(media key, "komm-e2ee-v1/h264|participant|generation") → AES-128-GCM
 *   nonce = 00 00 00 00 | counter
 *   AAD   = the 13 header bytes | the readable bytes of the slice NAL unit
 * </pre>
 *
 * The media keys are the call's SFrame keys ({@link VoiceE2ee}); the derivation keeps the AES keys
 * used here apart from the ones webrtc-java derives from the same media key. The counter belongs to
 * the session and never starts over, so no (key, nonce) pair repeats. Frames that can't be
 * encrypted are dropped, and so is every received frame that doesn't authenticate or repeats a
 * counter. The trailing {@code 0x81} is the format version.
 *
 * <p>The parameter sets and SEI in front of the slice are not authenticated (libwebrtc may rewrite
 * an SPS on the receiving side): whoever relays the media can read and alter them, which can spoil
 * a picture but can't put one of their own into it, since a frame carries no slice that didn't
 * authenticate.
 */
@Slf4j
final class H264FrameCrypto {

    private static final byte TRAILER = (byte) 0x81;
    private static final int HEADER_BYTES = 13;
    private static final int TAG_BYTES = 16;
    private static final int REPLAY_WINDOW = 128;
    /** How long a member's older keys stay usable once frames under a newer one decrypt. */
    private static final long RETENTION_AFTER_USE_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** The same, counted from the arrival of a newer key, for a member whose H.264 never shows up. */
    private static final long RETENTION_AFTER_ARRIVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long KEY_FRAME_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /** Why a frame was dropped. */
    enum Failure { MISSING_KEY, UNKNOWN_KEY, AUTHENTICATION, REPLAY, MALFORMED }

    static final class Rejected extends Exception {
        final Failure failure;

        Rejected(Failure failure) {
            super(failure.name(), null, false, false);
            this.failure = failure;
        }
    }

    private record LocalKey(int generation, SecretKey key) {}

    private static final class RemoteKey {
        final SecretKey key;
        /** Order of arrival; generations wrap around, so they don't tell which key is older. */
        final long sequence;
        boolean used;
        /** A newer key has been used: this one's time is running out for good. */
        private boolean superseded;
        private boolean expiring;
        private long deadline;
        // replay window
        private long highest = -1;
        private final boolean[] seen = new boolean[REPLAY_WINDOW];

        RemoteKey(SecretKey key, long sequence) {
            this.key = key;
            this.sequence = sequence;
        }

        /** Restarts the clock with every further new key: until one of them is used, this one may be. */
        void newerArrived() {
            if (superseded) return;
            deadline = System.nanoTime() + RETENTION_AFTER_ARRIVAL_NANOS;
            expiring = true;
        }

        void newerUsed() {
            superseded = true;
            long end = System.nanoTime() + RETENTION_AFTER_USE_NANOS;
            if (!expiring || end - deadline < 0) deadline = end;
            expiring = true;
        }

        boolean isExpired() {
            return expiring && System.nanoTime() - deadline >= 0;
        }

        synchronized boolean isFresh(long counter) {
            if (counter > highest) return true;
            return highest - counter < REPLAY_WINDOW && !seen[(int) (counter % REPLAY_WINDOW)];
        }

        /** Marks a counter as used. @return false if it already was */
        synchronized boolean accept(long counter) {
            if (!isFresh(counter)) return false;
            if (counter > highest) {
                for (long c = Math.max(highest + 1, counter - REPLAY_WINDOW + 1); c <= counter; c++) {
                    seen[(int) (c % REPLAY_WINDOW)] = false;
                }
                highest = counter;
            }
            seen[(int) (counter % REPLAY_WINDOW)] = true;
            return true;
        }
    }

    private final long participantId;
    private final AtomicLong counter = new AtomicLong();
    private volatile LocalKey encryptionKey;
    /** {@code participant << 8 | generation} → key. Guarded by itself, as is {@link #arrivals}. */
    private final Map<Long, RemoteKey> remoteKeys = new HashMap<>();
    private long arrivals;

    H264FrameCrypto(long participantId) {
        this.participantId = participantId;
    }

    // ── Keys ─────────────────────────────────────────────────────────────────

    void setEncryptionKey(int generation, byte[] mediaKey) {
        encryptionKey = new LocalKey(generation, derive(mediaKey, participantId, generation));
    }

    void setDecryptionKey(long participant, int generation, byte[] mediaKey) {
        if (participant == participantId) return; // our own frames are never to be accepted back
        SecretKey key = derive(mediaKey, participant, generation);
        synchronized (remoteKeys) {
            RemoteKey present = remoteKeys.get(id(participant, generation));
            // The same key again keeps its replay window.
            if (present != null && present.key.equals(key)) return;
            remoteKeys.forEach((id, older) -> {
                if (id >>> 8 == participant) older.newerArrived();
            });
            remoteKeys.put(id(participant, generation), new RemoteKey(key, arrivals++));
        }
    }

    void removeParticipant(long participant) {
        synchronized (remoteKeys) {
            remoteKeys.keySet().removeIf(id -> id >>> 8 == participant);
        }
    }

    /** Forgets every key: from here on every frame is dropped. */
    void close() {
        encryptionKey = null;
        synchronized (remoteKeys) {
            remoteKeys.clear();
        }
    }

    private static long id(long participant, int generation) {
        return participant << 8 | generation;
    }

    private RemoteKey remoteKey(long participant, int generation) {
        synchronized (remoteKeys) {
            RemoteKey key = remoteKeys.get(id(participant, generation));
            if (key != null && key.isExpired()) {
                remoteKeys.remove(id(participant, generation));
                return null;
            }
            return key;
        }
    }

    /** The first frame under {@code current} decrypted: the member's older keys are on their way out. */
    private void used(long participant, RemoteKey current) {
        synchronized (remoteKeys) {
            if (current.used) return;
            current.used = true;
            remoteKeys.forEach((id, key) -> {
                if (id >>> 8 == participant && key.sequence < current.sequence) key.newerUsed();
            });
        }
    }

    private static SecretKey derive(byte[] mediaKey, long participant, int generation) {
        String info = "komm-e2ee-v1/h264|" + participant + "|" + generation;
        try {
            return KDF.getInstance("HKDF-SHA256").deriveKey("AES", HKDFParameterSpec.ofExtract()
                    .addIKM(mediaKey)
                    .thenExpand(info.getBytes(StandardCharsets.UTF_8), 16));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA256 unavailable", e);
        }
    }

    // ── Frames ───────────────────────────────────────────────────────────────

    private static Cipher newCipher() {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    private static GCMParameterSpec nonce(long counter) {
        return new GCMParameterSpec(TAG_BYTES * 8, ByteBuffer.allocate(12).putInt(0).putLong(counter).array());
    }

    /** @param generation receives the generation used, in element 0 */
    byte[] encrypt(Cipher cipher, byte[] frame, int[] generation) throws Rejected, GeneralSecurityException {
        LocalKey key = encryptionKey;
        if (key == null) throw new Rejected(Failure.MISSING_KEY);

        int slice = H264Framing.firstSlice(frame);
        int clearEnd = slice < 0 ? -1 : H264Framing.clearEnd(frame, slice);
        if (clearEnd < 0) throw new Rejected(Failure.MALFORMED);

        long ctr = counter.getAndIncrement();
        byte[] body = new byte[HEADER_BYTES + frame.length - clearEnd + TAG_BYTES];
        ByteBuffer.wrap(body).putInt((int) participantId).put((byte) key.generation()).putLong(ctr);

        cipher.init(Cipher.ENCRYPT_MODE, key.key(), nonce(ctr));
        cipher.updateAAD(body, 0, HEADER_BYTES);
        cipher.updateAAD(frame, slice, clearEnd - slice);
        cipher.doFinal(frame, clearEnd, frame.length - clearEnd, body, HEADER_BYTES);

        byte[] out = new byte[clearEnd + body.length * 3 / 2 + 2];
        System.arraycopy(frame, 0, out, 0, clearEnd);
        int end = H264Framing.escape(body, out, clearEnd, H264Framing.trailingZeros(frame, clearEnd));
        out[end++] = TRAILER;

        generation[0] = key.generation();
        return Arrays.copyOf(out, end);
    }

    byte[] decrypt(Cipher cipher, byte[] frame) throws Rejected, GeneralSecurityException {
        int slice = H264Framing.firstSlice(frame);
        int clearEnd = slice < 0 ? -1 : H264Framing.clearEnd(frame, slice);
        if (clearEnd < 0 || frame.length - clearEnd < HEADER_BYTES + TAG_BYTES + 1
                || frame[frame.length - 1] != TRAILER) {
            throw new Rejected(Failure.MALFORMED);
        }
        byte[] body = H264Framing.unescape(frame, clearEnd, frame.length - 1,
                H264Framing.trailingZeros(frame, clearEnd));
        if (body.length < HEADER_BYTES + TAG_BYTES) throw new Rejected(Failure.MALFORMED);

        ByteBuffer header = ByteBuffer.wrap(body);
        long participant = header.getInt() & 0xFFFF_FFFFL;
        int generation = header.get() & 0xFF;
        long ctr = header.getLong();
        if (ctr < 0) throw new Rejected(Failure.MALFORMED);

        RemoteKey key = remoteKey(participant, generation);
        if (key == null) throw new Rejected(Failure.UNKNOWN_KEY);
        if (!key.isFresh(ctr)) throw new Rejected(Failure.REPLAY);

        byte[] out = new byte[clearEnd + body.length - HEADER_BYTES - TAG_BYTES];
        System.arraycopy(frame, 0, out, 0, clearEnd);
        cipher.init(Cipher.DECRYPT_MODE, key.key, nonce(ctr));
        cipher.updateAAD(body, 0, HEADER_BYTES);
        cipher.updateAAD(frame, slice, clearEnd - slice);
        try {
            cipher.doFinal(body, HEADER_BYTES, body.length - HEADER_BYTES, out, clearEnd);
        } catch (AEADBadTagException e) {
            throw new Rejected(Failure.AUTHENTICATION);
        }
        if (!key.accept(ctr)) throw new Rejected(Failure.REPLAY);
        used(participant, key);
        return out;
    }

    // ── Transforms ───────────────────────────────────────────────────────────

    /** @param keyFrameRequest asks our encoder for a key frame, or null */
    RTCEncodedFrameTransformer createEncryptor(Runnable keyFrameRequest) {
        return new Transform("send", keyFrameRequest) {
            private final int[] generation = new int[1];
            private int lastGeneration = -1;

            @Override
            byte[] process(Cipher cipher, byte[] frame) throws Rejected, GeneralSecurityException {
                return encrypt(cipher, frame, generation);
            }

            @Override
            boolean startedNewKey() {
                // Whoever just got the new key can start decoding at a key frame only.
                boolean changed = lastGeneration >= 0 && lastGeneration != generation[0];
                lastGeneration = generation[0];
                return changed;
            }
        };
    }

    /** @param keyFrameRequest asks the publisher for a key frame, or null */
    RTCEncodedFrameTransformer createDecryptor(Runnable keyFrameRequest) {
        return new Transform("receive", keyFrameRequest) {
            @Override
            byte[] process(Cipher cipher, byte[] frame) throws Rejected, GeneralSecurityException {
                return decrypt(cipher, frame);
            }
        };
    }

    /**
     * What both directions share. One instance serves one sender or receiver, whose frames arrive
     * one at a time on its transform thread.
     */
    private abstract static class Transform implements RTCEncodedFrameTransformer {
        private final String direction;
        private final Runnable keyFrameRequest;
        private final Cipher cipher = newCipher();
        /** Why frames are being dropped, or null while they go through. */
        private Failure failing;
        private boolean interrupted;
        private boolean keyFramePending;
        private long lastKeyFrameRequest;

        Transform(String direction, Runnable keyFrameRequest) {
            this.direction = direction;
            this.keyFrameRequest = keyFrameRequest;
        }

        abstract byte[] process(Cipher cipher, byte[] frame) throws Rejected, GeneralSecurityException;

        boolean startedNewKey() {
            return false;
        }

        @Override
        public void transform(RTCEncodedFrame frame) {
            ByteBuffer data = frame.getData();
            byte[] in = new byte[data.remaining()];
            data.get(in);
            byte[] out;
            try {
                out = process(cipher, in);
            } catch (Rejected e) {
                drop(frame, e.failure);
                return;
            } catch (GeneralSecurityException | RuntimeException e) {
                log.debug("[E2EE] H.264 {} transform error", direction, e);
                drop(frame, Failure.MALFORMED);
                return;
            }
            frame.setData(out);
            succeeded(frame instanceof RTCEncodedVideoFrame video && video.isKeyFrame());
        }

        @Override
        public boolean allowsPlaintextObservers() {
            return false;
        }

        private void drop(RTCEncodedFrame frame, Failure failure) {
            frame.drop();
            if (failure != Failure.REPLAY) interrupted = true; // a replayed copy loses nothing
            if (failing != failure) {
                failing = failure;
                // Reported once when a stream starts failing, not per frame.
                if (failure == Failure.UNKNOWN_KEY || failure == Failure.MISSING_KEY) {
                    log.info("[E2EE] H.264 {}: waiting for key ({})", direction, failure);
                } else {
                    log.warn("[E2EE] H.264 {}: frames dropped ({})", direction, failure);
                }
            }
        }

        /** Asks for a key frame, at most twice a second, after a gap or a key change. */
        private void succeeded(boolean keyFrame) {
            boolean wanted = startedNewKey() || interrupted;
            failing = null;
            interrupted = false;
            if (keyFrame) {
                keyFramePending = false;
                return;
            }
            if (wanted) keyFramePending = true;
            if (!keyFramePending || keyFrameRequest == null) return;
            long now = System.nanoTime();
            if (lastKeyFrameRequest != 0 && now - lastKeyFrameRequest < KEY_FRAME_INTERVAL_NANOS) return;
            lastKeyFrameRequest = now;
            try {
                keyFrameRequest.run();
            } catch (RuntimeException e) {
                // Not negotiated yet, or gone; the next frame asks again.
            }
        }
    }
}
