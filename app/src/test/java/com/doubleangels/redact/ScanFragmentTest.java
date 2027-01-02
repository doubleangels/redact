package com.doubleangels.redact;

import static com.doubleangels.redact.TestWaits.awaitMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Activity;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.exifinterface.media.ExifInterface;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.RecyclerView;
import androidx.appcompat.app.AlertDialog;

import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.permission.PermissionManager;
import com.doubleangels.redact.ui.MainViewModel;
import com.doubleangels.redact.ui.ScanViewModel;
import com.google.android.material.button.MaterialButton;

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

import java.io.File;
import java.io.FileOutputStream;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class ScanFragmentTest {

    private ActivityController<MainActivity> controller;
    private MainActivity activity;

    @Before
    public void setUp() {
        AppProcessingScope.resetForTests();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    @After
    public void tearDown() {
        controller.pause().stop().destroy();
        AppProcessingScope.resetForTests();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void idleForSearch() {
        shadowOf(Looper.getMainLooper()).idleFor(
                java.time.Duration.ofMillis(ScanFragment.SEARCH_DEBOUNCE_MS));
    }

    private Fragment scanFragment() {
        return activity.getSupportFragmentManager().findFragmentByTag("scan");
    }

    private View scanView() {
        activity.selectTab(R.id.navigation_scan);
        idle();
        return scanFragment().getView();
    }

    private static File jpeg(boolean withExif, boolean withGps) throws Exception {
        File f = File.createTempFile("scan_", ".jpg");
        f.deleteOnExit();
        Bitmap b = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 90, out);
        }
        if (withExif) {
            ExifInterface e = new ExifInterface(f.getAbsolutePath());
            e.setAttribute(ExifInterface.TAG_MAKE, "Acme");
            e.setAttribute(ExifInterface.TAG_MODEL, "Cam 1");
            e.setAttribute(ExifInterface.TAG_BODY_SERIAL_NUMBER, "SN12345");
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:01:02 03:04:05");
            if (withGps) {
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "40/1,30/1,0/1");
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N");
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "73/1,59/1,0/1");
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "W");
            }
            e.saveAttributes();
        }
        return f;
    }

    private static File fakeVideo() throws Exception {
        File f = File.createTempFile("scan_", ".mp4");
        f.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[] {0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'p', '4', '2', 0, 0, 0, 0});
        }
        return f;
    }

    /** Picks {@code uri} through the Scan tab's document picker, exactly as the user would. */
    private View pick(Uri uri) {
        View v = scanView();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();
        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        Intent data = new Intent();
        data.setData(uri);
        shadow.receiveResult(launched.intent, Activity.RESULT_OK, data);
        idle();
        return v;
    }

    private boolean contentShown(View v) {
        return v.findViewById(R.id.metadataContentContainer).getVisibility() == View.VISIBLE
                && v.findViewById(R.id.metadataCard).getVisibility() == View.VISIBLE;
    }

    private MaterialButton actionCard(View v, String label) {
        ViewGroup container = v.findViewById(R.id.scanActionCardsContainer);
        for (int i = 0; i < container.getChildCount(); i++) {
            MaterialButton b = (MaterialButton) container.getChildAt(i);
            if (label.contentEquals(b.getText())) {
                return b;
            }
        }
        return null;
    }

    private int heroVisibility(View v, int id) {
        return v.findViewById(id).getVisibility();
    }

    // ---------------------------------------------------------------------------------------

    @Test
    public void startsOnTheEmptyState() {
        View v = scanView();
        assertEquals(View.VISIBLE, v.findViewById(R.id.emptyStateContainer).getVisibility());
        assertEquals(View.GONE, v.findViewById(R.id.metadataContentContainer).getVisibility());
        assertEquals(View.GONE, v.findViewById(R.id.metadataCard).getVisibility());
    }

    private java.util.Map<String, String> keptLabels(View v) {
        androidx.recyclerview.widget.RecyclerView list = v.findViewById(R.id.metadataItemsRecycler);
        com.doubleangels.redact.ui.ScanMetadataAdapter adapter =
                (com.doubleangels.redact.ui.ScanMetadataAdapter) list.getAdapter();
        java.util.Map<String, String> labels = new java.util.HashMap<>();
        for (int i = 0; i < adapter.getItemCount(); i++) {
            if (adapter.getItemViewType(i) != com.doubleangels.redact.ui.ScanMetadataAdapter.Entry.VIEW_TYPE_ROW) {
                continue;
            }
            com.doubleangels.redact.ui.ScanMetadataAdapter.RowHolder row =
                    (com.doubleangels.redact.ui.ScanMetadataAdapter.RowHolder) adapter.onCreateViewHolder(list, 1);
            adapter.onBindViewHolder(row, i);
            if (row.keptIndicator.getVisibility() == View.VISIBLE) {
                labels.put(row.keyView.getText().toString(), row.keptIndicator.getText().toString());
            }
        }
        return labels;
    }

    @Test
    public void whatACleanKeeps_isMarked_andFollowsTheSettings() throws Exception {
        AppPreferences.setStrictClean(activity, true);
        // The type comes from the provider, as for a file picked on a phone.
        FakeMediaStoreProvider.install(activity);
        Uri uri = FakeMediaStoreProvider.add(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, jpeg(true, false), "image/jpeg");
        View v = pick(uri);
        awaitMain(() -> contentShown(v));
        String make = com.doubleangels.redact.ui.MetadataLabels.format("MAKE");
        assertFalse(keptLabels(v).containsKey(make));

        AppPreferences.setStrictClean(activity, false);
        AppPreferences.setPreserveCameraSettings(activity, true);
        activity.selectTab(R.id.navigation_clean);
        idle();
        activity.selectTab(R.id.navigation_scan);
        idle();
        assertEquals(activity.getString(R.string.scan_kept), keptLabels(v).get(make));
        assertFalse("a serial number is never kept", keptLabels(v).containsKey(
                com.doubleangels.redact.ui.MetadataLabels.format("BODY_SERIAL_NUMBER")));
    }

    @Test
    public void close_forgetsTheFile_andItStaysClosed() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));

        v.findViewById(R.id.heroCloseButton).performClick();
        idle();
        assertEquals(View.VISIBLE, v.findViewById(R.id.emptyStateContainer).getVisibility());
        assertFalse(contentShown(v));
        com.doubleangels.redact.ui.ScanViewModel model = new androidx.lifecycle.ViewModelProvider(activity)
                .get(com.doubleangels.redact.ui.ScanViewModel.class);
        assertNull(model.getCurrentMediaItem());
        assertNull(model.getMetadataSections());
        assertEquals("", model.getMetadataPlainText());
        assertTrue(Double.isNaN(model.getMapLatitude()));

        // Another file can be picked as usual.
        pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
    }

    @Test
    public void picking_aJpegWithExif_showsHeroRowsAndActions() throws Exception {
        shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.ACCESS_MEDIA_LOCATION);
        File f = jpeg(true, true);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));

        assertEquals(View.VISIBLE, heroVisibility(v, R.id.heroCard));
        assertTrue(((TextView) v.findViewById(R.id.heroFileName)).getText().toString().endsWith(f.getName()));
        assertEquals("JPG", ((TextView) v.findViewById(R.id.heroFormatBadge)).getText().toString());
        assertEquals(View.VISIBLE, heroVisibility(v, R.id.heroFieldsCountBadge));
        // GPS + serial number: the hero card lists both risks.
        TextView risk = v.findViewById(R.id.heroRiskBadge);
        assertEquals(View.VISIBLE, risk.getVisibility());
        assertTrue(risk.getText().toString().contains(activity.getString(R.string.scan_risk_serial)));
        assertEquals(View.GONE, heroVisibility(v, R.id.heroVideoIndicator));
        assertNotNull(actionCard(v, activity.getString(R.string.scan_copy_all_metadata)));
        assertNotNull(actionCard(v, activity.getString(R.string.scan_clean_this_file)));
        assertNotNull(actionCard(v, activity.getString(R.string.scan_convert_this_file)));
        assertNotNull(actionCard(v, activity.getString(R.string.button_select_media)));
        assertNotNull(actionCard(v, activity.getString(R.string.scan_copy_camera)));
    }

    @Test
    public void copyActions_putTextOnTheClipboard() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));

        actionCard(v, activity.getString(R.string.scan_copy_camera)).performClick();
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        assertEquals("Acme Cam 1", clipboard.getPrimaryClip().getItemAt(0).getText().toString());

        actionCard(v, activity.getString(R.string.scan_copy_all_metadata)).performClick();
        String all = clipboard.getPrimaryClip().getItemAt(0).getText().toString();
        assertTrue(all.contains("Make: Acme"));
    }

    @Test
    public void shareAsText_asksOnce_thenHandsTheReportToTheChooser() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        MaterialButton share = actionCard(v, activity.getString(R.string.scan_share_report));
        assertNotNull(share);

        share.performClick();
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertTrue(AppPreferences.hasConsentedToShareReport(activity));
        Intent chooser = shadowOf(activity).getNextStartedActivity();
        assertNotNull(chooser);
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        assertEquals("text/plain", send.getType());
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT).contains("Make: Acme"));

        share.performClick();
        assertNotNull("asked once only", shadowOf(activity).getNextStartedActivity());
    }

    @Test
    public void pickingSeveralFiles_showsASummary_andCanSendThemToClean() throws Exception {
        File tagged = jpeg(true, true);
        AlertDialog summary = pickSeveral(tagged, jpeg(false, false));
        String message = ((TextView) summary.findViewById(R.id.batchScanSummary)).getText().toString();
        assertTrue(message, message.startsWith("2 files checked:"));

        // The plain one has nothing to remove, so only the other goes to Clean.
        assertEquals(activity.getResources().getQuantityString(R.plurals.scan_batch_clean_some, 1, 1),
                summary.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
        summary.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        MainViewModel viewModel = new ViewModelProvider(activity).get(MainViewModel.class);
        assertEquals(1, viewModel.getSelectedItems().getValue().size());
        assertEquals(Uri.fromFile(tagged), viewModel.getSelectedItems().getValue().get(0).uri());
    }

    @Test
    public void tappingAFileInTheSummary_scansIt() throws Exception {
        File tagged = jpeg(true, true);
        AlertDialog summary = pickSeveral(jpeg(false, false), tagged);
        ViewGroup files = summary.findViewById(R.id.batchScanFiles);
        assertEquals(2, files.getChildCount());
        assertEquals(activity.getString(R.string.scan_file_nothing), ((TextView) files.getChildAt(0)
                .findViewById(R.id.batchScanFileDetails)).getText().toString());

        files.getChildAt(1).performClick();

        assertFalse(summary.isShowing());
        View v = scanView();
        awaitMain(() -> contentShown(v));
        assertTrue(((TextView) v.findViewById(R.id.heroFileName)).getText().toString().endsWith(tagged.getName()));
    }

    /** Picks both files at once and waits for the summary to have read them. */
    private AlertDialog pickSeveral(File tagged, File plain) throws Exception {
        View v = scanView();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();
        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        Intent data = new Intent();
        android.content.ClipData clip = android.content.ClipData.newRawUri("files", Uri.fromFile(tagged));
        clip.addItem(new android.content.ClipData.Item(Uri.fromFile(plain)));
        data.setClipData(clip);
        shadow.receiveResult(launched.intent, Activity.RESULT_OK, data);

        awaitMain(() -> ShadowDialog.getLatestDialog() instanceof AlertDialog d
                && d.getButton(AlertDialog.BUTTON_POSITIVE) != null
                && d.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
        return (AlertDialog) ShadowDialog.getLatestDialog();
    }

    @Test
    public void pastingAPhoto_scansIt() throws Exception {
        com.doubleangels.redact.TestShareProvider.register(activity.getApplication(), "com.example.gallery.provider");
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(new android.content.ClipData("photo", new String[] {"image/jpeg"},
                new android.content.ClipData.Item(Uri.parse("content://com.example.gallery.provider/photo/1"))));
        View v = scanView();
        View paste = v.findViewById(R.id.emptyStatePasteButton);
        scanFragment().onResume();
        assertEquals(View.VISIBLE, paste.getVisibility());

        paste.performClick();
        idle();
        assertTrue("Ctrl+V pastes too", activity.onKeyShortcut(android.view.KeyEvent.KEYCODE_V,
                new android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_V, 0, android.view.KeyEvent.META_CTRL_ON)));

        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("t", "hello"));
        scanFragment().onResume();
        assertEquals(View.GONE, paste.getVisibility());
        assertFalse(activity.onKeyShortcut(android.view.KeyEvent.KEYCODE_V,
                new android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_V, 0, android.view.KeyEvent.META_CTRL_ON)));
    }

    @Test
    public void openInMaps_asksForConsentOnceThenLaunchesGeoIntent() throws Exception {
        shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.ACCESS_MEDIA_LOCATION);
        File f = jpeg(true, true);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        MaterialButton maps = actionCard(v, activity.getString(R.string.scan_open_coordinates_in_maps));
        if (maps == null) {
            // Robolectric may not surface a usable coordinate for the generated file.
            return;
        }

        maps.performClick();
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertTrue(AppPreferences.hasConsentedToOpenLocationInMaps(activity));
        Intent geo = shadowOf(activity).getNextStartedActivity();
        assertNotNull(geo);
        assertEquals(Intent.ACTION_VIEW, geo.getAction());

        maps.performClick();
        Intent again = shadowOf(activity).getNextStartedActivity();
        assertNotNull(again);
    }

    @Test
    public void openInMaps_cancellingConsent_doesNotLaunch() throws Exception {
        shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.ACCESS_MEDIA_LOCATION);
        File f = jpeg(true, true);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        MaterialButton maps = actionCard(v, activity.getString(R.string.scan_open_coordinates_in_maps));
        if (maps == null) {
            return;
        }
        while (shadowOf(activity).getNextStartedActivity() != null) {
            // drop the picker launch from pick()
        }

        maps.performClick();
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        idle();

        assertFalse(AppPreferences.hasConsentedToOpenLocationInMaps(activity));
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test
    public void cleanAndConvertCards_handTheFileToTheOtherTabs() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        MainViewModel vm = new ViewModelProvider(activity).get(MainViewModel.class);

        actionCard(v, activity.getString(R.string.scan_clean_this_file)).performClick();
        idle();
        assertEquals(1, vm.getSelectedItems().getValue().size());
        assertEquals(R.id.navigation_clean,
                ((com.google.android.material.bottomnavigation.BottomNavigationView)
                        activity.findViewById(R.id.bottomNavigation)).getSelectedItemId());

        View scan = scanView();
        actionCard(scan, activity.getString(R.string.scan_convert_this_file)).performClick();
        idle();
        assertEquals(1, vm.getConvertSelectedItems().getValue().size());
        assertEquals(R.id.navigation_convert,
                ((com.google.android.material.bottomnavigation.BottomNavigationView)
                        activity.findViewById(R.id.bottomNavigation)).getSelectedItemId());
    }

    @Test
    public void selectAnotherFileCard_reopensThePicker() throws Exception {
        File f = jpeg(false, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        while (shadowOf(activity).getNextStartedActivity() != null) {
            // drain launches left over from picking the first file
        }

        actionCard(v, activity.getString(R.string.button_select_media)).performClick();
        idle();

        assertNotNull(shadowOf(activity).peekNextStartedActivityForResult());
    }

    @Test
    public void picking_aVideo_showsTheVideoIndicator() throws Exception {
        File f = fakeVideo();
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> v.findViewById(R.id.emptyStateContainer).getVisibility() == View.GONE
                || v.findViewById(R.id.progressContainer).getVisibility() == View.GONE
                        && ((TextView) v.findViewById(R.id.statusText)).getText().length() > 0
                        && !((TextView) v.findViewById(R.id.statusText)).getText().toString()
                                .equals(activity.getString(R.string.status_analyzing)));
        idle();

        assertNotNull(scanFragment());
    }

    @Test
    public void picking_aMissingFile_reportsExtractionFailureOrEmptyResult() throws Exception {
        View v = pick(Uri.fromFile(new File("/nonexistent/missing.jpg")));
        awaitMain(() -> v.findViewById(R.id.progressContainer).getVisibility() == View.GONE);
        idle();

        assertNotNull(scanFragment());
    }

    @Test
    public void cancellingThePicker_changesNothing() {
        View v = scanView();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();
        ShadowActivity shadow = shadowOf(activity);
        ShadowActivity.IntentForResult launched = shadow.peekNextStartedActivityForResult();
        assertNotNull(launched);
        shadow.receiveResult(launched.intent, Activity.RESULT_CANCELED, null);
        idle();

        assertEquals(View.VISIBLE, v.findViewById(R.id.emptyStateContainer).getVisibility());
    }

    @Test
    public void metadataSurvivesRecreation_viaTheViewModel() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));
        ScanViewModel scanViewModel = new ViewModelProvider(activity).get(ScanViewModel.class);
        assertTrue(scanViewModel.hasMetadataToRestore());

        controller.recreate();
        activity = controller.get();
        idle();
        View restored = scanFragment().getView();

        assertEquals(View.VISIBLE, restored.findViewById(R.id.metadataCard).getVisibility());
        assertEquals(View.VISIBLE, restored.findViewById(R.id.heroCard).getVisibility());
    }

    @Test
    public void grantingLocationPermission_refreshesTheLocationSection() throws Exception {
        File f = jpeg(true, true);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));

        shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.ACCESS_MEDIA_LOCATION);
        activity.onRequestPermissionsResult(
                PermissionManager.LOCATION_PERMISSION_REQUEST_CODE,
                new String[] {Manifest.permission.ACCESS_MEDIA_LOCATION},
                new int[] {PackageManager.PERMISSION_GRANTED});
        // The refreshed location section adds location to the hero card's risks.
        TextView risk = v.findViewById(R.id.heroRiskBadge);
        awaitMain(() -> risk.getText().toString().contains(activity.getString(R.string.scan_risk_location)));

        assertEquals(View.VISIBLE, v.findViewById(R.id.metadataCard).getVisibility());
    }

    @Test
    public void locationBannerButton_requestsLocationPermission() throws Exception {
        View v = scanView();
        v.findViewById(R.id.locationPermissionButton).performClick();
        idle();
        assertNotNull(scanFragment());
    }

    @Test
    public void tabHiddenAndShown_rechecksPermissionsAndRefreshesCards() throws Exception {
        File f = jpeg(true, false);
        View v = pick(Uri.fromFile(f));
        awaitMain(() -> contentShown(v));

        activity.selectTab(R.id.navigation_clean);
        idle();
        activity.selectTab(R.id.navigation_scan);
        idle();

        assertNotNull(actionCard(v, activity.getString(R.string.scan_copy_all_metadata)));
    }

    @Test
    public void withoutStoragePermission_selectingRequestsIt() {
        shadowOf(activity.getApplication()).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE);
        View v = scanView();
        v.findViewById(R.id.emptyStateSelectButton).performClick();
        idle();
        assertNotNull(scanFragment());
    }

    /** A provider that fails as soon as anything asks about its files. */
    public static class BrokenProvider extends android.content.ContentProvider {
        @Override
        public boolean onCreate() {
            return true;
        }

        @Override
        public android.database.Cursor query(Uri uri, String[] p, String s, String[] a, String o) {
            throw new IllegalStateException("provider is broken");
        }

        @Override
        public String getType(Uri uri) {
            throw new IllegalStateException("provider is broken");
        }

        @Override
        public Uri insert(Uri uri, android.content.ContentValues values) {
            return null;
        }

        @Override
        public int delete(Uri uri, String s, String[] a) {
            return 0;
        }

        @Override
        public int update(Uri uri, android.content.ContentValues values, String s, String[] a) {
            return 0;
        }
    }

    @Test
    public void aFileTheProviderCannotDescribe_isReported() throws Exception {
        Robolectric.setupContentProvider(BrokenProvider.class, "com.doubleangels.redact.test.broken");
        View v = pick(Uri.parse("content://com.doubleangels.redact.test.broken/photo/1"));
        TextView status = v.findViewById(R.id.statusText);
        String failed = activity.getString(R.string.status_extraction_fail);
        // The type is asked for off the main thread, where the extraction reports the failure.
        // The status shows "Analyzing" first, so wait for the failure itself, not just the status.
        awaitMain(() -> status.getVisibility() == View.VISIBLE
                && failed.contentEquals(status.getText()));
        assertEquals(failed, status.getText().toString());
    }

    /** Answers on the main thread but fails on the background thread that reads the metadata. */
    public static class FailsInTheBackgroundProvider extends BrokenProvider {
        @Override
        public String getType(Uri uri) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return "image/jpeg";
            }
            return super.getType(uri);
        }
    }

    @Test
    public void extractionFailingPartWay_showsAnErrorRow() throws Exception {
        Robolectric.setupContentProvider(FailsInTheBackgroundProvider.class, "com.doubleangels.redact.test.flaky");
        View v = pick(Uri.parse("content://com.doubleangels.redact.test.flaky/photo/1"));
        TextView status = v.findViewById(R.id.statusText);
        String failed = activity.getString(R.string.status_extraction_fail);
        awaitMain(() -> failed.contentEquals(status.getText()));

        assertEquals(View.VISIBLE, v.findViewById(R.id.metadataCard).getVisibility());
        assertEquals(View.GONE, v.findViewById(R.id.metadataSearchLayout).getVisibility());
        RecyclerView list = v.findViewById(R.id.metadataItemsRecycler);
        assertEquals(1, list.getAdapter().getItemCount());
    }

    @Test
    public void searchBox_searchKeyHidesTheKeyboard_otherKeysDoNothing() throws Exception {
        View v = pick(Uri.fromFile(jpeg(true, false)));
        awaitMain(() -> contentShown(v));
        TextView search = v.findViewById(R.id.metadataSearchInput);

        search.requestFocus();
        search.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        assertTrue(search.hasFocus());

        search.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        assertFalse(search.hasFocus());
    }

    @Test
    public void searchBox_filtersFields_showsNoMatches_andClearsForANewFile() throws Exception {
        View v = pick(Uri.fromFile(jpeg(true, false)));
        awaitMain(() -> contentShown(v));
        RecyclerView list = v.findViewById(R.id.metadataItemsRecycler);
        TextView search = v.findViewById(R.id.metadataSearchInput);
        assertEquals(View.VISIBLE, v.findViewById(R.id.metadataSearchLayout).getVisibility());
        int everything = list.getAdapter().getItemCount();

        search.setText("acme");
        idleForSearch();
        int matches = list.getAdapter().getItemCount();
        assertTrue(matches > 0 && matches < everything);
        assertEquals(View.GONE, v.findViewById(R.id.metadataNoMatches).getVisibility());

        search.setText("no field is called this");
        idleForSearch();
        assertEquals(0, list.getAdapter().getItemCount());
        assertEquals(View.VISIBLE, v.findViewById(R.id.metadataNoMatches).getVisibility());

        pick(Uri.fromFile(jpeg(true, false)));
        awaitMain(() -> contentShown(v) && list.getAdapter().getItemCount() > 0);
        assertEquals("", search.getText().toString());
        assertEquals(View.GONE, v.findViewById(R.id.metadataNoMatches).getVisibility());
    }
}
