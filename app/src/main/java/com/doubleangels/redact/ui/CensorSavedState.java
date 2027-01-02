package com.doubleangels.redact.ui;

import android.net.Uri;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.os.BundleCompat;

import com.doubleangels.redact.media.CensorEffects;
import com.doubleangels.redact.media.CensorRegion;
import com.doubleangels.redact.media.VideoCensorRegion;

import java.util.ArrayList;
import java.util.List;

/**
 * Censor's open file and its edits as the {@link Bundle} Android keeps for the screen when it ends
 * the app to free memory, and drops when the screen is closed. Nothing is written to storage.
 *
 * <p>The edits are kept whole or not at all: a photo that came back with some of its areas missing
 * could be saved with something left uncovered.
 */
final class CensorSavedState {

    /** Android limits what a screen can keep; this many numbers stay well under it. */
    private static final int MAX_NUMBERS = 10_000;

    private static final String FILES = "files";
    private static final String INDEX = "index";
    private static final String REGIONS = "regions";
    private static final String CROP = "crop";
    private static final String SAVED = "saved";
    private static final String SHAPE = "shape";
    private static final String POINTS = "points";
    private static final String WIDTH = "width";
    private static final String EFFECT = "effect";
    private static final String START = "start";
    private static final String END = "end";
    private static final String KEYFRAME_TIMES = "keyframeTimes";
    private static final String KEYFRAME_POINTS = "keyframePoints";

    private CensorSavedState() {
    }

    /** What came back. {@code edit} is null when there were no edits, or they could not be kept. */
    record Restored(@NonNull List<Uri> files, int index, @Nullable CensorViewModel.Edit edit, boolean saved) {
    }

    /** {@code saved} says whether a copy with exactly these edits has been saved. */
    @NonNull
    static Bundle toBundle(@NonNull List<Uri> files, int index, @NonNull CensorViewModel.Edit edit, boolean saved) {
        Bundle out = new Bundle();
        out.putParcelableArrayList(FILES, new ArrayList<>(files));
        out.putInt(INDEX, index);
        int numbers = 0;
        ArrayList<Bundle> regions = new ArrayList<>();
        for (int i = 0; i < edit.regions().size(); i++) {
            Bundle region = region(edit.regions().get(i), edit.times().get(i), edit.motions().get(i));
            numbers += region.getFloatArray(POINTS).length + region.getFloatArray(KEYFRAME_POINTS).length + 20;
            if (numbers > MAX_NUMBERS) {
                return out;
            }
            regions.add(region);
        }
        out.putParcelableArrayList(REGIONS, regions);
        if (edit.crop() != null) {
            out.putFloatArray(CROP, edit.crop().points());
        }
        out.putBoolean(SAVED, saved);
        return out;
    }

    @NonNull
    private static Bundle region(@NonNull CensorRegion region, @NonNull CensorViewModel.Span span,
                                 @NonNull List<VideoCensorRegion.Keyframe> motion) {
        Bundle out = new Bundle();
        out.putString(SHAPE, region.shape().name());
        out.putFloatArray(POINTS, region.points());
        out.putFloat(WIDTH, region.strokeWidth());
        out.putString(EFFECT, region.effect() != null ? region.effect().name() : null);
        out.putLong(START, span.startUs());
        out.putLong(END, span.endUs());
        long[] times = new long[motion.size()];
        float[] points = new float[motion.size() * 4];
        for (int i = 0; i < times.length; i++) {
            times[i] = motion.get(i).timeUs();
            System.arraycopy(motion.get(i).area().points(), 0, points, i * 4, 4);
        }
        out.putLongArray(KEYFRAME_TIMES, times);
        out.putFloatArray(KEYFRAME_POINTS, points);
        return out;
    }

    /** What {@link #toBundle} kept, or null when no file was open. */
    @Nullable
    static Restored fromBundle(@Nullable Bundle state) {
        List<Uri> files = state != null ? BundleCompat.getParcelableArrayList(state, FILES, Uri.class) : null;
        int index = state != null ? state.getInt(INDEX) : 0;
        if (files == null || index < 0 || index >= files.size()) {
            return null;
        }
        CensorViewModel.Edit edit = null;
        try {
            edit = edit(state);
        } catch (RuntimeException e) {
            // Kept by another version of the app: the file opens without its edits.
        }
        return new Restored(files, index, edit, state.getBoolean(SAVED));
    }

    @Nullable
    private static CensorViewModel.Edit edit(@NonNull Bundle state) {
        List<Bundle> kept = BundleCompat.getParcelableArrayList(state, REGIONS, Bundle.class);
        if (kept == null) {
            return null;
        }
        List<CensorRegion> regions = new ArrayList<>();
        List<CensorViewModel.Span> times = new ArrayList<>();
        List<List<VideoCensorRegion.Keyframe>> motions = new ArrayList<>();
        for (Bundle region : kept) {
            float[] points = region.getFloatArray(POINTS);
            String effectName = region.getString(EFFECT);
            CensorEffects.Effect effect = effectName != null ? CensorEffects.Effect.valueOf(effectName) : null;
            regions.add((CensorRegion.Shape.valueOf(region.getString(SHAPE)) == CensorRegion.Shape.RECT
                    ? rect(points, 0) : CensorRegion.stroke(points, region.getFloat(WIDTH))).withEffect(effect));
            times.add(new CensorViewModel.Span(region.getLong(START), region.getLong(END)));
            long[] keyframes = region.getLongArray(KEYFRAME_TIMES);
            float[] places = region.getFloatArray(KEYFRAME_POINTS);
            List<VideoCensorRegion.Keyframe> motion = new ArrayList<>();
            for (int i = 0; i < keyframes.length; i++) {
                motion.add(new VideoCensorRegion.Keyframe(keyframes[i], rect(places, i * 4).withEffect(effect)));
            }
            motions.add(List.copyOf(motion));
        }
        float[] crop = state.getFloatArray(CROP);
        return new CensorViewModel.Edit(regions, times, motions, crop != null ? rect(crop, 0) : null);
    }

    @NonNull
    private static CensorRegion rect(@NonNull float[] p, int from) {
        return CensorRegion.rect(p[from], p[from + 1], p[from + 2], p[from + 3]);
    }
}
