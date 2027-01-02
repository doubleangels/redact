package com.doubleangels.redact.notifications;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.net.Uri;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.R;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowNotificationManager;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
public class LocalNotificationsTest {

    private Application app;
    private NotificationManager nm;
    private ShadowNotificationManager shadowNm;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        shadowNm = Shadows.shadowOf(nm);
        shadowNm.setNotificationsEnabled(true);
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        AppPreferences.setNotificationsEnabled(app, true);
        AppPreferences.setCleanNotificationsEnabled(app, true);
        AppPreferences.setConvertNotificationsEnabled(app, true);
    }

    @After
    public void tearDown() {
    }

    private String onlyNotificationText() {
        List<Notification> posted = shadowNm.getAllNotifications();
        assertEquals(1, posted.size());
        return String.valueOf(posted.get(0).extras.getCharSequence(Notification.EXTRA_TEXT));
    }

    @Test
    public void ensureChannels_createsTasksChannel() {
        nm.deleteNotificationChannel(LocalNotifications.CHANNEL_ID_TASKS);
        LocalNotifications.ensureChannels(app);
        assertNotNull(nm.getNotificationChannel(LocalNotifications.CHANNEL_ID_TASKS));
    }


    @Test
    public void canPostNotifications_requiresRuntimePermission() {
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);
        assertFalse(LocalNotifications.canPostNotifications(app));
        assertFalse(LocalNotifications.canStartForegroundService(app));
    }

    @Test
    public void canPostNotifications_respectsSystemToggle() {
        shadowNm.setNotificationsEnabled(false);
        assertFalse(LocalNotifications.canPostNotifications(app));
        assertFalse(LocalNotifications.canStartForegroundService(app));
    }

    @Test
    public void canPostNotifications_respectsAppPreference() {
        AppPreferences.setNotificationsEnabled(app, false);
        assertFalse(LocalNotifications.canPostNotifications(app));
        assertTrue(LocalNotifications.canStartForegroundService(app));
    }

    @Test
    public void canPostNotifications_trueWhenAllowed() {
        assertTrue(LocalNotifications.canPostNotifications(app));
    }

    @Test
    public void showCleanComplete_saysItInSentences() {
        LocalNotifications.showCleanComplete(app, 3, 1, 2);
        assertEquals("Cleaned 3 files. 1 file couldn't be cleaned. Removed location data from 2 files.",
                onlyNotificationText());
        assertEquals("Cleaned 3 files.\n1 file couldn't be cleaned.\nRemoved location data from 2 files.",
                onlyNotificationBigText());
    }

    @Test
    public void showCleanComplete_leavesOutWhatDidNotHappen() {
        LocalNotifications.showCleanComplete(app, 1, 0, 0);
        assertEquals("Cleaned 1 file.", onlyNotificationText());
    }

    @Test
    public void showCleanComplete_whenEveryFileFailed_saysSo() {
        LocalNotifications.showCleanComplete(app, 0, 4, 0);
        assertEquals(app.getString(R.string.notification_clean_failed), onlyNotificationText());
    }

    @Test
    public void showCleanComplete_suppressedWhenCleanNotificationsDisabled() {
        AppPreferences.setCleanNotificationsEnabled(app, false);
        LocalNotifications.showCleanComplete(app, 1, 0, 0);
        assertEquals(0, shadowNm.size());
    }

    @Test
    public void showCensorComplete_saysWhetherTheCopyWasSaved() {
        LocalNotifications.showCensorComplete(app, Uri.parse("content://media/external/images/media/5"));
        assertEquals(app.getString(R.string.censor_saved), onlyNotificationText());
        LocalNotifications.showCensorComplete(app, null);
        assertEquals(app.getString(R.string.censor_error_save), onlyNotificationText());
    }

    @Test
    public void updateCensorProgress_goesThroughTheForegroundService() {
        AppPreferences.setProgressNotificationsEnabled(app, true);
        LocalNotifications.updateCensorProgress(app, 40);
        android.content.Intent started = Shadows.shadowOf(app).getNextStartedService();
        assertEquals(40, started.getIntExtra(ProcessingForegroundService.EXTRA_PERCENT, -1));
        assertEquals(app.getString(R.string.notification_censor_progress_title),
                started.getStringExtra(ProcessingForegroundService.EXTRA_TITLE));
    }

    @Test
    public void showConversionComplete_postsSuccessText() {
        LocalNotifications.showConversionComplete(app, 5, 0);
        assertEquals("Saved 5 files to the gallery.", onlyNotificationText());
    }

    @Test
    public void showConversionComplete_postsPartialText() {
        LocalNotifications.showConversionComplete(app, 1, 2);
        assertEquals("Saved 1 file to the gallery. 2 files couldn't be converted.", onlyNotificationText());
    }

    @Test
    public void showConversionComplete_postsFailureText() {
        LocalNotifications.showConversionComplete(app, 0, 0);
        assertEquals(app.getString(R.string.notification_convert_failed), onlyNotificationText());
    }

    @Test
    public void showConversionComplete_suppressedWhenMasterToggleOff() {
        AppPreferences.setNotificationsEnabled(app, false);
        LocalNotifications.showConversionComplete(app, 1, 0);
        assertEquals(0, shadowNm.size());
    }

    @Test
    public void cancelConvertProgress_removesConversionNotification() {
        LocalNotifications.showConversionComplete(app, 1, 0);
        assertEquals(1, shadowNm.size());
        LocalNotifications.cancelConvertProgress(app);
        assertEquals(0, shadowNm.size());
    }

    @Test
    public void eachJobsNotification_opensItsOwnTab() {
        assertEquals("clean", tabOf(LocalNotifications.ForegroundJob.CLEAN));
        assertEquals("convert", tabOf(LocalNotifications.ForegroundJob.CONVERT));
        assertEquals("censor", tabOf(LocalNotifications.ForegroundJob.CENSOR));
        assertNull(tabOf(LocalNotifications.ForegroundJob.SHARE));
        assertNull(tabOf(null));
        // The ones made later did not change the first one's.
        LocalNotifications.showCleanComplete(app, 1, 0, 0);
        assertEquals("clean", Shadows.shadowOf(shadowNm.getAllNotifications().get(0).contentIntent)
                .getSavedIntent().getStringExtra(com.doubleangels.redact.MainActivity.EXTRA_TAB));
    }

    @Test
    public void savedFiles_canBeSharedFromTheNotification_onceUnlocked() {
        List<Uri> outputs = List.of(Uri.parse("content://media/external/images/media/5"),
                Uri.parse("content://media/external/images/media/6"));
        LocalNotifications.showConversionComplete(app, 2, 0, outputs);
        android.app.Notification.Action share = shadowNm.getAllNotifications().get(0).actions[0];
        assertEquals(app.getString(R.string.button_share_results), share.title.toString());
        assertTrue(share.isAuthenticationRequired());
        android.content.Intent chooser = Shadows.shadowOf(share.actionIntent).getSavedIntent();
        assertEquals(android.content.Intent.ACTION_CHOOSER, chooser.getAction());
        android.content.Intent send = chooser.getParcelableExtra(android.content.Intent.EXTRA_INTENT);
        assertEquals(outputs, send.getParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM));
    }

    @Test
    public void nothingSaved_offersNothingToShare() {
        LocalNotifications.showCensorComplete(app, null);
        assertNull(shadowNm.getAllNotifications().get(0).actions);
    }

    private String tabOf(LocalNotifications.ForegroundJob job) {
        return Shadows.shadowOf(LocalNotifications.contentIntent(app, job)).getSavedIntent()
                .getStringExtra(com.doubleangels.redact.MainActivity.EXTRA_TAB);
    }

    // ---- progress notifications (routed through the foreground service) -------------------------

    @Test
    public void updateConversionProgress_sendsAClampedUpdateToTheForegroundService() {
        AppPreferences.setProgressNotificationsEnabled(app, true);

        LocalNotifications.updateConversionProgress(app, 250, "converting", 0, 0);

        android.content.Intent started = Shadows.shadowOf(app).getNextStartedService();
        assertNotNull(started);
        assertEquals(ProcessingForegroundService.ACTION_UPDATE, started.getAction());
        assertEquals(100, started.getIntExtra(ProcessingForegroundService.EXTRA_PERCENT, -1));
        assertEquals(app.getString(R.string.notification_convert_progress_title),
                started.getStringExtra(ProcessingForegroundService.EXTRA_TITLE));
    }

    @Test
    public void updateCleanProgress_sendsANegativeAsZero() {
        AppPreferences.setProgressNotificationsEnabled(app, true);

        LocalNotifications.updateCleanProgress(app, -5, "cleaning", 0, 0);

        android.content.Intent started = Shadows.shadowOf(app).getNextStartedService();
        assertNotNull(started);
        assertEquals(0, started.getIntExtra(ProcessingForegroundService.EXTRA_PERCENT, -1));
        assertEquals(app.getString(R.string.notification_clean_progress_title),
                started.getStringExtra(ProcessingForegroundService.EXTRA_TITLE));
    }

    @Test
    public void progressUpdates_passTheFileCountToTheForegroundService() {
        AppPreferences.setProgressNotificationsEnabled(app, true);
        LocalNotifications.cancelConvertProgress(app);
        LocalNotifications.cancelCleanProgress(app);

        LocalNotifications.updateConversionProgress(app, 40, "converting", 2, 5);
        android.content.Intent convert = Shadows.shadowOf(app).getNextStartedService();
        assertEquals(2, convert.getIntExtra(ProcessingForegroundService.EXTRA_FILE_NUMBER, -1));
        assertEquals(5, convert.getIntExtra(ProcessingForegroundService.EXTRA_FILE_COUNT, -1));

        LocalNotifications.updateCleanProgress(app, 70, "cleaning", 3, 4);
        android.content.Intent clean = Shadows.shadowOf(app).getNextStartedService();
        assertEquals(3, clean.getIntExtra(ProcessingForegroundService.EXTRA_FILE_NUMBER, -1));
        assertEquals(4, clean.getIntExtra(ProcessingForegroundService.EXTRA_FILE_COUNT, -1));
    }

    @Test
    public void progressUpdates_areThrottledAndCanBeReset() {
        AppPreferences.setProgressNotificationsEnabled(app, true);
        LocalNotifications.cancelConvertProgress(app);
        LocalNotifications.cancelCleanProgress(app);

        LocalNotifications.updateConversionProgress(app, 10, "a", 0, 0);
        LocalNotifications.updateConversionProgress(app, 20, "b", 0, 0);
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());
        assertNull("the second update falls inside the throttle window",
                Shadows.shadowOf(app).getNextStartedService());

        LocalNotifications.cancelConvertProgress(app);
        LocalNotifications.updateConversionProgress(app, 30, "c", 0, 0);
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());

        LocalNotifications.updateCleanProgress(app, 10, "a", 0, 0);
        LocalNotifications.updateCleanProgress(app, 20, "b", 0, 0);
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());
        assertNull(Shadows.shadowOf(app).getNextStartedService());
    }

    @Test
    public void progressUpdates_respectTheirToggles() {
        AppPreferences.setProgressNotificationsEnabled(app, false);
        LocalNotifications.cancelConvertProgress(app);
        LocalNotifications.updateConversionProgress(app, 10, "a", 0, 0);
        LocalNotifications.updateCleanProgress(app, 10, "a", 0, 0);
        assertNull(Shadows.shadowOf(app).getNextStartedService());

        AppPreferences.setProgressNotificationsEnabled(app, true);
        AppPreferences.setConvertNotificationsEnabled(app, false);
        AppPreferences.setCleanNotificationsEnabled(app, false);
        LocalNotifications.updateConversionProgress(app, 10, "a", 0, 0);
        LocalNotifications.updateCleanProgress(app, 10, "a", 0, 0);
        assertNull(Shadows.shadowOf(app).getNextStartedService());
    }

    @Test
    public void foregroundHelpers_delegateToTheService() {
        LocalNotifications.clearForegroundJobs();
        LocalNotifications.startProcessingForeground(app, LocalNotifications.ForegroundJob.CLEAN, "Working");
        android.content.Intent start = Shadows.shadowOf(app).getNextStartedService();
        assertEquals(ProcessingForegroundService.ACTION_START, start.getAction());

        LocalNotifications.stopProcessingForeground(app, LocalNotifications.ForegroundJob.CLEAN);
        android.content.Intent stop = Shadows.shadowOf(app).getNextStartedService();
        assertEquals(ProcessingForegroundService.ACTION_STOP, stop.getAction());
    }

    @Test
    public void theServiceKeepsRunningUntilEveryJobUsingItHasEnded() {
        LocalNotifications.clearForegroundJobs();
        LocalNotifications.startProcessingForeground(app, LocalNotifications.ForegroundJob.CLEAN, "Cleaning");
        LocalNotifications.startProcessingForeground(app, LocalNotifications.ForegroundJob.SHARE, "Sharing");
        while (Shadows.shadowOf(app).getNextStartedService() != null) {
            // Drain the two starts.
        }

        // A share ending, or a share screen closing that never started one, leaves the clean running.
        LocalNotifications.stopProcessingForeground(app, LocalNotifications.ForegroundJob.SHARE);
        LocalNotifications.stopProcessingForeground(app, LocalNotifications.ForegroundJob.SHARE);
        LocalNotifications.stopProcessingForeground(app, LocalNotifications.ForegroundJob.CONVERT);
        assertNull(Shadows.shadowOf(app).getNextStartedService());

        LocalNotifications.stopProcessingForeground(app, LocalNotifications.ForegroundJob.CLEAN);
        assertEquals(ProcessingForegroundService.ACTION_STOP,
                Shadows.shadowOf(app).getNextStartedService().getAction());
    }

    private String onlyNotificationBigText() {
        List<Notification> posted = shadowNm.getAllNotifications();
        assertEquals(1, posted.size());
        return String.valueOf(posted.get(0).extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
    }
}
