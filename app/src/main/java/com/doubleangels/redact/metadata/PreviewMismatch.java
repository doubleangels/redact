package com.doubleangels.redact.metadata;

import android.graphics.Bitmap;
import android.graphics.Matrix;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * Whether a hidden preview shows more than the photo it sits in: the case where an editor cropped,
 * blurred or covered the photo and left its old thumbnail alone.
 *
 * <p>Three checks, any of which flags it:
 * <ul>
 *   <li><b>Shape.</b> The aspect ratios differ by more than {@link #SHAPE_TOLERANCE}, either way
 *       round, since a thumbnail may be stored unrotated. This is a crop.</li>
 *   <li><b>Picture.</b> On 16 by 16 greyscale copies, the mean difference is above
 *       {@link #MEAN_LIMIT}, or at least {@link #CELLS_NEEDED} cells differ by more than
 *       {@link #CELL_LIMIT}. This is an area covered or filled.</li>
 *   <li><b>Detail.</b> On copies at the preview's size, a block of an 8 by 8 grid has much more
 *       edge detail in the preview than in the photo. This is an area blurred or pixelated, which
 *       a 16 by 16 copy can't see, since shrinking a picture blurs it too.</li>
 * </ul>
 * The picture checks try the preview in each of the four turns and keep the closest. A preview
 * that is only a lower-quality copy of the photo passes all three: compression loses detail
 * rather than adding it.
 */
public final class PreviewMismatch {

    static final double SHAPE_TOLERANCE = 0.03;
    static final double MEAN_LIMIT = 0.10;
    static final double CELL_LIMIT = 0.30;
    static final int CELLS_NEEDED = 2;
    /** A preview block counts as detailed above this mean edge strength (0 to 1). */
    static final double DETAIL_FLOOR = 0.035;
    /** And as hiding detail the photo lost when it has this many times the photo's. */
    static final double DETAIL_RATIO = 2.5;
    private static final int GRID = 16;
    private static final int DETAIL_GRID = 8;
    private static final int DETAIL_SIDE = 128;

    private PreviewMismatch() {
    }

    /** True when {@code preview} differs from {@code main} in shape or in picture. */
    public static boolean differs(@NonNull Bitmap main, @NonNull Bitmap preview) {
        if (shapeDiffers(main.getWidth(), main.getHeight(), preview.getWidth(), preview.getHeight())) {
            return true;
        }
        boolean differs = true;
        for (int turn = 0; turn < 4 && differs; turn++) {
            Bitmap turned = turn == 0 ? preview : rotate(preview, turn * 90);
            try {
                if (!shapeDiffers(main.getWidth(), main.getHeight(), turned.getWidth(), turned.getHeight())
                        && main.getWidth() >= main.getHeight() == turned.getWidth() >= turned.getHeight()
                        && !pictureDiffers(main, turned) && !detailDiffers(main, turned)) {
                    differs = false;
                }
            } finally {
                if (turned != preview) {
                    turned.recycle();
                }
            }
        }
        return differs;
    }

    @VisibleForTesting
    static boolean shapeDiffers(int mainW, int mainH, int previewW, int previewH) {
        if (mainW <= 0 || mainH <= 0 || previewW <= 0 || previewH <= 0) {
            return false;
        }
        double main = (double) mainW / mainH;
        double same = (double) previewW / previewH;
        double turned = (double) previewH / previewW;
        return Math.abs(same / main - 1) > SHAPE_TOLERANCE && Math.abs(turned / main - 1) > SHAPE_TOLERANCE;
    }

    @VisibleForTesting
    static boolean pictureDiffers(@NonNull Bitmap main, @NonNull Bitmap preview) {
        double[] a = grey(main, GRID, GRID);
        double[] b = grey(preview, GRID, GRID);
        double sum = 0;
        int cells = 0;
        for (int i = 0; i < a.length; i++) {
            double d = Math.abs(a[i] - b[i]);
            sum += d;
            if (d > CELL_LIMIT) {
                cells++;
            }
        }
        return sum / a.length > MEAN_LIMIT || cells >= CELLS_NEEDED;
    }

    @VisibleForTesting
    static boolean detailDiffers(@NonNull Bitmap main, @NonNull Bitmap preview) {
        int longSide = Math.min(DETAIL_SIDE, Math.max(preview.getWidth(), preview.getHeight()));
        double scale = (double) longSide / Math.max(preview.getWidth(), preview.getHeight());
        int w = Math.max(DETAIL_GRID * 2, (int) Math.round(preview.getWidth() * scale));
        int h = Math.max(DETAIL_GRID * 2, (int) Math.round(preview.getHeight() * scale));
        double[] mainEdges = edges(grey(main, w, h), w, h);
        double[] previewEdges = edges(grey(preview, w, h), w, h);
        for (int i = 0; i < mainEdges.length; i++) {
            if (previewEdges[i] > DETAIL_FLOOR && previewEdges[i] > DETAIL_RATIO * mainEdges[i] + 0.005) {
                return true;
            }
        }
        return false;
    }

    /** The mean edge strength in each block of a {@link #DETAIL_GRID} square grid. */
    private static double[] edges(double[] g, int w, int h) {
        double[] sum = new double[DETAIL_GRID * DETAIL_GRID];
        int[] count = new int[sum.length];
        for (int y = 0; y < h - 1; y++) {
            for (int x = 0; x < w - 1; x++) {
                double e = Math.abs(g[y * w + x + 1] - g[y * w + x]) + Math.abs(g[(y + 1) * w + x] - g[y * w + x]);
                int cell = (y * DETAIL_GRID / h) * DETAIL_GRID + x * DETAIL_GRID / w;
                sum[cell] += e;
                count[cell]++;
            }
        }
        for (int i = 0; i < sum.length; i++) {
            sum[i] = count[i] == 0 ? 0 : sum[i] / count[i];
        }
        return sum;
    }

    /** {@code bitmap} scaled to {@code w} by {@code h}, as greyscale from 0 to 1. */
    private static double[] grey(@NonNull Bitmap bitmap, int w, int h) {
        Bitmap small = Bitmap.createScaledBitmap(bitmap, w, h, true);
        int[] pixels = new int[w * h];
        small.getPixels(pixels, 0, w, 0, 0, w, h);
        if (small != bitmap) {
            small.recycle();
        }
        double[] out = new double[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            out[i] = (0.299 * (p >> 16 & 0xFF) + 0.587 * (p >> 8 & 0xFF) + 0.114 * (p & 0xFF)) / 255.0;
        }
        return out;
    }

    private static Bitmap rotate(@NonNull Bitmap bitmap, int degrees) {
        Matrix m = new Matrix();
        m.postRotate(degrees);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), m, true);
    }
}
