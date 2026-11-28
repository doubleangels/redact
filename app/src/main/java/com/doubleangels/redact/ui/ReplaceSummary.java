package com.doubleangels.redact.ui;

import android.content.res.Resources;

import androidx.annotation.NonNull;

import com.doubleangels.redact.R;

/** The line Clean shows once Replace Originals With Clean Version has run on a batch. */
public final class ReplaceSummary {

    private ReplaceSummary() {
    }

    /**
     * How many originals now hold their clean version, how many kept the clean copy as a new file
     * (another format, outside the gallery, declined or no room) and how many were put back.
     */
    @NonNull
    public static String describe(@NonNull Resources res, int replaced, int kept, int restored) {
        StringBuilder text = new StringBuilder();
        append(text, res, R.plurals.replace_summary_replaced, replaced);
        append(text, res, R.plurals.replace_summary_kept, kept);
        append(text, res, R.plurals.replace_summary_restored, restored);
        return text.toString();
    }

    private static void append(@NonNull StringBuilder text, @NonNull Resources res, int plural, int count) {
        if (count <= 0) {
            return;
        }
        if (text.length() > 0) {
            text.append(' ');
        }
        text.append(res.getQuantityString(plural, count, count));
    }
}
