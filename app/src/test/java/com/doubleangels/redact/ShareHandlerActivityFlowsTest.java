package com.doubleangels.redact;

import static com.doubleangels.redact.TestWaits.awaitMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import androidx.appcompat.app.AlertDialog;

import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.metadata.MetadataStripper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowToast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Share-sheet flows that do not need a FileProvider URI, so they also run on Windows hosts: new
 * intents, state restore, cancel, chooser results, delayed cleanup and content-URI snapshots.
 */
@SuppressWarnings("deprecation")
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class ShareHandlerActivityFlowsTest {

    /** Serves one JPEG (or video-typed file) over content:// for the inbound snapshot path. */
    public static class TestMediaProvider extends ContentProvider {
        static File file;
        static String type = "image/jpeg";

        @Override
        public boolean onCreate() {
            return true;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
            return null;
        }

        @Override
        public String getType(Uri uri) {
            return type;
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            return null;
        }

        @Override
        public int delete(Uri uri, String selection, String[] args) {
            return 0;
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] args) {
            return 0;
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
    }

    private static final String AUTHORITY = "com.example.test.media";

    private Application app;
    private ActivityController<ShareHandlerActivity> controller;
    private final List<File> files = new ArrayList<>();

    @Before
    public void setUp() {
        AppProcessingScope.resetForTests();
        app = RuntimeEnvironment.getApplication();
        AppPreferences.setShareConfirmBeforeStrip(app, true);
        TestShareProvider.install(app);
        // The fixture provider below stands for another app's, as the package manager knows it.
        TestShareProvider.register(app, AUTHORITY);
    }

    @After
    public void tearDown() {
        if (controller != null) {
            try {
                controller.pause().stop().destroy();
            } catch (RuntimeException ignored) {
                // already destroyed by the test
            }
        }
        for (CountDownLatch held : HeldStripper.release) {
            held.countDown();
        }
        for (File f : files) {
            f.delete();
        }
        File[] inbound = app.getCacheDir().listFiles((d, n) -> n.startsWith("inbound_"));
        if (inbound != null) {
            for (File f : inbound) {
                f.delete();
            }
        }
        ShareHandlerActivity.stripperFactory = MetadataStripper::new;
        AppProcessingScope.resetForTests();
    }

    // ---- helpers ------------------------------------------------------------------------------

    private ShareHandlerActivity launch(Intent intent) {
        controller = Robolectric.buildActivity(ShareHandlerActivity.class, intent).setup();
        awaitPreparation(controller.get());
        return controller.get();
    }

    /** Launches, agrees to the question and stops as the clean begins, with the copies still there. */
    private ShareHandlerActivity launchIntoClean(Intent intent) throws InterruptedException {
        HeldStripper.hold(1);
        ShareHandlerActivity activity = launch(intent);
        assertEquals("nothing is copied before the question", 0, inboundSnapshots().length);
        agreeAndAwaitClean(0);
        return activity;
    }

    private static void agreeAndAwaitClean(int clean) throws InterruptedException {
        agree();
        awaitMain(() -> HeldStripper.entered[clean].getCount() == 0);
    }

    private static void agree() {
        ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
    }

    /**
     * Shared items are checked and copied on background threads, each handing over to the main
     * thread; wait until the last of them has finished and its follow-up has run.
     */
    static void awaitPreparation(ShareHandlerActivity activity) {
        try {
            Thread last = null;
            for (int i = 0; i < 5; i++) {
                Thread thread = field(activity, "processingThread");
                if (thread == null || (thread == last && !thread.isAlive())) {
                    break;
                }
                thread.join(20_000);
                idle();
                last = thread;
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static Intent send(String type, Uri stream) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_STREAM, stream);
        return intent;
    }

    /**
     * Source files live in shared storage, outside the app's own directories, as real inbound
     * files would. They reach the activity through {@link TestShareProvider}, since file:// is
     * refused.
     */
    private File sourceDir() {
        File dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        dir.mkdirs();
        return dir;
    }

    private File jpeg() throws IOException {
        File f = File.createTempFile("flow_", ".jpg", sourceDir());
        files.add(f);
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(f)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
        }
        return f;
    }

    private File[] inboundSnapshots() {
        File[] found = app.getCacheDir().listFiles((d, n) -> n.startsWith("inbound_"));
        return found != null ? found : new File[0];
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    // ---- onNewIntent --------------------------------------------------------------------------

    @Test
    public void newIntent_replacesTheShareInFlight() throws Exception {
        ShareHandlerActivity activity = launchIntoClean(send("image/jpeg", TestShareProvider.share(jpeg())));
        assertEquals(1, inboundSnapshots().length);

        controller.newIntent(send("image/jpeg", TestShareProvider.share(jpeg())));
        idle();

        assertFalse(activity.isFinishing());
        assertNotNull(ShadowDialog.getLatestDialog());
        awaitMain(() -> inboundSnapshots().length == 0);
        assertFalse(AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());
    }

    /** Holds the first cleans of the test until released, one latch each, then cleans as usual. */
    private static final class HeldStripper extends MetadataStripper {
        static final AtomicInteger calls = new AtomicInteger();
        static CountDownLatch[] entered = {};
        static CountDownLatch[] release = {};

        static void hold(int cleans) {
            calls.set(0);
            entered = new CountDownLatch[cleans];
            release = new CountDownLatch[cleans];
            for (int i = 0; i < cleans; i++) {
                entered[i] = new CountDownLatch(1);
                release[i] = new CountDownLatch(1);
            }
            ShareHandlerActivity.stripperFactory = HeldStripper::new;
        }

        HeldStripper(android.content.Context context) {
            super(context);
        }

        @Override
        public com.doubleangels.redact.metadata.CleanResult cleanForSharing(
                Uri sourceUri, String originalFilename, boolean isVideo) {
            int call = calls.getAndIncrement();
            if (call < entered.length) {
                entered[call].countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        release[call].await();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return super.cleanForSharing(sourceUri, originalFilename, isVideo);
        }
    }

    @Test
    public void newIntent_duringTheClean_leavesTheNewShareRunning() throws Exception {
        FileProviderTestSupport.makeUsable(app);
        HeldStripper.hold(2);
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        agreeAndAwaitClean(0);
        Thread firstWorker = field(activity, "processingThread");
        List<File> firstSnapshots = Arrays.asList(inboundSnapshots());

        controller.newIntent(send("image/jpeg", TestShareProvider.share(jpeg())));
        idle();
        awaitPreparation(activity);
        agreeAndAwaitClean(1);
        List<File> secondSnapshots = new ArrayList<>(Arrays.asList(inboundSnapshots()));
        secondSnapshots.removeAll(firstSnapshots);
        assertEquals(1, secondSnapshots.size());

        // The first share's clean finishes after the second share took over.
        HeldStripper.release[0].countDown();
        firstWorker.join(20_000);
        idle();
        ShadowLooper.idleMainLooper();

        assertFalse(activity.isFinishing());
        assertTrue(secondSnapshots.get(0).exists());

        HeldStripper.release[1].countDown();
        awaitMain(() -> {
            idle();
            return shadowOf(activity).peekNextStartedActivityForResult() != null;
        });
        assertEquals(Intent.ACTION_CHOOSER,
                shadowOf(activity).peekNextStartedActivityForResult().intent.getAction());
        assertFalse(activity.isFinishing());
        awaitMain(() -> inboundSnapshots().length == 0);
    }

    /**
     * A file:// path on shared storage is refused like any other: Redact can read media there
     * that the sender may have no permission for.
     */
    @Test
    public void inboundFileUri_onSharedStorage_isRejected() throws IOException {
        ShareHandlerActivity activity = launch(send("image/jpeg", Uri.fromFile(jpeg())));
        idle();

        assertTrue(activity.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void inboundFileUri_insideTheAppsPrivateStorage_isRejected() throws IOException {
        File secret = File.createTempFile("secret_", ".jpg", app.getFilesDir());
        files.add(secret);

        ShareHandlerActivity activity = launch(send("image/jpeg", Uri.fromFile(secret)));
        idle();

        assertTrue(activity.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void inboundFileUri_insideTheAppsExternalFolders_isRejected() throws IOException {
        // Android/data/<package> holds working copies of unredacted videos while they transcode.
        File externalCache = app.getExternalCacheDir();
        externalCache.mkdirs();
        File cached = File.createTempFile("transcode_", ".mp4", externalCache);
        files.add(cached);
        File externalFiles = app.getExternalFilesDir(null);
        externalFiles.mkdirs();
        File kept = File.createTempFile("kept_", ".jpg", externalFiles);
        files.add(kept);

        ShareHandlerActivity first = launch(send("video/mp4", Uri.fromFile(cached)));
        idle();
        assertTrue(first.isFinishing());
        assertEquals(0, inboundSnapshots().length);
        controller.pause().stop().destroy();

        ShareHandlerActivity second = launch(send("image/jpeg", Uri.fromFile(kept)));
        idle();
        assertTrue(second.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void inboundContentUri_fromTheAppsOwnFileProvider_isRejected() {
        Uri own = Uri.parse("content://" + app.getPackageName() + ".fileprovider/converted/a.jpg");

        ShareHandlerActivity activity = launch(send("image/jpeg", own));
        idle();

        assertTrue(activity.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    /**
     * Android drops a {@code userId@} prefix from an authority before it finds the provider, so
     * {@code 0@<package>.fileprovider} opens Redact's own FileProvider (Robolectric's resolver does
     * the same). The test provider stands in for it, serving a file the sender should not reach.
     */
    @Test
    public void inboundContentUri_fromTheAppsOwnFileProvider_withAUserIdPrefix_isRejected() throws IOException {
        TestMediaProvider.file = jpeg();
        TestMediaProvider.type = "image/jpeg";
        Robolectric.setupContentProvider(TestMediaProvider.class, app.getPackageName() + ".fileprovider");
        Uri own = Uri.parse("content://0@" + app.getPackageName() + ".fileprovider/processed/a.jpg");

        ShareHandlerActivity activity = launch(send("image/jpeg", own));
        idle();
        assertTrue(activity.isFinishing());
        assertEquals(0, inboundSnapshots().length);
        controller.pause().stop().destroy();

        Intent multiple = new Intent(Intent.ACTION_SEND_MULTIPLE);
        multiple.setType("image/*");
        multiple.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(Arrays.asList(own)));
        ShareHandlerActivity second = launch(multiple);
        idle();
        assertTrue(second.isFinishing());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void newIntent_withUnsupportedAction_finishesWithAnError() {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(new File("/nope/x.jpg"))));

        controller.newIntent(new Intent(Intent.ACTION_VIEW));
        idle();

        assertTrue(activity.isFinishing());
        assertEquals(app.getString(R.string.share_error_unsupported_action), ShadowToast.getTextOfLatestToast());
    }

    // ---- state restore -------------------------------------------------------------------------

    @Test
    public void saveInstanceState_recordsTheSharingFlags() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        setField(activity, "sharingInitiated", true);
        setField(activity, "processingActive", true);

        Bundle out = new Bundle();
        controller.saveInstanceState(out);

        assertTrue(out.getBoolean("sharing_initiated"));
        assertTrue(out.getBoolean("processing_active"));
    }

    // ---- confirm / cancel ---------------------------------------------------------------------

    @Test
    public void confirming_startsProcessing_andCancellingTheProgressDialogStopsIt() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
        confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();

        AlertDialog progress = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(progress);
        progress.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
        idle();

        assertTrue(activity.isFinishing());
        assertEquals(app.getString(R.string.status_processing_cancelled), ShadowToast.getTextOfLatestToast());
        awaitMain(() -> !AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning());
    }

    @Test
    public void confirming_andFinishing_countsTheFileAndTheShare() throws Exception {
        FileProviderTestSupport.makeUsable(app);
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();

        awaitMain(() -> {
            idle();
            return shadowOf(activity).peekNextStartedActivityForResult() != null;
        });

        com.doubleangels.redact.stats.StatsSnapshot stats = com.doubleangels.redact.stats.StatsStore.snapshot(app);
        assertEquals(1, stats.imagesCleaned);
        assertEquals(1, stats.sharedIn);
        assertEquals(1, stats.shares);
    }

    @Test
    public void aSharedFileThatCannotBeCleaned_isNotCounted() throws Exception {
        FileProviderTestSupport.makeUsable(app);
        File broken = File.createTempFile("broken_", ".jpg", sourceDir());
        files.add(broken);
        try (FileOutputStream out = new FileOutputStream(broken)) {
            out.write(new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2, 3, 4, 5, 6, 7, 8});
        }

        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(broken)));
        android.app.Dialog dialog = ShadowDialog.getLatestDialog();
        if (dialog instanceof AlertDialog && dialog.isShowing()
                && ((AlertDialog) dialog).getButton(DialogInterface.BUTTON_POSITIVE) != null) {
            ((AlertDialog) dialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            idle();
        }
        awaitMain(() -> {
            idle();
            return !AppProcessingScope.get(RuntimeEnvironment.getApplication()).isShareRunning();
        });
        idle();

        assertTrue(com.doubleangels.redact.stats.StatsStore.snapshot(app).isEmpty());
        assertEquals(null, shadowOf(activity).peekNextStartedActivityForResult());
    }

    @Test
    public void cancelShareProcessing_cleansUpAndFinishes() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));

        call(activity, "cancelShareProcessing", new Class<?>[0]);
        idle();

        assertTrue(activity.isFinishing());
        awaitMain(() -> inboundSnapshots().length == 0);
    }

    // ---- building the share intents ---------------------------------------------------------------

    @Test
    public void shareCleanFile_buildsAChooserForASingleImageOrVideo() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        Uri cleaned = Uri.fromFile(new File("/cache/processed/abc123.jpg"));

        call(activity, "shareCleanFile", new Class<?>[] {boolean.class, Uri.class}, false, cleaned);
        ShadowActivity.IntentForResult launched = shadowOf(activity).peekNextStartedActivityForResult();
        assertNotNull(launched);
        assertEquals(Intent.ACTION_CHOOSER, launched.intent.getAction());
        Intent inner = launched.intent.<Intent>getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals(Intent.ACTION_SEND, inner.getAction());
        assertEquals("image/*", inner.getType());
        assertEquals(cleaned, inner.<Uri>getParcelableExtra(Intent.EXTRA_STREAM));
        assertTrue((inner.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);

        shadowOf(activity).getNextStartedActivityForResult();
        call(activity, "shareCleanFile", new Class<?>[] {boolean.class, Uri.class}, true, cleaned);
        Intent video = shadowOf(activity).peekNextStartedActivityForResult().intent
                .<Intent>getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals("video/*", video.getType());
    }

    @Test
    public void shareCleanFile_withoutAFile_finishesWithAnError() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));

        call(activity, "shareCleanFile", new Class<?>[] {boolean.class, Uri.class}, false, null);

        assertEquals(app.getString(R.string.share_error_failed_get_cleaned_file),
                ShadowToast.getTextOfLatestToast());
        assertTrue(activity.isFinishing());
    }

    @Test
    public void shareCleanFiles_picksTheMimeTypeFromTheContent() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(Uri.fromFile(new File("/cache/processed/a.jpg")));
        uris.add(Uri.fromFile(new File("/cache/processed/b.jpg")));
        Class<?>[] types = {boolean.class, boolean.class, ArrayList.class};

        boolean[][] cases = {{false, true}, {true, false}, {true, true}};
        String[] expected = {"image/*", "video/*", "*/*"};
        for (int i = 0; i < cases.length; i++) {
            call(activity, "shareCleanFiles", types, cases[i][0], cases[i][1], uris);
            ShadowActivity.IntentForResult launched = shadowOf(activity).getNextStartedActivityForResult();
            assertNotNull(launched);
            Intent inner = launched.intent.<Intent>getParcelableExtra(Intent.EXTRA_INTENT);
            assertEquals(Intent.ACTION_SEND_MULTIPLE, inner.getAction());
            assertEquals(expected[i], inner.getType());
            assertEquals(2, inner.<Uri>getParcelableArrayListExtra(Intent.EXTRA_STREAM).size());
            assertEquals(2, inner.getClipData().getItemCount());
        }
    }

    @Test
    public void shareCleanFiles_withNothing_finishesWithAnError() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));

        call(activity, "shareCleanFiles", new Class<?>[] {boolean.class, boolean.class, ArrayList.class},
                false, true, new ArrayList<Uri>());

        assertEquals(app.getString(R.string.share_error_failed_get_cleaned_files),
                ShadowToast.getTextOfLatestToast());
        assertTrue(activity.isFinishing());
    }

    // ---- chooser results + delayed cleanup -----------------------------------------------------------

    private File addProcessedFile(ShareHandlerActivity activity) throws Exception {
        File dir = new File(app.getCacheDir(), "processed");
        dir.mkdirs();
        File processed = new File(dir, "shared_" + System.nanoTime() + ".jpg");
        try (FileOutputStream out = new FileOutputStream(processed)) {
            out.write(new byte[64]);
        }
        files.add(processed);
        List<File> list = field(activity, "processedFiles");
        list.add(processed);
        List<String> names = field(activity, "processedDisplayNames");
        names.add(processed.getName());
        return processed;
    }

    @Test
    public void chooserCancelled_stillKeepsFilesForTheGracePeriod() throws Exception {
        // The chooser forwards the chosen app's result, which is RESULT_CANCELED for most apps
        // even after something was shared, so it must not delete what that app is reading.
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        File processed = addProcessedFile(activity);
        Uri cleaned = Uri.fromFile(processed);
        call(activity, "shareCleanFile", new Class<?>[] {boolean.class, Uri.class}, false, cleaned);
        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();

        shadow.receiveResult(launched.intent, Activity.RESULT_CANCELED, null);
        idle();

        assertTrue(activity.isFinishing());
        assertTrue("Files stay until the target app has read them", processed.exists());
        ShadowLooper.idleMainLooper(61, java.util.concurrent.TimeUnit.MINUTES);
        awaitMain(() -> !processed.exists());
    }

    @Test
    public void chooserCompleted_deletesProcessedFilesAfterTheGracePeriod() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        File processed = addProcessedFile(activity);
        call(activity, "shareCleanFile", new Class<?>[] {boolean.class, Uri.class}, false, Uri.fromFile(processed));
        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();

        shadow.receiveResult(launched.intent, Activity.RESULT_OK, new Intent());
        idle();
        assertTrue("Files stay until the target app has read them", processed.exists());
        ShadowLooper.idleMainLooper(61, java.util.concurrent.TimeUnit.MINUTES);

        awaitMain(() -> !processed.exists());
        assertTrue(activity.isFinishing());
    }

    @Test
    public void destroyingAfterSharing_schedulesTheDelayedCleanup() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        File processed = addProcessedFile(activity);
        setField(activity, "sharingInitiated", true);
        activity.finish();

        controller.pause().stop().destroy();
        ShadowLooper.idleMainLooper(61, java.util.concurrent.TimeUnit.MINUTES);

        awaitMain(() -> !processed.exists());
    }

    @Test
    public void destroyingWithoutSharing_deletesProcessedFilesImmediately() throws Exception {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(jpeg())));
        File processed = addProcessedFile(activity);
        activity.finish();

        controller.pause().stop().destroy();

        awaitMain(() -> !processed.exists());
    }

    // ---- inbound URIs ----------------------------------------------------------------------------------

    @Test
    public void contentUri_isCopiedIntoTheCache() throws Exception {
        Robolectric.setupContentProvider(TestMediaProvider.class, AUTHORITY);
        TestMediaProvider.file = jpeg();
        TestMediaProvider.type = "image/jpeg";

        launchIntoClean(send("image/jpeg", Uri.parse("content://" + AUTHORITY + "/photo/1")));

        File[] snapshots = inboundSnapshots();
        assertEquals(1, snapshots.length);
        assertTrue(snapshots[0].getName().endsWith(".jpg"));
        assertTrue(snapshots[0].length() > 0);
    }

    @Test
    public void videoContentUri_getsAnMp4Suffix() throws Exception {
        Robolectric.setupContentProvider(TestMediaProvider.class, AUTHORITY);
        TestMediaProvider.file = jpeg();
        TestMediaProvider.type = "video/mp4";

        launchIntoClean(send("video/mp4", Uri.parse("content://" + AUTHORITY + "/clip/1")));

        File[] snapshots = inboundSnapshots();
        assertEquals(1, snapshots.length);
        assertTrue(snapshots[0].getName().endsWith(".mp4"));
    }

    @Test
    public void unknownContentType_getsABinSuffix() throws Exception {
        Robolectric.setupContentProvider(TestMediaProvider.class, AUTHORITY);
        TestMediaProvider.file = jpeg();
        TestMediaProvider.type = "application/octet-stream";

        launchIntoClean(send("*/*", Uri.parse("content://" + AUTHORITY + "/blob/1")));

        File[] snapshots = inboundSnapshots();
        assertEquals(1, snapshots.length);
        assertTrue(snapshots[0].getName().endsWith(".bin"));
    }

    @Test
    public void fileUris_mapTheirExtensionToASnapshotSuffix() throws Exception {
        File mp4 = File.createTempFile("clip_", ".MOV", sourceDir());
        files.add(mp4);
        File bin = File.createTempFile("blob_", ".dat", sourceDir());
        files.add(bin);
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(TestShareProvider.share(mp4));
        uris.add(TestShareProvider.share(bin));
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
        intent.setType("*/*");
        intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);

        launchIntoClean(intent);

        List<String> suffixes = new ArrayList<>();
        for (File f : inboundSnapshots()) {
            suffixes.add(f.getName().substring(f.getName().lastIndexOf('.')));
        }
        assertTrue("a video keeps its own container", suffixes.contains(".mov"));
        assertTrue(suffixes.contains(".bin"));
    }

    @Test
    public void unreadableInboundFile_isDroppedAndTheShareFails() {
        ShareHandlerActivity activity = launch(send("image/jpeg", TestShareProvider.share(new File("/nonexistent/photo.jpg"))));
        agree();
        awaitPreparation(activity);

        assertTrue(activity.isFinishing());
        assertEquals(app.getString(R.string.share_error_failed_receive_media), ShadowToast.getTextOfLatestToast());
        assertEquals(0, inboundSnapshots().length);
    }

    @Test
    public void dataUriFallback_isUsedWhenThereIsNoStreamExtra() throws Exception {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("image/jpeg");
        intent.setData(TestShareProvider.share(jpeg()));

        ShareHandlerActivity activity = launchIntoClean(intent);

        assertFalse(activity.isFinishing());
        assertEquals(1, inboundSnapshots().length);
    }

}
