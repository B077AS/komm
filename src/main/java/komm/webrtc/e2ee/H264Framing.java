package komm.webrtc.e2ee;

import java.util.Arrays;

/**
 * The Annex-B side of encrypting H.264 ({@link H264FrameCrypto}): which bytes of a frame have to
 * stay readable for WebRTC and the SFU, and how to put bytes into a NAL unit without them looking
 * like a start code ({@code 00 00 01}), at which the packetizer would cut the frame.
 */
final class H264Framing {

    private H264Framing() {
    }

    /**
     * @return the offset of the NAL header byte of the frame's first coded slice (type 1 or 5), or
     * -1 if the frame doesn't start with a start code, has no such slice, or has a NAL unit in
     * front of it that isn't known to be free of picture data (it would be sent readable)
     */
    static int firstSlice(byte[] frame) {
        int nal = nextNal(frame, 0);
        if (nal < 0) return -1;
        for (int i = 0; i < nal - 3; i++) {
            if (frame[i] != 0) return -1;
        }
        while (nal >= 0 && nal < frame.length) {
            int type = frame[nal] & 0x1F;
            if (type == 1 || type == 5) return nal;
            if (!isHeaderOnly(type)) return -1;
            nal = nextNal(frame, nal + 1);
        }
        return -1;
    }

    /** SEI, SPS, PPS, access unit delimiter, SPS extension, prefix NAL, subset SPS. */
    private static boolean isHeaderOnly(int type) {
        return (type >= 6 && type <= 9) || (type >= 13 && type <= 15);
    }

    /** The offset just after the next start code at or after {@code from}, or -1. */
    private static int nextNal(byte[] frame, int from) {
        for (int i = from; i + 2 < frame.length; i++) {
            if (frame[i] == 0 && frame[i + 1] == 0 && frame[i + 2] == 1) return i + 3;
        }
        return -1;
    }

    /**
     * How far a slice NAL unit has to stay readable: through the byte that holds the last bit of
     * {@code pic_parameter_set_id}, the third field of the slice header, which a WebRTC receiver
     * reads before it hands the frame to the decrypting transform.
     *
     * @param nalHeader offset of the slice's NAL header byte
     * @return the offset of the first byte after that one, or -1 if the slice header is malformed
     */
    static int clearEnd(byte[] frame, int nalHeader) {
        BitReader bits = new BitReader(frame, nalHeader + 1);
        for (int field = 0; field < 3; field++) { // first_mb_in_slice, slice_type, pic_parameter_set_id
            if (!bits.skipExpGolomb()) return -1;
        }
        return bits.position;
    }

    /** Reads the bits of a NAL unit, stepping over emulation prevention bytes. */
    private static final class BitReader {
        private final byte[] data;
        /** The next byte to load. */
        private int position;
        private int current;
        private int bitsLeft;
        private int zeros;

        BitReader(byte[] data, int start) {
            this.data = data;
            this.position = start;
        }

        /** @return the next bit, or -1 at the end of the NAL unit */
        private int next() {
            if (bitsLeft == 0) {
                if (position < data.length && zeros >= 2 && data[position] == 3) {
                    position++;
                    zeros = 0;
                }
                if (position >= data.length) return -1;
                current = data[position] & 0xFF;
                if (zeros >= 2 && current <= 1) return -1; // a start code: the unit ended here
                position++;
                zeros = current == 0 ? zeros + 1 : 0;
                bitsLeft = 8;
            }
            return current >> --bitsLeft & 1;
        }

        boolean skipExpGolomb() {
            int leadingZeros = 0;
            int bit;
            while ((bit = next()) == 0) {
                if (++leadingZeros > 31) return false;
            }
            if (bit < 0) return false;
            for (int i = 0; i < leadingZeros; i++) {
                if (next() < 0) return false;
            }
            return true;
        }
    }

    /** How many zero bytes (at most 2, which is all that matters) end {@code data[0, end)}. */
    static int trailingZeros(byte[] data, int end) {
        int zeros = 0;
        while (zeros < 2 && zeros < end && data[end - 1 - zeros] == 0) zeros++;
        return zeros;
    }

    /**
     * Appends {@code source} to {@code target} at {@code offset} with an emulation prevention byte
     * ({@code 03}) in front of every byte of 3 or less that follows two zeros.
     *
     * @param target needs room for {@code source.length * 3 / 2 + 1} bytes from {@code offset}
     * @param zeros  the zero bytes already in front of {@code offset}, see {@link #trailingZeros}
     * @return the offset after the last byte written
     */
    static int escape(byte[] source, byte[] target, int offset, int zeros) {
        for (byte b : source) {
            if (zeros >= 2 && (b & 0xFF) <= 3) {
                target[offset++] = 3;
                zeros = 0;
            }
            target[offset++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return offset;
    }

    /** Reverses {@link #escape} for {@code source[from, to)}. */
    static byte[] unescape(byte[] source, int from, int to, int zeros) {
        byte[] out = new byte[Math.max(0, to - from)];
        int length = 0;
        for (int i = from; i < to; i++) {
            byte b = source[i];
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out[length++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return length == out.length ? out : Arrays.copyOf(out, length);
    }
}
