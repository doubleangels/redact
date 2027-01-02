package com.doubleangels.redact.notifications;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.MainActivity;
import com.doubleangels.redact.R;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;
import com.doubleangels.redact.ui.ShareResults;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Local notifications: channel setup, permission checks, and completion alerts
 * for long-running
 * work (convert, clean).
 */
public final class LocalNotifications {

    public static final String CHANNEL_ID_TASKS = "tasks";

    private static final int NOTIFICATION_ID_CONVERT = 7101;
    private static final int NOTIFICATION_ID_CLEAN = 7102;
    // 7103 is the foreground service's.
    private static final int NOTIFICATION_ID_CENSOR = 7104;

    private static final long PROGRESS_THROTTLE_MS = 400L;
    private static final AtomicLong lastConvertProgressNotifyMs = new AtomicLong(0);
    private static final AtomicLong lastCleanProgressNotifyMs = new AtomicLong(0);
    private static final AtomicLong lastCensorProgressNotifyMs = new AtomicLong(0);

    private static final int PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;

    /** First request code of the Share buttons, after the tabs' own; see {@link #contentIntent}. */
    private static final int SHARE_REQUEST_CODES = 100;

    private LocalNotifications() {
    }

    /**
     * Creates the notification channel (every supported API level has channels). Call from
     * {@link android.app.Application#onCreate()}.
     */
    public static void ensureChannels(@NonNull Context context) {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID_TASKS,
                context.getString(R.string.notification_channel_tasks_name),
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription(context.getString(R.string.notification_channel_tasks_description));
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(channel);
        }
    }

    /**
     * Whether we may show notifications (runtime permission on API 33+ and app
     * notifications enabled).
     */
    public static boolean canPostNotifications(@NonNull Context context) {
        Context app = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(app,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) {
            return false;
        }
        return AppPreferences.areNotificationsEnabled(app);
    }

    /**
     * Whether optional progress notification updates may be posted. Starting the processing
     * foreground service is always attempted so long work can continue when the app is backgrounded.
     */
    public static boolean canStartForegroundService(@NonNull Context context) {
        Context app = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(app,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return NotificationManagerCompat.from(app).areNotificationsEnabled();
    }

    /**
     * Whether clean-specific notifications are enabled (master must also be on).
     */
    private static boolean canPostCleanNotifications(@NonNull Context context) {
        if (!canPostNotifications(context))
            return false;
        return AppPreferences.areCleanNotificationsEnabled(context);
    }

    /**
     * Whether convert-specific notifications are enabled (master must also be on).
     */
    private static boolean canPostConvertNotifications(@NonNull Context context) {
        if (!canPostNotifications(context))
            return false;
        return AppPreferences.areConvertNotificationsEnabled(context);
    }

    /**
     * Ongoing notification while a batch conversion runs. Same ID as completion so
     * the bar is
     * replaced by the result. Updates are throttled to avoid flooding the system.
     */
    public static void updateConversionProgress(
            @NonNull Context context, int percent, @NonNull String message, int fileNumber, int fileCount) {
        // Throttled first: the checks below cost a permission check, an IPC call and preference
        // reads, and progress arrives several times a second.
        if (shouldThrottleProgress(lastConvertProgressNotifyMs)) {
            return;
        }
        if (!canPostConvertNotifications(context)) {
            return;
        }
        if (!AppPreferences.areProgressNotificationsEnabled(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        String title = app.getString(R.string.notification_convert_progress_title);
        try {
            ProcessingForegroundService.updateProgress(
                    app, clampPercent(percent), title, null, fileNumber, fileCount, ForegroundJob.CONVERT);
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    /**
     * Ongoing notification while cleaning metadata. Same ID as completion.
     */
    public static void updateCleanProgress(
            @NonNull Context context, int percent, @NonNull String message, int fileNumber, int fileCount) {
        // Throttled first: the checks below cost a permission check, an IPC call and preference
        // reads, and progress arrives several times a second.
        if (shouldThrottleProgress(lastCleanProgressNotifyMs)) {
            return;
        }
        if (!canPostCleanNotifications(context)) {
            return;
        }
        if (!AppPreferences.areProgressNotificationsEnabled(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        String title = app.getString(R.string.notification_clean_progress_title);
        try {
            ProcessingForegroundService.updateProgress(
                    app, clampPercent(percent), title, null, fileNumber, fileCount, ForegroundJob.CLEAN);
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    /** Ongoing notification while a censored video is saved. Follows the cleaning notifications' switch. */
    public static void updateCensorProgress(@NonNull Context context, int percent) {
        if (shouldThrottleProgress(lastCensorProgressNotifyMs)
                || !canPostCleanNotifications(context)
                || !AppPreferences.areProgressNotificationsEnabled(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        try {
            ProcessingForegroundService.updateProgress(app, clampPercent(percent),
                    app.getString(R.string.notification_censor_progress_title), null, 0, 0, ForegroundJob.CENSOR);
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    /** Shown when a censored copy was saved, or, with null, could not be. */
    public static void showCensorComplete(@NonNull Context context, @Nullable Uri saved) {
        if (!canPostCleanNotifications(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, CHANNEL_ID_TASKS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(app.getString(R.string.notification_censor_title))
                .setContentText(app.getString(saved != null ? R.string.censor_saved : R.string.censor_error_save))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(contentIntent(app, ForegroundJob.CENSOR));
        addShareAction(app, builder, ForegroundJob.CENSOR, saved != null ? List.of(saved) : List.of());
        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID_CENSOR, builder.build());
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    /**
     * Shown when a batch conversion finishes (any outcome).
     */
    public static void showConversionComplete(
            @NonNull Context context, int okCount, int failCount) {
        showConversionComplete(context, okCount, failCount, List.of());
    }

    /** With a Share button for {@code outputs}, the files the batch saved. */
    public static void showConversionComplete(
            @NonNull Context context, int okCount, int failCount, @NonNull List<Uri> outputs) {
        if (!canPostConvertNotifications(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        String title = app.getString(R.string.notification_convert_title);
        Resources res = app.getResources();
        List<String> sentences = new ArrayList<>();
        if (okCount > 0) {
            sentences.add(res.getQuantityString(R.plurals.notification_convert_done, okCount, okCount));
        }
        if (failCount > 0 && okCount > 0) {
            sentences.add(res.getQuantityString(
                    R.plurals.notification_convert_failures, failCount, failCount));
        }
        if (sentences.isEmpty()) {
            sentences.add(res.getString(R.string.notification_convert_failed));
        }
        String text = String.join(" ", sentences);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, CHANNEL_ID_TASKS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(String.join("\n", sentences)))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(contentIntent(app, ForegroundJob.CONVERT));
        addShareAction(app, builder, ForegroundJob.CONVERT, outputs);

        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID_CONVERT, builder.build());
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    /**
     * Cancels any ongoing clean-progress notification. Call this whenever the batch
     * ends,
     * regardless of success/failure, so the persistent progress bar is never left
     * behind.
     */
    public static void cancelCleanProgress(@NonNull Context context) {
        NotificationManagerCompat.from(context.getApplicationContext()).cancel(NOTIFICATION_ID_CLEAN);
        lastCleanProgressNotifyMs.set(0);
    }

    public static void cancelConvertProgress(@NonNull Context context) {
        NotificationManagerCompat.from(context.getApplicationContext()).cancel(NOTIFICATION_ID_CONVERT);
        lastConvertProgressNotifyMs.set(0);
    }

    /** The jobs that keep the processing foreground service running. */
    public enum ForegroundJob {
        CLEAN(MainActivity.TAG_CLEAN),
        CONVERT(MainActivity.TAG_CONVERT),
        /** Runs on its own screen, over the app that shared the files, so it has no tab. */
        SHARE(null),
        CENSOR(MainActivity.TAG_CENSOR);

        /** The tab its notifications open; null for none. */
        @Nullable
        final String tab;

        ForegroundJob(@Nullable String tab) {
            this.tab = tab;
        }
    }

    /** Jobs currently using the service; it stops when the last one ends. Guarded by itself. */
    private static final Set<ForegroundJob> foregroundJobs =
            EnumSet.noneOf(ForegroundJob.class);

    /**
     * Keeps the app running in the foreground for {@code job}. A share can run while a clean is
     * still going, so the service is shared and only stops once every job using it has ended.
     */
    public static void startProcessingForeground(
            @NonNull Context context, @NonNull ForegroundJob job, @NonNull String title) {
        synchronized (foregroundJobs) {
            foregroundJobs.add(job);
        }
        ProcessingForegroundService.start(context, title, job);
    }

    /** Ends {@code job}'s use of the service. Safe to call more than once, or for a job never started. */
    public static void stopProcessingForeground(@NonNull Context context, @NonNull ForegroundJob job) {
        synchronized (foregroundJobs) {
            if (!foregroundJobs.remove(job) || !foregroundJobs.isEmpty()) {
                return;
            }
        }
        ProcessingForegroundService.stop(context);
    }

    /** Forgets every job, for when the system has stopped the service itself. */
    static void clearForegroundJobs() {
        synchronized (foregroundJobs) {
            foregroundJobs.clear();
        }
    }

    /**
     * Shown when metadata stripping on the Clean tab finishes. Always cancels the ongoing progress
     * notification first. Says in plain sentences how many files were cleaned, how many could not
     * be, and how many had their location removed. Collapsed they share a line, expanded each gets
     * its own.
     */
    public static void showCleanComplete(
            @NonNull Context context, int okCount, int failCount, int locationsRemoved) {
        showCleanComplete(context, okCount, failCount, locationsRemoved, List.of());
    }

    /** With a Share button for {@code outputs}, the files the batch saved. */
    public static void showCleanComplete(
            @NonNull Context context, int okCount, int failCount, int locationsRemoved,
            @NonNull List<Uri> outputs) {
        cancelCleanProgress(context);

        if (!canPostCleanNotifications(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        Resources res = app.getResources();
        List<String> sentences = new ArrayList<>();
        if (okCount > 0) {
            sentences.add(res.getQuantityString(R.plurals.notification_clean_done, okCount, okCount));
        }
        if (failCount > 0) {
            sentences.add(okCount == 0
                    ? res.getString(R.string.notification_clean_failed)
                    : res.getQuantityString(R.plurals.notification_clean_failures, failCount, failCount));
        }
        if (okCount > 0 && locationsRemoved > 0) {
            sentences.add(res.getQuantityString(
                    R.plurals.notification_clean_locations, locationsRemoved, locationsRemoved));
        }
        if (sentences.isEmpty()) {
            sentences.add(res.getString(R.string.notification_clean_failed));
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, CHANNEL_ID_TASKS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(app.getString(R.string.notification_clean_title))
                .setContentText(String.join(" ", sentences))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(String.join("\n", sentences)))
                .setProgress(0, 0, false)
                .setOngoing(false)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(contentIntent(app, ForegroundJob.CLEAN));
        addShareAction(app, builder, ForegroundJob.CLEAN, outputs);

        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID_CLEAN, builder.build());
        } catch (SecurityException e) {
            SentryManager.recordException(e);
            AppMetrics.notificationFailure(e);
        }
    }

    private static boolean shouldThrottleProgress(@NonNull AtomicLong lastNotifyMs) {
        long now = SystemClock.elapsedRealtime();
        long prev = lastNotifyMs.get();
        if (now - prev < PROGRESS_THROTTLE_MS && prev != 0) {
            return true;
        }
        lastNotifyMs.set(now);
        return false;
    }

    private static int clampPercent(int percent) {
        if (percent < 0) {
            return 0;
        }
        if (percent > 100) {
            return 100;
        }
        return percent;
    }

    /**
     * A Share button that opens the share sheet for the saved copies, as the tab's does. The phone
     * has to be unlocked first: the lock screen must not hand out files.
     */
    private static void addShareAction(@NonNull Context app, @NonNull NotificationCompat.Builder builder,
                                       @NonNull ForegroundJob job, @NonNull List<Uri> outputs) {
        if (outputs.isEmpty()) {
            return;
        }
        Intent chooser = ShareResults.chooser(app, outputs).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent share = PendingIntent.getActivity(
                app, SHARE_REQUEST_CODES + job.ordinal(), chooser, PENDING_INTENT_FLAGS);
        builder.addAction(new NotificationCompat.Action.Builder(
                R.drawable.ic_share, app.getString(R.string.button_share_results), share)
                .setAuthenticationRequired(true)
                .build());
    }

    /** Opens the app on {@code job}'s tab, or as it was left when the job has none. */
    @NonNull
    static PendingIntent contentIntent(@NonNull Context context, @Nullable ForegroundJob job) {
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (job != null && job.tab != null) {
            intent.putExtra(MainActivity.EXTRA_TAB, job.tab);
        }
        // Extras don't tell two pending intents apart, so each job needs its own request code.
        int requestCode = job == null ? 0 : job.ordinal() + 1;
        return PendingIntent.getActivity(app, requestCode, intent, PENDING_INTENT_FLAGS);
    }
}
