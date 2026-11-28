package com.doubleangels.redact.media;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Reads an animated GIF frame by frame, each frame composited onto the whole canvas as a viewer
 * shows it, and writes one back from whole frames. Android can only play a GIF, not hand over its
 * frames or write one, and Censor must cover every frame as it is seen: a frame that changes a few
 * pixels over the one before is covered as the full picture.
 *
 * <p>The writer never relies on what an earlier frame left behind. Every frame covers the whole
 * canvas and is disposed to the background before the next one, so a see-through pixel shows the
 * background, never an earlier frame, and nothing of the original can show through.
 */
public final class GifCodec {

    /** Most frames an animation may have to be read. */
    public static final int MAX_FRAMES = 1000;
    /** Most pixels all of an animation's frames may have together. */
    public static final long MAX_TOTAL_PIXELS = 400L * 1000 * 1000;
    /** Longest side a canvas may have. */
    static final int MAX_SIDE = 8192;

    private GifCodec() {
    }

    /** One composited frame: the whole canvas as ARGB, and how long it shows in hundredths of a second. */
    public record Frame(@NonNull int[] argb, int delayCs) {
    }

    // ---- reading ------------------------------------------------------------------------------

    /** Reads frames one at a time from a GIF stream. */
    public static final class Reader {
        private final InputStream in;
        public final int width;
        public final int height;
        /** 0 loops forever; -1 when the file sets no loop count (play once). */
        private int loopCount = -1;
        @Nullable
        private final int[] globalTable;
        private final int[] canvas;
        private int frames;

        // The graphic control extension that applies to the next image.
        private int pendingDisposal;
        private int pendingDelay;
        private int pendingTransparent = -1;

        // What the previous frame asked to be done before this one.
        private int lastDisposal;
        private int[] lastRect;
        @Nullable
        private int[] restore;

        public Reader(@NonNull InputStream in) throws IOException {
            this.in = in;
            byte[] header = readFully(6);
            String sig = new String(header, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (!sig.equals("GIF87a") && !sig.equals("GIF89a")) {
                throw new IOException("Not a GIF");
            }
            width = u16();
            height = u16();
            int packed = u8();
            u8(); // background index: the canvas starts transparent, as browsers show it
            u8(); // aspect ratio
            if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE) {
                throw new IOException("GIF canvas out of range");
            }
            globalTable = (packed & 0x80) != 0 ? readTable(2 << (packed & 7)) : null;
            canvas = new int[width * height];
        }

        /** 0 for forever, -1 for none set; known once the first frame has been read. */
        public int loopCount() {
            return loopCount;
        }

        /** The next whole frame, or null after the last one. */
        @Nullable
        public Frame next() throws IOException {
            while (true) {
                int block = in.read();
                if (block == -1 || block == 0x3B) {
                    return null;
                }
                if (block == 0x21) {
                    extension();
                } else if (block == 0x2C) {
                    return image();
                } else if (block == 0x00) {
                    // Stray padding some encoders leave: ignored, as viewers do.
                } else {
                    throw new IOException("Unknown GIF block");
                }
            }
        }

        private void extension() throws IOException {
            int label = u8();
            if (label == 0xF9) {
                int size = u8();
                byte[] gce = readFully(size);
                if (size >= 4) {
                    pendingDisposal = (gce[0] >> 2) & 7;
                    pendingDelay = (gce[1] & 0xFF) | (gce[2] & 0xFF) << 8;
                    pendingTransparent = (gce[0] & 1) != 0 ? gce[3] & 0xFF : -1;
                }
                skipSubBlocks();
            } else if (label == 0xFF) {
                int size = u8();
                byte[] id = readFully(size);
                String app = new String(id, java.nio.charset.StandardCharsets.ISO_8859_1);
                if (app.startsWith("NETSCAPE2.0") || app.startsWith("ANIMEXTS1.0")) {
                    int sub;
                    while ((sub = u8()) != 0) {
                        byte[] data = readFully(sub);
                        if (sub >= 3 && data[0] == 1) {
                            loopCount = (data[1] & 0xFF) | (data[2] & 0xFF) << 8;
                        }
                    }
                } else {
                    skipSubBlocks();
                }
            } else {
                skipSubBlocks();
            }
        }

        private Frame image() throws IOException {
            if (++frames > MAX_FRAMES || (long) frames * width * height > MAX_TOTAL_PIXELS) {
                throw new IOException("GIF too large");
            }
            int left = u16();
            int top = u16();
            int w = u16();
            int h = u16();
            int packed = u8();
            int[] table = (packed & 0x80) != 0 ? readTable(2 << (packed & 7)) : globalTable;
            boolean interlaced = (packed & 0x40) != 0;
            if (table == null) {
                throw new IOException("GIF frame without colours");
            }
            int minCodeSize = u8();
            if (minCodeSize < 1 || minCodeSize > 11) {
                throw new IOException("Bad LZW code size");
            }
            byte[] indices = decodeLzw(minCodeSize, (long) w * h);

            // What the previous frame asked for before this one is drawn.
            if (lastDisposal == 2 && lastRect != null) {
                fill(lastRect, 0);
            } else if (lastDisposal == 3 && restore != null) {
                System.arraycopy(restore, 0, canvas, 0, canvas.length);
            }
            int disposal = pendingDisposal;
            if (disposal == 3) {
                restore = canvas.clone();
            }
            int transparent = pendingTransparent;
            for (int row = 0; row < h; row++) {
                int y = top + (interlaced ? interlacedRow(row, h) : row);
                if (y < 0 || y >= height) {
                    continue;
                }
                for (int col = 0; col < w; col++) {
                    int x = left + col;
                    if (x < 0 || x >= width) {
                        continue;
                    }
                    int index = indices[row * w + col] & 0xFF;
                    if (index == transparent) {
                        continue;
                    }
                    canvas[y * width + x] = index < table.length ? table[index] : 0xFF000000;
                }
            }
            Frame frame = new Frame(canvas.clone(), pendingDelay);
            lastDisposal = disposal;
            lastRect = new int[] {left, top, w, h};
            pendingDisposal = 0;
            pendingDelay = 0;
            pendingTransparent = -1;
            return frame;
        }

        private void fill(int[] rect, int colour) {
            for (int y = Math.max(0, rect[1]); y < Math.min(height, rect[1] + rect[3]); y++) {
                for (int x = Math.max(0, rect[0]); x < Math.min(width, rect[0] + rect[2]); x++) {
                    canvas[y * width + x] = colour;
                }
            }
        }

        /** The canvas row of the {@code row}th stored row of an interlaced image {@code h} high. */
        @VisibleForTesting
        static int interlacedRow(int row, int h) {
            int pass1 = (h + 7) / 8;
            if (row < pass1) {
                return row * 8;
            }
            row -= pass1;
            int pass2 = (h + 3) / 8;
            if (row < pass2) {
                return row * 8 + 4;
            }
            row -= pass2;
            int pass3 = (h + 1) / 4;
            if (row < pass3) {
                return row * 4 + 2;
            }
            row -= pass3;
            return row * 2 + 1;
        }

        /** Decodes an image's LZW data into exactly {@code count} colour indices (short data is padded with 0). */
        private byte[] decodeLzw(int minCodeSize, long count) throws IOException {
            if (count > (long) MAX_SIDE * MAX_SIDE) {
                throw new IOException("GIF frame too large");
            }
            byte[] out = new byte[(int) count];
            int clear = 1 << minCodeSize;
            int end = clear + 1;
            short[] prefix = new short[4096];
            byte[] suffix = new byte[4096];
            byte[] stack = new byte[4097];
            int codeSize = minCodeSize + 1;
            int next = clear + 2;
            int old = -1;
            int first = 0;
            int written = 0;
            int bits = 0;
            int datum = 0;
            int blockLeft = 0;
            boolean done = false;
            for (int i = 0; i < clear; i++) {
                suffix[i] = (byte) i;
                prefix[i] = -1;
            }
            while (!done) {
                while (bits < codeSize) {
                    if (blockLeft == 0) {
                        blockLeft = u8();
                        if (blockLeft == 0) {
                            done = true;
                            break;
                        }
                    }
                    datum |= u8() << bits;
                    bits += 8;
                    blockLeft--;
                }
                if (done) {
                    break;
                }
                int code = datum & ((1 << codeSize) - 1);
                datum >>>= codeSize;
                bits -= codeSize;
                if (code == clear) {
                    codeSize = minCodeSize + 1;
                    next = clear + 2;
                    old = -1;
                    continue;
                }
                if (code == end) {
                    // Skip whatever sub-blocks follow the end code.
                    while (blockLeft > 0) {
                        u8();
                        blockLeft--;
                    }
                    skipSubBlocks();
                    return out;
                }
                int top = 0;
                int in = code;
                if (old == -1) {
                    if (code >= clear) {
                        throw new IOException("Bad first LZW code");
                    }
                    if (written < out.length) {
                        out[written++] = (byte) code;
                    }
                    old = code;
                    first = code;
                    continue;
                }
                if (code >= next) {
                    if (code > next) {
                        throw new IOException("Bad LZW code");
                    }
                    stack[top++] = (byte) first;
                    code = old;
                }
                while (code >= clear) {
                    if (top >= stack.length - 1) {
                        throw new IOException("LZW loop");
                    }
                    stack[top++] = suffix[code];
                    code = prefix[code];
                }
                first = suffix[code] & 0xFF;
                stack[top++] = (byte) first;
                if (next < 4096) {
                    prefix[next] = (short) old;
                    suffix[next] = (byte) first;
                    next++;
                    if (next == (1 << codeSize) && codeSize < 12) {
                        codeSize++;
                    }
                }
                old = in;
                while (top > 0) {
                    byte b = stack[--top];
                    if (written < out.length) {
                        out[written++] = b;
                    }
                }
            }
            return out;
        }

        private int[] readTable(int entries) throws IOException {
            byte[] raw = readFully(entries * 3);
            int[] table = new int[entries];
            for (int i = 0; i < entries; i++) {
                table[i] = 0xFF000000 | (raw[i * 3] & 0xFF) << 16 | (raw[i * 3 + 1] & 0xFF) << 8 | (raw[i * 3 + 2] & 0xFF);
            }
            return table;
        }

        private void skipSubBlocks() throws IOException {
            int size;
            while ((size = u8()) != 0) {
                readFully(size);
            }
        }

        private int u8() throws IOException {
            int b = in.read();
            if (b == -1) {
                throw new EOFException("GIF ended early");
            }
            return b;
        }

        private int u16() throws IOException {
            return u8() | u8() << 8;
        }

        private byte[] readFully(int n) throws IOException {
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r == -1) {
                    throw new EOFException("GIF ended early");
                }
                off += r;
            }
            return b;
        }
    }

    /** Whether {@code in} is a GIF with more than one frame. Reads no further than the second frame. */
    public static boolean isAnimated(@NonNull InputStream in) {
        try {
            Reader reader = new Reader(in);
            return reader.next() != null && reader.next() != null;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return false;
        }
    }

    // ---- writing ------------------------------------------------------------------------------

    /** Writes whole frames as a GIF89a. */
    public static final class Writer {
        private final OutputStream out;
        private final int width;
        private final int height;
        private int frames;
        private boolean reducedColours;

        /** @param loopCount 0 for forever, -1 for no loop block (play once) */
        public Writer(@NonNull OutputStream out, int width, int height, int loopCount) throws IOException {
            this.out = out;
            this.width = width;
            this.height = height;
            out.write("GIF89a".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            u16(width);
            u16(height);
            out.write(0);  // no global colour table: every frame has its own
            out.write(0);
            out.write(0);
            if (loopCount >= 0) {
                out.write(new byte[] {0x21, (byte) 0xFF, 11});
                out.write("NETSCAPE2.0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                out.write(new byte[] {3, 1});
                u16(loopCount);
                out.write(0);
            }
        }

        /** Whether any frame had more than 256 colours and was reduced. */
        public boolean reducedColours() {
            return reducedColours;
        }

        public int frameCount() {
            return frames;
        }

        /** Adds one whole frame, {@code width} by {@code height} ARGB, shown for {@code delayCs}. */
        public void add(@NonNull int[] argb, int delayCs) throws IOException {
            if (argb.length != width * height) {
                throw new IOException("Frame size differs from the canvas");
            }
            Palette palette = Palette.of(argb);
            reducedColours |= palette.reduced;
            boolean transparent = palette.transparentIndex >= 0;
            // Graphic control: always disposed to the background, so the next frame's see-through
            // pixels never show this one, or any before it.
            out.write(new byte[] {0x21, (byte) 0xF9, 4, (byte) (2 << 2 | (transparent ? 1 : 0))});
            u16(Math.max(0, Math.min(0xFFFF, delayCs)));
            out.write(transparent ? palette.transparentIndex : 0);
            out.write(0);
            // The image covers the whole canvas.
            out.write(0x2C);
            u16(0);
            u16(0);
            u16(width);
            u16(height);
            int bits = palette.bits();
            out.write(0x80 | (bits - 1));
            int entries = 1 << bits;
            for (int i = 0; i < entries; i++) {
                int c = i < palette.colours.length ? palette.colours[i] : 0;
                out.write((c >> 16) & 0xFF);
                out.write((c >> 8) & 0xFF);
                out.write(c & 0xFF);
            }
            byte[] indices = palette.indices(argb);
            int minCodeSize = Math.max(2, bits);
            out.write(minCodeSize);
            writeLzw(indices, minCodeSize);
            frames++;
        }

        /** Ends the file. */
        public void finish() throws IOException {
            out.write(0x3B);
            out.flush();
        }

        private void writeLzw(byte[] indices, int minCodeSize) throws IOException {
            SubBlocks blocks = new SubBlocks(out);
            int clear = 1 << minCodeSize;
            int end = clear + 1;
            int codeSize = minCodeSize + 1;
            int next = clear + 2;
            Map<Integer, Integer> table = new HashMap<>(8192);
            // Bits waiting to be written, and how many. Starts with a clear code, as decoders expect.
            int[] state = {0, 0};
            emit(blocks, state, clear, codeSize);
            if (indices.length == 0) {
                emit(blocks, state, end, codeSize);
                flushBits(blocks, state);
                blocks.finish();
                return;
            }
            int prefix = indices[0] & 0xFF;
            for (int i = 1; i < indices.length; i++) {
                int k = indices[i] & 0xFF;
                int key = prefix << 8 | k;
                Integer code = table.get(key);
                if (code != null) {
                    prefix = code;
                    continue;
                }
                emit(blocks, state, prefix, codeSize);
                if (next < 4096) {
                    table.put(key, next++);
                    if (next > (1 << codeSize) && codeSize < 12) {
                        codeSize++;
                    }
                } else {
                    emit(blocks, state, clear, codeSize);
                    table.clear();
                    codeSize = minCodeSize + 1;
                    next = clear + 2;
                }
                prefix = k;
            }
            emit(blocks, state, prefix, codeSize);
            emit(blocks, state, end, codeSize);
            flushBits(blocks, state);
            blocks.finish();
        }

        private static void emit(SubBlocks blocks, int[] state, int code, int size) throws IOException {
            state[0] |= code << state[1];
            state[1] += size;
            while (state[1] >= 8) {
                blocks.write(state[0] & 0xFF);
                state[0] >>>= 8;
                state[1] -= 8;
            }
        }

        private static void flushBits(SubBlocks blocks, int[] state) throws IOException {
            if (state[1] > 0) {
                blocks.write(state[0] & 0xFF);
                state[0] = 0;
                state[1] = 0;
            }
        }

        private void u16(int v) throws IOException {
            out.write(v & 0xFF);
            out.write((v >> 8) & 0xFF);
        }
    }

    /** Data cut into sub-blocks of at most 255 bytes. */
    private static final class SubBlocks {
        private final OutputStream out;
        private final byte[] buffer = new byte[255];
        private int used;

        SubBlocks(OutputStream out) {
            this.out = out;
        }

        void write(int b) throws IOException {
            buffer[used++] = (byte) b;
            if (used == 255) {
                flush();
            }
        }

        private void flush() throws IOException {
            if (used > 0) {
                out.write(used);
                out.write(buffer, 0, used);
                used = 0;
            }
        }

        void finish() throws IOException {
            flush();
            out.write(0);
        }
    }

    /**
     * A frame's colour table: every colour exactly when there are at most 256 (255 with
     * transparency), which leaves every pixel as it was, and a median-cut reduction otherwise.
     */
    @VisibleForTesting
    static final class Palette {
        /** Opaque colours, then the transparent slot at {@link #transparentIndex} if any. */
        final int[] colours;
        final int transparentIndex;
        final boolean reduced;
        private final Map<Integer, Integer> exact;

        private Palette(int[] colours, int transparentIndex, boolean reduced, Map<Integer, Integer> exact) {
            this.colours = colours;
            this.transparentIndex = transparentIndex;
            this.reduced = reduced;
            this.exact = exact;
        }

        static Palette of(@NonNull int[] argb) {
            boolean transparent = false;
            Map<Integer, Integer> distinct = new HashMap<>();
            for (int p : argb) {
                if ((p >>> 24) < 0x80) {
                    transparent = true;
                    continue;
                }
                int rgb = p & 0xFFFFFF;
                if (distinct.size() <= 256) {
                    distinct.putIfAbsent(rgb, distinct.size());
                }
            }
            int room = transparent ? 255 : 256;
            if (distinct.size() <= room) {
                int[] colours = new int[distinct.size() + (transparent ? 1 : 0)];
                for (Map.Entry<Integer, Integer> e : distinct.entrySet()) {
                    colours[e.getValue()] = e.getKey();
                }
                int ti = transparent ? colours.length - 1 : -1;
                return new Palette(colours, ti, false, distinct);
            }
            int[] reducedColours = MedianCut.reduce(argb, room);
            int[] colours = transparent ? Arrays.copyOf(reducedColours, reducedColours.length + 1) : reducedColours;
            return new Palette(colours, transparent ? colours.length - 1 : -1, true, null);
        }

        int bits() {
            int bits = 1;
            while ((1 << bits) < colours.length) {
                bits++;
            }
            return bits;
        }

        byte[] indices(@NonNull int[] argb) {
            byte[] out = new byte[argb.length];
            Map<Integer, Integer> nearest = exact != null ? exact : new HashMap<>();
            int opaque = transparentIndex >= 0 ? colours.length - 1 : colours.length;
            for (int i = 0; i < argb.length; i++) {
                int p = argb[i];
                if ((p >>> 24) < 0x80) {
                    out[i] = (byte) transparentIndex;
                    continue;
                }
                int rgb = p & 0xFFFFFF;
                Integer index = nearest.get(rgb);
                if (index == null) {
                    index = closest(rgb, opaque);
                    nearest.put(rgb, index);
                }
                out[i] = (byte) (int) index;
            }
            return out;
        }

        private int closest(int rgb, int count) {
            int r = (rgb >> 16) & 0xFF;
            int g = (rgb >> 8) & 0xFF;
            int b = rgb & 0xFF;
            int best = 0;
            int bestDistance = Integer.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                int c = colours[i];
                int dr = ((c >> 16) & 0xFF) - r;
                int dg = ((c >> 8) & 0xFF) - g;
                int db = (c & 0xFF) - b;
                int d = dr * dr * 3 + dg * dg * 4 + db * db * 2;
                if (d < bestDistance) {
                    bestDistance = d;
                    best = i;
                }
            }
            return best;
        }
    }

    /** Median cut over a frame's opaque colours, without dithering. */
    static final class MedianCut {
        private MedianCut() {
        }

        static int[] reduce(@NonNull int[] argb, int count) {
            int n = 0;
            int[] pixels = new int[argb.length];
            for (int p : argb) {
                if ((p >>> 24) >= 0x80) {
                    pixels[n++] = p & 0xFFFFFF;
                }
            }
            java.util.List<int[]> boxes = new java.util.ArrayList<>();
            boxes.add(new int[] {0, n});
            while (boxes.size() < count) {
                int pick = -1;
                int pickRange = -1;
                int pickChannel = 0;
                for (int i = 0; i < boxes.size(); i++) {
                    int[] box = boxes.get(i);
                    if (box[1] - box[0] < 2) {
                        continue;
                    }
                    for (int ch = 0; ch < 3; ch++) {
                        int lo = 255;
                        int hi = 0;
                        for (int j = box[0]; j < box[1]; j++) {
                            int v = (pixels[j] >> (16 - ch * 8)) & 0xFF;
                            lo = Math.min(lo, v);
                            hi = Math.max(hi, v);
                        }
                        if (hi - lo > pickRange) {
                            pickRange = hi - lo;
                            pick = i;
                            pickChannel = ch;
                        }
                    }
                }
                if (pick < 0 || pickRange <= 0) {
                    break;
                }
                int[] box = boxes.remove(pick);
                int shift = 16 - pickChannel * 8;
                Integer[] slice = new Integer[box[1] - box[0]];
                for (int j = 0; j < slice.length; j++) {
                    slice[j] = pixels[box[0] + j];
                }
                Arrays.sort(slice, (a, b) -> Integer.compare((a >> shift) & 0xFF, (b >> shift) & 0xFF));
                for (int j = 0; j < slice.length; j++) {
                    pixels[box[0] + j] = slice[j];
                }
                int mid = box[0] + slice.length / 2;
                boxes.add(new int[] {box[0], mid});
                boxes.add(new int[] {mid, box[1]});
            }
            int[] colours = new int[boxes.size()];
            for (int i = 0; i < boxes.size(); i++) {
                int[] box = boxes.get(i);
                long r = 0;
                long g = 0;
                long b = 0;
                int size = Math.max(1, box[1] - box[0]);
                for (int j = box[0]; j < box[1]; j++) {
                    r += (pixels[j] >> 16) & 0xFF;
                    g += (pixels[j] >> 8) & 0xFF;
                    b += pixels[j] & 0xFF;
                }
                colours[i] = (int) (r / size) << 16 | (int) (g / size) << 8 | (int) (b / size);
            }
            return colours;
        }
    }

    /** Reads a whole stream into memory; for tests and small files. */
    @VisibleForTesting
    static byte[] readAll(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MediaSizeLimits.copyStream(in, out);
        return out.toByteArray();
    }
}
