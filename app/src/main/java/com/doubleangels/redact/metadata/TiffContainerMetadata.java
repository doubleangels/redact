package com.doubleangels.redact.metadata;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * TIFF and DNG: scanned and rebuilt IFD by IFD, keeping only the tags a viewer or raw developer
 * needs to show the picture, and the strips or tiles byte for byte.
 *
 * <p>A DNG is a TIFF whose IFDs also hold how to develop the raw data (colour matrices, black and
 * white levels, the CFA pattern, opcode lists). Those are kept; everything that names a device,
 * a person, a place, a time or the original file is not: the Exif and GPS IFDs, Make, Model,
 * Software, Artist, Copyright, XMP, IPTC, Photoshop data, the camera's serial number, a unique
 * raw ID, the maker's private data and the original raw file itself. Any tag not on the list,
 * private tags above 32768 included, is left out.
 *
 * <p>A picture stored as JPEG data (a DNG preview, lossless-JPEG raw tiles) keeps only the JPEG
 * segments a decoder needs: its APP1 to APP13, APP15 and comment segments, where EXIF, XMP and
 * maker data hide, are cut out, and the compressed data is copied as it is.
 *
 * <p>It fails closed: a file it can't walk completely, offsets outside the file, loops, too many
 * IFDs, BigTIFF, or JPEG data it can't follow, is not rebuilt.
 */
public final class TiffContainerMetadata {

    /** Most IFDs one file may have, SubIFDs included. */
    static final int MAX_IFDS = 64;
    /** Most entries one IFD may have. */
    static final int MAX_ENTRIES = 4096;
    /** Most bytes one tag's value may take. */
    static final long MAX_VALUE_BYTES = 64L * 1024 * 1024;
    /** Most strips or tiles one IFD may have. */
    static final int MAX_STRIPS = 1 << 20;

    static final int TAG_NEW_SUBFILE_TYPE = 254;
    static final int TAG_COMPRESSION = 259;
    static final int TAG_STRIP_OFFSETS = 273;
    static final int TAG_STRIP_BYTE_COUNTS = 279;
    static final int TAG_TILE_OFFSETS = 324;
    static final int TAG_TILE_BYTE_COUNTS = 325;
    static final int TAG_SUB_IFDS = 330;
    static final int TAG_ICC_PROFILE = 34675;
    static final int TAG_EXIF_IFD = 34665;
    static final int TAG_GPS_IFD = 34853;
    static final int TAG_DNG_VERSION = 50706;

    /**
     * Tags kept: how to read and show the picture (TIFF 6.0), and how to develop raw data (DNG
     * 1.7). Strip, tile and SubIFD offsets are rewritten; every other kept value is copied.
     */
    static final Set<Integer> KEPT = new HashSet<>(Arrays.asList(
            // Baseline and extension tags that describe the picture itself.
            254, 255, 256, 257, 258, 259, 262, 266, 274, 277, 278, 282, 283, 284, 296, 317, 320,
            322, 323, 338, 339, 340, 341, 347, 529, 530, 531, 532, TAG_ICC_PROFILE,
            // CFA layout, as TIFF/EP writes it.
            33421, 33422,
            // DNG: versions, the sensor's layout, levels, colour and the profile that develops it.
            50706, 50707, 50710, 50711, 50712, 50713, 50714, 50715, 50716, 50717, 50718, 50719,
            50720, 50721, 50722, 50723, 50724, 50725, 50726, 50727, 50728, 50729, 50730, 50731,
            50732, 50733, 50734, 50737, 50738, 50739, 50778, 50779, 50780, 50829, 50830, 50935,
            50936, 50937, 50938, 50939, 50940, 50941, 50964, 50965, 50970, 50974, 50975, 50981,
            50982, 51008, 51009, 51022, 51041, 51089, 51090, 51091, 51107, 51108, 51109, 51110,
            51112, 51125));

    /** Names for the tags Scan shows most, in the style of its other rows. */
    private static final Map<Integer, String> NAMES = new TreeMap<>();
    static {
        NAMES.put(269, "DOCUMENT_NAME");
        NAMES.put(270, "IMAGE_DESCRIPTION");
        NAMES.put(271, "MAKE");
        NAMES.put(272, "MODEL");
        NAMES.put(285, "PAGE_NAME");
        NAMES.put(305, "SOFTWARE");
        NAMES.put(306, "DATETIME");
        NAMES.put(315, "ARTIST");
        NAMES.put(316, "HOST_COMPUTER");
        NAMES.put(700, "XMP");
        NAMES.put(33432, "COPYRIGHT");
        NAMES.put(33723, "IPTC");
        NAMES.put(34377, "PHOTOSHOP_DATA");
        NAMES.put(TAG_EXIF_IFD, "EXIF_IFD");
        NAMES.put(TAG_GPS_IFD, "GPS_IFD");
        NAMES.put(37500, "MAKER_NOTE");
        NAMES.put(50708, "UNIQUE_CAMERA_MODEL");
        NAMES.put(50709, "LOCALIZED_CAMERA_MODEL");
        NAMES.put(50735, "CAMERA_SERIAL_NUMBER");
        NAMES.put(50740, "DNG_PRIVATE_DATA");
        NAMES.put(50781, "RAW_DATA_UNIQUE_ID");
        NAMES.put(50827, "ORIGINAL_RAW_FILE_NAME");
        NAMES.put(50828, "ORIGINAL_RAW_FILE_DATA");
        NAMES.put(50931, "CAMERA_CALIBRATION_SIGNATURE");
        NAMES.put(50932, "PROFILE_CALIBRATION_SIGNATURE");
        NAMES.put(50942, "PROFILE_COPYRIGHT");
        NAMES.put(50966, "PREVIEW_APPLICATION_NAME");
        NAMES.put(50971, "PREVIEW_DATE_TIME");
    }

    private static final Set<Integer> DATE_TAGS = new HashSet<>(Arrays.asList(306, 50971, 36867, 36868, 36880, 36881, 36882));
    private static final Set<Integer> DEVICE_TAGS = new HashSet<>(Arrays.asList(
            271, 272, 305, 316, 50708, 50709, 50735, 37500, 50740, 42033, 42037, 42036, 42035));
    private static final Set<Integer> NAME_TAGS = new HashSet<>(Arrays.asList(315, 33432, 50942, 42032, 270, 269));

    private TiffContainerMetadata() {
    }

    // ---- sniffing -----------------------------------------------------------------------------

    /** Whether {@code head} starts a classic TIFF (II*\0 or MM\0*). BigTIFF is not one. */
    public static boolean isTiff(@NonNull byte[] head, int length) {
        return length >= 4 && ((head[0] == 'I' && head[1] == 'I' && head[2] == 42 && head[3] == 0)
                || (head[0] == 'M' && head[1] == 'M' && head[2] == 0 && head[3] == 42));
    }

    public static boolean isTiff(@NonNull File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] head = new byte[4];
            int n = in.read(head);
            return isTiff(head, Math.max(n, 0));
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether {@code file} is a DNG: a TIFF whose first IFD has a DNGVersion. */
    public static boolean isDng(@NonNull File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            Walk walk = new Walk(in.getChannel());
            Ifd first = walk.readIfd(walk.firstIfd);
            return first.find(TAG_DNG_VERSION) != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // ---- the walk -----------------------------------------------------------------------------

    /** One IFD entry: where its value sits in the file. */
    static final class Entry {
        final int tag;
        final int type;
        final long count;
        /** The value's bytes when they fit in the entry, else null. */
        @Nullable final byte[] inline;
        /** Where the value's bytes start in the file when they don't fit. */
        final long offset;
        final long size;

        Entry(int tag, int type, long count, @Nullable byte[] inline, long offset, long size) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.inline = inline;
            this.offset = offset;
            this.size = size;
        }
    }

    static final class Ifd {
        final List<Entry> entries;
        final long next;

        Ifd(List<Entry> entries, long next) {
            this.entries = entries;
            this.next = next;
        }

        @Nullable
        Entry find(int tag) {
            for (Entry e : entries) {
                if (e.tag == tag) {
                    return e;
                }
            }
            return null;
        }
    }

    private static final class Walk {
        final FileChannel ch;
        final long length;
        final ByteOrder order;
        final long firstIfd;
        final Set<Long> seen = new HashSet<>();

        Walk(@NonNull FileChannel ch) throws IOException {
            this.ch = ch;
            this.length = ch.size();
            byte[] head = read(0, 8);
            if (!isTiff(head, 8)) {
                throw new IOException("Not a classic TIFF");
            }
            order = head[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
            firstIfd = ByteBuffer.wrap(head, 4, 4).order(order).getInt() & 0xFFFFFFFFL;
        }

        Ifd readIfd(long at) throws IOException {
            if (!seen.add(at)) {
                throw new IOException("IFD loop");
            }
            if (seen.size() > MAX_IFDS) {
                throw new IOException("Too many IFDs");
            }
            if (at < 8 || at + 2 > length) {
                throw new IOException("IFD outside the file");
            }
            int count = buffer(read(at, 2)).getShort() & 0xFFFF;
            if (count > MAX_ENTRIES || at + 2 + 12L * count + 4 > length) {
                throw new IOException("IFD out of range");
            }
            ByteBuffer b = buffer(read(at + 2, 12 * count + 4));
            List<Entry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int tag = b.getShort() & 0xFFFF;
                int type = b.getShort() & 0xFFFF;
                long n = b.getInt() & 0xFFFFFFFFL;
                byte[] field = new byte[4];
                b.get(field);
                int unit = typeSize(type);
                if (unit == 0) {
                    throw new IOException("Unknown TIFF type");
                }
                long size = unit * n;
                if (size > MAX_VALUE_BYTES) {
                    throw new IOException("TIFF value too large");
                }
                if (size <= 4) {
                    entries.add(new Entry(tag, type, n, Arrays.copyOf(field, (int) size), 0, size));
                } else {
                    long offset = ByteBuffer.wrap(field).order(order).getInt() & 0xFFFFFFFFL;
                    if (offset + size > length) {
                        throw new IOException("TIFF value outside the file");
                    }
                    entries.add(new Entry(tag, type, n, null, offset, size));
                }
            }
            long next = b.getInt() & 0xFFFFFFFFL;
            return new Ifd(entries, next);
        }

        byte[] value(@NonNull Entry e) throws IOException {
            return e.inline != null ? e.inline : read(e.offset, (int) e.size);
        }

        /** An entry's values as unsigned integers (SHORT, LONG or IFD). */
        long[] longs(@NonNull Entry e) throws IOException {
            if (e.count > MAX_STRIPS) {
                throw new IOException("Too many values");
            }
            ByteBuffer b = buffer(value(e));
            long[] out = new long[(int) e.count];
            for (int i = 0; i < out.length; i++) {
                switch (e.type) {
                    case 3:
                        out[i] = b.getShort() & 0xFFFF;
                        break;
                    case 4:
                    case 13:
                        out[i] = b.getInt() & 0xFFFFFFFFL;
                        break;
                    default:
                        throw new IOException("Offsets of an unexpected type");
                }
            }
            return out;
        }

        ByteBuffer buffer(byte[] bytes) {
            return ByteBuffer.wrap(bytes).order(order);
        }

        byte[] read(long pos, int n) throws IOException {
            if (pos < 0 || n < 0 || pos + n > length) {
                throw new IOException("Read outside the file");
            }
            ByteBuffer buf = ByteBuffer.allocate(n);
            while (buf.hasRemaining()) {
                if (ch.read(buf, pos + buf.position()) < 0) {
                    throw new IOException("TIFF ended early");
                }
            }
            return buf.array();
        }
    }

    static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7:
                return 1;
            case 3: case 8:
                return 2;
            case 4: case 9: case 11: case 13:
                return 4;
            case 5: case 10: case 12:
                return 8;
            default:
                return 0;
        }
    }

    // ---- scanning -----------------------------------------------------------------------------

    /** Scans a TIFF or DNG for everything a rebuild leaves out; never throws. */
    @NonNull
    static ImageContainerMetadata.Report scan(@NonNull FileChannel ch) {
        List<ImageContainerMetadata.Finding> findings = new ArrayList<>();
        try {
            Walk walk = new Walk(ch);
            scanChain(walk, walk.firstIfd, findings, 0);
            return new ImageContainerMetadata.Report(ImageContainerMetadata.Format.TIFF, true, findings,
                    new ArrayList<>());
        } catch (IOException | RuntimeException e) {
            return new ImageContainerMetadata.Report(ImageContainerMetadata.Format.TIFF, false, findings,
                    new ArrayList<>());
        }
    }

    private static void scanChain(Walk walk, long at, List<ImageContainerMetadata.Finding> findings, int depth)
            throws IOException {
        while (at != 0) {
            Ifd ifd = walk.readIfd(at);
            scanIfd(walk, ifd, findings, depth);
            at = ifd.next;
        }
    }

    private static void scanIfd(Walk walk, Ifd ifd, List<ImageContainerMetadata.Finding> findings, int depth)
            throws IOException {
        if (depth > 4) {
            throw new IOException("SubIFDs nested too deep");
        }
        for (Entry e : ifd.entries) {
            if (e.tag == TAG_SUB_IFDS) {
                for (long sub : walk.longs(e)) {
                    scanChain(walk, sub, findings, depth + 1);
                }
                continue;
            }
            if (e.tag == TAG_EXIF_IFD || e.tag == TAG_GPS_IFD) {
                boolean gps = e.tag == TAG_GPS_IFD;
                long[] at = walk.longs(e);
                if (at.length > 0) {
                    Ifd inner = walk.readIfd(at[0]);
                    for (Entry x : inner.entries) {
                        findings.add(finding(walk, x, gps));
                    }
                }
                continue;
            }
            if (KEPT.contains(e.tag) || isData(e.tag)) {
                continue;
            }
            findings.add(finding(walk, e, false));
        }
        if (!previewHasMetadata(walk, ifd)) {
            return;
        }
        findings.add(new ImageContainerMetadata.Finding("EMBEDDED_IMAGE_METADATA", null, 0,
                ImageContainerMetadata.Kind.OTHER));
    }

    private static ImageContainerMetadata.Finding finding(Walk walk, Entry e, boolean gps) throws IOException {
        String name = gps ? "GPS_TAG_" + e.tag : NAMES.getOrDefault(e.tag, "TIFF_TAG_" + e.tag);
        ImageContainerMetadata.Kind kind = gps ? ImageContainerMetadata.Kind.LOCATION
                : DATE_TAGS.contains(e.tag) ? ImageContainerMetadata.Kind.DATE
                : DEVICE_TAGS.contains(e.tag) ? ImageContainerMetadata.Kind.DEVICE
                : NAME_TAGS.contains(e.tag) ? ImageContainerMetadata.Kind.NAME
                : ImageContainerMetadata.Kind.OTHER;
        String text = null;
        if (e.type == 2 && e.size <= 4096) {
            text = new String(walk.value(e), java.nio.charset.StandardCharsets.ISO_8859_1).replace("\0", " ").trim();
            if (text.isEmpty()) {
                text = null;
            }
        }
        return new ImageContainerMetadata.Finding(name, text, e.size, kind);
    }

    private static boolean isData(int tag) {
        return tag == TAG_STRIP_OFFSETS || tag == TAG_STRIP_BYTE_COUNTS
                || tag == TAG_TILE_OFFSETS || tag == TAG_TILE_BYTE_COUNTS;
    }

    // ---- embedded JPEGs -----------------------------------------------------------------------

    /**
     * Whether an IFD's picture is JPEG data (old or new style, or DNG's lossy JPEG) carrying
     * segments beyond the picture: APP1 to APP13, APP15 or a comment. APP0 (JFIF) and APP14
     * (Adobe's colour transform) only say how to decode it.
     */
    private static boolean previewHasMetadata(Walk walk, Ifd ifd) throws IOException {
        if (!isJpegData(walk, ifd)) {
            return false;
        }
        long[][] parts = dataParts(walk, ifd);
        if (parts == null) {
            return false;
        }
        for (int i = 0; i < parts[0].length; i++) {
            if (jpegHasMetadata(walk, parts[0][i], parts[1][i])) {
                return true;
            }
        }
        return false;
    }

    /** Whether an IFD's strips or tiles are JPEG data: old or new style, or DNG's lossy JPEG. */
    private static boolean isJpegData(Walk walk, Ifd ifd) throws IOException {
        Entry compression = ifd.find(TAG_COMPRESSION);
        if (compression == null || compression.count < 1) {
            return false;
        }
        long c = walk.longs(compression)[0];
        return c == 6 || c == 7 || c == 34892;
    }

    /**
     * {@code jpeg} with only the segments a decoder needs: everything before the scan except
     * APP1 to APP13, APP15 and comments, then the scan and what follows as it is.
     *
     * @throws IOException when its segments can't be followed
     */
    @VisibleForTesting
    static byte[] pictureOnlyJpeg(@NonNull byte[] jpeg) throws IOException {
        if (jpeg.length < 4 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) {
            throw new IOException("Not JPEG data");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
        out.write(jpeg, 0, 2);
        int pos = 2;
        while (pos + 4 <= jpeg.length) {
            if ((jpeg[pos] & 0xFF) != 0xFF) {
                throw new IOException("JPEG segments can't be followed");
            }
            int marker = jpeg[pos + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                out.write(jpeg, pos, jpeg.length - pos);
                return out.toByteArray();
            }
            int length = (jpeg[pos + 2] & 0xFF) << 8 | (jpeg[pos + 3] & 0xFF);
            if (length < 2 || pos + 2 + length > jpeg.length) {
                throw new IOException("JPEG segment out of range");
            }
            boolean metadata = (marker >= 0xE1 && marker <= 0xED) || marker == 0xEF || marker == 0xFE;
            if (!metadata) {
                out.write(jpeg, pos, 2 + length);
            }
            pos += 2 + length;
        }
        throw new IOException("JPEG data without a scan");
    }

    private static boolean jpegHasMetadata(Walk walk, long start, long length) throws IOException {
        long end = start + length;
        if (length < 4 || end > walk.length) {
            return false;
        }
        byte[] soi = walk.read(start, 2);
        if ((soi[0] & 0xFF) != 0xFF || (soi[1] & 0xFF) != 0xD8) {
            return false; // a strip of a JPEG split across strips: only the first has the header
        }
        long pos = start + 2;
        while (pos + 4 <= end) {
            byte[] m = walk.read(pos, 4);
            if ((m[0] & 0xFF) != 0xFF) {
                return true; // not followable: treated as holding something
            }
            int marker = m[1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                return false;
            }
            int segLength = (m[2] & 0xFF) << 8 | (m[3] & 0xFF);
            if ((marker >= 0xE1 && marker <= 0xED) || marker == 0xEF || marker == 0xFE) {
                return true;
            }
            pos += 2 + segLength;
        }
        return false;
    }

    /** An IFD's strips or tiles as {offsets, byte counts}; null when it has none. */
    @Nullable
    private static long[][] dataParts(Walk walk, Ifd ifd) throws IOException {
        Entry offsets = ifd.find(TAG_STRIP_OFFSETS);
        Entry counts = ifd.find(TAG_STRIP_BYTE_COUNTS);
        if (offsets == null) {
            offsets = ifd.find(TAG_TILE_OFFSETS);
            counts = ifd.find(TAG_TILE_BYTE_COUNTS);
        }
        if (offsets == null && counts == null) {
            return null;
        }
        if (offsets == null || counts == null) {
            throw new IOException("Strip offsets without counts");
        }
        long[] o = walk.longs(offsets);
        long[] n = walk.longs(counts);
        if (o.length != n.length) {
            throw new IOException("Strip offsets and counts differ");
        }
        for (int i = 0; i < o.length; i++) {
            if (o[i] + n[i] > walk.length) {
                throw new IOException("Strip outside the file");
            }
        }
        return new long[][] {o, n};
    }

    // ---- rebuilding ---------------------------------------------------------------------------

    /** An IFD as it will be written. */
    private static final class OutIfd {
        final TreeMap<Integer, byte[]> values = new TreeMap<>();
        final TreeMap<Integer, int[]> typeAndCount = new TreeMap<>();
        long[] dataOffsets;
        long[] dataCounts;
        /** Per strip or tile, JPEG data with its metadata cut out, written instead; null to copy. */
        byte[][] replacements;
        boolean tiles;
        final List<OutIfd> subIfds = new ArrayList<>();
        @Nullable OutIfd next;
        // Filled in by the layout.
        long position;
        long[] newDataOffsets;
    }

    /**
     * Writes {@code source} to {@code target} with only the kept tags and the picture data byte
     * for byte. With {@code neutralIcc} (Strict Clean, shares) the colour profile keeps only its
     * colour tags; either way its header's device, date and creator are cleared.
     *
     * @throws IOException when the file can't be walked completely, or its full-size picture is
     *     JPEG data holding metadata; nothing usable is left in {@code target} then
     */
    public static void rebuild(@NonNull File source, @NonNull File target, boolean neutralIcc) throws IOException {
        try (FileInputStream in = new FileInputStream(source)) {
            Walk walk = new Walk(in.getChannel());
            OutIfd first = chain(walk, walk.firstIfd, neutralIcc, 0);
            if (first == null) {
                throw new IOException("No picture left to write");
            }
            List<OutIfd> order = new ArrayList<>();
            collect(first, order);
            // Layout: header, then every IFD with its values and offset arrays, then the data.
            long pos = 8;
            for (OutIfd ifd : order) {
                ifd.position = pos;
                pos += ifdSize(ifd);
            }
            for (OutIfd ifd : order) {
                if (ifd.dataOffsets == null) {
                    continue;
                }
                ifd.newDataOffsets = new long[ifd.dataOffsets.length];
                for (int i = 0; i < ifd.dataOffsets.length; i++) {
                    ifd.newDataOffsets[i] = pos;
                    pos += ifd.dataCounts[i];
                    pos += pos & 1; // word-aligned, as TIFF asks
                }
            }
            if (pos > 0xFFFFFFFFL) {
                throw new IOException("Too large for a classic TIFF");
            }
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024)) {
                ByteBuffer header = ByteBuffer.allocate(8).order(walk.order);
                header.put(walk.order == ByteOrder.LITTLE_ENDIAN ? (byte) 'I' : (byte) 'M');
                header.put(walk.order == ByteOrder.LITTLE_ENDIAN ? (byte) 'I' : (byte) 'M');
                header.putShort((short) 42);
                header.putInt((int) first.position);
                out.write(header.array());
                for (OutIfd ifd : order) {
                    out.write(serialize(ifd, walk.order));
                }
                byte[] buffer = new byte[64 * 1024];
                for (OutIfd ifd : order) {
                    if (ifd.dataOffsets == null) {
                        continue;
                    }
                    for (int i = 0; i < ifd.dataOffsets.length; i++) {
                        if (ifd.replacements != null && ifd.replacements[i] != null) {
                            out.write(ifd.replacements[i]);
                            if ((ifd.dataCounts[i] & 1) == 1) {
                                out.write(0);
                            }
                            continue;
                        }
                        long left = ifd.dataCounts[i];
                        long at = ifd.dataOffsets[i];
                        while (left > 0) {
                            int n = (int) Math.min(buffer.length, left);
                            ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                            while (chunk.hasRemaining()) {
                                if (walk.ch.read(chunk, at + chunk.position()) < 0) {
                                    throw new IOException("TIFF ended early");
                                }
                            }
                            out.write(buffer, 0, n);
                            at += n;
                            left -= n;
                        }
                        if ((ifd.dataCounts[i] & 1) == 1) {
                            out.write(0);
                        }
                    }
                }
            }
        }
    }

    @Nullable
    private static OutIfd chain(Walk walk, long at, boolean neutralIcc, int depth) throws IOException {
        OutIfd first = null;
        OutIfd last = null;
        while (at != 0) {
            Ifd ifd = walk.readIfd(at);
            OutIfd out = image(walk, ifd, neutralIcc, depth);
            if (out != null) {
                if (first == null) {
                    first = out;
                } else {
                    last.next = out;
                }
                last = out;
            }
            at = ifd.next;
        }
        return first;
    }

    /** One image IFD rebuilt, or null for a preview that is left out. */
    @Nullable
    private static OutIfd image(Walk walk, Ifd ifd, boolean neutralIcc, int depth) throws IOException {
        if (depth > 4) {
            throw new IOException("SubIFDs nested too deep");
        }
        OutIfd out = new OutIfd();
        for (Entry e : ifd.entries) {
            if (e.tag == TAG_SUB_IFDS) {
                for (long sub : walk.longs(e)) {
                    OutIfd child = chain(walk, sub, neutralIcc, depth + 1);
                    if (child != null) {
                        out.subIfds.add(child);
                    }
                }
                continue;
            }
            if (!KEPT.contains(e.tag)) {
                continue;
            }
            byte[] value = walk.value(e);
            if (e.tag == TAG_ICC_PROFILE) {
                value = profile(value, neutralIcc);
                if (value == null) {
                    continue;
                }
                out.values.put(e.tag, value);
                out.typeAndCount.put(e.tag, new int[] {7, value.length});
                continue;
            }
            out.values.put(e.tag, value);
            out.typeAndCount.put(e.tag, new int[] {e.type, (int) e.count});
        }
        long[][] parts = dataParts(walk, ifd);
        if (parts != null) {
            if (parts[0].length > MAX_STRIPS) {
                throw new IOException("Too many strips");
            }
            out.dataOffsets = parts[0];
            out.dataCounts = parts[1].clone();
            out.tiles = ifd.find(TAG_TILE_OFFSETS) != null;
            if (isJpegData(walk, ifd)) {
                for (int i = 0; i < parts[0].length; i++) {
                    if (!jpegHasMetadata(walk, parts[0][i], parts[1][i])) {
                        continue;
                    }
                    if (parts[1][i] > MAX_VALUE_BYTES) {
                        throw new IOException("JPEG strip too large to clean");
                    }
                    if (out.replacements == null) {
                        out.replacements = new byte[parts[0].length][];
                    }
                    out.replacements[i] = pictureOnlyJpeg(walk.read(parts[0][i], (int) parts[1][i]));
                    out.dataCounts[i] = out.replacements[i].length;
                }
            }
        }
        return out;
    }

    /** A colour profile with its header cleared, and only its colour tags when asked. */
    @Nullable
    private static byte[] profile(@NonNull byte[] icc, boolean neutral) {
        byte[] copy = icc.clone();
        ImageContainerMetadata.clearIccHeader(copy, 0);
        return neutral ? IccProfiles.neutralize(copy) : copy;
    }

    private static void collect(@NonNull OutIfd first, @NonNull List<OutIfd> into) {
        for (OutIfd ifd = first; ifd != null; ifd = ifd.next) {
            into.add(ifd);
            for (OutIfd sub : ifd.subIfds) {
                collect(sub, into);
            }
        }
    }

    private static int entryCount(OutIfd ifd) {
        return ifd.values.size() + (ifd.dataOffsets != null ? 2 : 0) + (ifd.subIfds.isEmpty() ? 0 : 1);
    }

    /** The IFD, its out-of-line values and its offset arrays, word-aligned. */
    private static long ifdSize(OutIfd ifd) {
        long size = 2 + 12L * entryCount(ifd) + 4;
        for (byte[] v : ifd.values.values()) {
            if (v.length > 4) {
                size += v.length + (v.length & 1);
            }
        }
        if (ifd.dataOffsets != null && ifd.dataOffsets.length > 1) {
            size += 8L * ifd.dataOffsets.length;
        }
        if (ifd.subIfds.size() > 1) {
            size += 4L * ifd.subIfds.size();
        }
        return size;
    }

    private static byte[] serialize(OutIfd ifd, ByteOrder order) throws IOException {
        // Every entry, in tag order, with the rewritten offsets as LONG.
        TreeMap<Integer, Object[]> entries = new TreeMap<>();
        for (Map.Entry<Integer, byte[]> e : ifd.values.entrySet()) {
            int[] tc = ifd.typeAndCount.get(e.getKey());
            entries.put(e.getKey(), new Object[] {tc[0], tc[1], e.getValue()});
        }
        if (ifd.dataOffsets != null) {
            int n = ifd.dataOffsets.length;
            ByteBuffer offsets = ByteBuffer.allocate(4 * n).order(order);
            ByteBuffer counts = ByteBuffer.allocate(4 * n).order(order);
            for (int i = 0; i < n; i++) {
                offsets.putInt((int) ifd.newDataOffsets[i]);
                counts.putInt((int) ifd.dataCounts[i]);
            }
            entries.put(ifd.tiles ? TAG_TILE_OFFSETS : TAG_STRIP_OFFSETS, new Object[] {4, n, offsets.array()});
            entries.put(ifd.tiles ? TAG_TILE_BYTE_COUNTS : TAG_STRIP_BYTE_COUNTS, new Object[] {4, n, counts.array()});
        }
        if (!ifd.subIfds.isEmpty()) {
            ByteBuffer subs = ByteBuffer.allocate(4 * ifd.subIfds.size()).order(order);
            for (OutIfd sub : ifd.subIfds) {
                subs.putInt((int) sub.position);
            }
            entries.put(TAG_SUB_IFDS, new Object[] {13, ifd.subIfds.size(), subs.array()});
        }
        int count = entries.size();
        long valuesAt = ifd.position + 2 + 12L * count + 4;
        ByteBuffer head = ByteBuffer.allocate(2 + 12 * count + 4).order(order);
        ByteArrayOutputStream tail = new ByteArrayOutputStream();
        head.putShort((short) count);
        for (Map.Entry<Integer, Object[]> e : entries.entrySet()) {
            int type = (int) e.getValue()[0];
            int n = (int) e.getValue()[1];
            byte[] value = (byte[]) e.getValue()[2];
            head.putShort((short) (int) e.getKey());
            head.putShort((short) type);
            head.putInt(n);
            if (value.length <= 4) {
                head.put(Arrays.copyOf(value, 4));
            } else {
                head.putInt((int) (valuesAt + tail.size()));
                tail.write(value, 0, value.length);
                if ((value.length & 1) == 1) {
                    tail.write(0);
                }
            }
        }
        head.putInt(ifd.next != null ? (int) ifd.next.position : 0);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(head.array(), 0, head.capacity());
        all.write(tail.toByteArray(), 0, tail.size());
        if (all.size() != ifdSize(ifd)) {
            throw new IOException("TIFF layout mismatch");
        }
        return all.toByteArray();
    }

    @VisibleForTesting
    @NonNull
    static String describe(@NonNull List<ImageContainerMetadata.Finding> findings) {
        StringBuilder b = new StringBuilder();
        for (ImageContainerMetadata.Finding f : findings) {
            b.append(f.key).append(';');
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }
}
