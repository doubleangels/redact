package com.doubleangels.redact.metadata;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** TIFF and DNG come out with only picture and develop tags, and the raw data byte for byte. */
public class TiffContainerMetadataTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final byte[] RAW = new byte[301];
    private static final byte[] PREVIEW = new byte[48];

    static {
        for (int i = 0; i < RAW.length; i++) {
            RAW[i] = (byte) (i * 37);
        }
        for (int i = 0; i < PREVIEW.length; i++) {
            PREVIEW[i] = (byte) (200 - i);
        }
    }

    /** Builds a TIFF from IFDs given as tag maps; values that need offsets are laid out after. */
    static final class Builder {
        final ByteOrder order;
        final List<TreeMap<Integer, Object[]>> ifds = new ArrayList<>();
        /** Per IFD, which entry holds a child IFD index (SubIFDs, Exif, GPS). */
        final List<TreeMap<Integer, int[]>> children = new ArrayList<>();
        final List<byte[]> data = new ArrayList<>();
        final List<Integer> dataIfd = new ArrayList<>();
        final List<Integer> chainNext = new ArrayList<>();
        boolean loop;

        Builder(ByteOrder order) {
            this.order = order;
        }

        int ifd() {
            ifds.add(new TreeMap<>());
            children.add(new TreeMap<>());
            chainNext.add(-1);
            return ifds.size() - 1;
        }

        Builder ascii(int ifd, int tag, String text) {
            byte[] v = (text + "\0").getBytes(StandardCharsets.ISO_8859_1);
            ifds.get(ifd).put(tag, new Object[] {2, v.length, v});
            return this;
        }

        Builder shorts(int ifd, int tag, int... values) {
            ByteBuffer b = ByteBuffer.allocate(values.length * 2).order(order);
            for (int v : values) {
                b.putShort((short) v);
            }
            ifds.get(ifd).put(tag, new Object[] {3, values.length, b.array()});
            return this;
        }

        Builder longs(int ifd, int tag, int... values) {
            ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(order);
            for (int v : values) {
                b.putInt(v);
            }
            ifds.get(ifd).put(tag, new Object[] {4, values.length, b.array()});
            return this;
        }

        Builder bytes(int ifd, int tag, int type, byte[] value) {
            ifds.get(ifd).put(tag, new Object[] {type, value.length / TiffContainerMetadata.typeSize(type), value});
            return this;
        }

        Builder child(int ifd, int tag, int childIfd) {
            children.get(ifd).put(tag, new int[] {childIfd});
            return this;
        }

        Builder strip(int ifd, byte[] bytes) {
            data.add(bytes);
            dataIfd.add(ifd);
            return this;
        }

        byte[] build() {
            // Pass 1: positions. Header, then each IFD with its out-of-line values, then strips.
            int n = ifds.size();
            int[] pos = new int[n];
            int p = 8;
            for (int i = 0; i < n; i++) {
                pos[i] = p;
                int entries = ifds.get(i).size() + children.get(i).size() + (hasStrip(i) ? 2 : 0);
                p += 2 + 12 * entries + 4;
                for (Object[] e : ifds.get(i).values()) {
                    byte[] v = (byte[]) e[2];
                    if (v.length > 4) {
                        p += v.length + (v.length & 1);
                    }
                }
            }
            int[] stripAt = new int[data.size()];
            for (int i = 0; i < data.size(); i++) {
                stripAt[i] = p;
                p += data.get(i).length + (data.get(i).length & 1);
            }
            ByteBuffer out = ByteBuffer.allocate(p).order(order);
            out.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[] {'I', 'I'} : new byte[] {'M', 'M'});
            out.putShort((short) 42);
            out.putInt(pos[0]);
            for (int i = 0; i < n; i++) {
                TreeMap<Integer, Object[]> all = new TreeMap<>(ifds.get(i));
                for (java.util.Map.Entry<Integer, int[]> c : children.get(i).entrySet()) {
                    ByteBuffer b = ByteBuffer.allocate(4).order(order).putInt(pos[c.getValue()[0]]);
                    all.put(c.getKey(), new Object[] {4, 1, b.array()});
                }
                for (int d = 0; d < data.size(); d++) {
                    if (dataIfd.get(d) == i) {
                        all.put(273, new Object[] {4, 1, ByteBuffer.allocate(4).order(order).putInt(stripAt[d]).array()});
                        all.put(279, new Object[] {4, 1, ByteBuffer.allocate(4).order(order).putInt(data.get(d).length).array()});
                    }
                }
                out.position(pos[i]);
                out.putShort((short) all.size());
                int valuesAt = pos[i] + 2 + 12 * all.size() + 4;
                int tail = valuesAt;
                for (java.util.Map.Entry<Integer, Object[]> e : all.entrySet()) {
                    byte[] v = (byte[]) e.getValue()[2];
                    out.putShort((short) (int) e.getKey());
                    out.putShort((short) (int) (Integer) e.getValue()[0]);
                    out.putInt((Integer) e.getValue()[1]);
                    if (v.length <= 4) {
                        out.put(java.util.Arrays.copyOf(v, 4));
                    } else {
                        out.putInt(tail);
                        int here = out.position();
                        out.position(tail);
                        out.put(v);
                        tail += v.length + (v.length & 1);
                        out.position(here);
                    }
                }
                int next = chainNext.get(i) >= 0 ? pos[chainNext.get(i)] : (loop && i == 0 ? pos[0] : 0);
                out.putInt(next);
            }
            for (int d = 0; d < data.size(); d++) {
                out.position(stripAt[d]);
                out.put(data.get(d));
            }
            return out.array();
        }

        private boolean hasStrip(int ifd) {
            return dataIfd.contains(ifd);
        }
    }

    /** A DNG: IFD0 is a small preview with every kind of metadata, its SubIFD the raw data. */
    static Builder dng(ByteOrder order) {
        Builder b = new Builder(order);
        int ifd0 = b.ifd();
        int raw = b.ifd();
        int exif = b.ifd();
        int gps = b.ifd();
        b.longs(ifd0, 254, 1).shorts(ifd0, 256, 4).shorts(ifd0, 257, 4).shorts(ifd0, 258, 8, 8, 8)
                .shorts(ifd0, 259, 1).shorts(ifd0, 262, 2).shorts(ifd0, 274, 6).shorts(ifd0, 277, 3)
                .ascii(ifd0, 271, "Google").ascii(ifd0, 272, "Pixel 10 Pro").ascii(ifd0, 305, "HDR+ 1.0")
                .ascii(ifd0, 306, "2026:11:28 10:00:00").ascii(ifd0, 315, "Jordan Example")
                .bytes(ifd0, 700, 1, "<x:xmpmeta>secret</x:xmpmeta>".getBytes(StandardCharsets.UTF_8))
                .bytes(ifd0, 50706, 1, new byte[] {1, 6, 0, 0})
                .ascii(ifd0, 50708, "Google Pixel 10 Pro")
                .ascii(ifd0, 50735, "SERIAL123456")
                .bytes(ifd0, 50740, 1, "Adobe\0MakN private".getBytes(StandardCharsets.ISO_8859_1))
                .bytes(ifd0, 50721, 10, new byte[72])
                .bytes(ifd0, 50827, 2, "IMG_20261128_100000.dng\0".getBytes(StandardCharsets.ISO_8859_1))
                .child(ifd0, 330, raw).child(ifd0, 34665, exif).child(ifd0, 34853, gps)
                .strip(ifd0, PREVIEW);
        b.longs(raw, 254, 0).longs(raw, 256, 10).longs(raw, 257, 10).shorts(raw, 258, 16)
                .shorts(raw, 259, 1).shorts(raw, 262, 32803).shorts(raw, 33421, 2, 2)
                .bytes(raw, 33422, 1, new byte[] {0, 1, 1, 2}).longs(raw, 50717, 1023)
                .strip(raw, RAW);
        b.ascii(exif, 42033, "BODY-SN-9").ascii(exif, 36867, "2026:11:28 10:00:00");
        b.ascii(gps, 1, "N").bytes(gps, 2, 5, new byte[24]);
        return b;
    }

    private File file(byte[] bytes) throws IOException {
        File f = folder.newFile();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
        }
        return f;
    }

    private static ImageContainerMetadata.Report scan(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return TiffContainerMetadata.scan(in.getChannel());
        }
    }

    @Test
    public void scan_findsEveryKindOfMetadata_inBothByteOrders() throws IOException {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            File f = file(dng(order).build());
            ImageContainerMetadata.Report report = scan(f);

            assertTrue(report.recognized);
            String keys = TiffContainerMetadata.describe(report.findings);
            for (String key : new String[] {"make", "model", "software", "datetime", "artist", "xmp",
                    "unique_camera_model", "camera_serial_number", "dng_private_data", "original_raw_file_name",
                    "tiff_tag_42033", "gps_tag_1"}) {
                assertTrue(key + " in " + keys, keys.contains(key + ";"));
            }
            assertTrue(report.has(ImageContainerMetadata.Kind.LOCATION));
            assertTrue(report.has(ImageContainerMetadata.Kind.DEVICE));
            assertTrue(report.has(ImageContainerMetadata.Kind.NAME));
            assertTrue(report.has(ImageContainerMetadata.Kind.DATE));
            assertTrue(TiffContainerMetadata.isDng(f));
        }
    }

    @Test
    public void rebuild_keepsOnlyPictureAndDevelopTags_andTheDataByteForByte() throws IOException {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            File source = file(dng(order).build());
            File clean = folder.newFile();

            TiffContainerMetadata.rebuild(source, clean, false);

            ImageContainerMetadata.Report report = scan(clean);
            assertTrue(TiffContainerMetadata.describe(report.findings), report.isClean());
            assertTrue("still a DNG", TiffContainerMetadata.isDng(clean));
            byte[] out = java.nio.file.Files.readAllBytes(clean.toPath());
            assertTrue("raw data kept", indexOf(out, RAW) > 0);
            assertTrue("preview data kept", indexOf(out, PREVIEW) > 0);
            for (String gone : new String[] {"Google", "Pixel", "Jordan", "SERIAL", "secret", "IMG_2026", "BODY-SN", "MakN"}) {
                assertEquals(gone, -1, indexOf(out, gone.getBytes(StandardCharsets.ISO_8859_1)));
            }
        }
    }

    @Test
    public void aLoopingIfdChain_isUnreadable_andNotRebuilt() throws IOException {
        Builder b = new Builder(ByteOrder.LITTLE_ENDIAN);
        int ifd0 = b.ifd();
        b.shorts(ifd0, 256, 1).strip(ifd0, new byte[] {1});
        b.loop = true;
        File f = file(b.build());

        assertFalse(scan(f).recognized);
        try {
            TiffContainerMetadata.rebuild(f, folder.newFile(), false);
            fail("rebuilt a looping file");
        } catch (IOException expected) {
            // as it should
        }
    }

    @Test
    public void damagedFiles_areUnreadable() throws IOException {
        byte[] good = dng(ByteOrder.LITTLE_ENDIAN).build();
        assertFalse(scan(file(java.util.Arrays.copyOf(good, 40))).recognized);
        byte[] badOffset = good.clone();
        badOffset[4] = (byte) 0xF0;
        badOffset[5] = (byte) 0xFF;
        assertFalse(scan(file(badOffset)).recognized);
        assertFalse(TiffContainerMetadata.isTiff(new byte[] {'I', 'I', 43, 0}, 4)); // BigTIFF
        assertFalse(TiffContainerMetadata.isDng(file(new byte[] {1, 2, 3})));
    }

    @Test
    public void jpegPicturesHoldingMetadata_haveItCutOut_withTheCompressedDataKept() throws IOException {
        byte[] jpegWithExif = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0, 8, 'E', 'x', 'i', 'f', 0, 0,
                (byte) 0xFF, (byte) 0xFE, 0, 4, 'h', 'i',
                (byte) 0xFF, (byte) 0xDB, 0, 3, 7, (byte) 0xFF, (byte) 0xDA, 0, 2, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        byte[] pictureOnly = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDB, 0, 3, 7,
                (byte) 0xFF, (byte) 0xDA, 0, 2, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        assertArrayEquals(pictureOnly, TiffContainerMetadata.pictureOnlyJpeg(jpegWithExif));

        Builder b = new Builder(ByteOrder.LITTLE_ENDIAN);
        int ifd0 = b.ifd();
        int raw = b.ifd();
        b.longs(ifd0, 254, 1).shorts(ifd0, 259, 7).child(ifd0, 330, raw).strip(ifd0, jpegWithExif)
                .bytes(ifd0, 50706, 1, new byte[] {1, 6, 0, 0});
        b.longs(raw, 254, 0).shorts(raw, 259, 7).strip(raw, jpegWithExif);
        File source = file(b.build());
        assertFalse(scan(source).isClean());

        File clean = folder.newFile();
        TiffContainerMetadata.rebuild(source, clean, false);
        assertTrue(TiffContainerMetadata.describe(scan(clean).findings), scan(clean).isClean());
        byte[] out = java.nio.file.Files.readAllBytes(clean.toPath());
        assertEquals(-1, indexOf(out, "Exif".getBytes(StandardCharsets.ISO_8859_1)));
        assertTrue(indexOf(out, pictureOnly) > 0);
        assertTrue(TiffContainerMetadata.isDng(clean));
    }

    @Test
    public void jpegDataThatCantBeFollowed_isNotRebuilt() {
        for (byte[] bad : new byte[][] {
                {1, 2, 3, 4},
                {(byte) 0xFF, (byte) 0xD8, 0x12, 0x34, 0, 0},
                {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0x7F, 0x7F},
                {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDB, 0, 2}}) {
            try {
                TiffContainerMetadata.pictureOnlyJpeg(bad);
                fail("followed broken JPEG data");
            } catch (IOException expected) {
                // as it should
            }
        }
    }

    @Test
    public void theColourProfile_losesItsHeaderDeviceAndDate() throws IOException {
        byte[] icc = new byte[132];
        icc[3] = (byte) 132;
        icc[4] = 'l'; // CMM
        icc[24] = 7;  // date
        icc[48] = 'X'; // device maker
        icc[36] = 'a';
        icc[37] = 'c';
        icc[38] = 's';
        icc[39] = 'p';
        Builder b = new Builder(ByteOrder.BIG_ENDIAN);
        int ifd0 = b.ifd();
        b.shorts(ifd0, 256, 1).bytes(ifd0, 34675, 7, icc).strip(ifd0, new byte[] {9, 9});
        File clean = folder.newFile();
        TiffContainerMetadata.rebuild(file(b.build()), clean, false);
        byte[] out = java.nio.file.Files.readAllBytes(clean.toPath());
        int at = indexOf(out, new byte[] {'a', 'c', 's', 'p'});
        assertTrue(at > 0);
        int start = at - 36;
        assertEquals(0, out[start + 4]);
        assertEquals(0, out[start + 24]);
        assertEquals(0, out[start + 48]);
    }

    @Test
    public void typeSizes_coverEveryTiffType() {
        assertEquals(1, TiffContainerMetadata.typeSize(2));
        assertEquals(2, TiffContainerMetadata.typeSize(8));
        assertEquals(4, TiffContainerMetadata.typeSize(13));
        assertEquals(8, TiffContainerMetadata.typeSize(12));
        assertEquals(0, TiffContainerMetadata.typeSize(99));
    }

    @Test
    public void isTiff_readsTheHeader() throws IOException {
        assertTrue(TiffContainerMetadata.isTiff(file(dng(ByteOrder.BIG_ENDIAN).build())));
        assertFalse(TiffContainerMetadata.isTiff(file(new byte[] {(byte) 0xFF, (byte) 0xD8, 0, 0})));
        assertNotNull(ImageContainerMetadata.Format.TIFF);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
