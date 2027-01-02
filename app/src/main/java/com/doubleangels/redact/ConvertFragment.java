package com.doubleangels.redact;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.doubleangels.redact.ui.FabScroll;
import com.doubleangels.redact.ui.Haptics;
import com.doubleangels.redact.ui.MainViewModel;
import com.doubleangels.redact.ui.Notice;
import com.doubleangels.redact.ui.SummaryCard;
import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.ConvertFileAdapter;
import com.doubleangels.redact.media.FormatConverter;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.media.MediaPickerContracts;
import com.doubleangels.redact.media.MediaSelector;
import com.doubleangels.redact.media.ProcessingResourceWarnings;
import com.doubleangels.redact.permission.PermissionManager;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;
import com.doubleangels.redact.ui.ErrorFeedbackPrompt;
import com.doubleangels.redact.ui.FailedFiles;
import com.doubleangels.redact.ui.ReviewPrompt;
import com.doubleangels.redact.ui.ScanViewModel;
import com.doubleangels.redact.ui.OpenResult;
import com.doubleangels.redact.ui.ShareResults;
import com.doubleangels.redact.ui.UIStateManager;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Converts images to JPEG, PNG, WebP, or HEIC and transcodes videos to MP4; saves under
 * Pictures/Redact or Movies/Redact respectively.
 */
public class ConvertFragment extends TabFragment {


    private PermissionManager permissionManager;
    private MediaSelector mediaSelector;
    private MainViewModel viewModel;

    private MaterialButton selectButton;
    @Nullable
    private List<MediaItem> lastObservedConvertItems;
    /** The convert state this view saw last, so finishing a run buzzes once and a replay does not. */
    private MainViewModel.ProcessingState lastObservedConvertState;

    private MaterialButton convertButton;
    private TextView statusText;
    private MaterialButton shareResultsButton;
    @Nullable private MaterialButton convertFailedButton;
    private View scanResultButton;
    private ImageButton openResultButton;
    private LinearLayout progressContainer;
    private TextView progressText;
    private LinearProgressIndicator progressBar;
    private ConvertFileAdapter convertFileAdapter;
    private View formatSection;
    private TextView formatLabel;
    private TextView formatBadge;
    private ChipGroup formatChipGroup;
    private ChipGroup videoFormatChipGroup;
    private ChipGroup imageQualityChipGroup;
    private View imageQualityLabel;
    private View imageFormatLabel;
    private View videoFormatLabel;
    /** True once the user taps a format chip; the default then stops overriding it as the selection changes. */
    private boolean userPickedImageFormat;
    private boolean userPickedVideoFormat;
    private TextView filesCountBadge;

    private View emptyStateContainer;
    private MaterialButton emptyStateSelectButton;
    private View convertContentContainer;
    private TextView convertSelectedCountText;
    private MaterialButton convertClearButton;
    private View convertSummaryCard;

    private ActivityResultLauncher<String[]> mediaPickerLauncher;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        if (getActivity() != null) {
            mediaSelector = new MediaSelector(requireActivity());
        }
        mediaPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(),
                uris -> {
                    if (uris == null || uris.isEmpty()) {
                        return;
                    }
                    SentryManager.logEvent("convert", "Media was selected successfully in ConvertFragment.");
                    onMediaReceived(uris);
                });
    }

    @Override
    boolean acceptsMedia() {
        return true;
    }

    /** Files picked, dropped or pasted join the selection, as many as a batch takes. */
    @Override
    void onMediaReceived(@NonNull List<Uri> received) {
        List<Uri> uris = received;
        boolean tooMany = uris.size() > MediaPickerContracts.MAX_PICK_ITEMS;
        if (tooMany) {
            showSelectionCapped();
            uris = MediaPickerContracts.trimToMax(uris, MediaPickerContracts.MAX_PICK_ITEMS);
        }
        if (mediaSelector != null && viewModel != null) {
            mediaSelector.processMediaUrisAsync(uris, items -> {
                if (viewModel.addConvertSelectedItems(items) > 0 && !tooMany && isAdded()) {
                    showSelectionCapped();
                }
            });
        }
    }

    private void showSelectionCapped() {
        Notice.show(requireContext(),
                getString(R.string.media_picker_selection_capped, MediaPickerContracts.MAX_PICK_ITEMS), true);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_convert, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        SentryManager.logEvent("convert", "The ConvertFragment view was created.");

        statusText = view.findViewById(R.id.statusText);
        shareResultsButton = view.findViewById(R.id.shareResultsButton);
        shareResultsButton.setOnClickListener(v -> {
            Haptics.tick(v);
            ShareResults.share(
                    requireContext(), viewModel.getConvertOutputs());
        });
        convertFailedButton = view.findViewById(R.id.convertFailedButton);
        scanResultButton = view.findViewById(R.id.scanResultButton);
        scanResultButton.setOnClickListener(v -> {
            Haptics.tick(v);
            openResultInScan();
        });
        openResultButton = view.findViewById(R.id.openResultButton);
        openResultButton.setOnClickListener(v -> {
            Haptics.tick(v);
            OpenResult.openAll(requireActivity(), viewModel.getConvertOutputs(),
                    viewModel.getConvertSelectedItems().getValue());
        });
        progressContainer = view.findViewById(R.id.progressContainer);
        progressText = view.findViewById(R.id.progressText);
        progressBar = view.findViewById(R.id.progressBar);
        convertButton = view.findViewById(R.id.convertButton);
        FabScroll.shrinkOnScroll(view.findViewById(R.id.convertScrollView),
                view.<ExtendedFloatingActionButton>findViewById(R.id.convertButton),
                view.<ExtendedFloatingActionButton>findViewById(R.id.shareResultsButton));
        selectButton = view.findViewById(R.id.selectButton);
        formatSection = view.findViewById(R.id.formatSection);
        formatLabel = view.findViewById(R.id.formatLabel);
        formatBadge = view.findViewById(R.id.formatBadge);
        formatChipGroup = view.findViewById(R.id.formatChipGroup);
        videoFormatChipGroup = view.findViewById(R.id.videoFormatChipGroup);
        imageQualityChipGroup = view.findViewById(R.id.imageQualityChipGroup);
        imageQualityLabel = view.findViewById(R.id.imageQualityLabel);
        imageFormatLabel = view.findViewById(R.id.imageFormatLabel);
        videoFormatLabel = view.findViewById(R.id.videoFormatLabel);

        emptyStateContainer = view.findViewById(R.id.emptyStateContainer);
        emptyStateSelectButton = view.findViewById(R.id.emptyStateSelectButton);
        convertContentContainer = view.findViewById(R.id.convertContentContainer);
        convertSummaryCard = view.findViewById(R.id.convertSummaryCard);
        SummaryCard.bind(convertSummaryCard, R.drawable.ic_convert, R.string.convert_status_hint,
                R.string.button_add_files, AppPreferences.HINT_CONVERT);
        convertSelectedCountText = view.findViewById(R.id.summaryTitle);
        convertClearButton = view.findViewById(R.id.summaryClearButton);
        filesCountBadge = view.findViewById(R.id.filesCountBadge);

        if (emptyStateSelectButton != null) {
            emptyStateSelectButton.setOnClickListener(v -> onSelectFilesClicked());
        }
        if (convertClearButton != null) {
            convertClearButton.setOnClickListener(v -> {
                offerUndoClear(viewModel, viewModel.clearConvertSelectedItems());
            });
        }

        // HEIC needs Android 14.
        view.findViewById(R.id.chipFormatHeif).setVisibility(
                FormatConverter.effectiveImageFormatIndex(3) == 3 ? View.VISIBLE : View.GONE);
        formatChipGroup.setOnCheckedStateChangeListener((group, checkedIds) -> updateFormatBadge());
        videoFormatChipGroup.setOnCheckedStateChangeListener((group, checkedIds) -> updateFormatBadge());
        onChipTapped(formatChipGroup, () -> userPickedImageFormat = true);
        onChipTapped(videoFormatChipGroup, () -> userPickedVideoFormat = true);

        for (int i = 0; i < imageQualityChipGroup.getChildCount(); i++) {
            // The chips show the setting; a checked state restored with the view would be stale.
            imageQualityChipGroup.getChildAt(i).setSaveEnabled(false);
        }
        onChipTapped(imageQualityChipGroup, () -> AppPreferences.setImageQualityPreset(
                requireContext(), selectedIndex(imageQualityChipGroup)));
        showImageQuality();

        RecyclerView recyclerView = view.findViewById(R.id.convertFileList);
        recyclerView.setLayoutManager(new LinearLayoutManager(requireContext()));
        convertFileAdapter = new ConvertFileAdapter();
        convertFileAdapter.setOnItemRemoveListener((position, item) -> {
            if (viewModel.getConvertProcessingState().getValue()
                    != MainViewModel.ProcessingState.PROCESSING) {
                List<MediaItem> current = currentSelectedItems();
                if (position >= 0 && position < current.size()) {
                    List<MediaItem> updated = new ArrayList<>(current);
                    updated.remove(position);
                    viewModel.setConvertSelectedItems(updated);
                }
            }
        });
        recyclerView.setAdapter(convertFileAdapter);

        permissionManager = new PermissionManager(
                requireActivity(),
                new PermissionManager.PermissionCallback() {
                    @Override
                    public void onPermissionsGranted() {
                        showIdleStatus(R.string.convert_status_ready);
                        selectButton.setEnabled(true);
                    }

                    @Override
                    public void onPermissionsDenied() {
                        if (permissionManager.isMediaPickerAvailable()) {
                            showIdleStatus(R.string.convert_status_ready);
                            selectButton.setEnabled(true);
                        } else {
                            showIdleStatus(R.string.status_storage_permissions_required);
                            selectButton.setEnabled(false);
                        }
                    }

                    @Override
                    public void onPermissionsRequestStarted() {
                        showIdleStatus(R.string.status_requesting_permissions);
                    }
                });
        permissionManager.applyPendingPermissionResultIfAny(
                PermissionManager.STORAGE_PERMISSION_REQUEST_CODE);

        if (mediaSelector == null) {
            mediaSelector = new MediaSelector(requireActivity());
        }

        selectButton.setOnClickListener(v -> onSelectFilesClicked());

        convertButton.setOnClickListener(v -> {
            if (viewModel.getConvertProcessingState().getValue()
                    == MainViewModel.ProcessingState.PROCESSING) {
                SentryManager.logEvent("convert", "The conversion is being cancelled.");
                Haptics.tick(v);
                viewModel.cancelConversion();
                return;
            }
            SentryManager.logEvent("convert", "A conversion is starting.");
            runConversion();
        });

        setupObservers();
        List<MediaItem> restored = viewModel.getConvertSelectedItems().getValue();
        if (restored != null && !restored.isEmpty()) {
            convertFileAdapter.setItems(restored);
            convertButton.setEnabled(true);
            statusText.setText(getResources().getQuantityString(R.plurals.summary_selected_files, restored.size(), restored.size()));
            refreshFormatSectionForSelection(restored);
            if (filesCountBadge != null) {
                filesCountBadge.setText(getResources().getQuantityString(
                        R.plurals.convert_hero_files_count, restored.size(), restored.size()));
                filesCountBadge.setVisibility(View.VISIBLE);
            }
        } else {
            refreshFormatSectionForSelection(List.of());
            if (filesCountBadge != null) {
                filesCountBadge.setVisibility(View.GONE);
            }
        }
        if (!isHidden()) {
            syncSelectButtonForPickerAccess();
        }
    }

    private void syncSelectButtonForPickerAccess() {
        if (permissionManager == null || selectButton == null || statusText == null) {
            return;
        }
        if (permissionManager.isMediaPickerAvailable()) {
            showIdleStatus(R.string.convert_status_ready);
            selectButton.setEnabled(true);
        } else {
            showIdleStatus(R.string.status_storage_permissions_required);
            selectButton.setEnabled(false);
        }
    }

    /** Sets the status line, unless it is showing how the last convert ended. */
    private void showIdleStatus(@StringRes int text) {
        if (!showingResult()) {
            statusText.setText(text);
        }
    }

    /** Whether the status line says how the last convert ended; it is hidden otherwise. */
    private boolean showingResult() {
        return MainViewModel.ProcessingState.isEnded(viewModel.getConvertProcessingState().getValue());
    }

    private List<MediaItem> currentSelectedItems() {
        List<MediaItem> items = viewModel.getConvertSelectedItems().getValue();
        return items != null ? items : List.of();
    }

    private static void onChipTapped(@NonNull ChipGroup group, @NonNull Runnable action) {
        for (int i = 0; i < group.getChildCount(); i++) {
            group.getChildAt(i).setOnClickListener(chip -> action.run());
        }
    }

    private static void setChipsEnabled(@NonNull ChipGroup group, boolean enabled) {
        for (int i = 0; i < group.getChildCount(); i++) {
            group.getChildAt(i).setEnabled(enabled);
        }
    }

    /** Shows the photo formats while photos are selected, and the video formats while videos are. */
    private void refreshFormatSectionForSelection(List<MediaItem> selectedItems) {
        if (selectedItems.isEmpty()) {
            formatSection.setVisibility(View.GONE);
            // An empty selection ends the session: the next one starts from the saved defaults.
            userPickedImageFormat = false;
            userPickedVideoFormat = false;
            return;
        }
        boolean images = false;
        boolean videos = false;
        for (MediaItem item : selectedItems) {
            videos |= item.isVideo();
            images |= !item.isVideo();
        }
        formatSection.setVisibility(View.VISIBLE);
        formatChipGroup.setVisibility(images ? View.VISIBLE : View.GONE);
        videoFormatChipGroup.setVisibility(videos ? View.VISIBLE : View.GONE);
        boolean both = images && videos;
        imageFormatLabel.setVisibility(both ? View.VISIBLE : View.GONE);
        videoFormatLabel.setVisibility(both ? View.VISIBLE : View.GONE);
        formatLabel.setText(both ? R.string.convert_output_format_mixed
                : images ? R.string.convert_output_format_images : R.string.convert_output_format_videos);

        if (!userPickedImageFormat) {
            formatChipGroup.check(SettingsFragment.chipIdForImageFormatIndex(FormatConverter
                    .effectiveImageFormatIndex(AppPreferences.getDefaultImageFormatIndex(requireContext()))));
        }
        if (!userPickedVideoFormat) {
            videoFormatChipGroup.check(SettingsFragment.chipIdForVideoFormatIndex(
                    AppPreferences.getDefaultVideoFormatIndex(requireContext())));
        }
        updateFormatBadge();
    }

    /** Shows the Image Quality setting, which Settings may have changed. */
    private void showImageQuality() {
        imageQualityChipGroup.check(imageQualityChipGroup.getChildAt(
                AppPreferences.getImageQualityPreset(requireContext())).getId());
    }

    /**
     * Names the format each kind of selected file becomes, and shows the quality for the photo
     * formats that have one: PNG never loses any.
     */
    private void updateFormatBadge() {
        boolean quality = formatChipGroup.getVisibility() == View.VISIBLE
                && formatChipGroup.getCheckedChipId() != R.id.chipFormatPng;
        imageQualityLabel.setVisibility(quality ? View.VISIBLE : View.GONE);
        imageQualityChipGroup.setVisibility(quality ? View.VISIBLE : View.GONE);
        CharSequence image = checkedText(formatChipGroup);
        CharSequence video = checkedText(videoFormatChipGroup);
        formatBadge.setText(image != null && video != null
                ? getString(R.string.convert_format_mixed_pair, image, video)
                : image != null ? image : video);
        formatBadge.setVisibility(image != null || video != null ? View.VISIBLE : View.GONE);
    }

    /** The label of the group's checked chip, or null while the group is hidden. */
    @Nullable
    private static CharSequence checkedText(@NonNull ChipGroup group) {
        Chip chip = group.findViewById(group.getCheckedChipId());
        return chip != null && group.getVisibility() == View.VISIBLE ? chip.getText() : null;
    }

    private void openMediaPicker() {
        try {
            mediaPickerLauncher.launch(MediaPickerContracts.IMAGE_AND_VIDEO_MIME_TYPES);
        } catch (ActivityNotFoundException e) {
            // The system file picker is turned off on some managed or stripped-down phones.
            AppMetrics.externalAppMissing(AppMetrics.EXTERNAL_FILE_PICKER);
            Notice.show(requireContext(), R.string.status_media_picker_fail, false);
        }
    }

    /** Which chip of {@code group} is checked; the chips are in the order of the format settings. */
    private static int selectedIndex(@NonNull ChipGroup group) {
        return Math.max(0, group.indexOfChild(group.findViewById(group.getCheckedChipId())));
    }

    /** Each file's size in its row, and what it became once it was converted. */
    private void showSizes() {
        convertFileAdapter.showSizes(requireContext(),
                showingResult() ? viewModel.getConvertedFiles() : Map.of());
    }

    private void setupObservers() {
        viewModel.getConvertSelectedItems().observe(getViewLifecycleOwner(), items -> {
            List<MediaItem> list = items != null ? items : List.of();
            boolean hasItems = !list.isEmpty();
            if (emptyStateContainer != null) {
                emptyStateContainer.setVisibility(hasItems ? View.GONE : View.VISIBLE);
            }
            if (convertContentContainer != null) {
                convertContentContainer.setVisibility(hasItems ? View.VISIBLE : View.GONE);
            }
            if (convertButton != null) {
                convertButton.setVisibility(hasItems ? View.VISIBLE : View.GONE);
            }
            if (convertSelectedCountText != null && hasItems) {
                convertSelectedCountText.setText(getResources().getQuantityString(R.plurals.summary_selected_files, list.size(), list.size()));
                SummaryCard.refreshHint(convertSummaryCard, AppPreferences.HINT_CONVERT);
            }
            if (filesCountBadge != null) {
                if (hasItems) {
                    filesCountBadge.setText(getResources().getQuantityString(
                            R.plurals.convert_hero_files_count, list.size(), list.size()));
                    filesCountBadge.setVisibility(View.VISIBLE);
                } else {
                    filesCountBadge.setVisibility(View.GONE);
                }
            }

            convertFileAdapter.setItems(list);
            showSizes();
            if (viewModel.getConvertProcessingState().getValue()
                    != MainViewModel.ProcessingState.PROCESSING) {
                convertButton.setEnabled(hasItems);
            }
            List<MediaItem> previous = lastObservedConvertItems;
            boolean selectionChanged = previous != null && !Objects.equals(previous, list);
            if (selectionChanged && showingResult()) {
                viewModel.setConvertProcessingState(MainViewModel.ProcessingState.IDLE);
            }
            lastObservedConvertItems = new ArrayList<>(list);
            if (list.isEmpty()) {
                statusText.setText(R.string.convert_status_ready);
            } else if (!showingResult()) {
                statusText.setText(getResources().getQuantityString(R.plurals.summary_selected_files, list.size(), list.size()));
            }
            refreshFormatSectionForSelection(list);
        });

        lastObservedConvertState = null;
        viewModel.getConvertProcessingState().observe(getViewLifecycleOwner(), state -> {
            boolean justCompleted = Haptics.justCompleted(lastObservedConvertState, state);
            lastObservedConvertState = state;
            boolean isProcessing = state == MainViewModel.ProcessingState.PROCESSING;
            setChipsEnabled(formatChipGroup, !isProcessing);
            setChipsEnabled(videoFormatChipGroup, !isProcessing);
            setChipsEnabled(imageQualityChipGroup, !isProcessing);
            SummaryCard.setSelectLabel(convertSummaryCard, state == MainViewModel.ProcessingState.COMPLETED
                    ? R.string.convert_select_files : R.string.button_add_files);
            if (convertClearButton != null) convertClearButton.setEnabled(!isProcessing);
            if (convertFileAdapter != null) convertFileAdapter.setRemovable(!isProcessing);

            if (state == MainViewModel.ProcessingState.PROCESSING) {
                convertButton.setText(R.string.button_cancel);
                convertButton.setIconResource(R.drawable.ic_close);
                convertButton.setEnabled(true);
                selectButton.setEnabled(false);
                showProgress(true);
            } else if (state == MainViewModel.ProcessingState.CANCELLED) {
                convertButton.setText(R.string.convert_run);
                convertButton.setIconResource(R.drawable.ic_convert);
                List<MediaItem> selected = currentSelectedItems();
                convertButton.setEnabled(!selected.isEmpty());
                selectButton.setEnabled(true);
                showProgress(false);
                statusText.setText(UIStateManager.cancelledText(
                        requireContext(), viewModel.getConvertOutputs().size()));
            } else if (state == MainViewModel.ProcessingState.COMPLETED) {
                convertButton.setText(R.string.convert_run);
                convertButton.setIconResource(R.drawable.ic_convert);
                List<MediaItem> selected = currentSelectedItems();
                convertButton.setEnabled(!selected.isEmpty());
                selectButton.setEnabled(true);
                showProgress(false);
                applyConvertCompletedStatus(selected);
                if (justCompleted) {
                    Integer finishedOk = viewModel.getConvertProcessedItemCount().getValue();
                    Haptics.runFinished(convertButton, finishedOk != null ? finishedOk : 0);
                }
                Integer okCount = viewModel.getConvertProcessedItemCount().getValue();
                Integer batchTotal = viewModel.getConvertBatchTotalCount().getValue();
                int total = batchTotal != null ? batchTotal : selected.size();
                if (okCount != null && okCount == total && okCount > 0) {
                    if (!isHidden()) {
                        Notice.show(requireContext(), R.string.convert_saved_to_gallery, false);
                    }
                    // Counted by the view model; asks only when this tab is showing.
                    ReviewPrompt.askIfDue(this);
                }
                if (!isHidden()) {
                    ErrorFeedbackPrompt.offer(
                            getView(), viewModel.takeConvertFeedbackEventId());
                }
            }
            statusText.setVisibility(showingResult() ? View.VISIBLE : View.GONE);
            if (showingResult()) {
                FailedFiles.bind(convertFailedButton, FailedFiles.Job.CONVERT,
                        viewModel.getConvertFailed(), this::retryFailed);
            } else {
                FailedFiles.hide(convertFailedButton);
            }
            // A cancelled convert may have saved files before it stopped; they can be used too.
            showSizes();
            ShareResults.updateButton(shareResultsButton, showingResult(), viewModel.getConvertOutputs());
            scanResultButton.setVisibility(showingResult()
                    && viewModel.getConvertOutputs().size() == 1 ? View.VISIBLE : View.GONE);
            OpenResult.updateButton(openResultButton, showingResult(), viewModel.getConvertOutputs());
        });
        viewModel.getConvertProgressPercent().observe(getViewLifecycleOwner(), percent -> {
            if (progressBar.getVisibility() == View.VISIBLE) {
                progressBar.setProgress(percent);
            }
        });
        viewModel.getConvertProgressMessage().observe(getViewLifecycleOwner(), msg -> {
            if (progressText.getVisibility() == View.VISIBLE && msg != null) {
                progressText.setText(msg);
            }
        });
    }

    /** Converts just the files a batch did not, as the new selection, to the format now chosen. */
    private void retryFailed(@NonNull List<MediaItem> items) {
        SentryManager.logEvent("convert", "A conversion of the files that failed is starting.");
        if (viewModel.setConvertSelectedItems(new ArrayList<>(items))) {
            runConversion();
        }
    }

    private void runConversion() {
        SentryManager.logEvent("convert", "The runConversion method started.");
        List<MediaItem> selectedItems = currentSelectedItems();
        if (selectedItems.isEmpty()) {
            SentryManager.logEvent("convert", "The runConversion method was aborted because nothing was selected.");
            statusText.setText(R.string.convert_nothing_selected);
            return;
        }
        int videoFormatIndex = selectedIndex(videoFormatChipGroup);
        int imageFormatIndex = FormatConverter.effectiveImageFormatIndex(selectedIndex(formatChipGroup));
        Bitmap.CompressFormat imageFormat = FormatConverter.formatAtIndex(imageFormatIndex);
        // On a phone whose Android has no HEIC encoder, HEIC becomes JPEG.
        final boolean heicOutputFallback = formatChipGroup.getVisibility() == View.VISIBLE
                && imageFormatIndex == 3 && !FormatConverter.isHeicOutputSupported();

        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        if (heicOutputFallback) {
            Notice.show(requireContext(), R.string.convert_heic_fallback_jpeg, true);
        }
        // Animated-image detection and resource assessment both do content-resolver I/O
        // (up to 64KB reads and a cache-directory walk per selected item), which can be slow
        // for cloud-backed URIs; run them off the main thread to avoid jank/ANRs.
        Context appContext = requireContext().getApplicationContext();
        MediaSelector selector = mediaSelector;
        // Only a weak reference: a slow read must not keep a closed screen alive.
        WeakReference<ConvertFragment> screen = new WeakReference<>(this);
        AppProcessingScope.get(appContext).ioExecutor().execute(() -> {
            Runnable convert = () -> {
                ConvertFragment f = screen.get();
                // The checks take a moment, and files swapped out meanwhile have lost the read
                // access a convert of them needs.
                if (f != null && selectedItems.equals(f.currentSelectedItems())) {
                    f.viewModel.startConversion(selectedItems, videoFormatIndex, imageFormatIndex, imageFormat);
                }
            };
            boolean hasAnimatedImage;
            List<ProcessingResourceWarnings.Warning> warnings;
            try {
                hasAnimatedImage = containsAnimatedImage(selector, selectedItems);
                warnings = ProcessingResourceWarnings.assess(appContext, selectedItems);
            } catch (Exception | OutOfMemoryError e) {
                SentryManager.recordException(e);
                // The checks only warn; when they can't run, convert without them rather than
                // leave the button doing nothing, as Clean does.
                onScreen(screen, f -> convert.run());
                return;
            }
            onScreen(screen, f -> {
                if (hasAnimatedImage) {
                    Notice.show(f.requireContext(), R.string.animated_image_warning, true);
                }
                ProcessingResourceWarnings.runWithWarnings(f.requireActivity(), warnings, convert);
            });
        });
    }

    /** Runs {@code action} on the main thread if the screen is still there and showing. */
    private static void onScreen(@NonNull WeakReference<ConvertFragment> screen,
                                 @NonNull Consumer<ConvertFragment> action) {
        ConvertFragment fragment = screen.get();
        if (fragment != null) {
            fragment.runOnUiThreadIfAdded(() -> action.accept(fragment));
        }
    }

    private void runOnUiThreadIfAdded(Runnable action) {
        Activity activity = getActivity();
        if (activity == null || !isAdded()) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (isAdded()) {
                action.run();
            }
        });
    }

    private void showProgress(boolean show) {
        progressContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        progressBar.setVisibility(show ? View.VISIBLE : View.GONE);
        progressText.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private static boolean containsAnimatedImage(@Nullable MediaSelector selector, @NonNull List<MediaItem> items) {
        if (selector == null) {
            return false;
        }
        for (MediaItem item : items) {
            if (selector.isAnimatedImage(item)) {
                return true;
            }
        }
        return false;
    }

    private void applyConvertCompletedStatus(@NonNull List<MediaItem> selected) {
        Integer okCount = viewModel.getConvertProcessedItemCount().getValue();
        Integer batchTotal = viewModel.getConvertBatchTotalCount().getValue();
        int total = batchTotal != null ? batchTotal : selected.size();
        if (okCount == null) {
            return;
        }
        if (okCount == total && okCount > 0) {
            statusText.setText(getString(R.string.convert_done_all, okCount));
        } else if (okCount > 0) {
            statusText.setText(getString(R.string.convert_done_partial, okCount, total - okCount));
        } else {
            statusText.setText(R.string.convert_done_failed);
        }
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (!hidden && imageQualityChipGroup != null) {
            showImageQuality();
        }
        if (!hidden && permissionManager != null && viewModel != null) {
            MainViewModel.ProcessingState state = viewModel.getConvertProcessingState().getValue();
            if (state == MainViewModel.ProcessingState.PROCESSING) {
                return;
            }
            if (state == MainViewModel.ProcessingState.COMPLETED) {
                applyConvertCompletedStatus(currentSelectedItems());
                return;
            }
            syncSelectButtonForPickerAccess();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!isHidden() && permissionManager != null) {
            permissionManager.checkPermissions();
        }
    }

    @Override
    void onHostPermissionFlowCompleted() {
        syncSelectButtonForPickerAccess();
    }

    private void onSelectFilesClicked() {
        if (permissionManager != null && permissionManager.shouldRequestStorageBeforePicker()) {
            SentryManager.logEvent("convert", "The app is requesting storage permissions in ConvertFragment.");
            permissionManager.requestStoragePermission();
        } else {
            SentryManager.logEvent("convert", "The app is launching the media picker in ConvertFragment.");
            openMediaPicker();
        }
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

    /** Opens the single converted file in Scan so the user can see what it still carries. */
    private void openResultInScan() {
        List<Uri> outputs = viewModel.getConvertOutputs();
        if (outputs.size() != 1) {
            return;
        }
        new ViewModelProvider(requireActivity()).get(ScanViewModel.class)
                .setPendingUri(outputs.get(0));
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_scan);
        }
    }
}
