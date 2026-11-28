package com.doubleangels.redact.metadata;

import android.graphics.Bitmap;
import android.graphics.Color;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Builds photos with hidden previews for the tests, from bitmaps and hand-made segments, so no
 * binary fixture is needed: an EXIF IFD1 thumbnail, a JFIF RGB thumbnail, a Photoshop thumbnail
 * resource, a portrait-mode original in extended XMP and extra JPEGs after the end.
 */
public final class PreviewFixtures {

    private PreviewFixtures() {
    }

    /** A grey pattern of 8-pixel blocks, varied enough that a crop, cover or blur shows. */
    public static Bitmap pattern(int width, int height) {
        Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int h = (x / 8) * 73856093 ^ (y / 8) * 19349663;
                int v = 40 + Math.floorMod(h, 176);
                row[x] = Color.rgb(v, Math.floorMod(v * 3, 256), 255 - v);
            }
            b.setPixels(row, 0, width, 0, y, width, 1);
        }
        return b;
    }

    /** {@code b} with a box blur of radius {@code r} over the given area. */
    public static Bitmap blurred(Bitmap b, int left, int top, int size, int r) {
        int w = b.getWidth();
        int h = b.getHeight();
        int[] src = new int[w * h];
        b.getPixels(src, 0, w, 0, 0, w, h);
        int[] dst = src.clone();
        for (int y = top; y < Math.min(h, top + size); y++) {
            for (int x = left; x < Math.min(w, left + size); x++) {
                long sr = 0, sg = 0, sb = 0;
                int n = 0;
                for (int dy = -r; dy <= r; dy += 2) {
                    int yy = Math.min(h - 1, Math.max(0, y + dy));
                    for (int dx = -r; dx <= r; dx += 2) {
                        int px = src[yy * w + Math.min(w - 1, Math.max(0, x + dx))];
                        sr += Color.red(px);
                        sg += Color.green(px);
                        sb += Color.blue(px);
                        n++;
                    }
                }
                dst[y * w + x] = Color.rgb((int) (sr / n), (int) (sg / n), (int) (sb / n));
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(dst, 0, w, 0, 0, w, h);
        return out;
    }

    /** {@code b} with a black box over the given area. */
    public static Bitmap covered(Bitmap b, int left, int top, int size) {
        Bitmap out = b.copy(Bitmap.Config.ARGB_8888, true);
        int w = Math.min(size, b.getWidth() - left);
        int h = Math.min(size, b.getHeight() - top);
        int[] black = new int[w * h];
        java.util.Arrays.fill(black, Color.BLACK);
        out.setPixels(black, 0, w, left, top, w, h);
        return out;
    }

    public static byte[] jpeg(Bitmap b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 92, out);
        return out.toByteArray();
    }

    /** {@code jpeg} with {@code segments} put straight after its start marker. */
    public static byte[] withSegments(byte[] jpeg, byte[]... segments) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        for (byte[] s : segments) {
            out.write(s, 0, s.length);
        }
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    public static byte[] then(byte[] first, byte[]... more) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(first, 0, first.length);
        for (byte[] m : more) {
            out.write(m, 0, m.length);
        }
        return out.toByteArray();
    }

    static byte[] segment(int marker, byte[] body) {
        byte[] s = new byte[4 + body.length];
        s[0] = (byte) 0xFF;
        s[1] = (byte) marker;
        int length = body.length + 2;
        s[2] = (byte) (length >> 8);
        s[3] = (byte) length;
        System.arraycopy(body, 0, s, 4, body.length);
        return s;
    }

    /** An EXIF APP1 segment whose IFD1 holds {@code thumbnail} as a JPEG. */
    public static byte[] exifWithThumbnail(byte[] thumbnail) {
        ByteArrayOutputStream tiff = new ByteArrayOutputStream();
        // Header, big-endian, IFD0 at 8.
        write(tiff, 'M', 'M', 0, 42, 0, 0, 0, 8);
        // IFD0: one entry (ExifInterface stops at an empty IFD0), next IFD (IFD1) at 26.
        write(tiff, 0, 1);
        entry(tiff, 0x0112, 3, 1, 1 << 16);           // Orientation: normal
        u32(tiff, 26);
        // IFD1 at 26: three entries, then next = 0, then the thumbnail at 26 + 2 + 36 + 4 = 68.
        write(tiff, 0, 3);
        entry(tiff, 0x0103, 3, 1, 6 << 16);           // Compression: JPEG (SHORT, left-justified)
        entry(tiff, 0x0201, 4, 1, 68);                // JPEGInterchangeFormat
        entry(tiff, 0x0202, 4, 1, thumbnail.length);  // JPEGInterchangeFormatLength
        u32(tiff, 0);
        tiff.write(thumbnail, 0, thumbnail.length);
        byte[] body = then("Exif\0\0".getBytes(StandardCharsets.ISO_8859_1), tiff.toByteArray());
        return segment(0xE1, body);
    }

    /** A JFIF APP0 segment with a {@code w} by {@code h} RGB thumbnail of solid {@code color}. */
    static byte[] jfifWithThumbnail(int w, int h, int color) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("JFIF\0".getBytes(StandardCharsets.ISO_8859_1), 0, 5);
        write(body, 1, 2, 0, 0, 1, 0, 1, w, h);
        for (int i = 0; i < w * h; i++) {
            write(body, Color.red(color), Color.green(color), Color.blue(color));
        }
        return segment(0xE0, body.toByteArray());
    }

    /** A Photoshop APP13 segment with a thumbnail resource (0x040C) holding {@code jpeg}. */
    static byte[] photoshopWithThumbnail(byte[] jpeg, int w, int h) {
        ByteArrayOutputStream res = new ByteArrayOutputStream();
        u32(res, 1);  // format: JPEG
        u32(res, w);
        u32(res, h);
        u32(res, w * 3);
        u32(res, w * 3 * h);
        u32(res, jpeg.length);
        write(res, 0, 24, 0, 1);  // bits per pixel, planes
        res.write(jpeg, 0, jpeg.length);
        byte[] resource = res.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("Photoshop 3.0\0".getBytes(StandardCharsets.ISO_8859_1), 0, 14);
        body.write("8BIM".getBytes(StandardCharsets.ISO_8859_1), 0, 4);
        write(body, 0x04, 0x0C, 0, 0);  // resource id, empty name padded to 2
        u32(body, resource.length);
        body.write(resource, 0, resource.length);
        if (resource.length % 2 == 1) {
            body.write(0);
        }
        return segment(0xED, body.toByteArray());
    }

    /** An extended XMP APP1 segment (one chunk) whose packet holds {@code original} as GImage:Data. */
    static byte[] extendedXmpWithOriginal(byte[] original) {
        String packet = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
                + "<rdf:Description xmlns:GImage=\"http://ns.google.com/photos/1.0/image/\" GImage:Mime=\"image/jpeg\" GImage:Data=\""
                + android.util.Base64.encodeToString(original, android.util.Base64.NO_WRAP)
                + "\"/></rdf:RDF></x:xmpmeta>";
        byte[] xmp = packet.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.ISO_8859_1), 0, 35);
        body.write("0123456789ABCDEF0123456789ABCDEF".getBytes(StandardCharsets.ISO_8859_1), 0, 32);
        u32(body, xmp.length);
        u32(body, 0);
        body.write(xmp, 0, xmp.length);
        return segment(0xE1, body.toByteArray());
    }

    /** A small JPEG whose XMP marks it as an Ultra HDR gain map. */
    static byte[] gainMap(Bitmap b) {
        byte[] xmp = ("http://ns.adobe.com/xap/1.0/\0<x:xmpmeta><rdf:Description hdrgm:Version=\"1.0\"/></x:xmpmeta>")
                .getBytes(StandardCharsets.ISO_8859_1);
        return withSegments(jpeg(b), segment(0xE1, xmp));
    }

    public static File write(File dir, String name, byte[] bytes) throws IOException {
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
        }
        return f;
    }

    private static void entry(ByteArrayOutputStream out, int tag, int type, int count, int value) {
        write(out, tag >> 8, tag & 0xFF, type >> 8, type & 0xFF);
        u32(out, count);
        u32(out, value);
    }

    private static void u32(ByteArrayOutputStream out, int v) {
        write(out, v >>> 24, (v >> 16) & 0xFF, (v >> 8) & 0xFF, v & 0xFF);
    }

    private static void write(ByteArrayOutputStream out, int... bytes) {
        for (int b : bytes) {
            out.write(b & 0xFF);
        }
    }
}
