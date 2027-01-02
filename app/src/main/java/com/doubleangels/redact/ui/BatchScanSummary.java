package com.doubleangels.redact.ui;

import android.content.Context;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

import com.doubleangels.redact.R;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.metadata.CleanStats;
import com.doubleangels.redact.metadata.MetadataSurvey;
import com.doubleangels.redact.sentry.SentryManager;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import io.sentry.SpanStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Scan's summary of several files at once: how many of them carry a location, a date, the
 * phone's or camera's name, or a person's name, with the names of the files that have a
 * location, and a button that sends those with something to remove to Clean. Each file is read on the phone the way
 * Scan reads one; nothing is kept once the dialog closes.
 */
public final class BatchScanSummary {

    /** What the files carried, counted. */
    static final class Tally {
        int files;
        int unreadable;
        int withLocation;
        int withDate;
        int withDevice;
        int withName;
        int clean;

        void add(@Nullable CleanStats stats) {
            files++;
            if (stats == null) {
                unreadable++;
                return;
            }
            withLocation += stats.hadLocation ? 1 : 0;
            withDate += stats.hadDate ? 1 : 0;
            withDevice += stats.hadDevice ? 1 : 0;
            withName += stats.hadName ? 1 : 0;
            clean += stats.removedFields == 0 ? 1 : 0;
        }

        @NonNull
        String describe(@NonNull Resources res) {
            StringBuilder text = new StringBuilder(
                    res.getQuantityString(R.plurals.scan_batch_checked, files, files));
            line(text, res, R.plurals.scan_batch_location, withLocation);
            line(text, res, R.plurals.scan_batch_date, withDate);
            line(text, res, R.plurals.scan_batch_device, withDevice);
            line(text, res, R.plurals.scan_batch_name, withName);
            line(text, res, R.plurals.scan_batch_nothing, clean);
            line(text, res, R.plurals.scan_batch_unreadable, unreadable);
            return text.toString();
        }

        private static void line(@NonNull StringBuilder text, @NonNull Resources res, int plural, int count) {
            if (count > 0) {
                text.append("\n• ").append(res.getQuantityString(plural, count, count));
            }
        }
    }

    private BatchScanSummary() {
    }

    /** What one file carries, for its row: "Location · Camera & Phone". */
    @NonNull
    static String details(@NonNull Resources res, @Nullable CleanStats stats) {
        if (stats == null) {
            return res.getString(R.string.scan_file_unreadable);
        }
        List<String> kinds = new ArrayList<>();
        if (stats.hadLocation) {
            kinds.add(res.getString(R.string.stats_removed_location));
        }
        if (stats.hadDate) {
            kinds.add(res.getString(R.string.stats_removed_dates));
        }
        if (stats.hadDevice) {
            kinds.add(res.getString(R.string.stats_removed_devices));
        }
        if (stats.hadName) {
            kinds.add(res.getString(R.string.stats_removed_names));
        }
        if (kinds.isEmpty()) {
            return res.getString(stats.removedFields == 0 ? R.string.scan_file_nothing : R.string.scan_file_other);
        }
        return TextUtils.join(" · ", kinds);
    }

    /** One file's row: its name over what it carries. */
    private record Row(@NonNull MediaItem item, @NonNull String name, @Nullable CleanStats stats) {
    }

    /** Anything but a file that was read and has nothing to remove; one that can't be read might. */
    static boolean needsCleaning(@Nullable CleanStats stats) {
        return stats == null || stats.removedFields > 0;
    }

    /**
     * Reads {@code items} off the main thread and shows what they carry. {@code onClean} gets
     * those with something to remove when the person chooses to clean them, or all of them when
     * none has. {@code onOpen} gets the file whose row was tapped.
     */
    public static void show(@NonNull Fragment fragment, @NonNull List<MediaItem> items,
                            @NonNull Consumer<List<MediaItem>> onClean,
                            @NonNull Consumer<MediaItem> onOpen) {
        Context context = fragment.requireContext();
        Context app = context.getApplicationContext();
        // Every file, until reading them shows that some have nothing to remove.
        AtomicReference<List<MediaItem>> chosen = new AtomicReference<>(new ArrayList<>(items));
        View content = LayoutInflater.from(context).inflate(R.layout.dialog_batch_scan, null);
        TextView summary = content.findViewById(R.id.batchScanSummary);
        summary.setText(context.getResources().getQuantityString(
                R.plurals.scan_batch_reading, items.size(), items.size()));
        AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.scan_batch_title)
                .setView(content)
                .setNegativeButton(R.string.licenses_close, null)
                .setPositiveButton(R.string.scan_batch_clean, (d, w) -> onClean.accept(chosen.get()))
                .show();
        FoldDialogs.place(dialog);
        // Not until every file has been read: the summary is what the choice is made on.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        Handler main = new Handler(Looper.getMainLooper());
        SentryManager.logEvent("scan", "A summary scan of several files is starting.");
        Thread worker = new Thread(() -> SentryManager.runInTransaction("scan.multi_file_summary", () -> {
            Tally tally = new Tally();
            List<Row> rows = new ArrayList<>();
            List<MediaItem> toClean = new ArrayList<>();
            try {
                for (MediaItem item : items) {
                    if (!dialog.isShowing()) {
                        SentryManager.setCurrentSpanStatus(SpanStatus.CANCELLED);
                        return; // closed while reading: no need to finish
                    }
                    CleanStats stats = SentryManager.inSpan("scan.file_survey",
                            () -> MetadataSurvey.survey(app, item));
                    tally.add(stats);
                    rows.add(new Row(item, item.displayName(app), stats));
                    if (needsCleaning(stats)) {
                        toClean.add(item);
                    }
                }
            } catch (Exception | OutOfMemoryError e) {
                // Recorded, and the dialog closed, rather than a crash or a summary left reading.
                SentryManager.recordException(e);
                SentryManager.failCurrentSpan(e);
                main.post(() -> {
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                    }
                });
                return;
            }
            SentryManager.logEvent("scan", "A summary scan of several files finished.");
            main.post(() -> {
                if (!dialog.isShowing() || !fragment.isAdded()) {
                    return;
                }
                String text = tally.describe(fragment.getResources()) + "\n\n"
                        + fragment.getString(R.string.scan_batch_files);
                summary.setText(text);
                addRows(content.findViewById(R.id.batchScanFiles), rows, item -> {
                    dialog.dismiss();
                    onOpen.accept(item);
                });
                Button clean = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                clean.setEnabled(tally.files > tally.unreadable);
                if (!toClean.isEmpty() && toClean.size() < items.size()) {
                    clean.setText(fragment.getResources().getQuantityString(
                            R.plurals.scan_batch_clean_some, toClean.size(), toClean.size()));
                    chosen.set(toClean);
                }
            });
        }), "redact-batch-scan");
        worker.start();
    }

    private static void addRows(@NonNull ViewGroup list, @NonNull List<Row> rows,
                                @NonNull Consumer<MediaItem> onOpen) {
        LayoutInflater inflater = LayoutInflater.from(list.getContext());
        for (Row row : rows) {
            View view = inflater.inflate(R.layout.item_batch_scan_file, list, false);
            view.<TextView>findViewById(R.id.batchScanFileName).setText(row.name());
            view.<TextView>findViewById(R.id.batchScanFileDetails).setText(details(list.getResources(), row.stats()));
            view.setOnClickListener(v -> onOpen.accept(row.item()));
            list.addView(view);
        }
    }
}
