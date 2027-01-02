package com.doubleangels.redact;

import static com.doubleangels.redact.TestWaits.awaitMain;
import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.InboundSnapshots;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.doubleangels.redact.media.MediaPickerContracts;

import android.app.Application;
import android.content.ClipData;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import androidx.appcompat.app.AlertDialog;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowToast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ShareHandlerActivityTest {


    private Application app;
    private ActivityController<ShareHandlerActivity> controller;
    private final List<File> sourceFiles = new ArrayList<>();

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        AppPreferences.setShareConfirmBeforeStrip(app, false);
        deleteInboundSnapshots();
        clearFileProviderCache();
        TestShareProvider.install(app);
    }

    /**
     * FileProvider caches its path roots statically, but Robolectric gives each test a new
     * data directory, so a cached strategy from an earlier test rejects this test's files.
     */
    private static void clearFileProviderCache() {
        try {
            java.lang.reflect.Field cache =
                    androidx.core.content.FileProvider.class.getDeclaredField("sCache");
            cache.setAccessible(true);
            Object map = cache.get(null);
            synchronized (map) {
                ((java.util.Map<?, ?>) map).clear();
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Could not reset FileProvider cache", e);
        }
    }

    @After
    public void tearDown() {
        if (controller != null) {
            controller.pause().stop().destroy();
        }
        for (File file : sourceFiles) {
            file.delete();
        }
        deleteInboundSnapshots();
    }

    private ShareHandlerActivity launch(Intent intent) {
        controller = Robolectric.buildActivity(ShareHandlerActivity.class, intent).setup();
        ShareHandlerActivityFlowsTest.awaitPreparation(controller.get());
        return controller.get();
    }

    private static Intent sendIntent(String type, Uri stream) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(type);
        if (stream != null) {
            intent.putExtra(Intent.EXTRA_STREAM, stream);
        }
        return intent;
    }

    private static Intent sendMultipleIntent(String type, ArrayList<Uri> streams) {
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
        intent.setType(type);
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams);
        return intent;
    }

    /**
     * Source files live in shared storage, outside the app's own directories, as real inbound
     * files would: a file:// URI into the app's private or app-specific folders is rejected.
     */
    private File sourceDir() {
        File dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        dir.mkdirs();
        return dir;
    }

    private Uri createJpeg() throws IOException {
        File jpeg = File.createTempFile("share_src_", ".jpg", sourceDir());
        sourceFiles.add(jpeg);
        Bitmap bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLUE);
        try (FileOutputStream fos = new FileOutputStream(jpeg)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos));
        }
        return TestShareProvider.share(jpeg);
    }

    private File[] inboundSnapshots() {
        File[] files = app.getCacheDir().listFiles((dir, name) -> name.startsWith("inbound_"));
        return files != null ? files : new File[0];
    }

    private void deleteInboundSnapshots() {
        for (File file : inboundSnapshots()) {
            file.delete();
        }
    }

    /** Lets FileProvider produce the cleaned content URI on Windows hosts too. */
    private static void makeFileProviderUsable() {
        FileProviderTestSupport.makeUsable(RuntimeEnvironment.getApplication());
    }

    /** Error-level logcat captured during the test, to make CI failures diagnosable. */
    private static String loggedErrors() {
        StringBuilder sb = new StringBuilder();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.type >= android.util.Log.WARN) {
                sb.append(System.lineSeparator()).append(item.tag).append(": ").append(item.msg);
                if (item.throwable != null) {
                    sb.append(" -> ").append(item.throwable);
                }
            }
        }
        return sb.toString();
    }

    private void assertFinishedWithError(ShareHandlerActivity activity, int messageRes) {
        assertEquals(app.getString(messageRes), ShadowToast.getTextOfLatestToast());
        assertTrue(activity.isFinishing());
    }

    /** The share sheet the activity opened, or null when it finished without opening one. */
    private Intent awaitStartedActivity(ShareHandlerActivity activity) throws InterruptedException {
        Intent[] started = {null};
        awaitMain(() -> {
            if (started[0] == null && Shadows.shadowOf(activity).peekNextStartedActivityForResult() != null) {
                started[0] = Shadows.shadowOf(activity).getNextStartedActivityForResult().intent;
            }
            return started[0] != null || activity.isFinishing();
        });
        return started[0];
    }

    @Test
    public void unsupportedAction_finishesWithError() {
        ShareHandlerActivity activity = launch(new Intent(Intent.ACTION_VIEW));
        assertFinishedWithError(activity, R.string.share_error_unsupported_action);
    }

    @Test
    public void send_unsupportedMimeType_finishesWithError() {
        ShareHandlerActivity activity = launch(sendIntent("text/plain", Uri.parse("content://x/y")));
        assertFinishedWithError(activity, R.string.share_error_unsupported_media);
    }

    @Test
    public void sendMultiple_unsupportedMimeType_finishesWithError() {
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(Uri.parse("content://x/y"));
        ShareHandlerActivity activity = launch(sendMultipleIntent("application/pdf", uris));
        assertFinishedWithError(activity, R.string.share_error_unsupported_media);
    }

    @Test
    public void send_withoutStream_finishesWithReceiveError() {
        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", null));
        assertFinishedWithError(activity, R.string.share_error_failed_receive_media);
    }

    @Test
    public void send_withUnsupportedScheme_finishesWithReceiveError() {
        ShareHandlerActivity activity =
                launch(sendIntent("image/jpeg", Uri.parse("https://example.com/a.jpg")));
        assertFinishedWithError(activity, R.string.share_error_failed_receive_media);
    }

    @Test
    public void sendMultiple_emptyList_finishesWithReceiveError() {
        ShareHandlerActivity activity = launch(sendMultipleIntent("image/*", new ArrayList<>()));
        assertFinishedWithError(activity, R.string.share_error_failed_receive_media);
    }

    @Test
    public void sendMultiple_tooManyItems_takesTheFirstOnes_andSaysSo() throws IOException {
        AppPreferences.setShareConfirmBeforeStrip(app, true);
        ArrayList<Uri> uris = new ArrayList<>();
        for (int i = 0; i < MediaPickerContracts.MAX_SHARE_ITEMS + 2; i++) {
            uris.add(createJpeg());
        }
        ShareHandlerActivity activity = launch(sendMultipleIntent("image/*", uris));
        assertTrue(ShadowToast.showedToast(app.getString(R.string.share_first_items_only,
                MediaPickerContracts.MAX_SHARE_ITEMS)));
        assertFalse(activity.isFinishing());
        assertAsksAbout(MediaPickerContracts.MAX_SHARE_ITEMS);
    }

    private Uri createSvg() throws IOException {
        File svg = File.createTempFile("share_src_", ".svg", sourceDir());
        sourceFiles.add(svg);
        try (FileOutputStream fos = new FileOutputStream(svg)) {
            fos.write("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4\" height=\"4\"/>"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return TestShareProvider.share(svg);
    }

    @Test
    public void send_svg_finishesWithUnsupportedMediaError() throws Exception {
        ShareHandlerActivity activity = launch(sendIntent("image/*", createSvg()));

        assertNull(awaitStartedActivity(activity));
        assertFinishedWithError(activity, R.string.share_error_unsupported_media);
        assertFalse(AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());
    }

    @Test
    public void sendMultiple_onlyUndecodableImages_finishesWithUnsupportedMediaError() throws Exception {
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(createSvg());
        uris.add(createSvg());
        ShareHandlerActivity activity = launch(sendMultipleIntent("image/*", uris));

        assertNull(awaitStartedActivity(activity));
        assertFinishedWithError(activity, R.string.share_error_unsupported_media);
    }

    @Test
    public void isUnsupportedMediaType_rejectsNonMediaAndVectorTypes() {
        assertTrue(ShareHandlerActivity.isUnsupportedMediaType("application/pdf"));
        assertTrue(ShareHandlerActivity.isUnsupportedMediaType("text/plain"));
        assertTrue(ShareHandlerActivity.isUnsupportedMediaType("audio/mpeg"));
        assertTrue(ShareHandlerActivity.isUnsupportedMediaType("image/svg+xml"));
        assertTrue(ShareHandlerActivity.isUnsupportedMediaType("IMAGE/SVG+XML"));

        assertFalse(ShareHandlerActivity.isUnsupportedMediaType(null));
        assertFalse(ShareHandlerActivity.isUnsupportedMediaType("*/*"));
        assertFalse(ShareHandlerActivity.isUnsupportedMediaType("application/octet-stream"));
        assertFalse(ShareHandlerActivity.isUnsupportedMediaType("image/jpeg"));
        assertFalse(ShareHandlerActivity.isUnsupportedMediaType("image/heic"));
        assertFalse(ShareHandlerActivity.isUnsupportedMediaType("video/webm"));
    }

    @Test
    public void send_withConfirmEnabled_asksBeforeCopyingAnything() throws Exception {
        AppPreferences.setShareConfirmBeforeStrip(app, true);

        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", createJpeg()));

        assertFalse(activity.isFinishing());
        assertAsksAbout(1);
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        assertFalse(AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());

        makeFileProviderUsable();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        assertNotNull("agreeing copies, cleans and shares", awaitStartedActivity(activity));
    }

    /** The question names how many files it is about, and none has been copied in yet. */
    private void assertAsksAbout(int files) {
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        String message = ((android.widget.TextView) dialog.findViewById(android.R.id.message)).getText().toString();
        assertTrue(message, message.startsWith(app.getResources().getQuantityString(
                R.plurals.summary_selected_files, files, files)));
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void send_deduplicatesStreamAndClipDataUris() throws IOException {
        AppPreferences.setShareConfirmBeforeStrip(app, true);
        Uri jpeg = createJpeg();
        Intent intent = sendIntent("image/jpeg", jpeg);
        intent.setClipData(ClipData.newRawUri("photo", jpeg));

        launch(intent);

        assertAsksAbout(1);
    }

    @Test
    public void sendMultiple_takesEachDistinctItem() throws IOException {
        AppPreferences.setShareConfirmBeforeStrip(app, true);
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(createJpeg());
        uris.add(createJpeg());
        uris.add(Uri.parse("https://example.com/ignored.jpg"));

        launch(sendMultipleIntent("image/*", uris));

        assertAsksAbout(2);
    }

    @Test
    public void confirmDialogCancel_finishesWithoutCopyingAnything() throws IOException {
        AppPreferences.setShareConfirmBeforeStrip(app, true);
        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", createJpeg()));

        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue(activity.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void send_image_stripsAndLaunchesShareChooser() throws Exception {
        makeFileProviderUsable();
        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", createJpeg()));

        Intent chooser = awaitStartedActivity(activity);

        assertNotNull("Expected share chooser; toast was: " + ShadowToast.getTextOfLatestToast()
                        + loggedErrors(),
                chooser);
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent share = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        assertNotNull(share);
        assertEquals(Intent.ACTION_SEND, share.getAction());
        assertEquals("image/*", share.getType());
        assertTrue((share.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        Uri cleaned = share.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        assertNotNull(cleaned);
        assertEquals("content", cleaned.getScheme());
        assertEquals("the share sheet opens with what was removed",
                app.getString(R.string.clean_summary_nothing_found), ShadowToast.getTextOfLatestToast());
        assertFalse(AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());
    }

    @Test
    public void aSuccessfulShare_deletesTheCopiesOfTheOriginals() throws Exception {
        makeFileProviderUsable();
        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", createJpeg()));

        assertNotNull(awaitStartedActivity(activity));

        // Only the cleaned file is shared; the snapshot still holds the original's metadata.
        awaitMain(() -> inboundSnapshots().length == 0);
        assertFalse(activity.isFinishing());
    }

    @Test
    public void sendMultiple_images_launchesMultipleShareChooser() throws Exception {
        makeFileProviderUsable();
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(createJpeg());
        uris.add(createJpeg());
        ShareHandlerActivity activity = launch(sendMultipleIntent("image/*", uris));

        Intent chooser = awaitStartedActivity(activity);

        assertNotNull("Expected share chooser; toast was: " + ShadowToast.getTextOfLatestToast()
                        + loggedErrors(),
                chooser);
        Intent share = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        assertNotNull(share);
        assertEquals(Intent.ACTION_SEND_MULTIPLE, share.getAction());
        assertEquals("image/*", share.getType());
        ArrayList<Uri> cleaned = share.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
        assertNotNull(cleaned);
        assertEquals(2, cleaned.size());
        assertEquals(2, share.getClipData().getItemCount());
    }

    @Test
    public void send_nonImageBytes_finishesWithUnsupportedMediaError() throws Exception {
        File garbage = File.createTempFile("share_bad_", ".jpg", sourceDir());
        sourceFiles.add(garbage);
        try (FileOutputStream fos = new FileOutputStream(garbage)) {
            fos.write("definitely not a jpeg".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        ShareHandlerActivity activity = launch(sendIntent("image/jpeg", TestShareProvider.share(garbage)));

        Intent started = awaitStartedActivity(activity);

        assertNull("Unexpected share chooser" + loggedErrors(), started);
        assertFinishedWithError(activity, R.string.share_error_unsupported_media);
        assertFalse(AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());
    }

    @Test
    public void restoredWhileProcessing_finishesWithInterruptedError() {
        Bundle saved = new Bundle();
        saved.putBoolean("processing_active", true);
        controller = Robolectric.buildActivity(ShareHandlerActivity.class,
                sendIntent("image/jpeg", Uri.parse("content://x/y")));
        controller.create(saved);

        assertFinishedWithError(controller.get(), R.string.share_error_interrupted);
    }

    @Test
    public void restoredAfterShareLaunched_finishesSilently() {
        ShadowToast.reset();
        Bundle saved = new Bundle();
        saved.putBoolean("sharing_initiated", true);
        controller = Robolectric.buildActivity(ShareHandlerActivity.class,
                sendIntent("image/jpeg", Uri.parse("content://x/y")));
        controller.create(saved);

        assertTrue(controller.get().isFinishing());
        assertNull(ShadowToast.getTextOfLatestToast());
    }

    @Test
    public void snapshotSuffix_keepsTheSharedItemsOwnFormat() {
        assertEquals(".png", InboundSnapshots.suffixFor("image/png", "shot.png"));
        assertEquals(".webp", InboundSnapshots.suffixFor("image/webp", null));
        assertEquals(".heic", InboundSnapshots.suffixFor("image/heic", "IMG_1.HEIC"));
        assertEquals(".avif", InboundSnapshots.suffixFor("image/avif", null));
        assertEquals(".avif", InboundSnapshots.suffixFor(null, "photo.AVIF"));
        assertEquals(".gif", InboundSnapshots.suffixFor("image/gif", null));
        assertEquals(".jpg", InboundSnapshots.suffixFor("image/jpeg", "a.png"));
        assertEquals(".mov", InboundSnapshots.suffixFor("video/quicktime", null));
        assertEquals(".webm", InboundSnapshots.suffixFor("video/webm", null));
        // No type: the name decides, so an untyped video is not handed to the image decoder.
        assertEquals(".png", InboundSnapshots.suffixFor(null, "Screenshot.PNG"));
        assertEquals(".jpg", InboundSnapshots.suffixFor(null, "photo.jpeg"));
        assertEquals(".mkv", InboundSnapshots.suffixFor("application/octet-stream", "clip.mkv"));
        // An unfamiliar type keeps to its kind; nothing usable at all is left to the decoders.
        assertEquals(".jpg", InboundSnapshots.suffixFor("image/x-unknown", "picture"));
        assertEquals(".mp4", InboundSnapshots.suffixFor("video/x-unknown", null));
        assertEquals(".bin", InboundSnapshots.suffixFor(null, null));
    }
}
