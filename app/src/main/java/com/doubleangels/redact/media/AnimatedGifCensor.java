package com.doubleangels.redact.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.bumptech.glide.gifdecoder.GifDecoder;
import com.bumptech.glide.gifdecoder.StandardGifDecoder;
import com.doubleangels.redact.R;
import com.doubleangels.redact.metadata.CleanResult;
import com.doubleangels.redact.metadata.MetadataStripper;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Censors every frame of an animated GIF and saves it still animated, instead of only its first
 * frame. Each frame is composited onto the whole canvas ({@link GifCodec.Reader}) and covered with
 * {@link CensorEffects} as a photo is, with fresh noise each time; then the crop is applied and
 * the frame written whole ({@link GifCodec.Writer}).
 *
 * <p>Before anything reaches the gallery, {@link #requireCovered} decodes the saved file with
 * Glide's own GIF decoder, which shares no code with the reader, and checks that it has as many
 * frames as the source and that every area is covered in every one of them. The file then goes
 * through the same save as every Censor result, metadata check included. Any failure saves
 * nothing.
 */
public final class AnimatedGifCensor {

    /** Largest saved GIF the check reads into memory. */
    private static final long MAX_CHECK_BYTES = 256L * 1024 * 1024;
    /** How far inside an area's shape its pixels are checked, past its anti-aliased edge. */
    private static final int SHAPE_INSET = 2;

    private AnimatedGifCensor() {
    }

    /** Whether {@code source} is a GIF with more than one frame. */
    public static boolean isAnimatedGif(@NonNull Context context, @NonNull Uri source, @Nullable String mimeType) {
        if (mimeType != null && !"image/gif".equalsIgnoreCase(mimeType)) {
            return false;
        }
        try (InputStream in = context.getContentResolver().openInputStream(source)) {
            return in != null && GifCodec.isAnimated(new BufferedInputStream(in, 64 * 1024));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Covers every frame of {@code source} and saves it as an animated GIF. */
    @NonNull
    public static CensorExporter.Result export(
            @NonNull Context context, @NonNull Uri source, @Nullable String fileName,
            @NonNull List<CensorRegion> regions, @Nullable CensorRegion crop,
            @NonNull CensorEffects.Effect effect) throws IOException {
        File censored = File.createTempFile("censored_", ".gif", context.getCacheDir());
        try {
            int[] written = write(context, source, regions, crop, effect, censored);
            int canvasWidth = written[0];
            int canvasHeight = written[1];
            int frames = written[2];
            SentryManager.runInSpan("verify.censor_animation", () ->
                    requireCovered(censored, canvasWidth, canvasHeight, regions, crop, effect, frames));
            AppMetrics.censorAnimationFrames(frames);
            String name = MediaFileNames.outputBaseName(context, fileName, R.string.censor_file_name) + ".gif";
            CleanResult saved = new MetadataStripper(context).saveCensored(source, censored, name,
                    FormatConverter.resolveCleanFormat(".gif", "image/gif"));
            return new CensorExporter.Result(saved.uri(), false, saved.stats());
        } finally {
            if (!SecureDelete.secureDelete(censored)) {
                censored.deleteOnExit();
            }
        }
    }

    /** Writes the covered frames to {@code target}; returns the canvas width, height and frame count. */
    @VisibleForTesting
    static int[] write(@NonNull Context context, @NonNull Uri source, @NonNull List<CensorRegion> regions,
                       @Nullable CensorRegion crop, @NonNull CensorEffects.Effect effect,
                       @NonNull File target) throws IOException {
        try (InputStream raw = context.getContentResolver().openInputStream(source)) {
            if (raw == null) {
                throw new IOException("Cannot open the GIF");
            }
            GifCodec.Reader reader = new GifCodec.Reader(new BufferedInputStream(raw, 64 * 1024));
            GifCodec.Writer writer = null;
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024)) {
                GifCodec.Frame frame;
                while ((frame = reader.next()) != null) {
                    int[] covered = cover(frame.argb(), reader.width, reader.height, regions, crop, effect);
                    int outWidth = covered[covered.length - 2];
                    int outHeight = covered[covered.length - 1];
                    if (writer == null) {
                        writer = new GifCodec.Writer(out, outWidth, outHeight, reader.loopCount());
                    }
                    int[] pixels = new int[outWidth * outHeight];
                    System.arraycopy(covered, 0, pixels, 0, pixels.length);
                    writer.add(pixels, frame.delayCs());
                }
                if (writer == null) {
                    throw new IOException("The GIF has no frames");
                }
                writer.finish();
            }
            return new int[] {reader.width, reader.height, writer.frameCount()};
        }
    }

    /** One frame covered and cropped, its pixels followed by its width and height. */
    private static int[] cover(@NonNull int[] argb, int width, int height, @NonNull List<CensorRegion> regions,
                               @Nullable CensorRegion crop, @NonNull CensorEffects.Effect effect) throws IOException {
        Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        frame.setPixels(argb, 0, width, 0, 0, width, height);
        try {
            CensorEffects.apply(frame, regions, effect);
            Bitmap cropped = crop != null ? CensorExporter.cropTo(frame, crop) : frame;
            try {
                int w = cropped.getWidth();
                int h = cropped.getHeight();
                int[] out = new int[w * h + 2];
                cropped.getPixels(out, 0, w, 0, 0, w, h);
                out[w * h] = w;
                out[w * h + 1] = h;
                return out;
            } finally {
                if (cropped != frame) {
                    cropped.recycle();
                }
            }
        } finally {
            frame.recycle();
        }
    }

    /**
     * Fails unless {@code gif}, decoded by Glide's decoder, has {@code expectedFrames} frames and
     * every area of {@code regions} is covered in each of them.
     *
     * @param sourceWidth  the source canvas width the regions were drawn on
     * @param sourceHeight the source canvas height
     */
    @VisibleForTesting
    static void requireCovered(@NonNull File gif, int sourceWidth, int sourceHeight,
                               @NonNull List<CensorRegion> regions, @Nullable CensorRegion crop,
                               @NonNull CensorEffects.Effect effect, int expectedFrames) throws IOException {
        if (gif.length() > MAX_CHECK_BYTES) {
            throw fail("the saved animation is too large to check");
        }
        StandardGifDecoder decoder = new StandardGifDecoder(new PlainBitmaps());
        decoder.setDefaultBitmapConfig(Bitmap.Config.ARGB_8888);
        if (decoder.read(Files.readAllBytes(gif.toPath())) != GifDecoder.STATUS_OK) {
            throw fail("the saved animation can't be decoded");
        }
        if (decoder.getFrameCount() != expectedFrames) {
            throw fail("the saved animation has a different number of frames");
        }
        List<VideoCensorLayout.Area> areas = areas(regions, effect, sourceWidth, sourceHeight);
        boolean[][] masks = null;
        for (int f = 0; f < expectedFrames; f++) {
            decoder.advance();
            Bitmap frame = decoder.getNextFrame();
            if (frame == null) {
                throw fail("a frame of the saved animation can't be decoded");
            }
            try {
                int width = frame.getWidth();
                int height = frame.getHeight();
                int[] pixels = new int[width * height];
                frame.getPixels(pixels, 0, width, 0, 0, width, height);
                CensorVerifier.Mapping mapping =
                        CensorVerifier.Mapping.of(sourceWidth, sourceHeight, crop, width, height);
                if (masks == null) {
                    masks = shapes(regions, areas, sourceWidth, sourceHeight, mapping, width, height);
                }
                int[] luma = CensorVerifier.luma(pixels);
                for (int t = 0; t < areas.size(); t++) {
                    boolean[] inside = masks[t * 2];
                    boolean[] later = masks[t * 2 + 1];
                    if (count(inside) < 4) {
                        continue;  // cropped away, or too thin to hold anything readable
                    }
                    VideoCensorLayout.Area area = areas.get(t);
                    if (!CensorVerifier.isCovered(luma, width, height, mapping, area,
                            (x, y) -> !inside[y * width + x] || later[y * width + x])) {
                        throw fail("an area is not covered in a frame of the saved animation");
                    }
                }
            } finally {
                frame.recycle();
            }
        }
    }

    /**
     * Where {@link CensorEffects#apply} draws each non-empty region on a {@code width} by
     * {@code height} frame: the bounds of its shape, a brush stroke's included, and the block grid
     * on the image's own grid, the same way it lays them out.
     */
    @VisibleForTesting
    static List<VideoCensorLayout.Area> areas(@NonNull List<CensorRegion> regions,
                                              @NonNull CensorEffects.Effect defaultEffect, int width, int height) {
        int imageBlock = CensorBlocks.imageBlock(width, height);
        List<VideoCensorLayout.Area> out = new ArrayList<>();
        for (int i = 0; i < regions.size(); i++) {
            CensorRegion region = regions.get(i);
            if (region.isEmpty()) {
                continue;
            }
            CensorEffects.Effect effect = region.effect() != null ? region.effect() : defaultEffect;
            RectF b = new RectF();
            region.toPath(width, height).computeBounds(b, true);
            if (effect == CensorEffects.Effect.BLACK) {
                out.add(new VideoCensorLayout.Area(i, effect, 0, (int) Math.floor(b.left), (int) Math.floor(b.top),
                        (int) Math.ceil(b.right), (int) Math.ceil(b.bottom), b.left, b.top, b.right, b.bottom, null));
                continue;
            }
            int block = CensorBlocks.areaBlock(imageBlock, b.width(), b.height());
            int gridLeft = Math.max(0, Math.floorDiv((int) Math.floor(b.left), block) * block);
            int gridTop = Math.max(0, Math.floorDiv((int) Math.floor(b.top), block) * block);
            int gridRight = Math.min(width, ceilTo((int) Math.ceil(b.right), block));
            int gridBottom = Math.min(height, ceilTo((int) Math.ceil(b.bottom), block));
            if (gridRight <= gridLeft || gridBottom <= gridTop) {
                continue;
            }
            out.add(new VideoCensorLayout.Area(i, effect, block, gridLeft, gridTop, gridRight, gridBottom,
                    b.left, b.top, b.right, b.bottom, null));
        }
        return out;
    }

    private static int ceilTo(int value, int step) {
        return Math.floorDiv(value + step - 1, step) * step;
    }

    /**
     * For each area, the frame pixels well inside its region's shape, and the pixels any later
     * region may have drawn over, which its check leaves out.
     */
    private static boolean[][] shapes(@NonNull List<CensorRegion> regions, @NonNull List<VideoCensorLayout.Area> tracks,
                                      int sourceWidth, int sourceHeight, @NonNull CensorVerifier.Mapping mapping,
                                      int width, int height) {
        boolean[][] out = new boolean[tracks.size() * 2][];
        for (int t = 0; t < tracks.size(); t++) {
            int index = tracks.get(t).regionIndex;
            out[t * 2] = erode(raster(regions.get(index), sourceWidth, sourceHeight, mapping, width, height),
                    width, height, SHAPE_INSET);
            boolean[] later = new boolean[width * height];
            for (int u = t + 1; u < tracks.size(); u++) {
                boolean[] other = dilate(raster(regions.get(tracks.get(u).regionIndex), sourceWidth, sourceHeight,
                        mapping, width, height), width, height, SHAPE_INSET + 1);
                for (int i = 0; i < later.length; i++) {
                    later[i] |= other[i];
                }
            }
            out[t * 2 + 1] = later;
        }
        return out;
    }

    /** Which frame pixels {@code region}'s shape touches at all. */
    private static boolean[] raster(@NonNull CensorRegion region, int sourceWidth, int sourceHeight,
                                    @NonNull CensorVerifier.Mapping mapping, int width, int height) {
        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(mask);
            Matrix matrix = new Matrix();
            // Source pixels to frame pixels, as Mapping does: (x - offset) * scale.
            matrix.setScale(mapping.scaleX, mapping.scaleY);
            matrix.postTranslate(mapping.x(0f), mapping.y(0f));
            Path path = region.toPath(sourceWidth, sourceHeight);
            path.transform(matrix);
            Paint paint = new Paint();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            canvas.drawPath(path, paint);
            int[] px = new int[width * height];
            mask.getPixels(px, 0, width, 0, 0, width, height);
            boolean[] out = new boolean[px.length];
            for (int i = 0; i < px.length; i++) {
                out[i] = (px[i] >>> 24) > 0;
            }
            return out;
        } finally {
            mask.recycle();
        }
    }

    /** Pixels whose whole square of radius {@code r} is inside. */
    private static boolean[] erode(@NonNull boolean[] in, int width, int height, int r) {
        boolean[] out = new boolean[in.length];
        for (int y = r; y < height - r; y++) {
            for (int x = r; x < width - r; x++) {
                boolean all = true;
                for (int dy = -r; dy <= r && all; dy++) {
                    for (int dx = -r; dx <= r; dx++) {
                        if (!in[(y + dy) * width + x + dx]) {
                            all = false;
                            break;
                        }
                    }
                }
                out[y * width + x] = all;
            }
        }
        return out;
    }

    /** Pixels with any inside pixel within radius {@code r}. */
    private static boolean[] dilate(@NonNull boolean[] in, int width, int height, int r) {
        boolean[] out = new boolean[in.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (!in[y * width + x]) {
                    continue;
                }
                for (int dy = Math.max(0, y - r); dy <= Math.min(height - 1, y + r); dy++) {
                    for (int dx = Math.max(0, x - r); dx <= Math.min(width - 1, x + r); dx++) {
                        out[dy * width + dx] = true;
                    }
                }
            }
        }
        return out;
    }

    private static int count(@NonNull boolean[] mask) {
        int n = 0;
        for (boolean b : mask) {
            if (b) {
                n++;
            }
        }
        return n;
    }

    private static IOException fail(@NonNull String why) {
        SentryManager.logEvent("verify", "The censored animation failed its check: " + why + ".");
        return new IOException("Censored animation check failed");
    }

    /** Glide's decoder asks for bitmaps and arrays; plain new ones, nothing pooled or kept. */
    private static final class PlainBitmaps implements GifDecoder.BitmapProvider {
        @NonNull
        @Override
        public Bitmap obtain(int width, int height, @NonNull Bitmap.Config config) {
            return Bitmap.createBitmap(width, height, config);
        }

        @Override
        public void release(@NonNull Bitmap bitmap) {
            bitmap.recycle();
        }

        @NonNull
        @Override
        public byte[] obtainByteArray(int size) {
            return new byte[size];
        }

        @Override
        public void release(@NonNull byte[] bytes) {
            // Left to the garbage collector.
        }

        @NonNull
        @Override
        public int[] obtainIntArray(int size) {
            return new int[size];
        }

        @Override
        public void release(@NonNull int[] array) {
            // Left to the garbage collector.
        }
    }
}
