package com.doubleangels.redact.ui;

import static com.doubleangels.redact.TestWaits.awaitMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Looper;

import androidx.arch.core.executor.testing.InstantTaskExecutorRule;
import androidx.lifecycle.SavedStateHandle;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.FakeMediaStoreProvider;
import com.doubleangels.redact.R;
import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.notifications.ProcessingForegroundService;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Batches that really succeed (images are written through the fake MediaStore). */
@RunWith(RobolectricTestRunner.class)
public class MainViewModelSuccessFlowTest {

    @Rule
    public InstantTaskExecutorRule instantTaskExecutorRule = new InstantTaskExecutorRule();

    private Application app;
    private MainViewModel vm;
    private final List<File> files = new ArrayList<>();

    @Before
    public void setUp() {
        AppProcessingScope.resetForTests();
        app = RuntimeEnvironment.getApplication();
        FakeMediaStoreProvider.install(app);
        AppPreferences.setStrictClean(app, true);
        vm = new MainViewModel(app, new SavedStateHandle());
    }

    @After
    public void tearDown() {
        setShareSessions(0);
        FakeMediaStoreProvider.reset();
        AppProcessingScope.resetForTests();
        for (File f : files) {
            f.delete();
        }
    }

    private MediaItem jpeg(String name) throws IOException {
        File f = File.createTempFile("vm_", ".jpg", app.getFilesDir());
        files.add(f);
        Bitmap bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(f)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
        }
        return new MediaItem(Uri.fromFile(f), false, name);
    }

    private static MediaItem missing(String name) {
        return new MediaItem(Uri.fromFile(new File("/nonexistent/" + name)), false, name);
    }

    private static void setShareSessions(int count) {
        AppProcessingScope.get(RuntimeEnvironment.getApplication()).activeSharesForTests().set(count);
    }

    // ---- clean ------------------------------------------------------------------------------------

    @Test
    public void cleaning_realImages_succeedsAndRemembersTheSources() throws Exception {
        MediaItem a = jpeg("a.jpg");
        MediaItem b = jpeg("b.jpg");

        vm.startCleaning(Arrays.asList(a, b));
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(2), vm.getCleanProcessedItemCount().getValue());
        assertEquals(Integer.valueOf(2), vm.getCleanBatchTotalCount().getValue());
        assertEquals(Arrays.asList(a.uri(), b.uri()), vm.getCleanSucceededSources());
        assertEquals(2, FakeMediaStoreProvider.entries().size());
        assertTrue(vm.getCleanProgressMessage().getValue() != null);
        com.doubleangels.redact.stats.StatsSnapshot stats =
                com.doubleangels.redact.stats.StatsStore.snapshot(app);
        assertEquals(2, stats.imagesCleaned);
        assertEquals(0, stats.sharedIn);
    }

    @Test
    public void succeededSources_areHandedOutOnlyOnce() throws Exception {
        MediaItem a = jpeg("a.jpg");
        vm.startCleaning(Arrays.asList(a));
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Arrays.asList(a.uri()), vm.takeCleanSucceededSources());
        assertTrue("a second request (e.g. a re-delivered COMPLETED) must find nothing",
                vm.takeCleanSucceededSources().isEmpty());
        assertTrue(vm.getCleanSucceededSources().isEmpty());
    }

    @Test
    public void cleaning_aMixedBatch_reportsPartialSuccess() throws Exception {
        vm.startCleaning(Arrays.asList(jpeg("a.jpg"), missing("b.jpg")));
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(1), vm.getCleanProcessedItemCount().getValue());
        assertEquals(Integer.valueOf(2), vm.getCleanBatchTotalCount().getValue());
        // Only the file that was cleaned counts towards the statistics.
        assertEquals(1, com.doubleangels.redact.stats.StatsStore.snapshot(app).filesCleaned());
    }

    @Test
    public void cleaning_cancelledByTheProcessor_endsAsCancelled() throws Exception {
        List<MediaItem> items = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            items.add(jpeg("p" + i + ".jpg"));
        }

        vm.startCleaning(items);
        AppProcessingScope.get(app).mediaProcessor().cancel();
        awaitMain(() -> {
            MainViewModel.ProcessingState state = vm.getCleanProcessingState().getValue();
            return state == MainViewModel.ProcessingState.CANCELLED
                    || state == MainViewModel.ProcessingState.COMPLETED;
        });

        assertFalse(vm.isProcessingActive() && vm.getCleanProcessingState().getValue()
                == MainViewModel.ProcessingState.PROCESSING);
    }

    @Test
    public void cleaning_isRefusedWhileASharIsBeingProcessed() {
        setShareSessions(1);
        vm.startCleaning(Arrays.asList(missing("a.jpg")));
        assertEquals(app.getString(R.string.status_already_processing), vm.getCleanProgressMessage().getValue());
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
    }

    // ---- convert ----------------------------------------------------------------------------------

    @Test
    public void converting_realImages_reportsEverythingConverted() throws Exception {
        vm.startConversion(Arrays.asList(jpeg("a.jpg"), jpeg("b.jpg")), 1, 1, Bitmap.CompressFormat.PNG);

        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(2), vm.getConvertProcessedItemCount().getValue());
        assertEquals(app.getString(R.string.convert_done_all, 2), vm.getConvertProgressMessage().getValue());
        assertEquals(2, FakeMediaStoreProvider.entries().size());
        for (FakeMediaStoreProvider.Entry e : FakeMediaStoreProvider.entries().values()) {
            assertEquals("image/png", e.mimeType());
        }
    }

    @Test
    public void converting_aMixedBatch_reportsPartialSuccess() throws Exception {
        vm.startConversion(Arrays.asList(jpeg("a.jpg"), missing("b.jpg")), 2, 2, Bitmap.CompressFormat.WEBP);

        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(1), vm.getConvertProcessedItemCount().getValue());
        assertEquals(app.getString(R.string.convert_done_partial, 1, 1), vm.getConvertProgressMessage().getValue());
        assertEquals(1, com.doubleangels.redact.stats.StatsStore.snapshot(app).converted);
    }

    @Test
    public void converting_isRefusedWhileASharIsBeingProcessed() {
        setShareSessions(1);
        vm.startConversion(Arrays.asList(missing("a.jpg")), 0, 0, Bitmap.CompressFormat.JPEG);
        assertEquals(app.getString(R.string.status_already_processing), vm.getConvertProgressMessage().getValue());
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getConvertProcessingState().getValue());
    }

    @Test
    public void converting_whenTheForegroundServiceTimesOut_endsCancelledInsteadOfStayingBusy() throws Exception {
        // Hold the single convert worker so the timeout lands before the loop starts.
        CountDownLatch release = new CountDownLatch(1);
        AppProcessingScope.get(app).convertExecutor().execute(() -> {
            try {
                release.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        vm.startConversion(Arrays.asList(jpeg("a.jpg"), jpeg("b.jpg"), jpeg("c.jpg")), 1, 1, Bitmap.CompressFormat.PNG);
        assertEquals(MainViewModel.ProcessingState.PROCESSING, vm.getConvertProcessingState().getValue());

        ServiceController<ProcessingForegroundService> service =
                Robolectric.buildService(ProcessingForegroundService.class).create();
        service.get().onTimeout(1, 0);
        release.countDown();

        awaitMain(() -> vm.getConvertProcessingState().getValue() != MainViewModel.ProcessingState.PROCESSING);
        assertEquals(MainViewModel.ProcessingState.CANCELLED, vm.getConvertProcessingState().getValue());
        assertEquals(app.getString(R.string.status_processing_cancelled), vm.getConvertProgressMessage().getValue());
        assertFalse(AppProcessingScope.get(app).convertInProgress().get());
        assertFalse("the batch must not run after the timeout", vm.isProcessingActive());
        assertTrue(FakeMediaStoreProvider.entries().isEmpty());

        // A later batch is not affected by the earlier timeout.
        vm.startConversion(Arrays.asList(jpeg("d.jpg")), 1, 1, Bitmap.CompressFormat.PNG);
        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        assertEquals(Integer.valueOf(1), vm.getConvertProcessedItemCount().getValue());
    }

    @Test
    public void converting_cancelledPartWay_endsCancelled() throws Exception {
        List<MediaItem> items = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            items.add(jpeg("c" + i + ".jpg"));
        }

        vm.startConversion(items, 1, 1, Bitmap.CompressFormat.PNG);
        vm.cancelConversion();
        awaitMain(() -> !AppProcessingScope.get(app).convertInProgress().get());
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(MainViewModel.ProcessingState.CANCELLED, vm.getConvertProcessingState().getValue());
    }

    @Test
    public void converting_cancelledAfterAFile_keepsWhatItSaved_andReportsItOnceStopped() throws Exception {
        List<MediaItem> items = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            items.add(jpeg("k" + i + ".jpg"));
        }
        List<MainViewModel.ProcessingState> seen = new ArrayList<>();
        vm.getConvertProcessingState().observeForever(seen::add);

        vm.startConversion(items, 1, 1, Bitmap.CompressFormat.PNG);
        awaitMain(() -> !vm.getConvertOutputs().isEmpty());
        vm.cancelConversion();
        int cancelledAt = seen.size();
        awaitMain(() -> seen.size() > cancelledAt);

        assertEquals(MainViewModel.ProcessingState.CANCELLED, seen.get(seen.size() - 1));
        assertFalse(vm.getConvertOutputs().isEmpty());

        // The next run starts from nothing.
        vm.startConversion(Arrays.asList(missing("x.jpg")), 1, 1, Bitmap.CompressFormat.PNG);
        assertTrue(vm.getConvertOutputs().isEmpty());
        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        assertTrue(vm.getConvertOutputs().isEmpty());
    }
}
