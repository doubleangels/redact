package com.doubleangels.redact.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Reading GIF frames as a viewer composites them, and writing whole frames back. */
public class GifCodecTest {

    private static final int RED = 0xFFFF0000;
    private static final int GREEN = 0xFF00FF00;
    private static final int BLUE = 0xFF0000FF;
    private static final int WHITE = 0xFFFFFFFF;

    // ---- a hand-made GIF, so the reader is tested against bytes the writer didn't make ---------

    /** A tiny GIF builder: global table of {red, green, blue, white}, frames with sub-rectangles. */
    private static final class Builder {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Builder(int w, int h, int loop) {
            write("GIF89a");
            u16(w);
            u16(h);
            out.write(0x80 | 1);  // global table of 4
            out.write(0);
            out.write(0);
            for (int c : new int[] {RED, GREEN, BLUE, WHITE}) {
                out.write((c >> 16) & 0xFF);
                out.write((c >> 8) & 0xFF);
                out.write(c & 0xFF);
            }
            if (loop >= 0) {
                out.write(0x21);
                out.write(0xFF);
                out.write(11);
                write("NETSCAPE2.0");
                out.write(3);
                out.write(1);
                u16(loop);
                out.write(0);
            }
        }

        Builder frame(int left, int top, int w, int h, int disposal, int transparent, int delay,
                      boolean interlaced, int[] indices) {
            out.write(0x21);
            out.write(0xF9);
            out.write(4);
            out.write(disposal << 2 | (transparent >= 0 ? 1 : 0));
            u16(delay);
            out.write(Math.max(transparent, 0));
            out.write(0);
            out.write(0x2C);
            u16(left);
            u16(top);
            u16(w);
            u16(h);
            out.write(interlaced ? 0x40 : 0);
            int[] stored = indices;
            if (interlaced) {
                stored = new int[indices.length];
                for (int row = 0; row < h; row++) {
                    System.arraycopy(indices, GifCodec.Reader.interlacedRow(row, h) * w, stored, row * w, w);
                }
            }
            out.write(2);  // min code size
            byte[] data = uncompressedLzw(stored, 2);
            for (int i = 0; i < data.length; i += 255) {
                int n = Math.min(255, data.length - i);
                out.write(n);
                out.write(data, i, n);
            }
            out.write(0);
            return this;
        }

        byte[] done() {
            out.write(0x3B);
            return out.toByteArray();
        }

        private void write(String s) {
            for (char c : s.toCharArray()) {
                out.write(c);
            }
        }

        private void u16(int v) {
            out.write(v & 0xFF);
            out.write((v >> 8) & 0xFF);
        }
    }

    /** LZW with a clear code often enough that codes never grow: every decoder reads it. */
    private static byte[] uncompressedLzw(int[] indices, int minCodeSize) {
        int clear = 1 << minCodeSize;
        int size = minCodeSize + 1;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int[] acc = {0, 0};
        java.util.function.IntConsumer emit = code -> {
            acc[0] |= code << acc[1];
            acc[1] += size;
            while (acc[1] >= 8) {
                out.write(acc[0] & 0xFF);
                acc[0] >>>= 8;
                acc[1] -= 8;
            }
        };
        int sinceClear = 0;
        emit.accept(clear);
        for (int index : indices) {
            if (sinceClear == (1 << minCodeSize) - 2) {
                emit.accept(clear);
                sinceClear = 0;
            }
            emit.accept(index);
            sinceClear++;
        }
        emit.accept(clear + 1);
        if (acc[1] > 0) {
            out.write(acc[0] & 0xFF);
        }
        return out.toByteArray();
    }

    private static List<GifCodec.Frame> readAll(byte[] gif) throws IOException {
        GifCodec.Reader reader = new GifCodec.Reader(new ByteArrayInputStream(gif));
        List<GifCodec.Frame> frames = new ArrayList<>();
        GifCodec.Frame f;
        while ((f = reader.next()) != null) {
            frames.add(f);
        }
        return frames;
    }

    @Test
    public void deltaFrames_areCompositedOntoTheWholeCanvas() throws IOException {
        byte[] gif = new Builder(4, 2, 0)
                .frame(0, 0, 4, 2, 1, -1, 10, false, new int[] {0, 0, 0, 0, 0, 0, 0, 0})
                .frame(1, 0, 2, 1, 1, -1, 20, false, new int[] {1, 2})
                .done();

        List<GifCodec.Frame> frames = readAll(gif);

        assertEquals(2, frames.size());
        assertEquals(20, frames.get(1).delayCs());
        assertArrayEquals(new int[] {RED, GREEN, BLUE, RED, RED, RED, RED, RED}, frames.get(1).argb());
    }

    @Test
    public void transparency_letsTheCanvasShow_andDisposalToBackgroundClears() throws IOException {
        byte[] gif = new Builder(2, 1, 0)
                .frame(0, 0, 2, 1, 2, -1, 5, false, new int[] {1, 1})
                .frame(0, 0, 2, 1, 1, 3, 5, false, new int[] {3, 2})
                .done();

        List<GifCodec.Frame> frames = readAll(gif);

        // Frame one was disposed to the (transparent) background, so index 3 shows nothing.
        assertArrayEquals(new int[] {0, BLUE}, frames.get(1).argb());
    }

    @Test
    public void disposalToPrevious_restoresTheCanvasBeforeTheFrame() throws IOException {
        byte[] gif = new Builder(2, 1, -1)
                .frame(0, 0, 2, 1, 1, -1, 5, false, new int[] {0, 0})
                .frame(0, 0, 1, 1, 3, -1, 5, false, new int[] {2})
                .frame(1, 0, 1, 1, 1, -1, 5, false, new int[] {1})
                .done();

        GifCodec.Reader reader = new GifCodec.Reader(new ByteArrayInputStream(gif));
        reader.next();
        assertArrayEquals(new int[] {BLUE, RED}, reader.next().argb());
        assertArrayEquals(new int[] {RED, GREEN}, reader.next().argb());
        assertNull(reader.next());
        assertEquals(-1, reader.loopCount());
    }

    @Test
    public void interlacedFrames_comeOutInRowOrder() throws IOException {
        int[] indices = new int[1 * 10];
        for (int i = 0; i < 10; i++) {
            indices[i] = i % 4;
        }
        byte[] gif = new Builder(1, 10, 0).frame(0, 0, 1, 10, 0, -1, 0, true, indices).done();

        int[] argb = readAll(gif).get(0).argb();

        int[] palette = {RED, GREEN, BLUE, WHITE};
        for (int y = 0; y < 10; y++) {
            assertEquals("row " + y, palette[y % 4], argb[y]);
        }
    }

    @Test
    public void damagedFiles_failWithIoException() {
        for (byte[] bad : new byte[][] {
                "GIF89".getBytes(),
                "NOTGIF1234567".getBytes(),
                java.util.Arrays.copyOf(new Builder(2, 1, 0).frame(0, 0, 2, 1, 1, -1, 1, false, new int[] {1, 1}).done(), 30)}) {
            try {
                readAll(bad);
                fail("read a damaged GIF");
            } catch (IOException expected) {
                // as it should
            }
        }
        assertFalse(GifCodec.isAnimated(new ByteArrayInputStream("junk".getBytes())));
    }

    // ---- round trips through the writer -------------------------------------------------------

    @Test
    public void roundTrip_keepsEveryPixel_timing_andLoop_withinTwoHundredFiftySixColours() throws IOException {
        int w = 23;
        int h = 17;
        List<int[]> frames = new ArrayList<>();
        for (int f = 0; f < 3; f++) {
            int[] argb = new int[w * h];
            for (int i = 0; i < argb.length; i++) {
                argb[i] = 0xFF000000 | ((i * 7 + f * 31) % 200) << 16 | ((i * 13) % 50) << 8 | f * 40;
            }
            argb[5] = 0;  // one see-through pixel
            frames.add(argb);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GifCodec.Writer writer = new GifCodec.Writer(out, w, h, 3);
        for (int f = 0; f < frames.size(); f++) {
            writer.add(frames.get(f), 7 + f);
        }
        writer.finish();
        assertFalse(writer.reducedColours());

        GifCodec.Reader reader = new GifCodec.Reader(new ByteArrayInputStream(out.toByteArray()));
        for (int f = 0; f < frames.size(); f++) {
            GifCodec.Frame frame = reader.next();
            assertArrayEquals("frame " + f, frames.get(f), frame.argb());
            assertEquals(7 + f, frame.delayCs());
        }
        assertNull(reader.next());
        assertEquals(3, reader.loopCount());
    }

    @Test
    public void aLargeFrame_roundTripsThroughCodeGrowthAndTableResets() throws IOException {
        int w = 300;
        int h = 200;
        int[] argb = new int[w * h];
        long seed = 1;
        for (int i = 0; i < argb.length; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            argb[i] = 0xFF000000 | (int) ((seed >>> 33) % 250);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GifCodec.Writer writer = new GifCodec.Writer(out, w, h, 0);
        writer.add(argb, 4);
        writer.finish();

        GifCodec.Reader reader = new GifCodec.Reader(new ByteArrayInputStream(out.toByteArray()));
        assertArrayEquals(argb, reader.next().argb());
    }

    @Test
    public void moreThanTwoHundredFiftySixColours_areReduced_closely() throws IOException {
        int w = 64;
        int h = 64;
        int[] argb = new int[w * h];
        for (int i = 0; i < argb.length; i++) {
            argb[i] = 0xFF000000 | (i % 64) * 4 << 16 | (i / 64) * 4 << 8 | 128;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GifCodec.Writer writer = new GifCodec.Writer(out, w, h, 0);
        writer.add(argb, 1);
        writer.finish();
        assertTrue(writer.reducedColours());

        int[] back = new GifCodec.Reader(new ByteArrayInputStream(out.toByteArray())).next().argb();
        for (int i = 0; i < argb.length; i++) {
            for (int shift = 0; shift <= 16; shift += 8) {
                int d = Math.abs(((argb[i] >> shift) & 0xFF) - ((back[i] >> shift) & 0xFF));
                assertTrue("channel off by " + d, d <= 24);
            }
        }
    }

    @Test
    public void writer_refusesAFrameOfTheWrongSize() throws IOException {
        GifCodec.Writer writer = new GifCodec.Writer(new ByteArrayOutputStream(), 2, 2, 0);
        try {
            writer.add(new int[3], 1);
            fail("took a frame of the wrong size");
        } catch (IOException expected) {
            assertEquals(0, writer.frameCount());
        }
    }

    @Test
    public void isAnimated_needsTwoFrames() {
        byte[] one = new Builder(1, 1, 0).frame(0, 0, 1, 1, 0, -1, 0, false, new int[] {0}).done();
        byte[] two = new Builder(1, 1, 0).frame(0, 0, 1, 1, 0, -1, 0, false, new int[] {0})
                .frame(0, 0, 1, 1, 0, -1, 0, false, new int[] {1}).done();
        assertFalse(GifCodec.isAnimated(new ByteArrayInputStream(one)));
        assertTrue(GifCodec.isAnimated(new ByteArrayInputStream(two)));
    }
}
