package com.doubleangels.redact;

import com.doubleangels.redact.ui.FailedFiles;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.MediaAdapter;
import com.doubleangels.redact.media.MediaItem;
import com.doubleangels.redact.media.MediaPickerContracts;
import com.doubleangels.redact.media.ProcessingResourceWarnings;
import com.doubleangels.redact.media.MediaSelector;
import com.doubleangels.redact.permission.PermissionManager;
import com.doubleangels.redact.ui.CleanQuickToggles;
import com.doubleangels.redact.ui.FabScroll;
import com.doubleangels.redact.ui.FoldDialogs;
import com.doubleangels.redact.ui.FoldPosture;
import com.doubleangels.redact.ui.Haptics;
import com.doubleangels.redact.ui.MainViewModel;
import com.doubleangels.redact.ui.Notice;
import com.doubleangels.redact.ui.OpenResult;
import com.doubleangels.redact.ui.SummaryCard;
import com.doubleangels.redact.ui.UIStateManager;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.doubleangels.redact.sentry.SentryManager;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.doubleangels.redact.metadata.AlreadyCleanCheck;
import com.doubleangels.redact.ui.CensorViewModel;
import com.doubleangels.redact.ui.ErrorFeedbackPrompt;
import com.doubleangels.redact.ui.ReviewPrompt;
import com.doubleangels.redact.ui.ScanViewModel;
import com.doubleangels.redact.ui.ShareResults;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Hosts the Clean (strip metadata) UI and logic; shown in {@link MainActivity}'s fragment container.
 */
public class CleanFragment extends TabFragment {

    /** Total time the already-clean check may spend reading files before it gives up. */
    private static final long ALREADY_CLEAN_BUDGET_MS = 8_000L;

    @Nullable
    private List<MediaItem> lastObservedSelectedItems;
    /** The clean state this view saw last, so finishing a run buzzes once and a replay does not. */
    private MainViewModel.ProcessingState lastObservedCleanState;

    private MainViewModel viewModel;
    private PermissionManager permissionManager;
    private MediaSelector mediaSelector;
    private UIStateManager uiStateManager;

    private MaterialButton stripButton;
    private MaterialButton selectButton;
    private TextView statusText;
    private View shareResultsButton;
    private View scanResultButton;
    private View censorResultButton;
    private ImageButton openResultButton;
    private View shareWithoutSavingButton;
    private View deleteOriginalsButton;
    /** Originals in the trash request on screen, whose clean copies get their names back if it is accepted. */
    @Nullable
    private List<Uri> pendingTrashSources;
    private LinearLayout progressContainer;
    private TextView progressText;
    private LinearProgressIndicator progressBar;
    private MediaAdapter mediaAdapter;

    private View emptyStateContainer;
    private MaterialButton emptyStateSelectButton;
    private View mediaContentContainer;
    @Nullable private CleanQuickToggles quickToggles;
    @Nullable private MaterialButton cleanFailedButton;
    private TextView cleanSelectedCountText;
    private MaterialButton cleanClearButton;
    private View cleanSummaryCard;

    private ActivityResultLauncher<String[]> mediaPickerLauncher;
    private ActivityResultLauncher<IntentSenderRequest> trashRequestLauncher;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        if (getActivity() != null) {
            mediaSelector = new MediaSelector(requireActivity());
        }
        trashRequestLauncher = registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(), result -> {
                    List<Uri> trashed = pendingTrashSources;
                    pendingTrashSources = null;
                    if (result.getResultCode() == Activity.RESULT_OK && trashed != null
                            && viewModel != null) {
                        // From the button these are still on offer; now they are dealt with.
                        if (!viewModel.getCleanSucceededSources().isEmpty()) {
                            viewModel.takeCleanSucceededSources();
                        }
                        viewModel.restoreCleanOriginalNames(trashed);
                        updateDeleteOriginals();
                    }
                });
        mediaPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(),
                uris -> {
                    if (uris != null && !uris.isEmpty()) {
                        SentryManager.logEvent("clean", "Media was selected successfully.");
                        onMediaReceived(uris);
                    }
                }
        );
    }

    @Override
    boolean acceptsMedia() {
        return true;
    }

    /** Files picked, dropped or pasted join the selection, as many as a batch takes. */
    @Override
    void onMediaReceived(@NonNull List<Uri> received) {
        try {
            List<Uri> uris = received;
            boolean tooMany = uris.size() > MediaPickerContracts.MAX_PICK_ITEMS;
            if (tooMany) {
                showSelectionCapped();
                uris = MediaPickerContracts.trimToMax(uris, MediaPickerContracts.MAX_PICK_ITEMS);
            }
            if (mediaSelector != null && viewModel != null) {
                mediaSelector.processMediaUrisAsync(uris, items -> {
                    SentryManager.setCustomKey("clean.selected_count", items.size());
                    if (viewModel.addSelectedItems(items) > 0 && !tooMany && isAdded()) {
                        showSelectionCapped();
                    }
                });
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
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
        return inflater.inflate(R.layout.fragment_clean, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        try {
            SentryManager.logEvent("clean", "The CleanFragment view was created.");
            viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
            setupViews(view);
            initUtilityClasses();
            setupObservers();
            if (!isHidden()) {
                syncPermissionUi();
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    private void setupViews(View view) {
        try {
            RecyclerView selectedItemsGrid = view.findViewById(R.id.selectedItemsGrid);
            MaterialButton selectButton = view.findViewById(R.id.selectButton);
            this.selectButton = selectButton;
            stripButton = view.findViewById(R.id.stripButton);
            FabScroll.shrinkOnScroll(view.findViewById(R.id.cleanScrollView),
                    view.<ExtendedFloatingActionButton>findViewById(R.id.stripButton));
            statusText = view.findViewById(R.id.statusText);
            shareResultsButton = view.findViewById(R.id.shareResultsButton);
            shareResultsButton.setOnClickListener(v -> {
                Haptics.tick(v);
                ShareResults.share(
                        requireContext(), viewModel.getCleanOutputs());
            });
            scanResultButton = view.findViewById(R.id.scanResultButton);
            scanResultButton.setOnClickListener(v -> {
                Haptics.tick(v);
                openResultInScan();
            });
            censorResultButton = view.findViewById(R.id.censorResultButton);
            censorResultButton.setOnClickListener(v -> {
                Haptics.tick(v);
                openResultInCensor();
            });
            openResultButton = view.findViewById(R.id.openResultButton);
            openResultButton.setOnClickListener(v -> {
                Haptics.tick(v);
                OpenResult.openAll(requireActivity(), viewModel.getCleanOutputs(),
                        viewModel.getSelectedItems().getValue());
            });
            deleteOriginalsButton = view.findViewById(R.id.deleteOriginalsButton);
            deleteOriginalsButton.setOnClickListener(v -> {
                Haptics.tick(v);
                SentryManager.logEvent("clean", "Deleting the originals was asked for after a clean.");
                if (!requestTrashOriginals(viewModel.getCleanSucceededSources())) {
                    Notice.show(requireContext(), R.string.clean_delete_originals_none, true);
                }
            });
            shareWithoutSavingButton = view.findViewById(R.id.shareWithoutSavingButton);
            shareWithoutSavingButton.setOnClickListener(v -> {
                Haptics.tick(v);
                shareWithoutSaving();
            });
            progressContainer = view.findViewById(R.id.progressContainer);
            progressText = view.findViewById(R.id.progressText);
            progressBar = view.findViewById(R.id.progressBar);

            emptyStateContainer = view.findViewById(R.id.emptyStateContainer);
            emptyStateSelectButton = view.findViewById(R.id.emptyStateSelectButton);
            mediaContentContainer = view.findViewById(R.id.mediaContentContainer);
            quickToggles = new CleanQuickToggles(view);
            cleanFailedButton = view.findViewById(R.id.cleanFailedButton);
            cleanSummaryCard = view.findViewById(R.id.cleanSummaryCard);
            SummaryCard.bind(cleanSummaryCard, R.drawable.ic_clean, R.string.clean_selected_hint,
                    R.string.button_add_files, AppPreferences.HINT_CLEAN);
            cleanSelectedCountText = view.findViewById(R.id.summaryTitle);
            cleanClearButton = view.findViewById(R.id.summaryClearButton);

            if (emptyStateSelectButton != null) {
                emptyStateSelectButton.setOnClickListener(v -> onSelectMediaClicked());
            }
            if (cleanClearButton != null) {
                cleanClearButton.setOnClickListener(v -> {
                    offerUndoClear(viewModel, viewModel.clearSelectedItems());
                });
            }

            stripButton.setEnabled(false);

            mediaAdapter = new MediaAdapter(new ArrayList<>());
            mediaAdapter.setOnRemove(item -> {
                List<MediaItem> current = viewModel.getSelectedItems().getValue();
                if (current != null) {
                    List<MediaItem> left = new ArrayList<>(current);
                    left.remove(item);
                    viewModel.setSelectedItems(left);
                }
            });
            mediaAdapter.setOnOpen(item -> {
                SentryManager.logEvent("clean", "A selected file is opening in Scan.");
                openInScan(item.uri());
            });
            selectedItemsGrid.setAdapter(mediaAdapter);
            int columns = getResources().getInteger(R.integer.selected_grid_columns);
            GridLayoutManager gridLayout = new GridLayoutManager(requireContext(), columns);
            selectedItemsGrid.setLayoutManager(gridLayout);
            // The column count comes from the window width, too many for half of a folded screen.
            viewModel.getFoldPosture().observe(getViewLifecycleOwner(), posture -> gridLayout.setSpanCount(
                    posture.type() == FoldPosture.Type.BOOK
                            ? getResources().getInteger(R.integer.selected_grid_columns_folded) : columns));

            selectButton.setOnClickListener(v -> onSelectMediaClicked());

            stripButton.setOnClickListener(v -> {
                try {
                    if (viewModel.getCleanProcessingState().getValue()
                            == MainViewModel.ProcessingState.PROCESSING) {
                        SentryManager.logEvent("clean", "The clean is being cancelled.");
                        Haptics.tick(v);
                        viewModel.cancelCleaning();
                        return;
                    }
                    SentryManager.logEvent("clean", "A clean is starting.");
                    List<MediaItem> items = viewModel.getSelectedItems().getValue();
                    if (items != null && !items.isEmpty()) {
                        SentryManager.setCustomKey("clean.processing_count", items.size());
                        // Animated-image detection and resource assessment both do
                        // content-resolver I/O (up to 64KB reads and a cache-directory walk
                        // per selected item), which can be slow for cloud-backed URIs; run
                        // them off the main thread to avoid jank/ANRs.
                        Context appContext = requireContext().getApplicationContext();
                        // Only a weak reference: a slow read must not keep a closed screen alive.
                        WeakReference<CleanFragment> screen = new WeakReference<>(this);
                        AppProcessingScope.get(appContext).ioExecutor().execute(
                                () -> runCleanChecks(appContext, items, screen));
                    } else {
                        SentryManager.logEvent("clean", "No items were selected for processing.");
                        uiStateManager.setFirstSelectMediaFilesStatus();
                    }
                } catch (Exception e) {
                    SentryManager.recordException(e);
                }
            });
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    private void initUtilityClasses() {
        try {
            uiStateManager = new UIStateManager(
                    requireActivity(),
                    statusText,
                    stripButton,
                    progressContainer,
                    progressBar,
                    progressText
            );

            permissionManager = new PermissionManager(
                    requireActivity(),
                    new PermissionManager.PermissionCallback() {
                        @Override
                        public void onPermissionsGranted() {
                            try {
                                SentryManager.setCustomKey("permission.all_granted", true);
                                showReadyStatus();
                            } catch (Exception e) {
                                SentryManager.recordException(e);
                            }
                        }

                        @Override
                        public void onPermissionsDenied() {
                            try {
                                SentryManager.setCustomKey("permission.all_granted", false);
                                if (permissionManager.isMediaPickerAvailable()) {
                                    showReadyStatus();
                                    if (selectButton != null) {
                                        selectButton.setEnabled(true);
                                    }
                                } else {
                                    showPermissionsRequiredStatus();
                                    if (selectButton != null) {
                                        selectButton.setEnabled(false);
                                    }
                                }
                            } catch (Exception e) {
                                SentryManager.recordException(e);
                            }
                        }

                        @Override
                        public void onPermissionsRequestStarted() {
                            try {
                                SentryManager.logEvent("clean", "The permission request started.");
                                uiStateManager.setPermissionRequestingStatus();
                            } catch (Exception e) {
                                SentryManager.recordException(e);
                            }
                        }
                    }
            );

            if (mediaSelector == null) {
                mediaSelector = new MediaSelector(requireActivity());
            }
            permissionManager.applyPendingPermissionResultIfAny(
                    PermissionManager.STORAGE_PERMISSION_REQUEST_CODE);
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    /**
     * Delete Originals shows after a clean that saved copies, until their originals were trashed.
     * With the setting on, the clean already asked by itself.
     */
    private void updateDeleteOriginals() {
        if (deleteOriginalsButton != null) {
            deleteOriginalsButton.setVisibility(showingCleanResult()
                    && !AppPreferences.isDeleteOriginalsAfterClean(requireContext())
                    && !viewModel.getCleanSucceededSources().isEmpty() ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Asks the system (with its own confirmation dialog) to trash the originals of cleaned items.
     * False when none of them is a gallery file it could trash.
     */
    private boolean requestTrashOriginals(List<Uri> sources) {
        try {
            List<Uri> mediaUris = new ArrayList<>();
            List<Uri> trashable = new ArrayList<>();
            for (Uri u : sources) {
                try {
                    Uri m = MediaStore.getMediaUri(requireContext(), u);
                    if (m != null) {
                        mediaUris.add(trashableMediaUri(m,
                                requireContext().getContentResolver().getType(m)));
                        trashable.add(u);
                    }
                } catch (Exception ignored) {
                    // Non-media provider: leave the original alone.
                }
            }
            if (mediaUris.isEmpty()) {
                return false;
            }
            pendingTrashSources = trashable;
            trashRequestLauncher.launch(new IntentSenderRequest.Builder(
                    MediaStore.createTrashRequest(requireContext().getContentResolver(), mediaUris, true)
                            .getIntentSender()).build());
            return true;
        } catch (Exception e) {
            SentryManager.recordException(e);
            return false;
        }
    }

    /**
     * The Images or Video item for {@code media}. A file picked in the Files app maps to a generic
     * {@code .../file/<id>} item, which {@link MediaStore#createTrashRequest} rejects.
     */
    @NonNull
    static Uri trashableMediaUri(@NonNull Uri media, @Nullable String mimeType) {
        String volume = MediaStore.getVolumeName(media);
        Uri collection = mimeType != null && mimeType.startsWith("video/")
                ? MediaStore.Video.Media.getContentUri(volume)
                : MediaStore.Images.Media.getContentUri(volume);
        return ContentUris.withAppendedId(collection, ContentUris.parseId(media));
    }

    /** Shows the single file a clean just saved in Scan, so the user can see what it still holds. */
    private void openResultInScan() {
        List<Uri> outputs = viewModel.getCleanOutputs();
        if (outputs.size() == 1) {
            openInScan(outputs.get(0));
        }
    }

    private void openInScan(@NonNull Uri file) {
        new ViewModelProvider(requireActivity()).get(ScanViewModel.class)
                .setPendingUri(file);
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_scan);
        }
    }

    private void openResultInCensor() {
        Uri photo = singleImageOutput();
        if (photo == null) {
            return;
        }
        new ViewModelProvider(requireActivity()).get(CensorViewModel.class)
                .requestOpen(photo);
        if (requireActivity() instanceof MainActivity mainActivity) {
            mainActivity.selectTab(R.id.navigation_censor);
        }
    }

    /**
     * The one file the last clean saved, when it is a photo; otherwise null. A finished clean
     * still shows the batch it cleaned (changing the selection ends that state), so a batch of
     * photos alone tells it is a photo without asking the output's storage provider.
     */
    @Nullable
    private Uri singleImageOutput() {
        List<Uri> outputs = viewModel.getCleanOutputs();
        List<MediaItem> batch = viewModel.getSelectedItems().getValue();
        if (outputs.size() != 1 || batch == null || batch.isEmpty()) {
            return null;
        }
        for (MediaItem item : batch) {
            if (item.isVideo()) {
                return null;
            }
        }
        return outputs.get(0);
    }

    @Override
    void onHostPermissionFlowCompleted() {
        syncPermissionUi();
    }

    /**
     * The status line shows only after a clean ended, to say what it removed or saved. The permission
     * check runs again whenever the screen is recreated (rotation, dark mode) and must not replace
     * that result with a ready or permission message.
     */
    private boolean showingCleanResult() {
        return viewModel != null
                && MainViewModel.ProcessingState.isEnded(viewModel.getCleanProcessingState().getValue());
    }

    private void showReadyStatus() {
        if (!showingCleanResult()) {
            uiStateManager.setReadyStatus();
        }
    }

    private void showPermissionsRequiredStatus() {
        if (!showingCleanResult()) {
            uiStateManager.setPermissionsRequiredStatus();
        }
    }

    private void syncPermissionUi() {
        if (permissionManager == null || uiStateManager == null) {
            return;
        }
        if (permissionManager.isMediaPickerAvailable()) {
            showReadyStatus();
            if (selectButton != null) {
                selectButton.setEnabled(true);
            }
        } else {
            showPermissionsRequiredStatus();
            if (selectButton != null) {
                selectButton.setEnabled(false);
            }
        }
    }

    /**
     * Share Without Saving shows while files are selected and neither being cleaned nor just
     * cleaned: after a clean, Share sends the saved copies from the same place.
     */
    private void updateShareWithoutSaving() {
        if (shareWithoutSavingButton == null) {
            return;
        }
        List<MediaItem> items = viewModel.getSelectedItems().getValue();
        MainViewModel.ProcessingState state = viewModel.getCleanProcessingState().getValue();
        boolean shown = items != null && !items.isEmpty()
                && state != MainViewModel.ProcessingState.PROCESSING
                && state != MainViewModel.ProcessingState.COMPLETED
                && !(state == MainViewModel.ProcessingState.CANCELLED && !viewModel.getCleanOutputs().isEmpty());
        shareWithoutSavingButton.setVisibility(shown ? View.VISIBLE : View.GONE);
    }

    /**
     * Cleans the selected files as a share into Redact does (location always removed, the Keep
     * options not applied) and opens the share sheet; the clean copies are deleted afterwards
     * instead of being saved to the gallery.
     */
    @VisibleForTesting
    void shareWithoutSaving() {
        List<MediaItem> items = viewModel.getSelectedItems().getValue();
        if (items == null || items.isEmpty()) {
            return;
        }
        if (items.size() > MediaPickerContracts.MAX_SHARE_ITEMS) {
            Notice.show(requireContext(), getString(R.string.share_error_too_many_items,
                    MediaPickerContracts.MAX_SHARE_ITEMS), true);
            return;
        }
        List<Uri> uris = new ArrayList<>();
        for (MediaItem item : items) {
            uris.add(item.uri());
        }
        SentryManager.logEvent("clean", "A share without saving is starting.");
        try {
            ShareHandlerActivity.shareWithoutSaving(requireContext(), uris);
        } catch (RuntimeException e) {
            SentryManager.recordException(e);
            Notice.show(requireContext(), R.string.share_error_generic, false);
        }
    }

    private void setupObservers() {
        try {
            viewModel.getSelectedItems().observe(getViewLifecycleOwner(), items -> {
                try {
                    boolean hasItems = items != null && !items.isEmpty();
                    if (emptyStateContainer != null) {
                        emptyStateContainer.setVisibility(hasItems ? View.GONE : View.VISIBLE);
                    }
                    if (mediaContentContainer != null) {
                        mediaContentContainer.setVisibility(hasItems ? View.VISIBLE : View.GONE);
                    }
                    if (stripButton != null) {
                        stripButton.setVisibility(hasItems ? View.VISIBLE : View.GONE);
                    }
                    updateShareWithoutSaving();
                    if (cleanSelectedCountText != null && hasItems) {
                        cleanSelectedCountText.setText(getResources().getQuantityString(R.plurals.summary_selected_files, items.size(), items.size()));
                        SummaryCard.refreshHint(cleanSummaryCard, AppPreferences.HINT_CLEAN);
                    }

                    mediaAdapter.updateItems(items);
                    if (viewModel.getCleanProcessingState().getValue()
                            != MainViewModel.ProcessingState.PROCESSING) {
                        uiStateManager.enableStripButton(hasItems);
                    }
                    List<MediaItem> previous = lastObservedSelectedItems;
                    boolean selectionChanged = previous != null
                            && !Objects.equals(previous, items);
                    if (selectionChanged && showingCleanResult()) {
                        viewModel.setCleanProcessingState(MainViewModel.ProcessingState.IDLE);
                    }
                    lastObservedSelectedItems = items != null
                            ? new ArrayList<>(items) : new ArrayList<>();
                    if (!showingCleanResult()) {
                        uiStateManager.setSelectedItemsStatus(items != null ? items.size() : 0);
                    }
                    SentryManager.setCustomKey("clean.selected_count", items != null ? items.size() : 0);
                } catch (Exception e) {
                    SentryManager.recordException(e);
                }
            });

            lastObservedCleanState = null;
            viewModel.getCleanProcessingState().observe(getViewLifecycleOwner(), state -> {
                try {
                    boolean justCompleted = Haptics.justCompleted(lastObservedCleanState, state);
                    lastObservedCleanState = state;
                    SentryManager.setCustomKey("clean.screen_state", state.toString());
                    if (quickToggles != null) {
                        quickToggles.setLocked(state == MainViewModel.ProcessingState.PROCESSING);
                    }
                    if (cleanClearButton != null) {
                        cleanClearButton.setEnabled(state != MainViewModel.ProcessingState.PROCESSING);
                    }
                    mediaAdapter.setRemovable(state != MainViewModel.ProcessingState.PROCESSING);
                    SummaryCard.setSelectLabel(cleanSummaryCard, state == MainViewModel.ProcessingState.COMPLETED
                            ? R.string.button_select_media : R.string.button_add_files);
                    if (MainViewModel.ProcessingState.isEnded(state)) {
                        FailedFiles.bind(cleanFailedButton, FailedFiles.Job.CLEAN, viewModel.getCleanFailed(), this::retryFailed);
                    } else {
                        FailedFiles.hide(cleanFailedButton);
                    }
                    switch (state) {
                        case PROCESSING:
                            uiStateManager.showProgress(true);
                            uiStateManager.setProcessingStatus();
                            if (selectButton != null) {
                                selectButton.setEnabled(false);
                            }
                            stripButton.setText(R.string.button_cancel);
                            stripButton.setIconResource(R.drawable.ic_close);
                            stripButton.setEnabled(true);
                            break;

                        case CANCELLED:
                            uiStateManager.showProgress(false);
                            uiStateManager.setCancelledStatus(viewModel.getCleanOutputs().size());
                            stripButton.setText(R.string.button_strip_exif_data);
                            stripButton.setIconResource(R.drawable.ic_clean);
                            if (selectButton != null) {
                                selectButton.setEnabled(true);
                            }
                            List<MediaItem> cancelledItems = viewModel.getSelectedItems().getValue();
                            uiStateManager.enableStripButton(cancelledItems != null && !cancelledItems.isEmpty());
                            break;

                        case COMPLETED:
                            uiStateManager.showProgress(false);
                            Integer count = viewModel.getCleanProcessedItemCount().getValue();
                            Integer total = viewModel.getCleanBatchTotalCount().getValue();
                            if (count != null) {
                                SentryManager.setCustomKey("clean.processed_count", count);
                                int batchTotal = total != null ? total : count;
                                uiStateManager.setProcessedItemsStatus(
                                        count, batchTotal, viewModel.getCleanSummaryText());
                            }
                            if (justCompleted) {
                                Haptics.runFinished(stripButton, count != null ? count : 0);
                            }
                            stripButton.setText(R.string.button_strip_exif_data);
                            stripButton.setIconResource(R.drawable.ic_clean);
                            if (selectButton != null) {
                                selectButton.setEnabled(true);
                            }
                            List<MediaItem> items = viewModel.getSelectedItems().getValue();
                            uiStateManager.enableStripButton(items != null && !items.isEmpty());
                            boolean trashing = AppPreferences.isDeleteOriginalsAfterClean(requireContext());
                            if (trashing) {
                                requestTrashOriginals(viewModel.takeCleanSucceededSources());
                            }
                            // Android's trash confirmation takes priority over asking for a rating.
                            // Asked on every COMPLETED delivery, not just a live one, so a clean that
                            // finished while the app was away is still asked about; the prompt
                            // itself is a one-time question.
                            if (!trashing && count != null && count > 0
                                    && count.equals(total != null ? total : count)) {
                                ReviewPrompt.askIfDue(this);
                            }
                            if (!isHidden()) {
                                ErrorFeedbackPrompt.offer(
                                        getView(), viewModel.takeCleanFeedbackEventId());
                            }
                            break;

                        case IDLE:
                        default:
                            uiStateManager.showProgress(false);
                            stripButton.setText(R.string.button_strip_exif_data);
                            stripButton.setIconResource(R.drawable.ic_clean);
                            if (selectButton != null) {
                                selectButton.setEnabled(true);
                            }
                            break;
                    }
                    // A cancelled clean may have saved files before it stopped; they can be used too.
                    boolean ended = MainViewModel.ProcessingState.isEnded(state);
                    ShareResults.updateButton(shareResultsButton, ended, viewModel.getCleanOutputs());
                    scanResultButton.setVisibility(ended
                            && viewModel.getCleanOutputs().size() == 1 ? View.VISIBLE : View.GONE);
                    censorResultButton.setVisibility(ended
                            && singleImageOutput() != null ? View.VISIBLE : View.GONE);
                    OpenResult.updateButton(openResultButton, ended, viewModel.getCleanOutputs());
                    updateShareWithoutSaving();
                    updateDeleteOriginals();
                    // The result line (with what the batch removed) shows only once a clean has ended.
                    statusText.setVisibility(ended ? View.VISIBLE : View.GONE);
                } catch (Exception e) {
                    SentryManager.recordException(e);
                }
            });

            viewModel.getCleanProgressPercent().observe(getViewLifecycleOwner(), percent -> {
                try {
                    progressBar.setProgress(percent);
                } catch (Exception e) {
                    SentryManager.recordException(e);
                }
            });

            viewModel.getCleanProgressMessage().observe(getViewLifecycleOwner(), message -> {
                try {
                    if (message != null && !message.isEmpty()) {
                        progressText.setText(message);
                    }
                } catch (Exception e) {
                    SentryManager.recordException(e);
                }
            });
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    /** Cleans just the files a batch did not, as the new selection. */
    private void retryFailed(@NonNull List<MediaItem> items) {
        if (items.isEmpty() || viewModel == null) {
            return;
        }
        SentryManager.logEvent("clean", "A clean of the files that failed is starting.");
        viewModel.setSelectedItems(new ArrayList<>(items));
        viewModel.startCleaning(new ArrayList<>(items));
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (!hidden && quickToggles != null) {
            quickToggles.sync(); // Settings may have changed them while this tab was hidden
        }
        if (!hidden && viewModel != null) {
            MainViewModel.ProcessingState state = viewModel.getCleanProcessingState().getValue();
            if (state == MainViewModel.ProcessingState.PROCESSING) {
                return;
            }
            if (state == MainViewModel.ProcessingState.COMPLETED && uiStateManager != null) {
                uiStateManager.showProgress(false);
                Integer count = viewModel.getCleanProcessedItemCount().getValue();
                Integer total = viewModel.getCleanBatchTotalCount().getValue();
                if (count != null) {
                    int batchTotal = total != null ? total : count;
                    uiStateManager.setProcessedItemsStatus(
                            count, batchTotal, viewModel.getCleanSummaryText());
                }
                stripButton.setText(R.string.button_strip_exif_data);
                if (selectButton != null) {
                    selectButton.setEnabled(true);
                }
                List<MediaItem> items = viewModel.getSelectedItems().getValue();
                uiStateManager.enableStripButton(items != null && !items.isEmpty());
            }
            updateDeleteOriginals(); // Settings may have changed it while this tab was hidden
            syncPermissionUi();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (quickToggles != null) {
            quickToggles.sync(); // Settings may have changed them
        }
        if (!isHidden() && permissionManager != null) {
            permissionManager.checkPermissions();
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

    private void onSelectMediaClicked() {
        try {
            if (viewModel.getCleanProcessingState().getValue()
                    == MainViewModel.ProcessingState.PROCESSING) {
                return;
            }
            if (permissionManager.shouldRequestStorageBeforePicker()) {
                SentryManager.logEvent("clean", "The app is requesting permissions.");
                permissionManager.requestStoragePermission();
            } else {
                SentryManager.logEvent("clean", "The app is launching the media selector.");
                mediaPickerLauncher.launch(MediaPickerContracts.IMAGE_AND_VIDEO_MIME_TYPES);
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    /**
     * Warns when some or all of the selected files look clean already (no metadata to remove, or a
     * copy Redact made earlier) and lets the user skip them, clean everything anyway, or cancel.
     * Calls {@code proceed} with the items to clean; never calls it on cancel. With no warning
     * needed (setting off, nothing flagged) it proceeds with every item right away.
     */
    private void confirmAlreadyClean(
            @NonNull List<MediaItem> items,
            @Nullable List<AlreadyCleanCheck.Status> statuses,
            @NonNull Consumer<List<MediaItem>> proceed) {
        List<MediaItem> needCleaning = new ArrayList<>();
        int alreadyClean = 0;
        for (int i = 0; i < items.size(); i++) {
            boolean clean = statuses != null && i < statuses.size()
                    && statuses.get(i) == AlreadyCleanCheck.Status.ALREADY_CLEAN;
            if (clean) {
                alreadyClean++;
            } else {
                needCleaning.add(items.get(i));
            }
        }
        if (alreadyClean == 0) {
            proceed.accept(items);
            return;
        }
        int total = items.size();
        MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.already_clean_dialog_title)
                .setNegativeButton(R.string.button_cancel, null);
        if (alreadyClean == total) {
            dialog.setMessage(getResources().getQuantityString(
                            R.plurals.already_clean_dialog_message_all, total, total))
                    .setPositiveButton(R.string.already_clean_clean_anyway, (d, w) -> proceed.accept(items));
        } else {
            dialog.setMessage(getResources().getQuantityString(
                            R.plurals.already_clean_dialog_message_some, alreadyClean, alreadyClean, total))
                    .setPositiveButton(R.string.already_clean_skip, (d, w) -> proceed.accept(needCleaning))
                    .setNeutralButton(R.string.already_clean_clean_all, (d, w) -> proceed.accept(items));
        }
        FoldDialogs.place(dialog.show());
    }

    /** The checks before a clean, off the main thread; they only warn, so a failure cleans anyway. */
    private static void runCleanChecks(@NonNull Context app, @NonNull List<MediaItem> items,
                                       @NonNull WeakReference<CleanFragment> screen) {
        SentryManager.runInTransaction("clean.pre_clean_checks", () -> runCleanChecksTraced(app, items, screen));
    }

    private static void runCleanChecksTraced(@NonNull Context app, @NonNull List<MediaItem> items,
                                             @NonNull WeakReference<CleanFragment> screen) {
        List<ProcessingResourceWarnings.Warning> warnings;
        List<AlreadyCleanCheck.Status> cleanStatuses;
        try {
            warnings = SentryManager.inSpan("storage.free_space_check", () -> ProcessingResourceWarnings.assess(app, items));
            // Reads each file's metadata, so it also runs off the main thread.
            cleanStatuses = AppPreferences.isWarnAlreadyClean(app)
                    ? SentryManager.inSpan("already_clean.selection_check",
                            () -> AlreadyCleanCheck.assess(app, items, ALREADY_CLEAN_BUDGET_MS))
                    : null;
        } catch (Exception | OutOfMemoryError e) {
            SentryManager.recordException(e);
            SentryManager.failCurrentSpan(e);
            // The checks only warn; when they can't run, clean without them rather than leave the
            // button doing nothing.
            onScreen(screen, f -> f.startIfStillSelected(items, items));
            return;
        }
        onScreen(screen, f -> {
            if (f.isStillSelected(items)) {
                f.confirmAlreadyClean(items, cleanStatuses, chosen ->
                        ProcessingResourceWarnings.runWithWarnings(f.requireActivity(), warnings,
                                () -> f.startIfStillSelected(items, chosen)));
            }
        });
    }

    /**
     * Whether {@code checked} is still the selection. The checks take a moment, and files swapped
     * out meanwhile have lost the read access a clean of them needs.
     */
    private boolean isStillSelected(@NonNull List<MediaItem> checked) {
        return checked.equals(viewModel.getSelectedItems().getValue());
    }

    private void startIfStillSelected(@NonNull List<MediaItem> checked, @NonNull List<MediaItem> chosen) {
        if (isStillSelected(checked)) {
            viewModel.startCleaning(chosen);
        }
    }

    /** Runs {@code action} on the main thread if the screen is still there and showing. */
    private static void onScreen(@NonNull WeakReference<CleanFragment> screen,
                                 @NonNull Consumer<CleanFragment> action) {
        CleanFragment fragment = screen.get();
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
}
