package com.doubleangels.redact;

import com.doubleangels.redact.ui.BatchScanSummary;
import android.os.SystemClock;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Pair;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.media.MediaPickerContracts;
import com.doubleangels.redact.media.MediaSelector;
import com.doubleangels.redact.metadata.HiddenPreviews;
import com.doubleangels.redact.metadata.MetadataDisplayer;
import com.doubleangels.redact.permission.PermissionManager;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;
import com.doubleangels.redact.ui.CensorViewModel;
import com.doubleangels.redact.ui.ErrorFeedbackPrompt;
import com.doubleangels.redact.ui.FabScroll;
import com.doubleangels.redact.ui.FoldDialogs;
import com.doubleangels.redact.ui.Haptics;
import com.doubleangels.redact.ui.MainViewModel;
import com.doubleangels.redact.ui.MetadataLabels;
import com.doubleangels.redact.ui.HiddenPreviewSheet;
import com.doubleangels.redact.ui.Notice;
import com.doubleangels.redact.ui.ReviewPrompt;
import com.doubleangels.redact.ui.ScanMetadataAdapter;
import com.doubleangels.redact.ui.ScanViewModel;
import com.doubleangels.redact.ui.SecureWindow;
import com.doubleangels.redact.ui.SensitiveClipboard;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.imageview.ShapeableImageView;
import com.google.android.material.textfield.TextInputEditText;

import io.sentry.ITransaction;
import io.sentry.SpanStatus;
import io.sentry.protocol.SentryId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scan tab: metadata inspection UI; hosted in {@link MainActivity}'s fragment container.
 */
public class ScanFragment extends TabFragment {

    /** How long the metadata search waits after the last keystroke before filtering. */
    static final long SEARCH_DEBOUNCE_MS = 150;

    private static final Comparator<Pair<String, String>> METADATA_ROW_KEY_ORDER = (a, b) -> {
        String ka = a.first;
        String kb = b.first;
        boolean blankA = ka == null || ka.isEmpty();
        boolean blankB = kb == null || kb.isEmpty();
        if (blankA && blankB) {
            return 0;
        }
        if (blankA) {
            return 1;
        }
        if (blankB) {
            return -1;
        }
        return String.CASE_INSENSITIVE_ORDER.compare(ka, kb);
    };

    private TextView statusText;
    private TextView progressText;
    private View progressBar;
    private View progressContainer;
    private MaterialButton selectMediaButton;

    private View emptyStateContainer;
    private MaterialButton emptyStateSelectButton;
    private View metadataContentContainer;

    private MaterialCardView heroCard;
    private ShapeableImageView heroThumbnail;
    private ImageView heroVideoIndicator;
    private TextView heroFileName;
    private TextView heroFormatBadge;
    private TextView heroFieldsCountBadge;
    private TextView heroSizeBadge;
    private TextView heroRiskBadge;
    @Nullable
    private TextView previewWarning;
    /** The scanned photo's hidden previews, once worked out; null for a video or before then. */
    @Nullable
    private HiddenPreviews.Analysis hiddenPreviews;

    private MaterialCardView locationPermissionBanner;
    private MaterialButton locationPermissionButton;

    private RecyclerView metadataItemsRecycler;
    private ScanMetadataAdapter scanMetadataAdapter;
    private TextView metadataFooter;
    private MaterialCardView metadataCard;
    private View metadataSearchLayout;
    private TextInputEditText metadataSearchInput;
    private TextView metadataNoMatches;
    /** Applies the search once typing pauses, so a fast typist does not re-filter on every key. */
    private final Runnable applyMetadataSearch = this::applyMetadataSearch;
    private HorizontalScrollView scanActionCardsScroll;
    private LinearLayout scanActionCardsContainer;

    private double lastMapLatitude = Double.NaN;
    private double lastMapLongitude = Double.NaN;
    private List<Pair<String, String>> lastMetadataRows = List.of();
    private String lastMetadataPlainText = "";
    @Nullable
    private Map<String, String> lastMetadataSections;
    private final AtomicInteger scanGeneration = new AtomicInteger(0);

    private ActivityResultLauncher<String[]> mediaPickerLauncher;
    private PermissionManager permissionManager;
    private MediaSelector mediaSelector;
    private ScanViewModel scanViewModel;
    @Nullable
    private MediaItem currentMediaItem;
    /** Counts picks, so a slow earlier pick does not replace a newer one. */
    private int scanPickCount;
    @Nullable
    /** Set on the main thread, cleared from the scan callback's thread. */
    private volatile ITransaction activeScanTransaction;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mediaPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(),
                uris -> {
                    if (uris == null || uris.isEmpty()) {
                        return;
                    }
                    SentryManager.logEvent("scan", "Media was selected successfully in ScanFragment.");
                    onMediaReceived(uris);
                });
    }

    @Override
    boolean acceptsMedia() {
        return true;
    }

    /** One file is scanned; several get a summary of what they carry. */
    @Override
    void onMediaReceived(@NonNull List<Uri> uris) {
        if (uris.size() == 1) {
            scanUri(uris.get(0));
        } else if (!uris.isEmpty()) {
            scanSeveral(MediaPickerContracts.trimToMax(uris, MediaPickerContracts.MAX_PICK_ITEMS));
        }
    }

    /** Several files picked at once: a summary of what they carry rather than one file's list. */
    private void scanSeveral(@NonNull List<Uri> uris) {
        if (mediaSelector == null) {
            return;
        }
        mediaSelector.processMediaUrisAsync(uris, items -> {
            if (!isAdded() || items.isEmpty()) {
                return;
            }
            if (items.size() == 1) {
                scanUri(items.get(0).uri());
                return;
            }
            BatchScanSummary.show(this, items, this::openInCleanTab);
        });
    }

    private void scanUri(@NonNull Uri uri) {
        if (mediaSelector == null) {
            currentMediaItem = null;
            checkLocationPermissionAndDisplayMetadata(uri);
            return;
        }
        // The read grant, name and type come from the provider, which can be slow (a cloud file),
        // so they are read off the main thread. Only the latest pick is shown.
        int pick = ++scanPickCount;
        mediaSelector.processMediaUrisAsync(List.of(uri), items -> {
            if (pick != scanPickCount || !isAdded()) {
                return;
            }
            currentMediaItem = items.isEmpty() ? null : items.get(0);
            checkLocationPermissionAndDisplayMetadata(currentMediaItem != null ? currentMediaItem.uri() : uri);
        });
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_scan, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        SentryManager.logEvent("scan", "The ScanFragment view was created.");

        scanViewModel = new ViewModelProvider(requireActivity()).get(ScanViewModel.class);

        statusText = view.findViewById(R.id.statusText);
        progressText = view.findViewById(R.id.progressText);
        progressBar = view.findViewById(R.id.progressBar);
        progressContainer = view.findViewById(R.id.progressContainer);
        selectMediaButton = view.findViewById(R.id.selectButton);
        FabScroll.shrinkOnScroll(view.findViewById(R.id.scrollView),
                view.<ExtendedFloatingActionButton>findViewById(R.id.selectButton));

        emptyStateContainer = view.findViewById(R.id.emptyStateContainer);
        emptyStateSelectButton = view.findViewById(R.id.emptyStateSelectButton);
        metadataContentContainer = view.findViewById(R.id.metadataContentContainer);

        heroCard = view.findViewById(R.id.heroCard);
        heroThumbnail = view.findViewById(R.id.heroThumbnail);
        heroVideoIndicator = view.findViewById(R.id.heroVideoIndicator);
        heroFileName = view.findViewById(R.id.heroFileName);
        heroFormatBadge = view.findViewById(R.id.heroFormatBadge);
        heroFieldsCountBadge = view.findViewById(R.id.heroFieldsCountBadge);
        heroSizeBadge = view.findViewById(R.id.heroSizeBadge);
        heroRiskBadge = view.findViewById(R.id.heroRiskBadge);
        previewWarning = view.findViewById(R.id.scanPreviewWarning);

        locationPermissionBanner = view.findViewById(R.id.locationPermissionBanner);
        locationPermissionButton = view.findViewById(R.id.locationPermissionButton);

        metadataItemsRecycler = view.findViewById(R.id.metadataItemsRecycler);
        scanMetadataAdapter = new ScanMetadataAdapter();
        metadataItemsRecycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        metadataItemsRecycler.setAdapter(scanMetadataAdapter);
        metadataItemsRecycler.setNestedScrollingEnabled(false);

        metadataFooter = view.findViewById(R.id.metadataFooter);
        metadataCard = view.findViewById(R.id.metadataCard);
        setUpMetadataSearch(view);
        scanActionCardsScroll = view.findViewById(R.id.scanActionCardsScroll);
        scanActionCardsContainer = view.findViewById(R.id.scanActionCardsContainer);

        showEmptyState(true);
        metadataCard.setVisibility(View.GONE);

        emptyStateSelectButton.setOnClickListener(v -> onSelectMediaClicked());

        locationPermissionButton.setOnClickListener(v -> {
            if (permissionManager != null) {
                permissionManager.requestLocationPermission();
            }
        });

        mediaSelector = new MediaSelector(requireActivity());

        permissionManager = new PermissionManager(requireActivity(),
                new PermissionManager.PermissionCallback() {
                    @Override
                    public void onPermissionsGranted() {
                        syncSelectButtonForPickerAccess();
                    }

                    @Override
                    public void onPermissionsDenied() {
                        syncSelectButtonForPickerAccess();
                    }

                    @Override
                    public void onPermissionsRequestStarted() {
                        showStatus(getString(R.string.status_requesting_permissions));
                    }

                    @Override
                    public void onLocationPermissionGranted() {
                        if (currentMediaItem != null && lastMetadataSections != null) {
                            refreshLocationSection(currentMediaItem.uri());
                        } else if (currentMediaItem != null) {
                            displayMetadata(currentMediaItem.uri());
                        }
                    }
                });
        permissionManager.applyPendingPermissionResultIfAny(
                PermissionManager.STORAGE_PERMISSION_REQUEST_CODE,
                PermissionManager.LOCATION_PERMISSION_REQUEST_CODE);

        selectMediaButton.setOnClickListener(v -> onSelectMediaClicked());
        if (!isHidden()) {
            permissionManager.checkPermissions();
        }
        restoreScanUiIfNeeded();

        // Files opened from another app (ACTION_VIEW); delivered via MainActivity.
        scanViewModel.getPendingUri().observe(getViewLifecycleOwner(), pending -> {
            if (pending != null) {
                scanUri(scanViewModel.consumePendingUri());
            }
        });
    }

    private void onSelectMediaClicked() {
        if (permissionManager != null && permissionManager.shouldRequestStorageBeforePicker()) {
            permissionManager.requestStoragePermission();
        } else {
            openMediaPicker();
        }
    }

    private void showEmptyState(boolean show) {
        if (emptyStateContainer != null) {
            emptyStateContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (metadataContentContainer != null) {
            metadataContentContainer.setVisibility(show ? View.GONE : View.VISIBLE);
        }
        if (selectMediaButton != null) {
            selectMediaButton.setVisibility(show ? View.GONE : View.VISIBLE);
        }
    }

    private void restoreScanUiIfNeeded() {
        if (scanViewModel == null || !scanViewModel.hasMetadataToRestore()) {
            return;
        }
        lastMetadataSections = scanViewModel.getMetadataSections() != null
                ? new HashMap<>(scanViewModel.getMetadataSections()) : null;
        lastMetadataRows = scanViewModel.getMetadataRows();
        lastMetadataPlainText = scanViewModel.getMetadataPlainText();
        lastMapLatitude = scanViewModel.getMapLatitude();
        lastMapLongitude = scanViewModel.getMapLongitude();
        currentMediaItem = scanViewModel.getCurrentMediaItem();
        String status = scanViewModel.getStatusMessage();
        if (status != null && !status.isEmpty()) {
            showStatus(status);
        }
        showProgress(false);
        if (lastMetadataSections != null) {
            displayCombinedMetadata(lastMetadataSections);
            showHiddenPreviews(scanViewModel.getHiddenPreviews());
        }
    }

    private void syncScanStateToViewModel() {
        if (scanViewModel == null) {
            return;
        }
        scanViewModel.setMetadataSections(lastMetadataSections);
        scanViewModel.setMetadataRows(lastMetadataRows);
        scanViewModel.setMetadataPlainText(lastMetadataPlainText);
        if (!Double.isNaN(lastMapLatitude) && !Double.isNaN(lastMapLongitude)) {
            scanViewModel.setMapCoordinates(lastMapLatitude, lastMapLongitude);
        } else {
            scanViewModel.clearMapCoordinates();
        }
        scanViewModel.setCurrentMediaItem(currentMediaItem);
        if (statusText != null && statusText.getText() != null) {
            scanViewModel.setStatusMessage(statusText.getText().toString());
        }
    }

    private void checkLocationPermissionAndDisplayMetadata(Uri mediaUri) {
        displayMetadata(mediaUri);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (metadataCard != null && metadataCard.getVisibility() == View.VISIBLE) {
            updateScanActionCards(lastMetadataRows);
        }
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        updateRecentsPreview();
        if (!hidden && permissionManager != null) {
            permissionManager.checkPermissions();
            if (metadataCard != null && metadataCard.getVisibility() == View.VISIBLE) {
                updateScanActionCards(lastMetadataRows);
            }
        }
    }

    @Override
    void onHostPermissionFlowCompleted() {
        if (permissionManager != null) {
            permissionManager.applyPendingPermissionResultIfAny(
                    PermissionManager.STORAGE_PERMISSION_REQUEST_CODE,
                    PermissionManager.LOCATION_PERMISSION_REQUEST_CODE);
        }
        syncSelectButtonForPickerAccess();
    }

    @Override
    void handlePermissionResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        try {
            if (permissionManager != null) {
                permissionManager.handlePermissionResult(requestCode, permissions, grantResults);
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    @Override
    public void onDestroyView() {
        Activity activity = getActivity();
        if (activity != null) {
            SecureWindow.setSensitiveContentShowing(
                    activity, SecureWindow.SOURCE_SCAN, false);
        }
        MetadataDisplayer.cancelActiveScan();
        if (metadataSearchInput != null) {
            metadataSearchInput.removeCallbacks(applyMetadataSearch);
        }
        if (heroThumbnail != null) {
            try {
                Glide.with(heroThumbnail).clear(heroThumbnail);
            } catch (Exception ignored) {
            }
        }
        super.onDestroyView();
    }

    private void openMediaPicker() {
        try {
            SentryManager.logEvent("scan", "The app is launching the media picker in ScanFragment.");
            mediaPickerLauncher.launch(MediaPickerContracts.IMAGE_AND_VIDEO_MIME_TYPES);
        } catch (Exception e) {
            SentryManager.recordException(e);
            showStatus(getString(R.string.status_media_picker_fail));
        }
    }

    private void syncSelectButtonForPickerAccess() {
        if (permissionManager == null || selectMediaButton == null) {
            return;
        }
        if (permissionManager.isMediaPickerAvailable()) {
            selectMediaButton.setEnabled(true);
        } else {
            selectMediaButton.setEnabled(false);
            showStatus(getString(R.string.status_storage_permissions_required));
        }
    }

    private void refreshLocationSection(Uri mediaUri) {
        final int generation = scanGeneration.incrementAndGet();
        MetadataDisplayer.extractLocationSectionOnly(
                requireContext().getApplicationContext(),
                mediaUri,
                new MetadataDisplayer.LocationSectionCallback() {
                    @Override
                    public void onLocationSectionExtracted(@Nullable String locationSectionContent) {
                        if (generation != scanGeneration.get() || !isAdded() || lastMetadataSections == null) {
                            return;
                        }
                        Map<String, String> merged = new HashMap<>(lastMetadataSections);
                        if (locationSectionContent != null && !locationSectionContent.isEmpty()) {
                            merged.put(MetadataDisplayer.SECTION_LOCATION, locationSectionContent);
                        } else {
                            merged.remove(MetadataDisplayer.SECTION_LOCATION);
                        }
                        lastMetadataSections = merged;
                        double[] coords = MetadataDisplayer.resolveMapCoordinates(merged);
                        if (coords != null
                                && MetadataDisplayer.isUsableMapCoordinate(coords[0], coords[1])) {
                            lastMapLatitude = coords[0];
                            lastMapLongitude = coords[1];
                        }
                        displayCombinedMetadata(merged);
                        metadataFooter.setVisibility(View.GONE);
                    }

                    @Override
                    public void onExtractionFailed(String error) {
                        if (generation != scanGeneration.get() || !isAdded()) {
                            return;
                        }
                        SentryManager.logEvent("scan", "The location metadata refresh failed.");
                    }
                });
    }

    private void displayMetadata(Uri mediaUri) {
        try {
            final int generation = scanGeneration.incrementAndGet();
            final SentryId reportedBefore = SentryManager.lastReportedEventId();
            showStatus(getString(R.string.status_analyzing));
            showProgress(true);

            clearMetadataUi();
            clearMetadataSearch();
            lastMetadataSections = null;
            hiddenPreviews = null;
            if (scanViewModel != null) {
                scanViewModel.setHiddenPreviews(null);
            }
            metadataCard.setVisibility(View.GONE);
            clearCoordinateState();

            // A picked item already knows whether it is a video (worked out off the main thread);
            // only a file that arrived some other way asks its provider here, which can be slow.
            boolean isVideo;
            if (currentMediaItem != null && mediaUri.equals(currentMediaItem.uri())) {
                isVideo = currentMediaItem.isVideo();
            } else {
                String mimeType = requireContext().getContentResolver().getType(mediaUri);
                String fileName = mediaSelector != null ? mediaSelector.getFileName(mediaUri) : null;
                isVideo = MediaSelector.isVideoFromMimeAndName(mimeType, fileName);
            }

            // The worker tags its own operation with the type and permission: these keys belong to
            // the thread that sets them, and set here they would only tag later main-thread events.
            SentryManager.logEvent("scan", "The app is starting metadata extraction.");

            progressText.setText(isVideo ? R.string.status_extracting_media : R.string.status_extracting_image);

            finishActiveScanTransaction(SpanStatus.CANCELLED);
            final ITransaction transaction = SentryManager.startTransaction("scan.metadata_read");
            activeScanTransaction = transaction;
            final long scanStartMs = SystemClock.elapsedRealtime();
            final boolean scannedVideo = isVideo;
            MetadataDisplayer.extractSectionedMetadata(
                    requireContext().getApplicationContext(), mediaUri, transaction,
                    new MetadataDisplayer.SectionedMetadataCallback() {
                // Both callbacks arrive on the main thread (MetadataDisplayer delivers them there).
                @Override
                public void onMetadataExtracted(Map<String, String> metadataSections, boolean isVideo) {
                    transaction.setStatus(SpanStatus.OK);
                    finishScanTransaction(transaction);
                    if (!isAdded() || generation != scanGeneration.get()) {
                        return; // a newer scan replaced this one: nobody sees this result
                    }
                    AppMetrics.item(AppMetrics.SCAN, isVideo, AppMetrics.SUCCESS,
                            SystemClock.elapsedRealtime() - scanStartMs);
                    try {
                        lastMetadataSections = new HashMap<>(metadataSections);
                        showProgress(false);
                        showStatus(getString(R.string.status_extraction_complete));

                        double[] coords = MetadataDisplayer.resolveMapCoordinates(metadataSections);
                        if (coords != null
                                && MetadataDisplayer.isUsableMapCoordinate(coords[0], coords[1])) {
                            lastMapLatitude = coords[0];
                            lastMapLongitude = coords[1];
                        } else {
                            clearMapPreviewCoordinatesOnly();
                        }
                        displayCombinedMetadata(metadataSections);
                        syncScanStateToViewModel();
                        if (!isVideo) {
                            findHiddenPreviews(mediaUri, generation);
                        }
                        ReviewPrompt.onJobSucceeded(ScanFragment.this);

                        String locationSection = metadataSections.get(MetadataDisplayer.SECTION_LOCATION);
                        boolean hasLocationRows = locationSection != null && !locationSection.trim().isEmpty();
                        if (permissionManager.needsLocationPermission() && !hasLocationRows) {
                            if (locationPermissionBanner != null) {
                                locationPermissionBanner.setVisibility(View.VISIBLE);
                            }
                        } else if (permissionManager.needsLocationPermission()
                                && locationSection != null
                                && locationSection.contains(
                                        getString(R.string.metadata_location_permission_needed))) {
                            permissionManager.requestLocationPermission();
                        }
                    } catch (Exception e) {
                        SentryManager.recordException(e);
                    }
                }

                @Override
                public void onExtractionFailed(String error) {
                    transaction.setStatus(SpanStatus.INTERNAL_ERROR);
                    finishScanTransaction(transaction);
                    if (!isAdded() || generation != scanGeneration.get()) {
                        return; // a newer scan replaced this one
                    }
                    AppMetrics.item(AppMetrics.SCAN, scannedVideo, AppMetrics.FAILED, -1);
                    lastMetadataSections = null;
                    showProgress(false);
                    showStatus(getString(R.string.status_extraction_fail));
                    clearMetadataUi();
                    List<ScanMetadataAdapter.Entry> errorRow = new ArrayList<>();
                    errorRow.add(ScanMetadataAdapter.Entry.row(null, getString(R.string.scan_extraction_fail)));
                    scanMetadataAdapter.setEntries(errorRow);
                    metadataSearchLayout.setVisibility(View.GONE);
                    updateNoMatches();
                    showEmptyState(false);
                    metadataCard.setVisibility(View.VISIBLE);
                    clearCoordinateState();
                    SentryManager.logEvent("scan", "Metadata extraction failed.");
                    ErrorFeedbackPrompt.offer(
                            getView(), SentryManager.reportedSince(reportedBefore));
                }
            });
        } catch (Exception e) {
            SentryManager.recordException(e);
            showProgress(false);
            showStatus(getString(R.string.status_extraction_media_fail));
        }
    }

    private void displayCombinedMetadata(Map<String, String> sections) {
        clearMetadataUi();

        List<Pair<String, String>> allRows = new ArrayList<>();
        for (Map.Entry<String, String> e : sections.entrySet()) {
            String content = e.getValue();
            if (content != null && !content.trim().isEmpty()) {
                allRows.addAll(parseMetadataBlockToRows(content));
            }
        }
        Collections.sort(allRows, METADATA_ROW_KEY_ORDER);
        lastMetadataRows = allRows;
        lastMetadataPlainText = metadataPlainTextFromRows(allRows);

        if (allRows.isEmpty()) {
            showEmptyState(true);
            metadataCard.setVisibility(View.GONE);
            clearCoordinateState();
            syncScanStateToViewModel();
            return;
        }

        showEmptyState(false);
        updateHeroCard(currentMediaItem, allRows, sections);

        List<ScanMetadataAdapter.Entry> adapterEntries = new ArrayList<>();
        String[] orderedSectionIds = {
                MetadataDisplayer.SECTION_BASIC_INFO,
                MetadataDisplayer.SECTION_CAMERA_DETAILS,
                MetadataDisplayer.SECTION_LOCATION,
                MetadataDisplayer.SECTION_EMBEDDED,
                MetadataDisplayer.SECTION_TECHNICAL
        };
        boolean isVideo = currentMediaItem != null && currentMediaItem.isVideo();
        Map<String, Integer> availableSections = new HashMap<>();

        for (String sectionId : orderedSectionIds) {
            String content = sections.get(sectionId);
            if (content != null && !content.trim().isEmpty()) {
                List<Pair<String, String>> rows = parseMetadataBlockToRows(content);
                Collections.sort(rows, METADATA_ROW_KEY_ORDER);
                if (!rows.isEmpty()) {
                    availableSections.put(sectionId, rows.size());
                    String title = getSectionTitle(sectionId, isVideo);
                    int iconRes = getSectionIcon(sectionId);
                    adapterEntries.add(ScanMetadataAdapter.Entry.header(sectionId, title, iconRes, rows.size()));
                    for (Pair<String, String> row : rows) {
                        adapterEntries.add(ScanMetadataAdapter.Entry.row(sectionId, row.first, row.second));
                    }
                }
            }
        }

        for (Map.Entry<String, String> entry : sections.entrySet()) {
            String sectionId = entry.getKey();
            boolean handled = false;
            for (String id : orderedSectionIds) {
                if (id.equals(sectionId)) {
                    handled = true;
                    break;
                }
            }
            if (!handled && entry.getValue() != null && !entry.getValue().trim().isEmpty()) {
                List<Pair<String, String>> rows = parseMetadataBlockToRows(entry.getValue());
                Collections.sort(rows, METADATA_ROW_KEY_ORDER);
                if (!rows.isEmpty()) {
                    availableSections.put(sectionId, rows.size());
                    adapterEntries.add(ScanMetadataAdapter.Entry.header(sectionId, formatCustomSectionTitle(sectionId), R.drawable.ic_scan, rows.size()));
                    for (Pair<String, String> row : rows) {
                        adapterEntries.add(ScanMetadataAdapter.Entry.row(sectionId, row.first, row.second));
                    }
                }
            }
        }

        scanMetadataAdapter.setEntries(adapterEntries);
        metadataSearchLayout.setVisibility(View.VISIBLE);
        updateNoMatches();
        metadataCard.setVisibility(View.VISIBLE);

        updateScanActionCards(allRows);
        syncScanStateToViewModel();
    }

    private void updateHeroCard(@Nullable MediaItem mediaItem,
                               @NonNull List<Pair<String, String>> allRows,
                               @NonNull Map<String, String> sections) {
        if (heroCard == null) {
            return;
        }
        heroCard.setVisibility(View.VISIBLE);
        updateRecentsPreview();

        if (mediaItem != null) {
            Glide.with(heroThumbnail)
                    .load(mediaItem.uri())
                    .override(180, 180)
                    .placeholder(R.drawable.placeholder_image)
                    .error(R.drawable.error_image)
                    .centerCrop()
                    .into(heroThumbnail);

            heroVideoIndicator.setVisibility(mediaItem.isVideo() ? View.VISIBLE : View.GONE);
            String name = mediaItem.fileName();
            if (name == null || name.isEmpty()) {
                name = mediaSelector != null ? mediaSelector.getFileName(mediaItem.uri())
                        : getString(R.string.scan_default_file_name);
            }
            heroFileName.setText(name);

            String format = resolveMediaFormat(mediaItem);
            heroFormatBadge.setText(format);
            heroFormatBadge.setVisibility(View.VISIBLE);
        } else {
            heroVideoIndicator.setVisibility(View.GONE);
            heroFileName.setText(R.string.scan_metadata);
            heroFormatBadge.setVisibility(View.GONE);
        }

        heroFieldsCountBadge.setText(getResources().getQuantityString(
                R.plurals.scan_hero_fields_count, allRows.size(), allRows.size()));
        heroFieldsCountBadge.setVisibility(allRows.isEmpty() ? View.GONE : View.VISIBLE);

        String sizeText = resolveFileSizeFromRows(allRows);
        if (sizeText != null && !sizeText.isEmpty()) {
            heroSizeBadge.setText(sizeText);
            heroSizeBadge.setVisibility(View.VISIBLE);
        } else {
            heroSizeBadge.setVisibility(View.GONE);
        }

        String locationSection = sections.get(MetadataDisplayer.SECTION_LOCATION);
        boolean hasLocationRows = locationSection != null && !locationSection.trim().isEmpty();
        List<String> risks = new ArrayList<>();
        if (hasLocationRows) {
            risks.add(getString(R.string.scan_risk_location));
        }
        for (Pair<String, String> row : allRows) {
            if (row.first != null && row.first.toLowerCase(Locale.ROOT).contains("serial")) {
                risks.add(getString(R.string.scan_risk_serial));
                break;
            }
        }
        heroRiskBadge.setText(TextUtils.join(" · ", risks));
        heroRiskBadge.setVisibility(risks.isEmpty() ? View.GONE : View.VISIBLE);

        if (permissionManager != null && permissionManager.needsLocationPermission() && !hasLocationRows) {
            if (locationPermissionBanner != null) {
                locationPermissionBanner.setVisibility(View.VISIBLE);
            }
        } else if (locationPermissionBanner != null) {
            locationPermissionBanner.setVisibility(View.GONE);
        }
    }

    private String resolveMediaFormat(@NonNull MediaItem item) {
        try {
            String mime = requireContext().getContentResolver().getType(item.uri());
            if (mime != null) {
                int slash = mime.indexOf('/');
                if (slash >= 0 && slash < mime.length() - 1) {
                    return mime.substring(slash + 1).toUpperCase(Locale.ROOT);
                }
            }
        } catch (Exception ignored) {
        }
        String name = item.fileName();
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                return name.substring(dot + 1).toUpperCase(Locale.ROOT);
            }
        }
        return getString(item.isVideo() ? R.string.convert_item_type_video : R.string.convert_item_type_image)
                .toUpperCase(Locale.getDefault());
    }

    @Nullable
    private static String resolveFileSizeFromRows(List<Pair<String, String>> rows) {
        for (Pair<String, String> row : rows) {
            if (row.first != null) {
                String k = row.first.toUpperCase(Locale.ROOT);
                if ("FILE_SIZE".equals(k) || "FILE SIZE".equals(k) || "SIZE".equals(k)) {
                    return row.second;
                }
            }
        }
        return null;
    }

    private String getSectionTitle(String sectionId, boolean isVideo) {
        if (MetadataDisplayer.SECTION_BASIC_INFO.equals(sectionId)) {
            String raw = getString(isVideo ? R.string.metadata_video_properties_header : R.string.metadata_image_properties_header);
            return cleanHeaderString(raw);
        } else if (MetadataDisplayer.SECTION_CAMERA_DETAILS.equals(sectionId)) {
            return cleanHeaderString(getString(R.string.metadata_camera_information_header));
        } else if (MetadataDisplayer.SECTION_LOCATION.equals(sectionId)) {
            return cleanHeaderString(getString(R.string.metadata_location_information_header));
        } else if (MetadataDisplayer.SECTION_TECHNICAL.equals(sectionId)) {
            return cleanHeaderString(getString(R.string.metadata_technical_details_header));
        } else if (MetadataDisplayer.SECTION_EMBEDDED.equals(sectionId)) {
            return getString(R.string.metadata_embedded_data_header);
        }
        return formatCustomSectionTitle(sectionId);
    }

    private static String cleanHeaderString(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.endsWith(":")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private int getSectionIcon(String sectionId) {
        if (MetadataDisplayer.SECTION_BASIC_INFO.equals(sectionId)) {
            return R.drawable.ic_info_outline_20;
        } else if (MetadataDisplayer.SECTION_CAMERA_DETAILS.equals(sectionId)) {
            return R.drawable.ic_camera_24;
        } else if (MetadataDisplayer.SECTION_LOCATION.equals(sectionId)) {
            return R.drawable.ic_map_24;
        } else if (MetadataDisplayer.SECTION_TECHNICAL.equals(sectionId)) {
            return R.drawable.ic_scan;
        } else if (MetadataDisplayer.SECTION_EMBEDDED.equals(sectionId)) {
            return R.drawable.ic_search;
        }
        return R.drawable.ic_scan;
    }

    private String formatCustomSectionTitle(String sectionId) {
        if (sectionId == null || sectionId.isEmpty()) {
            return getString(R.string.scan_section_details);
        }
        String[] words = sectionId.replace('_', ' ').split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (!w.isEmpty()) {
                sb.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) {
                    sb.append(w.substring(1).toLowerCase(Locale.ROOT));
                }
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }

    /**
     * Filters the metadata list as the user types. The field restores its own text after a
     * rotation, which re-applies the filter; scanning a new file clears it.
     */
    private void setUpMetadataSearch(@NonNull View view) {
        metadataSearchLayout = view.findViewById(R.id.metadataSearchLayout);
        metadataSearchInput = view.findViewById(R.id.metadataSearchInput);
        metadataNoMatches = view.findViewById(R.id.metadataNoMatches);
        metadataSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                metadataSearchInput.removeCallbacks(applyMetadataSearch);
                metadataSearchInput.postDelayed(applyMetadataSearch, SEARCH_DEBOUNCE_MS);
            }
        });
        metadataSearchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) {
                return false;
            }
            InputMethodManager imm = v.getContext().getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
            }
            v.clearFocus();
            return true;
        });
    }

    private void applyMetadataSearch() {
        Editable text = metadataSearchInput.getText();
        scanMetadataAdapter.setQuery(text != null ? text.toString() : null);
        updateNoMatches();
    }

    private void clearMetadataSearch() {
        metadataSearchInput.setText(null);
        metadataSearchInput.clearFocus();
        // Apply now rather than after the pause, so the next file never shows through the old query.
        metadataSearchInput.removeCallbacks(applyMetadataSearch);
        applyMetadataSearch();
    }

    private void updateNoMatches() {
        metadataNoMatches.setVisibility(scanMetadataAdapter.hasQuery()
                && scanMetadataAdapter.getItemCount() == 0 ? View.VISIBLE : View.GONE);
    }

    /**
     * Keeps the recent apps preview from showing a scanned photo and its metadata (a location,
     * say) while this tab shows them.
     */
    private void updateRecentsPreview() {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        boolean showing = !isHidden() && getView() != null
                && heroCard != null && heroCard.getVisibility() == View.VISIBLE;
        SecureWindow.setSensitiveContentShowing(
                activity, SecureWindow.SOURCE_SCAN, showing);
    }

    /**
     * Works out the photo's hidden previews off the main thread and shows them once ready, if the
     * same file is still on screen.
     */
    private void findHiddenPreviews(@NonNull Uri mediaUri, int generation) {
        Context app = requireContext().getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            HiddenPreviews.Analysis analysis = SentryManager.inSpan("scan.hidden_previews",
                    () -> HiddenPreviews.analyze(app, mediaUri));
            AppMetrics.hiddenPreviews(analysis.previews.size(), analysis.mismatchCount());
            main.post(() -> {
                if (!isAdded() || generation != scanGeneration.get()) {
                    return; // another file replaced this one
                }
                hiddenPreviews = analysis;
                if (scanViewModel != null) {
                    scanViewModel.setHiddenPreviews(analysis);
                }
                showHiddenPreviews(analysis);
            });
        }, "redact-hidden-previews").start();
    }

    private void showHiddenPreviews(@Nullable HiddenPreviews.Analysis analysis) {
        hiddenPreviews = analysis;
        if (analysis == null || analysis.previews.isEmpty()) {
            scanMetadataAdapter.setPreviews(null, null);
            if (previewWarning != null) {
                previewWarning.setVisibility(View.GONE);
            }
            return;
        }
        scanMetadataAdapter.setPreviews(analysis, source -> {
            if (isAdded()) {
                HiddenPreviewSheet.show(requireContext(), analysis, source);
            }
        });
        if (previewWarning != null) {
            previewWarning.setVisibility(analysis.anyMismatch() ? View.VISIBLE : View.GONE);
        }
    }

    private void clearMetadataUi() {
        scanMetadataAdapter.clear();
        scanMetadataAdapter.setPreviews(null, null);
        if (previewWarning != null) {
            previewWarning.setVisibility(View.GONE);
        }
        lastMetadataRows = List.of();
        lastMetadataPlainText = "";
        metadataFooter.setVisibility(View.GONE);
        metadataFooter.setText("");
        if (heroCard != null) {
            heroCard.setVisibility(View.GONE);
        }
        updateRecentsPreview();
        if (locationPermissionBanner != null) {
            locationPermissionBanner.setVisibility(View.GONE);
        }
        clearScanActionCards();
        showEmptyState(true);
    }

    private void updateScanActionCards(List<Pair<String, String>> allRows) {
        clearScanActionCards();
        boolean added = false;

        addScanActionCard(R.drawable.ic_add_photo, getString(R.string.button_select_media),
                v -> onSelectMediaClicked());
        added = true;

        boolean hasCoords = !Double.isNaN(lastMapLatitude) && !Double.isNaN(lastMapLongitude)
                && MetadataDisplayer.isUsableMapCoordinate(lastMapLatitude, lastMapLongitude);
        if (hasCoords) {
            double latForMaps = lastMapLatitude;
            double lonForMaps = lastMapLongitude;
            addScanActionCard(R.drawable.ic_map_24, getString(R.string.scan_open_coordinates_in_maps),
                    v -> onOpenCoordinatesInMaps(latForMaps, lonForMaps));
            added = true;
        }

        if (currentMediaItem != null) {
            addScanActionCard(R.drawable.ic_clean, getString(R.string.scan_clean_this_file),
                    v -> openInCleanTab(currentMediaItem));
            addScanActionCard(R.drawable.ic_convert, getString(R.string.scan_convert_this_file),
                    v -> openInConvertTab(currentMediaItem));
            MediaItem censorable = currentMediaItem;
            addScanActionCard(R.drawable.ic_censor, getString(censorable.isVideo()
                            ? R.string.scan_censor_this_video : R.string.scan_censor_this_photo),
                    v -> openInCensorTab(censorable));
            added = true;
        }

        String cameraLabel = cameraLabelFromMetadataRows(allRows);
        if (cameraLabel != null && !cameraLabel.isEmpty()) {
            addScanActionCard(R.drawable.ic_camera_24, getString(R.string.scan_copy_camera),
                    v -> copyPlainTextToClipboard(cameraLabel));
            added = true;
        }

        if (lastMetadataPlainText != null && !lastMetadataPlainText.isEmpty()) {
            addScanActionCard(R.drawable.ic_content_copy_24, getString(R.string.scan_copy_all_metadata),
                    v -> copyPlainTextToClipboard(lastMetadataPlainText));
            String report = lastMetadataPlainText;
            addScanActionCard(R.drawable.ic_share, getString(R.string.scan_share_report),
                    v -> shareReport(report));
            added = true;
        }

        if (added) {
            scanActionCardsScroll.setVisibility(View.VISIBLE);
        }
    }

    private void addScanActionCard(int iconRes, String contentDescription, View.OnClickListener listener) {
        MaterialButton button = (MaterialButton) LayoutInflater.from(requireContext())
                .inflate(R.layout.item_scan_action_card, scanActionCardsContainer, false);
        button.setIconResource(iconRes);
        button.setText(contentDescription);
        button.setContentDescription(contentDescription);
        button.setOnClickListener(listener);
        scanActionCardsContainer.addView(button);
    }

    @Nullable
    private static String cameraLabelFromMetadataRows(List<Pair<String, String>> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        String make = null;
        String model = null;
        for (Pair<String, String> row : rows) {
            if (row.first == null) {
                continue;
            }
            String key = row.first.toUpperCase(Locale.ROOT);
            String value = row.second;
            if (value == null) {
                continue;
            }
            value = value.trim();
            if (value.isEmpty()) {
                continue;
            }
            if ("MAKE".equals(key)) {
                make = value;
            } else if ("MODEL".equals(key)) {
                model = value;
            }
        }
        if (make == null && model == null) {
            return null;
        }
        if (make == null) {
            return model;
        }
        if (model == null) {
            return make;
        }
        return make + " " + model;
    }

    /**
     * Hands the whole report to an app the person picks, as text: for a support question, or to
     * show someone what a file gives away. The first time, it says what the report can hold.
     */
    private void shareReport(@NonNull String report) {
        if (AppPreferences.hasConsentedToShareReport(requireContext())) {
            sendReport(report);
            return;
        }
        FoldDialogs.place(new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.scan_share_report_consent_title)
                .setMessage(R.string.scan_share_report_consent_message)
                .setPositiveButton(R.string.scan_maps_consent_continue, (dialog, which) -> {
                    AppPreferences.setConsentedToShareReport(requireContext(), true);
                    sendReport(report);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show());
    }

    private void sendReport(@NonNull String report) {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.scan_share_report_subject))
                .putExtra(Intent.EXTRA_TEXT, report);
        SentryManager.logEvent("scan", "A metadata report is being shared as text.");
        try {
            startActivity(Intent.createChooser(send, getString(R.string.scan_share_report)));
        } catch (ActivityNotFoundException e) {
            SentryManager.logEvent("scan", "No app can take a metadata report shared as text.");
            AppMetrics.externalAppMissing(AppMetrics.EXTERNAL_SHARE_SHEET);
            Notice.show(requireContext(), R.string.scan_share_report_unavailable, false);
        }
    }

    private void copyPlainTextToClipboard(@NonNull String text) {
        if (SensitiveClipboard.copy(requireContext(), getString(R.string.scan_metadata), text)) {
            Haptics.confirm(getView());
            Notice.show(requireContext(), R.string.scan_copied_to_clipboard, false);
        }
    }

    /**
     * Opening a coordinate in the maps app hands the GPS location to a separate, third-party
     * app, unlike every other Scan action, which stays entirely on-device, so the first use
     * requires explicit consent. Once given, it's remembered and this goes straight to Maps.
     */
    private void onOpenCoordinatesInMaps(double latitude, double longitude) {
        if (AppPreferences.hasConsentedToOpenLocationInMaps(requireContext())) {
            openCoordinatesInMaps(latitude, longitude);
            return;
        }
        FoldDialogs.place(new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.scan_maps_consent_title)
                .setMessage(R.string.scan_maps_consent_message)
                .setPositiveButton(R.string.scan_maps_consent_continue, (dialog, which) -> {
                    AppPreferences.setConsentedToOpenLocationInMaps(requireContext(), true);
                    openCoordinatesInMaps(latitude, longitude);
                })
                .setNegativeButton(R.string.button_cancel, null)
                .show());
    }

    private void openCoordinatesInMaps(double latitude, double longitude) {
        String coords = String.format(Locale.US, "%.7f,%.7f", latitude, longitude);
        Uri geoUri = Uri.parse("geo:" + coords + "?q=" + coords);
        Intent intent = new Intent(Intent.ACTION_VIEW, geoUri);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            AppMetrics.externalAppMissing(AppMetrics.EXTERNAL_MAPS);
            Notice.show(requireContext(), R.string.scan_maps_not_available, false);
        }
    }

    private void openInCleanTab(@NonNull MediaItem item) {
        openInCleanTab(List.of(item));
    }

    private void openInCleanTab(@NonNull List<MediaItem> items) {
        MainViewModel viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        viewModel.setSelectedItems(new ArrayList<>(items));
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_clean);
        }
    }

    private void openInCensorTab(@NonNull MediaItem item) {
        new ViewModelProvider(requireActivity()).get(CensorViewModel.class)
                .requestOpen(item.uri());
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_censor);
        }
    }

        private void openInConvertTab(@NonNull MediaItem item) {
        MainViewModel viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        viewModel.setConvertSelectedItems(List.of(item));
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_convert);
        }
    }

    @NonNull
    private static String metadataPlainTextFromRows(@NonNull List<Pair<String, String>> rows) {
        StringBuilder sb = new StringBuilder();
        for (Pair<String, String> row : rows) {
            if (row.first != null && !row.first.isEmpty()) {
                sb.append(MetadataLabels.format(row.first)).append(": ");
            }
            if (row.second != null) {
                sb.append(row.second);
            }
            sb.append('\n');
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\n') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    private void clearScanActionCards() {
        scanActionCardsContainer.removeAllViews();
        scanActionCardsScroll.setVisibility(View.GONE);
    }

    private static List<Pair<String, String>> parseMetadataBlockToRows(String block) {
        List<Pair<String, String>> rows = new ArrayList<>();
        if (block.indexOf('\u001e') >= 0 || block.indexOf('\u001f') >= 0) {
            // A block of one record has no trailing record separator (trimmed as whitespace).
            for (String entry : block.split("\u001e", -1)) {
                if (entry.isEmpty()) {
                    continue;
                }
                int sep = entry.indexOf('\u001f');
                if (sep <= 0) {
                    rows.add(Pair.create(null, entry.trim()));
                    continue;
                }
                String key = entry.substring(0, sep).trim();
                String value = entry.substring(sep + 1);
                rows.add(Pair.create(key.isEmpty() ? null : key, value));
            }
        } else {
            for (String rawLine : block.split("\n")) {
                String line = rawLine.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int sep = line.indexOf(':');
                if (sep <= 0) {
                    rows.add(Pair.create(null, line));
                    continue;
                }
                String key = line.substring(0, sep).trim();
                String value = line.substring(sep + 1).trim();
                rows.add(Pair.create(key.isEmpty() ? null : key, value));
            }
        }
        return rows;
    }

    private void clearMapPreviewCoordinatesOnly() {
        lastMapLatitude = Double.NaN;
        lastMapLongitude = Double.NaN;
    }

    private void clearCoordinateState() {
        clearMapPreviewCoordinatesOnly();
        clearScanActionCards();
    }

    /**
     * Finishes {@code transaction}, a scan's, and forgets it only if it is still the active one: a
     * scan that was replaced must not drop the newer scan's, which would then never be finished.
     */
    private void finishScanTransaction(@NonNull ITransaction transaction) {
        if (!transaction.isFinished()) {
            transaction.finish();
        }
        if (activeScanTransaction == transaction) {
            activeScanTransaction = null;
        }
    }

    private void finishActiveScanTransaction(SpanStatus status) {
        if (activeScanTransaction != null && !activeScanTransaction.isFinished()) {
            activeScanTransaction.setStatus(status);
            activeScanTransaction.finish();
        }
        activeScanTransaction = null;
    }

    private void showProgress(boolean show) {
        if (progressBar != null) {
            progressBar.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (progressText != null) {
            progressText.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (progressContainer != null) {
            progressContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    private void showStatus(String message) {
        statusText.setText(message);
        boolean isRoutineMessage = message == null || message.isEmpty()
                || message.equals(getString(R.string.scan_status_ready))
                || message.equals(getString(R.string.status_extraction_complete));
        statusText.setVisibility(isRoutineMessage ? View.GONE : View.VISIBLE);
    }
}
