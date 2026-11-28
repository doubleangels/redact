package com.doubleangels.redact.metadata;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The smaller copies of a photo hidden inside it, for Scan to show: the EXIF thumbnail, a JFIF or
 * JFXX thumbnail, a Photoshop thumbnail, the extra pictures after a JPEG's end (MPF), and the
 * original picture a phone's portrait mode keeps in extended XMP ({@code GImage:Data}).
 *
 * <p>Everything stays in memory: a preview is a few bytes until Scan decodes it into a bitmap,
 * and nothing is written to a file or an image cache. The JPEG structure is followed by
 * {@link ImageContainerMetadata}'s walker, which already finds these; this class only turns what
 * it hands over into pictures. Clean removes all of them already.
 */
public final class HiddenPreviews {

    /** What a preview is, which decides how Scan labels it and whether it is compared. */
    public enum Kind {
        /** A small copy of the photo (EXIF, JFIF, Photoshop). */
        THUMBNAIL,
        /** Another picture stored after the photo (MPF): a larger preview, a second frame. */
        EXTRA_PICTURE,
        /** The picture before a phone's portrait blur, kept whole in XMP. */
        ORIGINAL_BEFORE_EDIT,
        /** A brightness (Ultra HDR) or depth map: a grey map, not a preview, so never compared. */
        HDR_LAYER
    }

    /** Where Scan lists each source: the row keys {@link MetadataDisplayer} already uses. */
    public static final String SOURCE_EXIF = "EXIF_THUMBNAIL";
    public static final String SOURCE_JFIF = "JFIF_THUMBNAIL";
    public static final String SOURCE_PHOTOSHOP = "PHOTOSHOP_THUMBNAIL";
    public static final String SOURCE_EXTRA = "EMBEDDED_IMAGES";
    public static final String SOURCE_XMP = "XMP_EXTENDED";

    /** Longest side a preview may declare or decode to; anything larger is not shown. */
    static final int MAX_SIDE = 4096;
    /** Bytes one preview may take before decoding. */
    static final int MAX_BYTES = 16 * 1024 * 1024;
    /** Previews kept per file; more are left out rather than held in memory. */
    static final int MAX_PREVIEWS = 16;
    /** Bytes all of a file's previews may take together. */
    static final long MAX_TOTAL_BYTES = 48L * 1024 * 1024;

    private static final Pattern GIMAGE_ATTRIBUTE = Pattern.compile(
            "GImage:Data\\s*=\\s*\"([A-Za-z0-9+/=\\s]+)\"");
    private static final Pattern GIMAGE_ELEMENT = Pattern.compile(
            "<GImage:Data>([A-Za-z0-9+/=\\s]+)</GImage:Data>");
    /** Words in an extra picture's first bytes that mark a gain, depth or matte map. */
    private static final String[] MAP_MARKERS = {
            "hdrgm:", "hdrgainmap", "HDRGainMap", "GDepth:", "aux:depth", "aux:portraiteffectsmatte",
            "auxiliary:depth", "portraiteffectsmatte", "semanticsegmentationmatte"};

    /** One hidden preview. */
    public static final class Preview {
        /** The Scan row it belongs to, one of the {@code SOURCE_} keys. */
        @NonNull public final String source;
        @NonNull public final Kind kind;
        /** Encoded picture bytes (JPEG or PNG), or for {@link #rgb} raw 8-bit RGB pixels. */
        @NonNull final byte[] data;
        /** True when {@link #data} is raw RGB pixels, {@link #width} by {@link #height}. */
        final boolean rgb;
        /** The size it declares, 0 when it declares none. */
        public final int width;
        public final int height;

        @VisibleForTesting
        public Preview(@NonNull String source, @NonNull Kind kind, @NonNull byte[] data, boolean rgb,
                       int width, int height) {
            this.source = source;
            this.kind = kind;
            this.data = data;
            this.rgb = rgb;
            this.width = width;
            this.height = height;
        }

        /** How many bytes it takes in the file. */
        public int byteCount() {
            return data.length;
        }

        @Override
        @NonNull
        public String toString() {
            return source + "/" + kind + " " + width + "x" + height + " (" + data.length + " bytes)";
        }
    }

    private HiddenPreviews() {
    }

    /** The previews in a content or file URI; empty when there are none or it can't be read. */
    @NonNull
    public static List<Preview> find(@NonNull Context context, @NonNull Uri uri) {
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) {
                return Collections.emptyList();
            }
            try (FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
                return find(in);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return Collections.emptyList();
        }
    }

    /** The previews in {@code file}; empty when there are none or it can't be read. */
    @NonNull
    @VisibleForTesting
    public static List<Preview> find(@NonNull File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            return find(in);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return Collections.emptyList();
        }
    }

    @NonNull
    private static List<Preview> find(@NonNull FileInputStream in) throws IOException {
        Collector found = new Collector();
        exifThumbnail(in, found);
        in.getChannel().position(0);
        ImageContainerMetadata.collectPreviews(in.getChannel(), found);
        return Collections.unmodifiableList(found.previews);
    }

    /** The EXIF IFD1 thumbnail, which {@link ExifInterface} finds in every format it reads. */
    private static void exifThumbnail(@NonNull FileInputStream in, @NonNull Collector found) {
        try {
            // From a stream, not the descriptor: given a descriptor, ExifInterface reads the
            // thumbnail later through a copy of it that it has already closed.
            ExifInterface exif = new ExifInterface(new java.io.BufferedInputStream(new FilterInputStream(in) {
                @Override
                public void close() {
                    // The caller still needs the file.
                }
            }, 64 * 1024));
            if (!exif.hasThumbnail()) {
                return;
            }
            byte[] bytes = exif.getThumbnailBytes();
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
                return;
            }
            int[] size = declaredSize(bytes);
            found.add(new Preview(SOURCE_EXIF, Kind.THUMBNAIL, bytes, false, size[0], size[1]));
        } catch (IOException | RuntimeException e) {
            // No thumbnail Scan can show; the row still lists its size.
        }
    }

    // ---- Scan's analysis ----------------------------------------------------------------------

    /** Longest side of the small picture shown beside a Scan row. */
    public static final int THUMB_SIDE = 144;
    /** Longest side the photo is decoded at to compare with its previews. */
    static final int COMPARE_SIDE = 512;

    /** A file's previews, a small picture of each and which show more than the photo. */
    public static final class Analysis {
        public static final Analysis EMPTY = new Analysis(Collections.emptyList(), new Bitmap[0], new boolean[0]);

        @NonNull public final List<Preview> previews;
        @NonNull private final Bitmap[] thumbs;
        @NonNull private final boolean[] mismatched;

        @VisibleForTesting
        public Analysis(@NonNull List<Preview> previews, @NonNull Bitmap[] thumbs, @NonNull boolean[] mismatched) {
            this.previews = previews;
            this.thumbs = thumbs;
            this.mismatched = mismatched;
        }

        /** The small picture of preview {@code i}, or null when it can't be shown. */
        @Nullable
        public Bitmap thumb(int i) {
            return thumbs[i];
        }

        public boolean mismatched(int i) {
            return mismatched[i];
        }

        public boolean anyMismatch() {
            for (boolean m : mismatched) {
                if (m) {
                    return true;
                }
            }
            return false;
        }

        /** How many previews show more than the photo. */
        public int mismatchCount() {
            int n = 0;
            for (boolean m : mismatched) {
                if (m) {
                    n++;
                }
            }
            return n;
        }

        /** The index of the first preview listed under Scan row {@code source}, or -1. */
        public int firstFor(@NonNull String source) {
            for (int i = 0; i < previews.size(); i++) {
                if (previews.get(i).source.equals(source)) {
                    return i;
                }
            }
            return -1;
        }

        /** Whether any preview under row {@code source} shows more than the photo. */
        public boolean mismatchedFor(@NonNull String source) {
            for (int i = 0; i < previews.size(); i++) {
                if (mismatched[i] && previews.get(i).source.equals(source)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Finds {@code uri}'s previews, decodes a small picture of each and compares each thumbnail
     * and extra picture with the photo ({@link PreviewMismatch}). The original before a portrait
     * edit is always flagged; gain and depth maps never are. The photo is decoded once, small,
     * and freed before this returns. Runs off the main thread; never throws.
     */
    @NonNull
    public static Analysis analyze(@NonNull Context context, @NonNull Uri uri) {
        List<Preview> previews = find(context, uri);
        if (previews.isEmpty()) {
            return Analysis.EMPTY;
        }
        Bitmap[] thumbs = new Bitmap[previews.size()];
        boolean[] mismatched = new boolean[previews.size()];
        Bitmap main = null;
        boolean mainTried = false;
        try {
            for (int i = 0; i < previews.size(); i++) {
                Preview p = previews.get(i);
                Bitmap full = decode(p, COMPARE_SIDE);
                if (full == null) {
                    continue;
                }
                try {
                    if (p.kind == Kind.ORIGINAL_BEFORE_EDIT) {
                        mismatched[i] = true;
                    } else if (p.kind == Kind.THUMBNAIL || p.kind == Kind.EXTRA_PICTURE) {
                        if (!mainTried) {
                            main = decodeMain(context, uri, COMPARE_SIDE);
                            mainTried = true;
                        }
                        mismatched[i] = main != null && PreviewMismatch.differs(main, full);
                    }
                    thumbs[i] = scaledToFit(full, THUMB_SIDE);
                } finally {
                    if (thumbs[i] != full) {
                        full.recycle();
                    }
                }
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            // What was worked out before is still shown.
        } finally {
            if (main != null) {
                main.recycle();
            }
        }
        return new Analysis(previews, thumbs, mismatched);
    }

    @NonNull
    private static Bitmap scaledToFit(@NonNull Bitmap bitmap, int maxSide) {
        int longSide = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longSide <= maxSide) {
            return bitmap;
        }
        double scale = (double) maxSide / longSide;
        return Bitmap.createScaledBitmap(bitmap, Math.max(1, (int) Math.round(bitmap.getWidth() * scale)),
                Math.max(1, (int) Math.round(bitmap.getHeight() * scale)), true);
    }

    // ---- what the walker hands over -----------------------------------------------------------

    /** Gathers previews with the count and total-size limits applied. */
    static final class Collector {
        final List<Preview> previews = new ArrayList<>();
        private long total;

        void add(@Nullable Preview preview) {
            if (preview == null || previews.size() >= MAX_PREVIEWS
                    || total + preview.data.length > MAX_TOTAL_BYTES) {
                return;
            }
            if (preview.width > MAX_SIDE || preview.height > MAX_SIDE) {
                return;
            }
            total += preview.data.length;
            previews.add(preview);
        }
    }

    /**
     * A JFIF APP0 segment's thumbnail: raw RGB after the 14-byte header, {@code data[12]} by
     * {@code data[13]} pixels. Null when it has none or its length doesn't match.
     */
    @Nullable
    static Preview jfif(@NonNull byte[] data) {
        if (data.length < 14) {
            return null;
        }
        int w = data[12] & 0xFF;
        int h = data[13] & 0xFF;
        int pixels = w * h * 3;
        if (w == 0 || h == 0 || data.length < 14 + pixels) {
            return null;
        }
        byte[] rgb = new byte[pixels];
        System.arraycopy(data, 14, rgb, 0, pixels);
        return new Preview(SOURCE_JFIF, Kind.THUMBNAIL, rgb, true, w, h);
    }

    /**
     * A JFXX APP0 extension: a JPEG (0x10), a palette picture (0x11) or raw RGB (0x13). Null when
     * it is damaged or of another kind.
     */
    @Nullable
    static Preview jfxx(@NonNull byte[] data) {
        if (data.length < 6) {
            return null;
        }
        int code = data[5] & 0xFF;
        if (code == 0x10) {
            byte[] jpeg = slice(data, 6, data.length);
            int[] size = declaredSize(jpeg);
            return jpeg.length == 0 ? null
                    : new Preview(SOURCE_JFIF, Kind.THUMBNAIL, jpeg, false, size[0], size[1]);
        }
        if (data.length < 8) {
            return null;
        }
        int w = data[6] & 0xFF;
        int h = data[7] & 0xFF;
        if (w == 0 || h == 0) {
            return null;
        }
        if (code == 0x13) {
            if (data.length < 8 + w * h * 3) {
                return null;
            }
            return new Preview(SOURCE_JFIF, Kind.THUMBNAIL, slice(data, 8, 8 + w * h * 3), true, w, h);
        }
        if (code == 0x11) {
            int indices = 8 + 768;
            if (data.length < indices + w * h) {
                return null;
            }
            byte[] rgb = new byte[w * h * 3];
            for (int i = 0; i < w * h; i++) {
                int p = (data[indices + i] & 0xFF) * 3;
                rgb[i * 3] = data[8 + p];
                rgb[i * 3 + 1] = data[8 + p + 1];
                rgb[i * 3 + 2] = data[8 + p + 2];
            }
            return new Preview(SOURCE_JFIF, Kind.THUMBNAIL, rgb, true, w, h);
        }
        return null;
    }

    /**
     * A Photoshop thumbnail resource (0x0409 or 0x040C) from {@code start} to {@code end}: a
     * 28-byte header, then a JPEG when its format is 1. Null for the raw format or a damaged one.
     */
    @Nullable
    static Preview photoshop(@NonNull byte[] data, int start, int end) {
        if (end - start <= 28 || u32(data, start) != 1) {
            return null;
        }
        long w = u32(data, start + 4);
        long h = u32(data, start + 8);
        if (w > MAX_SIDE || h > MAX_SIDE) {
            return null;
        }
        return new Preview(SOURCE_PHOTOSHOP, Kind.THUMBNAIL, slice(data, start + 28, end), false,
                (int) w, (int) h);
    }

    /** An extra JPEG stored after the photo's end. Gain, depth and matte maps are marked as such. */
    @Nullable
    static Preview extra(@NonNull byte[] jpeg) {
        if (jpeg.length < 4 || jpeg.length > MAX_BYTES) {
            return null;
        }
        int[] size = declaredSize(jpeg);
        String head = new String(jpeg, 0, Math.min(jpeg.length, 64 * 1024), StandardCharsets.ISO_8859_1);
        Kind kind = Kind.EXTRA_PICTURE;
        for (String marker : MAP_MARKERS) {
            if (head.contains(marker)) {
                kind = Kind.HDR_LAYER;
                break;
            }
        }
        return new Preview(SOURCE_EXTRA, kind, jpeg, false, size[0], size[1]);
    }

    /** The pictures in a whole extended XMP packet's {@code GImage:Data}, decoded from base64. */
    @NonNull
    static List<Preview> fromXmp(@NonNull String xmp) {
        List<Preview> out = new ArrayList<>();
        for (Pattern pattern : new Pattern[] {GIMAGE_ATTRIBUTE, GIMAGE_ELEMENT}) {
            Matcher m = pattern.matcher(xmp);
            while (m.find()) {
                byte[] bytes;
                try {
                    bytes = Base64.decode(m.group(1).replaceAll("\\s", ""), Base64.DEFAULT);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                    continue;
                }
                int[] size = declaredSize(bytes);
                out.add(new Preview(SOURCE_XMP, Kind.ORIGINAL_BEFORE_EDIT, bytes, false, size[0], size[1]));
            }
        }
        return out;
    }

    // ---- decoding -----------------------------------------------------------------------------

    /**
     * {@code preview} as a bitmap no larger than {@code maxSide} on its longer side, or null when
     * it can't be shown: damaged, too large or in a format Android can't decode.
     */
    @Nullable
    public static Bitmap decode(@NonNull Preview preview, int maxSide) {
        try {
            if (preview.rgb) {
                int w = preview.width;
                int h = preview.height;
                if (w <= 0 || h <= 0 || preview.data.length < w * h * 3) {
                    return null;
                }
                int[] pixels = new int[w * h];
                for (int i = 0; i < pixels.length; i++) {
                    pixels[i] = 0xFF000000 | (preview.data[i * 3] & 0xFF) << 16
                            | (preview.data[i * 3 + 1] & 0xFF) << 8 | (preview.data[i * 3 + 2] & 0xFF);
                }
                return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
            }
            return decodeBytes(preview.data, maxSide);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** Encoded picture bytes as a bitmap no larger than {@code maxSide}, or null. */
    @Nullable
    static Bitmap decodeBytes(@NonNull byte[] bytes, int maxSide) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                || bounds.outWidth > MAX_SIDE * 4 || bounds.outHeight > MAX_SIDE * 4) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide);
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    /** The main picture of {@code uri}, small, for the comparison; null when it can't be read. */
    @Nullable
    public static Bitmap decodeMain(@NonNull Context context, @NonNull Uri uri, int maxSide) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    return null;
                }
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide);
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                return in == null ? null : BitmapFactory.decodeStream(in, null, options);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    static int sampleSize(int width, int height, int maxSide) {
        int sample = 1;
        while (Math.max(width, height) / (sample * 2) >= maxSide) {
            sample *= 2;
        }
        return sample;
    }

    /** A JPEG's or PNG's declared width and height; zeros when it declares none. */
    @NonNull
    static int[] declaredSize(@NonNull byte[] d) {
        String text = EmbeddedData.describe(d)[1];
        int x = text.indexOf('×');
        if (x > 0) {
            try {
                return new int[] {Integer.parseInt(text.substring(0, x).trim()),
                        Integer.parseInt(text.substring(x + 1).trim())};
            } catch (NumberFormatException ignored) {
                // falls through
            }
        }
        return new int[] {0, 0};
    }

    @NonNull
    private static byte[] slice(@NonNull byte[] data, int from, int to) {
        byte[] out = new byte[Math.max(0, to - from)];
        System.arraycopy(data, from, out, 0, out.length);
        return out;
    }

    private static long u32(byte[] d, int at) {
        if (at + 4 > d.length) {
            return -1;
        }
        return (d[at] & 0xFFL) << 24 | (d[at + 1] & 0xFFL) << 16 | (d[at + 2] & 0xFFL) << 8 | (d[at + 3] & 0xFFL);
    }

    @NonNull
    static String describe(@NonNull List<Preview> previews) {
        StringBuilder b = new StringBuilder();
        for (Preview p : previews) {
            b.append(String.format(Locale.ROOT, "%s;", p));
        }
        return b.toString();
    }
}
