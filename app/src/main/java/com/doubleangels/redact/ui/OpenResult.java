package com.doubleangels.redact.ui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.ImageButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.doubleangels.redact.R;
import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.media.OutputDestination;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Opens a file Redact just saved in the app the user views photos and videos with, so they can
 * look at the result without leaving to find it in the gallery.
 *
 * <p>Redact itself takes photos and videos opened from other apps (into Scan), so it is one of the
 * viewers Android offers. With a default viewer set, the file goes straight to it. Otherwise, or if
 * Redact was made the default, the user picks from a list that leaves Redact out: opening a result
 * back in Redact would only land in Scan, and choosing Always there would make every Open do so.
 * Seeing the other viewers needs the {@code <queries>} entry in the manifest.
 */
public final class OpenResult {

    private OpenResult() {
    }

    /** Shows the Open button after a job that saved something: the one file, or the folder of several. */
    public static void updateButton(@NonNull ImageButton button, boolean completed, @NonNull List<Uri> outputs) {
        boolean several = outputs.size() > 1;
        CharSequence label = button.getContext().getString(
                several ? R.string.button_open_folder : R.string.button_open_result);
        button.setImageResource(several ? R.drawable.ic_folder_open : R.drawable.ic_open_in_new);
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setVisibility(completed && !outputs.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /**
     * Opens what a job saved: the file itself, or for several the folder they went to. Photos and
     * videos have a folder each, so a {@code batch} of both asks which.
     */
    public static void openAll(@NonNull Activity activity, @NonNull List<Uri> outputs,
                               @Nullable List<MediaItem> batch) {
        if (outputs.size() == 1) {
            open(activity, outputs.get(0));
        }
        if (outputs.size() <= 1) {
            return;
        }
        boolean photos = false;
        boolean videos = false;
        for (MediaItem item : batch != null ? batch : List.<MediaItem>of()) {
            photos |= !item.isVideo();
            videos |= item.isVideo();
        }
        if (photos && videos) {
            CharSequence[] folders = {activity.getString(R.string.settings_output_open_images),
                    activity.getString(R.string.settings_output_open_videos)};
            FoldDialogs.place(new MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.button_open_folder)
                    .setItems(folders, (dialog, which) -> openFolder(activity, which == 1))
                    .setNegativeButton(R.string.button_cancel, null)
                    .show());
        } else {
            openFolder(activity, videos);
        }
    }

    /** Finds the folder off the main thread, as asking a chosen one's storage can be slow. */
    private static void openFolder(@NonNull Activity activity, boolean video) {
        Context app = activity.getApplicationContext();
        WeakReference<Activity> screen = new WeakReference<>(activity);
        AppProcessingScope.get(app).ioExecutor().execute(() -> {
            Uri folder = OutputDestination.currentFolderDocument(app, video);
            new Handler(Looper.getMainLooper()).post(() -> {
                Activity showing = screen.get();
                if (showing != null && !showing.isFinishing() && !showing.isDestroyed()) {
                    viewFolder(showing, folder);
                }
            });
        });
    }

    /** Shows {@code folder} in the system file manager, or says that no app can. */
    public static void viewFolder(@NonNull Context context, @NonNull Uri folder) {
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR);
        // Only a chosen folder is under a grant Redact can pass on; asking to grant the default
        // folder, which Redact holds no grant for, makes startActivity throw.
        if (DocumentsContract.isTreeUri(folder)) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            AppMetrics.externalAppMissing(AppMetrics.EXTERNAL_FILE_MANAGER);
            Notice.show(context, R.string.settings_output_open_unavailable, false);
        }
    }

    /** Opens {@code uri} for viewing, or says no app can when none is installed. */
    public static void open(@NonNull Context context, @Nullable Uri uri) {
        if (uri == null) {
            return;
        }
        String type;
        try {
            type = context.getContentResolver().getType(uri);
        } catch (RuntimeException e) {
            // The viewer is asked to work out the type itself.
            SentryManager.logEvent("ui", "A saved result's type could not be read: "
                    + e.getClass().getSimpleName() + ".");
            type = null;
        }
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, type != null ? type : "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        view.setClipData(ClipData.newRawUri(null, uri));

        Intent launch = view;
        if (!hasOtherDefaultViewer(context, view)) {
            launch = Intent.createChooser(view, context.getString(R.string.open_result_chooser_title))
                    .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{
                            new ComponentName(context.getPackageName(),
                                    "com.doubleangels.redact.MainActivity")})
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (!(context instanceof Activity)) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        SentryManager.logEvent("ui", "A saved result is being opened in another app.");
        try {
            context.startActivity(launch);
        } catch (ActivityNotFoundException | SecurityException e) {
            SentryManager.logEvent("ui", "No app could open a saved result.");
            Notice.show(context, R.string.open_result_no_app, false);
        }
    }

    /** Whether a viewer other than Redact is set to open {@code view} without asking. */
    private static boolean hasOtherDefaultViewer(@NonNull Context context, @NonNull Intent view) {
        try {
            PackageManager pm = context.getPackageManager();
            return isOtherDefaultViewer(
                    pm.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY),
                    pm.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY),
                    context.getPackageName());
        } catch (RuntimeException e) {
            // Unsure: the list is always safe, only one tap longer.
            return false;
        }
    }

    /**
     * Whether {@code chosen}, what Android would open without asking, is a default viewer that is
     * not Redact. With no default, Android names its own picker instead, which is not one of the
     * {@code candidates}; that is how a real default is told apart from the picker.
     */
    @VisibleForTesting
    static boolean isOtherDefaultViewer(@Nullable ResolveInfo chosen,
                                        @Nullable List<ResolveInfo> candidates,
                                        @NonNull String ownPackage) {
        if (chosen == null || chosen.activityInfo == null || candidates == null) {
            return false;
        }
        ActivityInfo target = chosen.activityInfo;
        if (ownPackage.equals(target.packageName)) {
            return false;
        }
        for (ResolveInfo candidate : candidates) {
            ActivityInfo info = candidate.activityInfo;
            if (info != null && target.packageName.equals(info.packageName)
                    && target.name.equals(info.name)) {
                return true;
            }
        }
        return false;
    }
}
