package com.doubleangels.redact.ui;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.annotation.NonNull;

import com.doubleangels.redact.R;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.stats.StatsStore;

import java.util.ArrayList;
import java.util.List;

/** Opens the system share sheet for files Redact just saved. */
public final class ShareResults {

    private ShareResults() {}

    /** Shows the Share button only after a completed batch that saved something. */
    public static void updateButton(@NonNull View button, boolean completed,
                                    @NonNull List<Uri> outputs) {
        button.setVisibility(completed && !outputs.isEmpty()
                ? View.VISIBLE : View.GONE);
    }

    /**
     * Leaves Redact's own share targets out of {@code chooser}. A share into Redact forwards
     * Redact's own file, which they all refuse, so picking one would only show an error; and
     * sending a result back into Redact from a share sheet is never needed, since the tabs (and
     * Scan Result) are a tap away.
     */
    @NonNull
    public static Intent withoutOwnTargets(@NonNull Context context, @NonNull Intent chooser) {
        String pkg = context.getPackageName();
        return chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{
                new ComponentName(pkg, "com.doubleangels.redact.ShareHandlerActivity"),
                new ComponentName(pkg, "com.doubleangels.redact.ScanShareTarget"),
                new ComponentName(pkg, "com.doubleangels.redact.ConvertShareTarget"),
                new ComponentName(pkg, "com.doubleangels.redact.CensorShareTarget")});
    }

    /** The share sheet for {@code uris}, which must not be empty, without Redact's own targets. */
    @NonNull
    public static Intent chooser(@NonNull Context context, @NonNull List<Uri> uris) {
        String type = commonType(context, uris);
        Intent send = new Intent(uris.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
        send.setType(type);
        if (uris.size() == 1) {
            send.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris));
        }
        ClipData clip = ClipData.newRawUri(null, uris.get(0));
        for (int i = 1; i < uris.size(); i++) {
            clip.addItem(new ClipData.Item(uris.get(i)));
        }
        send.setClipData(clip);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return withoutOwnTargets(context,
                Intent.createChooser(send, context.getString(R.string.share_results_chooser_title)));
    }

    public static void share(@NonNull Context context, @NonNull List<Uri> uris) {
        if (uris.isEmpty()) {
            return;
        }
        try {
            context.startActivity(chooser(context, uris));
            StatsStore.recordShare(context);
        } catch (ActivityNotFoundException e) {
            AppMetrics.externalAppMissing(AppMetrics.EXTERNAL_SHARE_SHEET);
            Notice.show(context, R.string.share_error_generic, false);
        }
    }

    /** The exact MIME type for one file; a family wildcard when all files match; else any type. */
    static String commonType(@NonNull Context context, @NonNull List<Uri> uris) {
        String common = null;
        for (Uri uri : uris) {
            String type;
            try {
                type = context.getContentResolver().getType(uri);
            } catch (RuntimeException e) {
                // A provider that no longer answers for the file: any type will do.
                type = null;
            }
            if (type == null) {
                return "*/*";
            }
            if (uris.size() == 1) {
                return type;
            }
            String family = type.substring(0, type.indexOf('/') + 1) + "*";
            if (common == null) {
                common = family;
            } else if (!common.equals(family)) {
                return "*/*";
            }
        }
        return common != null ? common : "*/*";
    }
}
