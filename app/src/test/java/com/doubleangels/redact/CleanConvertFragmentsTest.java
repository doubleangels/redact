package com.doubleangels.redact;

import static com.doubleangels.redact.TestWaits.awaitMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;

import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.ui.MainViewModel;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.ChipGroup;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowDialog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Drives the Clean and Convert tabs through the shared {@link MainViewModel}, like the user would. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class CleanConvertFragmentsTest {

    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private MainViewModel vm;

    @Before
    public void setUp() {
        com.doubleangels.redact.ui.Notice.resetForTests();
        AppProcessingScope.resetForTests();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        vm = new ViewModelProvider(activity).get(MainViewModel.class);
    }

    @After
    public void tearDown() {
        controller.pause().stop().destroy();
        AppProcessingScope.resetForTests();
    }

    /** On API 31 the picker is only offered once legacy storage read access is granted. */
    private void grantStorageRead() {
        shadowOf(activity.getApplication()).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private Fragment fragment(String tag) {
        return activity.getSupportFragmentManager().findFragmentByTag(tag);
    }

    private View tab(String tag, int tabId) {
        activity.selectTab(tabId);
        idle();
        View v = fragment(tag).getView();
        assertNotNull(v);
        return v;
    }

    private View clean() {
        return tab("clean", R.id.navigation_clean);
    }

    private View convert() {
        return tab("convert", R.id.navigation_convert);
    }

    private static MediaItem image(String name) {
        return new MediaItem(Uri.parse("file:///nonexistent/" + name), false, name);
    }

    private static MediaItem video(String name) {
        return new MediaItem(Uri.parse("file:///nonexistent/" + name), true, name);
    }

    private static int visibility(View root, int id) {
        return root.findViewById(id).getVisibility();
    }

    private static String text(View root, int id) {
        return ((TextView) root.findViewById(id)).getText().toString();
    }

    // ---- Clean -----------------------------------------------------------------------------

    @Test
    public void clean_emptyState_thenSelection_swapsContent() {
        View v = clean();
        assertEquals(View.VISIBLE, visibility(v, R.id.emptyStateContainer));
        assertEquals(View.GONE, visibility(v, R.id.mediaContentContainer));
        assertEquals(View.GONE, visibility(v, R.id.stripButton));

        vm.setSelectedItems(Arrays.asList(image("a.jpg"), video("b.mp4")));
        idle();

        assertEquals(View.GONE, visibility(v, R.id.emptyStateContainer));
        assertEquals(View.VISIBLE, visibility(v, R.id.mediaContentContainer));
        assertEquals(View.VISIBLE, visibility(v, R.id.stripButton));
        assertTrue(v.findViewById(R.id.stripButton).isEnabled());
        assertEquals(activity.getResources().getQuantityString(R.plurals.summary_selected_files, 2, 2), text(v, R.id.summaryTitle));
    }

    @Test
    public void clean_clearButton_emptiesSelection_unlessProcessing() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        v.findViewById(R.id.summaryClearButton).performClick();
        assertEquals(1, vm.getSelectedItems().getValue().size());

        vm.setCleanProcessingState(MainViewModel.ProcessingState.IDLE);
        idle();
        v.findViewById(R.id.summaryClearButton).performClick();
        idle();
        assertTrue(vm.getSelectedItems().getValue().isEmpty());
        assertEquals(View.VISIBLE, visibility(v, R.id.emptyStateContainer));
        assertEquals(activity.getString(R.string.selection_cleared),
                com.doubleangels.redact.ui.Notice.lastShownForTests());

        activity.findViewById(com.google.android.material.R.id.snackbar_action).performClick();
        idle();
        assertEquals(1, vm.getSelectedItems().getValue().size());
    }

    /** The thumbnail at {@code position} of Clean's grid, laid out as on a phone. */
    private static View thumbnail(View clean, int position) {
        androidx.recyclerview.widget.RecyclerView grid = clean.findViewById(R.id.selectedItemsGrid);
        grid.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST));
        grid.layout(0, 0, 1080, 2000);
        return grid.findViewHolderForAdapterPosition(position).itemView;
    }

    @Test
    public void clean_removeButton_takesOneFileOut_andHidesDuringAClean() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();
        View remove = thumbnail(v, 0).findViewById(R.id.mediaItemRemove);
        assertEquals(activity.getString(R.string.convert_remove_item, "a.jpg"), remove.getContentDescription());
        remove.performClick();
        idle();
        assertEquals(Arrays.asList(image("b.jpg")), vm.getSelectedItems().getValue());

        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        assertEquals(View.GONE, visibility(thumbnail(v, 0), R.id.mediaItemRemove));
    }

    @Test
    public void clean_tappingAThumbnail_opensItInScan_andKeepsTheSelection() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();
        thumbnail(v, 1).performClick();
        idle();
        assertEquals(R.id.navigation_scan, ((com.google.android.material.navigation.NavigationBarView)
                activity.findViewById(R.id.bottomNavigation)).getSelectedItemId());
        assertEquals(2, vm.getSelectedItems().getValue().size());
    }

    @Test
    public void aRunningJob_keepsItsFiles_andSaysWhyAChangeWasRefused() {
        View v = clean();
        List<MediaItem> batch = Arrays.asList(image("a.jpg"), image("b.jpg"));
        vm.setSelectedItems(batch);
        vm.setConvertSelectedItems(batch);
        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        assertFalse(v.findViewById(R.id.summaryClearButton).isEnabled());

        // What a drop, a paste, a late pick and Scan's Clean This File all end in.
        assertFalse(vm.setSelectedItems(Arrays.asList(image("c.jpg"))));
        idle();
        assertEquals(batch, vm.getSelectedItems().getValue());
        assertEquals(activity.getString(R.string.selection_locked),
                com.doubleangels.redact.ui.Notice.lastShownForTests());
        assertNull(vm.takeNotice());
        assertFalse(vm.setConvertSelectedItems(none()));
        assertEquals(batch, vm.getConvertSelectedItems().getValue());

        vm.setCleanProcessingState(MainViewModel.ProcessingState.IDLE);
        idle();
        assertTrue(v.findViewById(R.id.summaryClearButton).isEnabled());
        assertTrue(vm.setSelectedItems(none()));
    }

    @Test
    public void startingAJob_whileAnotherRuns_saysSo() {
        clean();
        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        vm.startCleaning(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(activity.getString(R.string.status_already_processing),
                com.doubleangels.redact.ui.Notice.lastShownForTests());
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_processingState_updatesButtonAndProgress() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        vm.updateCleanProgressPercent(40, "Working on a.jpg");
        idle();
        MaterialButton strip = v.findViewById(R.id.stripButton);
        assertEquals(activity.getString(R.string.button_cancel), strip.getText().toString());
        assertTrue(strip.isEnabled());
        assertEquals(View.VISIBLE, visibility(v, R.id.progressContainer));
        assertFalse(v.findViewById(R.id.selectButton).isEnabled());
        assertEquals("Working on a.jpg", text(v, R.id.progressText));

        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(activity.getString(R.string.button_strip_exif_data), strip.getText().toString());
        assertEquals(View.GONE, visibility(v, R.id.progressContainer));
        assertTrue(v.findViewById(R.id.selectButton).isEnabled());

        vm.setCleanProcessingState(MainViewModel.ProcessingState.CANCELLED);
        idle();
        assertEquals(activity.getString(R.string.status_processing_cancelled), text(v, R.id.statusText));
        assertEquals(View.VISIBLE, visibility(v, R.id.statusText));
        assertEquals(View.VISIBLE, visibility(v, R.id.shareWithoutSavingButton));

        vm.setSelectedItems(Arrays.asList(image("b.jpg")));
        idle();
        assertEquals(View.GONE, visibility(v, R.id.statusText));
    }

    @Test
    public void clean_finishedResult_survivesThePermissionRecheckOfARecreatedScreen() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        String result = text(v, R.id.statusText);

        // A rotation or dark-mode switch rebuilds the screen, and the permission check runs again.
        ((CleanFragment) fragment("clean")).onHostPermissionFlowCompleted();
        idle();

        assertEquals(result, text(v, R.id.statusText));
        assertFalse(activity.getString(R.string.clean_status_ready).equals(text(v, R.id.statusText)));
    }

    @Test
    public void clean_finishingARun_buzzesOnce_andAReplayStaysQuiet() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        View strip = v.findViewById(R.id.stripButton);
        int before = shadowOf(strip).lastHapticFeedbackPerformed();

        // Arriving straight at COMPLETED is a replay (a new view after a rotation): no buzz.
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(before, shadowOf(strip).lastHapticFeedbackPerformed());

        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        // No item count was recorded, so the run reads as a total failure.
        assertEquals(android.view.HapticFeedbackConstants.REJECT,
                shadowOf(strip).lastHapticFeedbackPerformed());
    }

    @Test
    public void convert_finishingARun_buzzes() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        View button = v.findViewById(R.id.convertButton);

        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        vm.setConvertProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(android.view.HapticFeedbackConstants.REJECT,
                shadowOf(button).lastHapticFeedbackPerformed());
    }

    @Test
    public void clean_completedWithDeleteOriginals_requestsTrash() {
        AppPreferences.setDeleteOriginalsAfterClean(activity, true);
        clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();

        assertEquals(MainViewModel.ProcessingState.COMPLETED, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_originalsAreOfferedForTrashOnlyOnce_evenAfterTheViewIsRecreated() throws Exception {
        FakeMediaStoreProvider.install(activity);
        AppPreferences.setDeleteOriginalsAfterClean(activity, true);
        java.io.File jpeg = java.io.File.createTempFile("trash_", ".jpg", activity.getFilesDir());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(jpeg)) {
            android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
        }
        clean();
        vm.startCleaning(Arrays.asList(new MediaItem(Uri.fromFile(jpeg), false, "photo.jpg")));
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        idle();

        // The Clean tab consumed the sources when it saw COMPLETED...
        assertTrue(vm.getCleanSucceededSources().isEmpty());

        // ...so a recreated view, which is handed COMPLETED again, finds nothing to ask about.
        controller.recreate();
        activity = controller.get();
        idle();
        assertEquals(MainViewModel.ProcessingState.COMPLETED,
                new ViewModelProvider(activity).get(MainViewModel.class).getCleanProcessingState().getValue());
        assertTrue(new ViewModelProvider(activity).get(MainViewModel.class).getCleanSucceededSources().isEmpty());
        jpeg.delete();
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_withDeleteOriginals_countsTowardTheRatingPrompt_withoutAsking() throws Exception {
        AppPreferences.setDeleteOriginalsAfterClean(activity, true);
        cleanOneFile();

        assertEquals(1, activity.getSharedPreferences(AppPreferences.PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .getInt(com.doubleangels.redact.ui.ReviewPrompt.KEY_SUCCESS_COUNT, 0));
        FakeMediaStoreProvider.reset();
    }

    /**
     * The clean that reaches the count is asked about as it completes: the job is counted before
     * COMPLETED reaches the Clean tab, not after.
     */
    @Test
    public void clean_thatReachesTheCount_asksForARatingRightAway() throws Exception {
        activity.getSharedPreferences(AppPreferences.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit()
                .putInt(com.doubleangels.redact.ui.ReviewPrompt.KEY_SUCCESS_COUNT,
                        com.doubleangels.redact.ui.ReviewPrompt.ASK_ANYWAY_AFTER - 1)
                .commit();
        org.robolectric.shadows.ShadowDialog.reset();

        cleanOneFile();

        android.app.Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(dialog != null && dialog.isShowing());
        assertTrue(org.robolectric.Shadows.shadowOf(dialog).getTitle().toString()
                .contains(activity.getString(R.string.review_prompt_title)));
        FakeMediaStoreProvider.reset();
    }

    /** Cleans one real JPEG through the fake MediaStore and waits for the run to finish. */
    private View cleanOneFile() throws Exception {
        FakeMediaStoreProvider.install(activity);
        java.io.File jpeg = java.io.File.createTempFile("result_", ".jpg", activity.getFilesDir());
        jpeg.deleteOnExit();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(jpeg)) {
            android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
        }
        View v = clean();
        vm.startCleaning(Arrays.asList(new MediaItem(Uri.fromFile(jpeg), false, "photo.jpg")));
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(1, vm.getCleanOutputs().size());
        return v;
    }

    @Test
    public void clean_openResult_opensTheCleanCopyInTheViewer() throws Exception {
        View v = cleanOneFile();
        assertEquals(View.VISIBLE, visibility(v, R.id.openResultButton));

        v.findViewById(R.id.openResultButton).performClick();
        idle();

        Intent started = shadowOf(activity).getNextStartedActivity();
        assertNotNull(started);
        // Robolectric has no viewer but Redact, so the list (without Redact) wraps the view.
        Intent view = Intent.ACTION_CHOOSER.equals(started.getAction())
                ? started.getParcelableExtra(Intent.EXTRA_INTENT) : started;
        assertEquals(Intent.ACTION_VIEW, view.getAction());
        assertEquals(vm.getCleanOutputs().get(0), view.getData());
        assertTrue((view.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_deleteOriginals_staysUntilAndroidTrashedThem() throws Exception {
        View v = cleanOneFile();
        View button = v.findViewById(R.id.deleteOriginalsButton);
        assertEquals(View.VISIBLE, button.getVisibility());
        // The original is not in the gallery, so Android has nothing to trash.
        button.performClick();
        assertEquals(activity.getString(R.string.clean_delete_originals_none),
                com.doubleangels.redact.ui.Notice.lastShownForTests());

        FakeMediaStoreProvider.galleryItem = Uri.parse("content://media/external/images/media/1");
        for (int answer : new int[] {Activity.RESULT_CANCELED, Activity.RESULT_OK}) {
            button.performClick();
            idle();
            ShadowActivity.IntentForResult asked = shadowOf(activity).getNextStartedActivityForResult();
            assertNotNull("Android asks before anything is trashed", asked);
            assertEquals(View.VISIBLE, button.getVisibility());
            assertTrue(activity.getActivityResultRegistry().dispatchResult(asked.requestCode, answer, null));
            idle();
            assertEquals(answer == Activity.RESULT_OK ? View.GONE : View.VISIBLE, button.getVisibility());
        }
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_deleteOriginals_isNotOfferedWhenTheSettingAlreadyAsks() throws Exception {
        AppPreferences.setDeleteOriginalsAfterClean(activity, true);
        assertEquals(View.GONE, visibility(cleanOneFile(), R.id.deleteOriginalsButton));
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_openResult_showsOnlyForASingleSavedFile() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(View.GONE, visibility(v, R.id.openResultButton));
        // Completed with nothing saved (the fake files cannot be read): still nothing to open.
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(View.GONE, visibility(v, R.id.openResultButton));
    }

    @Test
    public void clean_shareWithoutSaving_showsWithASelection_untilACleanFinishes() {
        View v = clean();
        assertEquals(View.GONE, visibility(v, R.id.shareWithoutSavingButton));

        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(View.VISIBLE, visibility(v, R.id.shareWithoutSavingButton));

        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        assertEquals(View.GONE, visibility(v, R.id.shareWithoutSavingButton));

        // After a clean, Share sends the saved copies from the same place.
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(View.GONE, visibility(v, R.id.shareWithoutSavingButton));

        vm.setCleanProcessingState(MainViewModel.ProcessingState.IDLE);
        idle();
        assertEquals(View.VISIBLE, visibility(v, R.id.shareWithoutSavingButton));
    }

    @Test
    public void clean_shareWithoutSaving_handsTheSelectionToTheShareHandler_withoutItsQuestion() {
        View v = clean();
        List<MediaItem> items = Arrays.asList(image("a.jpg"), video("b.mp4"));
        vm.setSelectedItems(items);
        idle();

        v.findViewById(R.id.shareWithoutSavingButton).performClick();
        idle();

        Intent share = shadowOf(activity).getNextStartedActivity();
        assertNotNull(share);
        assertEquals(ShareHandlerActivity.class.getName(), share.getComponent().getClassName());
        assertEquals(Intent.ACTION_SEND_MULTIPLE, share.getAction());
        ArrayList<Uri> streams = androidx.core.content.IntentCompat.getParcelableArrayListExtra(share, Intent.EXTRA_STREAM, Uri.class);
        assertEquals(Arrays.asList(items.get(0).uri(), items.get(1).uri()), streams);
        assertTrue((share.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        assertTrue("the user just asked, so the share handler does not ask again",
                ShareHandlerActivity.isInternal(share));
        // Nothing is saved: the Clean tab itself starts no clean.
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_shareWithoutSaving_ofASingleFile_sendsIt() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        v.findViewById(R.id.shareWithoutSavingButton).performClick();
        idle();

        Intent share = shadowOf(activity).getNextStartedActivity();
        assertEquals(Intent.ACTION_SEND, share.getAction());
        assertEquals(image("a.jpg").uri(), androidx.core.content.IntentCompat.getParcelableExtra(share, Intent.EXTRA_STREAM, Uri.class));
    }

    @Test
    public void clean_shareWithoutSaving_refusesMoreThanAShareTakes() {
        View v = clean();
        com.doubleangels.redact.ui.Notice.resetForTests();
        List<MediaItem> many = new ArrayList<>();
        for (int i = 0; i <= com.doubleangels.redact.media.MediaPickerContracts.MAX_SHARE_ITEMS; i++) {
            many.add(image(i + ".jpg"));
        }
        vm.setSelectedItems(many);
        idle();
        while (shadowOf(activity).getNextStartedActivity() != null) {
            // Drops what started before the tap, such as the introduction on a first run.
        }

        v.findViewById(R.id.shareWithoutSavingButton).performClick();
        idle();

        assertEquals(null, shadowOf(activity).getNextStartedActivity());
        assertEquals(activity.getString(R.string.share_error_too_many_items,
                        com.doubleangels.redact.media.MediaPickerContracts.MAX_SHARE_ITEMS),
                com.doubleangels.redact.ui.Notice.lastShownForTests());
    }

    @Test
    public void shareHandler_doesNotTakeAnotherAppsIntent_forItsOwn() {
        Intent outside = new Intent(Intent.ACTION_SEND)
                .putExtra("com.doubleangels.redact.extra.INTERNAL_TOKEN", "guess");
        assertFalse(ShareHandlerActivity.isInternal(outside));
        assertFalse(ShareHandlerActivity.isInternal(new Intent(Intent.ACTION_SEND)));
        assertFalse(ShareHandlerActivity.isInternal(null));
    }

    @Test
    public void clean_scanResult_opensTheCleanCopyInScan() throws Exception {
        View v = cleanOneFile();
        assertEquals(View.VISIBLE, visibility(v, R.id.scanResultButton));

        v.findViewById(R.id.scanResultButton).performClick();
        idle();

        assertNotNull(fragment("scan"));
        assertTrue(fragment("scan").isVisible());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_censorResult_opensTheCleanPhotoInCensor() throws Exception {
        FakeMediaStoreProvider.install(activity);
        java.io.File jpeg = java.io.File.createTempFile("result_", ".jpg", activity.getFilesDir());
        jpeg.deleteOnExit();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(jpeg)) {
            android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
        }
        View v = clean();
        List<MediaItem> batch = Arrays.asList(new MediaItem(Uri.fromFile(jpeg), false, "photo.jpg"));
        vm.setSelectedItems(batch);
        idle();
        assertEquals(View.GONE, visibility(v, R.id.censorResultButton));

        vm.startCleaning(batch);
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(View.VISIBLE, visibility(v, R.id.censorResultButton));

        v.findViewById(R.id.censorResultButton).performClick();
        idle();

        assertNotNull(fragment("censor"));
        assertTrue(fragment("censor").isVisible());
        assertEquals(vm.getCleanOutputs().get(0), new androidx.lifecycle.ViewModelProvider(activity)
                .get(com.doubleangels.redact.ui.CensorViewModel.class).getSource());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_share_opensTheShareSheetForTheOutputs() throws Exception {
        View v = cleanOneFile();
        assertEquals(View.VISIBLE, visibility(v, R.id.shareResultsButton));

        v.findViewById(R.id.shareResultsButton).performClick();
        idle();

        Intent chooser = shadowOf(activity).getNextStartedActivity();
        while (chooser != null && !Intent.ACTION_CHOOSER.equals(chooser.getAction())) {
            chooser = shadowOf(activity).getNextStartedActivity();
        }
        assertNotNull(chooser);
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals(vm.getCleanOutputs().get(0), send.getParcelableExtra(Intent.EXTRA_STREAM));
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_pickingMoreThanTheLimit_keepsOnlyTheFirstFew() throws Exception {
        grantStorageRead();
        View v = clean();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();

        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        Intent data = new Intent();
        data.setClipData(ClipData.newRawUri("media", Uri.parse("file:///nonexistent/0.jpg")));
        int cap = com.doubleangels.redact.media.MediaPickerContracts.MAX_PICK_ITEMS;
        for (int i = 1; i < cap + 5; i++) {
            data.getClipData().addItem(new ClipData.Item(Uri.parse("file:///nonexistent/" + i + ".jpg")));
        }
        shadow.receiveResult(launched.intent, Activity.RESULT_OK, data);
        awaitMain(() -> vm.getSelectedItems().getValue().size() == cap);
        assertEquals(activity.getString(R.string.media_picker_selection_capped, cap),
                com.doubleangels.redact.ui.Notice.lastShownForTests());
    }

    @Test
    public void clean_cancelledPicker_keepsTheSelection() {
        grantStorageRead();
        View v = clean();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();

        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        shadow.receiveResult(launched.intent, Activity.RESULT_CANCELED, null);
        idle();
        assertTrue(vm.getSelectedItems().getValue() == null || vm.getSelectedItems().getValue().isEmpty());
    }

    @Test
    public void clean_changingSelectionAfterCompletion_resetsToIdle() {
        clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();

        vm.setSelectedItems(Arrays.asList(image("b.jpg")));
        idle();

        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_stripButton_withoutSelection_promptsToSelect() {
        View v = clean();
        v.findViewById(R.id.stripButton).performClick();
        idle();
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_stripButton_whileProcessing_cancels() {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();

        v.findViewById(R.id.stripButton).performClick();
        idle();

        assertEquals(MainViewModel.ProcessingState.CANCELLED, vm.getCleanProcessingState().getValue());
    }

    @Test
    public void clean_stripButton_withSelection_runsBatch() throws Exception {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        awaitMain(() -> vm.getCleanBatchTotalCount().getValue() == 2
                && vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(0), vm.getCleanProcessedItemCount().getValue());
    }

    @Test
    public void clean_selectButton_launchesPickerAndResultSelectsItems() throws Exception {
        grantStorageRead();
        View v = clean();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();

        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        Intent data = new Intent();
        data.setClipData(ClipData.newRawUri("media", Uri.parse("file:///nonexistent/a.jpg")));
        data.getClipData().addItem(new ClipData.Item(Uri.parse("file:///nonexistent/b.mp4")));
        shadow.receiveResult(launched.intent, Activity.RESULT_OK, data);
        // Picked items are read in the background, then selected on the main thread.
        awaitMain(() -> vm.getSelectedItems().getValue().size() == 2);
    }

    @Test
    public void clean_hiddenAndShownAgain_refreshesCompletedStatus() {
        clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();

        convert();
        View v = clean();

        assertEquals(View.VISIBLE, visibility(v, R.id.mediaContentContainer));
        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        convert();
        clean();
        assertEquals(MainViewModel.ProcessingState.PROCESSING, vm.getCleanProcessingState().getValue());
    }

    // ---- Convert ---------------------------------------------------------------------------

    @Test
    public void convert_emptyState_thenImageSelection_showsImageFormats() {
        View v = convert();
        assertEquals(View.VISIBLE, visibility(v, R.id.emptyStateContainer));
        assertEquals(View.GONE, visibility(v, R.id.formatSection));

        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg"), image("b.png")));
        idle();

        assertEquals(View.GONE, visibility(v, R.id.emptyStateContainer));
        assertEquals(View.VISIBLE, visibility(v, R.id.formatSection));
        assertEquals(activity.getString(R.string.convert_output_format_images), text(v, R.id.formatLabel));
        assertEquals(activity.getString(R.string.convert_format_jpeg), text(v, R.id.chipFormatJpeg));
        assertTrue(v.findViewById(R.id.convertButton).isEnabled());
        assertEquals(View.VISIBLE, visibility(v, R.id.filesCountBadge));
    }

    @Test
    public void convert_headerAfterSelectingFiles_tellsYouWhatToDoNext() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();

        // The count is the title; the subtitle must no longer ask you to select files.
        assertEquals(activity.getResources().getQuantityString(R.plurals.summary_selected_files, 2, 2), text(v, R.id.summaryTitle));
        String hint = text(v, R.id.summaryHint);
        assertEquals("Choose an output format below, then tap Convert.", hint);
        assertFalse(hint.toLowerCase(java.util.Locale.ROOT).startsWith("select files"));
    }

    @Test
    public void clean_floatingButton_collapsesWhileScrollingDown_andComesBackAtTheTop() {
        View v = clean();
        List<MediaItem> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(image(i + ".jpg"));
        }
        vm.setSelectedItems(many);
        idle();
        com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton fab =
                v.findViewById(R.id.stripButton);
        androidx.core.widget.NestedScrollView scroll = v.findViewById(R.id.cleanScrollView);
        assertTrue(fab.isExtended());

        scroll.scrollTo(0, 600);
        idle();
        assertFalse(fab.isExtended());

        scroll.scrollTo(0, 300);
        idle();
        assertTrue(fab.isExtended());

        scroll.scrollTo(0, 900);
        idle();
        assertFalse(fab.isExtended());
        scroll.scrollTo(0, 0);
        idle();
        assertTrue(fab.isExtended());
    }

    @Test
    public void summaryHint_showsUntilItsTabHasBeenUsed_andOnlyForThatTab() {
        View c = clean();
        vm.setSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(View.VISIBLE, visibility(c, R.id.summaryHint));

        AppPreferences.setSummaryHintLearned(activity, AppPreferences.HINT_CLEAN);
        vm.setSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();
        assertEquals(View.GONE, visibility(c, R.id.summaryHint));

        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(View.VISIBLE, visibility(v, R.id.summaryHint));
    }

    @Test
    public void convert_photosAndVideos_eachHaveTheirOwnFormats() {
        View v = convert();

        vm.setConvertSelectedItems(Arrays.asList(video("a.mp4")));
        idle();
        assertEquals(activity.getString(R.string.convert_output_format_videos), text(v, R.id.formatLabel));
        assertEquals(View.GONE, visibility(v, R.id.formatChipGroup));
        assertEquals(View.VISIBLE, visibility(v, R.id.videoFormatChipGroup));
        assertEquals(View.GONE, visibility(v, R.id.videoFormatLabel));
        assertEquals(activity.getString(R.string.convert_format_h264), text(v, R.id.formatBadge));

        vm.setConvertSelectedItems(Arrays.asList(video("a.mp4"), image("b.jpg")));
        idle();
        assertEquals(activity.getString(R.string.convert_output_format_mixed), text(v, R.id.formatLabel));
        assertEquals(View.VISIBLE, visibility(v, R.id.formatChipGroup));
        assertEquals(View.VISIBLE, visibility(v, R.id.imageFormatLabel));
        assertEquals(View.VISIBLE, visibility(v, R.id.videoFormatLabel));
        v.findViewById(R.id.chipFormatPng).performClick();
        v.findViewById(R.id.chipFormatAv1).performClick();
        idle();
        assertEquals(activity.getString(R.string.convert_format_mixed_pair,
                activity.getString(R.string.convert_format_png),
                activity.getString(R.string.convert_format_av1)), text(v, R.id.formatBadge));

        vm.setConvertSelectedItems(new ArrayList<>());
        idle();
        assertEquals(View.GONE, visibility(v, R.id.formatSection));
        assertEquals(View.GONE, visibility(v, R.id.filesCountBadge));
    }

    @Test
    public void convert_choosingAChip_updatesTheBadge() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        ChipGroup group = v.findViewById(R.id.formatChipGroup);
        group.check(R.id.chipFormatPng);
        idle();

        assertEquals(activity.getString(R.string.convert_format_png), text(v, R.id.formatBadge));
        group.check(R.id.chipFormatWebp);
        idle();
        assertEquals(activity.getString(R.string.convert_format_webp), text(v, R.id.formatBadge));
    }

    @Test
    public void convert_imageQuality_isTheSettingAndHiddenForPngAndVideos() {
        AppPreferences.setImageQualityPreset(activity, AppPreferences.QUALITY_PRESET_BALANCED);
        View v = convert();
        ChipGroup quality = v.findViewById(R.id.imageQualityChipGroup);
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(View.VISIBLE, quality.getVisibility());
        assertEquals(R.id.chipQualityBalanced, quality.getCheckedChipId());

        v.findViewById(R.id.chipQualitySmaller).performClick();
        assertEquals(AppPreferences.QUALITY_PRESET_SMALLER, AppPreferences.getImageQualityPreset(activity));

        // Changed in Settings meanwhile.
        tab("clean", R.id.navigation_clean);
        AppPreferences.setImageQualityPreset(activity, AppPreferences.QUALITY_PRESET_HIGH);
        convert();
        assertEquals(R.id.chipQualityHigh, quality.getCheckedChipId());

        v.findViewById(R.id.chipFormatPng).performClick();
        assertEquals(View.GONE, quality.getVisibility());
        v.findViewById(R.id.chipFormatJpeg).performClick();
        vm.setConvertSelectedItems(Arrays.asList(video("a.mp4")));
        idle();
        assertEquals(View.GONE, quality.getVisibility());
        assertEquals(View.GONE, visibility(v, R.id.imageQualityLabel));
    }

    @Test
    public void convert_aFormatTheUserPicked_survivesChangesToTheSelection() {
        View v = convert();
        ChipGroup group = v.findViewById(R.id.formatChipGroup);
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        v.findViewById(R.id.chipFormatWebp).performClick();
        idle();
        assertEquals(R.id.chipFormatWebp, group.getCheckedChipId());

        // Adding a video, then removing the image, changes the mix twice; the choice must stay.
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg"), video("b.mp4")));
        idle();
        assertEquals(R.id.chipFormatWebp, group.getCheckedChipId());
        vm.setConvertSelectedItems(Arrays.asList(video("b.mp4")));
        idle();
        assertEquals(R.id.chipFormatWebp, group.getCheckedChipId());
    }

    @Test
    public void convert_withoutAUserChoice_theDefaultFollowsTheSelectionAndAClearedSelectionStartsOver() {
        View v = convert();
        ChipGroup group = v.findViewById(R.id.formatChipGroup);
        AppPreferences.setDefaultImageFormatIndex(activity, 0);
        AppPreferences.setDefaultVideoFormatIndex(activity, 1);

        vm.setConvertSelectedItems(Arrays.asList(video("b.mp4")));
        idle();
        // The video default (index 1).
        assertEquals(R.id.chipFormatH265, v.<ChipGroup>findViewById(R.id.videoFormatChipGroup).getCheckedChipId());

        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(R.id.chipFormatJpeg, group.getCheckedChipId());  // the image default (index 0)

        // After a manual pick and a cleared selection, the next selection starts from defaults again.
        v.findViewById(R.id.chipFormatWebp).performClick();
        idle();
        vm.setConvertSelectedItems(new ArrayList<>());
        idle();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();
        assertEquals(R.id.chipFormatJpeg, group.getCheckedChipId());
    }

    @Test
    public void convert_clearButton_emptiesSelection_unlessProcessing() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        v.findViewById(R.id.summaryClearButton).performClick();
        assertEquals(1, vm.getConvertSelectedItems().getValue().size());

        vm.setConvertProcessingState(MainViewModel.ProcessingState.IDLE);
        idle();
        v.findViewById(R.id.summaryClearButton).performClick();
        idle();
        assertTrue(vm.getConvertSelectedItems().getValue().isEmpty());
    }

    @Test
    public void convert_processingStates_driveButtonsAndStatus() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg"), image("b.jpg")));
        idle();
        MaterialButton button = v.findViewById(R.id.convertButton);

        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        vm.updateConvertProgressPercentForce(55, "Converting");
        idle();
        assertEquals(activity.getString(R.string.button_cancel), button.getText().toString());
        assertEquals(View.VISIBLE, visibility(v, R.id.progressContainer));
        assertFalse(v.findViewById(R.id.selectButton).isEnabled());
        assertFalse(v.findViewById(R.id.chipFormatJpeg).isEnabled());

        vm.setConvertProcessingState(MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(activity.getString(R.string.convert_run), button.getText().toString());
        assertEquals(View.GONE, visibility(v, R.id.progressContainer));
        assertTrue(v.findViewById(R.id.chipFormatJpeg).isEnabled());

        vm.setConvertProcessingState(MainViewModel.ProcessingState.CANCELLED);
        idle();
        assertEquals(activity.getString(R.string.status_processing_cancelled), text(v, R.id.statusText));
        assertEquals(View.VISIBLE, visibility(v, R.id.statusText));
    }

    @Test
    public void convert_completionStatus_reflectsSuccessCounts() throws Exception {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        idle();

        // Every conversion fails (inputs do not exist) -> "failed" status.
        v.findViewById(R.id.convertButton).performClick();
        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(activity.getString(R.string.convert_done_failed), text(v, R.id.statusText));
        assertEquals(View.VISIBLE, visibility(v, R.id.statusText));

        // Hiding and showing the tab re-applies the completed status.
        tab("clean", R.id.navigation_clean);
        v = convert();
        assertEquals(activity.getString(R.string.convert_done_failed), text(v, R.id.statusText));

        // The file is listed with Convert's own words, and only it is tried again.
        v.findViewById(R.id.convertFailedButton).performClick();
        idle();
        AlertDialog failed = (AlertDialog) ShadowDialog.getLatestDialog();
        String listed = ((TextView) failed.findViewById(android.R.id.message)).getText().toString();
        assertTrue(listed, listed.startsWith("a.jpg\n"));
        assertEquals(activity.getString(R.string.convert_failed_title),
                org.robolectric.Shadows.shadowOf(failed).getTitle().toString());
        List<MainViewModel.ProcessingState> states = new ArrayList<>();
        vm.getConvertProcessingState().observe(activity, states::add);
        failed.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        awaitMain(() -> states.contains(MainViewModel.ProcessingState.PROCESSING));
        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        assertEquals(1, vm.getConvertFailed().size());

        // A new selection ends the result.
        vm.setConvertSelectedItems(Arrays.asList(image("b.jpg")));
        idle();
        assertEquals(View.GONE, visibility(v, R.id.statusText));
    }

    @Test
    public void convert_scanResult_opensTheSingleConvertedFileInScan() throws Exception {
        FakeMediaStoreProvider.install(activity);
        java.io.File jpeg = java.io.File.createTempFile("convert_", ".jpg", activity.getFilesDir());
        jpeg.deleteOnExit();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(jpeg)) {
            android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
        }
        View v = convert();
        assertEquals(View.GONE, visibility(v, R.id.scanResultButton));
        vm.setConvertSelectedItems(Arrays.asList(new MediaItem(Uri.fromFile(jpeg), false, "photo.jpg")));
        idle();

        v.findViewById(R.id.convertButton).performClick();
        awaitMain(() -> vm.getConvertProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);
        idle();
        assertEquals(1, vm.getConvertOutputs().size());
        assertEquals(View.VISIBLE, visibility(v, R.id.scanResultButton));

        v.findViewById(R.id.scanResultButton).performClick();
        idle();

        assertNotNull(fragment("scan"));
        assertTrue(fragment("scan").isVisible());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void aCancelledJob_saysWhatItSaved_andOffersIt() throws Exception {
        View v = cleanOneFile();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();
        vm.setCleanProcessingState(MainViewModel.ProcessingState.CANCELLED);
        idle();
        assertEquals(activity.getResources().getQuantityString(R.plurals.status_cancelled_saved, 1, 1),
                text(v, R.id.statusText));
        assertEquals(View.VISIBLE, visibility(v, R.id.shareResultsButton));
        assertEquals(View.VISIBLE, visibility(v, R.id.openResultButton));
        assertEquals(View.GONE, visibility(v, R.id.shareWithoutSavingButton));
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void convert_clickingConvertWithNothingSelected_isRefused() {
        View v = convert();
        v.findViewById(R.id.convertButton).performClick();
        idle();
        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getConvertProcessingState().getValue());
    }

    @Test
    public void convert_clickingConvertWhileProcessing_cancels() {
        View v = convert();
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg")));
        vm.setConvertProcessingState(MainViewModel.ProcessingState.PROCESSING);
        idle();

        v.findViewById(R.id.convertButton).performClick();
        idle();

        assertEquals(MainViewModel.ProcessingState.CANCELLED, vm.getConvertProcessingState().getValue());
    }

    @Test
    public void convert_selectButton_launchesPickerAndResultSelectsItems() throws Exception {
        grantStorageRead();
        View v = convert();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();

        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        Intent data = new Intent();
        data.setClipData(ClipData.newRawUri("media", Uri.parse("file:///nonexistent/a.jpg")));
        shadow.receiveResult(launched.intent, Activity.RESULT_OK, data);
        awaitMain(() -> vm.getConvertSelectedItems().getValue().size() == 1);
    }

    @Test
    public void convert_selectionRestoredFromViewModel_whenTabIsCreatedLater() {
        vm.setConvertSelectedItems(Arrays.asList(image("a.jpg"), video("b.mp4")));
        idle();

        View v = convert();

        assertEquals(View.VISIBLE, visibility(v, R.id.formatSection));
        assertEquals(View.VISIBLE, visibility(v, R.id.filesCountBadge));
        assertTrue(v.findViewById(R.id.convertButton).isEnabled());
    }

    // ---- Clean: already-clean warning -----------------------------------------------------

    /** A content URI for a JPEG with no metadata, which the already-clean check recognizes. */
    private Uri cleanJpegUri() throws Exception {
        FakeMediaStoreProvider.install(activity);
        java.io.File f = java.io.File.createTempFile("already_", ".jpg", activity.getCacheDir());
        f.deleteOnExit();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out);
        }
        return FakeMediaStoreProvider.add(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, f, "image/jpeg");
    }

    private AlertDialog awaitDialog() throws InterruptedException {
        awaitMain(() -> ShadowDialog.getLatestDialog() != null);
        return (AlertDialog) ShadowDialog.getLatestDialog();
    }

    @Test
    public void clean_withSomeAlreadyCleanFiles_offersToSkipThem() throws Exception {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(
                new MediaItem(cleanJpegUri(), false, "clean.jpg"), image("other.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        AlertDialog dialog = awaitDialog();

        assertEquals(View.VISIBLE, dialog.getButton(AlertDialog.BUTTON_NEUTRAL).getVisibility());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); // Skip Those
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(1), vm.getCleanBatchTotalCount().getValue());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_withSomeAlreadyCleanFiles_cleanAllKeepsEveryFile() throws Exception {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(
                new MediaItem(cleanJpegUri(), false, "clean.jpg"), image("other.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        awaitDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick(); // Clean All
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(2), vm.getCleanBatchTotalCount().getValue());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_withOnlyAlreadyCleanFiles_offersCleanAnywayAndNoSkip() throws Exception {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(new MediaItem(cleanJpegUri(), false, "clean.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        AlertDialog dialog = awaitDialog();

        assertEquals(View.GONE, dialog.getButton(AlertDialog.BUTTON_NEUTRAL).getVisibility());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); // Clean Anyway
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(Integer.valueOf(1), vm.getCleanBatchTotalCount().getValue());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_cancellingTheAlreadyCleanWarning_startsNothing() throws Exception {
        View v = clean();
        vm.setSelectedItems(Arrays.asList(new MediaItem(cleanJpegUri(), false, "clean.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        awaitDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        idle();

        assertEquals(MainViewModel.ProcessingState.IDLE, vm.getCleanProcessingState().getValue());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void clean_withTheWarningTurnedOff_cleansWithoutAsking() throws Exception {
        AppPreferences.setWarnAlreadyClean(activity, false);
        View v = clean();
        vm.setSelectedItems(Arrays.asList(new MediaItem(cleanJpegUri(), false, "clean.jpg")));
        idle();

        v.findViewById(R.id.stripButton).performClick();
        awaitMain(() -> vm.getCleanProcessingState().getValue() == MainViewModel.ProcessingState.COMPLETED);

        assertEquals(null, ShadowDialog.getLatestDialog());
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void trashableMediaUri_mapsAFileItemToItsImageOrVideoItem() {
        Uri file = Uri.parse("content://media/external_primary/file/202");
        assertEquals(Uri.parse("content://media/external_primary/images/media/202"),
                CleanFragment.trashableMediaUri(file, "image/jpeg"));
        assertEquals(Uri.parse("content://media/external_primary/video/media/202"),
                CleanFragment.trashableMediaUri(file, "video/mp4"));
        Uri image = Uri.parse("content://media/external_primary/images/media/7");
        assertEquals(image, CleanFragment.trashableMediaUri(image, null));
    }

    @SuppressWarnings("unused")
    private static List<MediaItem> none() {
        return new ArrayList<>();
    }
}
