package com.doubleangels.redact.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.R;
import com.doubleangels.redact.metadata.HiddenPreviews;
import com.doubleangels.redact.sentry.SentryManager;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.ArrayList;
import java.util.List;

/**
 * Shows the hidden previews listed under one Scan row at their own size, with what each is, its
 * size and where it was found. The pictures are decoded from the bytes Scan already holds, off the
 * main thread, and freed when the sheet closes: nothing goes to a file or an image cache. The sheet
 * keeps screenshots out like the rest of Scan when Hide Content in Screenshots and Recents is on.
 */
public final class HiddenPreviewSheet {

    /** Longest side a preview is shown at; larger ones are scaled down. */
    static final int SHOWN_SIDE = 1600;

    private HiddenPreviewSheet() {
    }

    /** Opens the sheet for the previews of {@code analysis} listed under row {@code source}. */
    @NonNull
    public static BottomSheetDialog show(@NonNull Context context, @NonNull HiddenPreviews.Analysis analysis,
                                         @NonNull String source) {
        BottomSheetDialog dialog = new BottomSheetDialog(context);
        View content = LayoutInflater.from(context).inflate(R.layout.sheet_hidden_previews, null, false);
        LinearLayout list = content.findViewById(R.id.hiddenPreviewList);
        List<Bitmap> shown = new ArrayList<>();
        Handler main = new Handler(Looper.getMainLooper());
        for (int i = 0; i < analysis.previews.size(); i++) {
            HiddenPreviews.Preview preview = analysis.previews.get(i);
            if (!preview.source.equals(source)) {
                continue;
            }
            View item = LayoutInflater.from(context).inflate(R.layout.item_hidden_preview, list, false);
            bind(context, item, preview, analysis.mismatched(i));
            list.addView(item);
            ImageView image = item.findViewById(R.id.hiddenPreviewImage);
            TextView unavailable = item.findViewById(R.id.hiddenPreviewUnavailable);
            new Thread(() -> {
                Bitmap bitmap = HiddenPreviews.decode(preview, SHOWN_SIDE);
                main.post(() -> {
                    if (!dialog.isShowing()) {
                        if (bitmap != null) {
                            bitmap.recycle();
                        }
                        return;
                    }
                    if (bitmap == null) {
                        image.setVisibility(View.GONE);
                        unavailable.setVisibility(View.VISIBLE);
                        return;
                    }
                    shown.add(bitmap);
                    image.setImageBitmap(bitmap);
                });
            }, "redact-hidden-preview").start();
        }
        dialog.setContentView(content);
        dialog.setOnDismissListener(d -> {
            for (Bitmap bitmap : shown) {
                bitmap.recycle();
            }
            shown.clear();
        });
        Window window = dialog.getWindow();
        if (window != null && AppPreferences.isSecureWindow(context)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        SentryManager.logEvent("scan", "The hidden previews sheet was opened.");
        dialog.show();
        return dialog;
    }

    private static void bind(@NonNull Context context, @NonNull View item,
                             @NonNull HiddenPreviews.Preview preview, boolean mismatched) {
        String kind = context.getString(kindLabel(preview.kind));
        String size = sizeText(context, preview);
        ((TextView) item.findViewById(R.id.hiddenPreviewKind)).setText(kind);
        ((TextView) item.findViewById(R.id.hiddenPreviewDetails)).setText(
                context.getString(R.string.hidden_preview_description, size,
                        context.getString(whereLabel(preview.source))));
        item.findViewById(R.id.hiddenPreviewMismatch).setVisibility(mismatched ? View.VISIBLE : View.GONE);
        item.findViewById(R.id.hiddenPreviewImage).setContentDescription(
                context.getString(R.string.hidden_preview_description, kind, size));
    }

    @NonNull
    @VisibleForTesting
    static String sizeText(@NonNull Context context, @NonNull HiddenPreviews.Preview preview) {
        return preview.width > 0 && preview.height > 0
                ? context.getString(R.string.hidden_preview_size, preview.width, preview.height)
                : context.getString(R.string.hidden_preview_size_unknown);
    }

    @StringRes
    @VisibleForTesting
    static int kindLabel(@NonNull HiddenPreviews.Kind kind) {
        switch (kind) {
            case EXTRA_PICTURE:
                return R.string.hidden_preview_kind_extra;
            case ORIGINAL_BEFORE_EDIT:
                return R.string.hidden_preview_kind_original;
            case HDR_LAYER:
                return R.string.hidden_preview_kind_hdr;
            case THUMBNAIL:
            default:
                return R.string.hidden_preview_kind_thumbnail;
        }
    }

    @StringRes
    @VisibleForTesting
    static int whereLabel(@NonNull String source) {
        switch (source) {
            case HiddenPreviews.SOURCE_JFIF:
                return R.string.hidden_preview_where_jfif;
            case HiddenPreviews.SOURCE_PHOTOSHOP:
                return R.string.hidden_preview_where_photoshop;
            case HiddenPreviews.SOURCE_EXTRA:
                return R.string.hidden_preview_where_extra;
            case HiddenPreviews.SOURCE_XMP:
                return R.string.hidden_preview_where_xmp;
            case HiddenPreviews.SOURCE_EXIF:
            default:
                return R.string.hidden_preview_where_exif;
        }
    }
}
