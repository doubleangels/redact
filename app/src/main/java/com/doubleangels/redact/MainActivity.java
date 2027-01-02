package com.doubleangels.redact;

import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsetsController;
import android.widget.EditText;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.IntentCompat;
import androidx.core.graphics.Insets;
import androidx.core.splashscreen.SplashScreen;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentTransaction;
import androidx.lifecycle.ViewModelProvider;

import com.doubleangels.redact.whatsnew.WhatsNew;
import com.doubleangels.redact.whatsnew.WhatsNewActivity;
import com.doubleangels.redact.whatsnew.WhatsNewGate;
import com.google.android.material.navigation.NavigationBarView;
import com.google.android.material.color.DynamicColors;
import com.doubleangels.redact.media.InboundUriPolicy;
import com.doubleangels.redact.media.MediaPickerContracts;
import com.doubleangels.redact.media.MediaSelector;
import com.doubleangels.redact.permission.PermissionManager;
import com.doubleangels.redact.ui.FoldPosture;
import com.doubleangels.redact.ui.FoldTracker;
import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;
import com.doubleangels.redact.ui.CensorViewModel;
import com.doubleangels.redact.ui.MainViewModel;
import com.doubleangels.redact.ui.Notice;
import com.doubleangels.redact.ui.ScanViewModel;
import com.doubleangels.redact.ui.SecureWindow;
import com.google.android.material.navigationrail.NavigationRailView;

import java.util.ArrayList;
import java.util.List;

/**
 * Single host activity: version line and bottom navigation stay fixed;
 * tab fragments are added on first visit to reduce cold-start cost.
 */
public class MainActivity extends AppCompatActivity {

    public static final String TAG_CLEAN = "clean";
    static final String TAG_SCAN = "scan";
    public static final String TAG_CONVERT = "convert";
    public static final String TAG_CENSOR = "censor";
    private static final String TAG_SETTINGS = "settings";
    private static final String KEY_SELECTED_TAB = "selected_tab";
    /** False until the first tab is up, so only tab changes the user makes fade through. */
    private boolean animateTabSwitches;
    /** Back on another tab goes to Clean before it leaves the app. */
    private final OnBackPressedCallback backToClean = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            selectTab(R.id.navigation_clean);
        }
    };
    /** Extra set by the launcher shortcuts in res/xml/shortcuts.xml and by the Quick Settings tiles ({@link TabTileService}). */
    public static final String EXTRA_TAB = "tab";
    /**
     * Debug builds only: launching with {@code --ez skip_intro true} marks the introduction and the
     * first-launch permission prompts as done, so a cleared install opens straight to the tabs.
     */
    static final String EXTRA_SKIP_INTRO = "skip_intro";
    /**
     * Debug builds only: launching with {@code --ez show_whats_new true} opens What's New
     * whatever the rules say, for testing the screen.
     */
    static final String EXTRA_SHOW_WHATS_NEW = "show_whats_new";
    /** Manifest alias that receives Redact › Convert shares. */
    private static final String CONVERT_SHARE_TARGET = ".ConvertShareTarget";
    /** Manifest alias that receives Redact › Censor shares. */
    private static final String CENSOR_SHARE_TARGET = ".CensorShareTarget";
    /**
     * The first-start introduction, which asks for each permission and about crash reports on its
     * own page. When it finishes, the first-launch flow ends without prompting again. Backing out
     * of its first page closes the app, and the introduction shows again on the next start.
     */
    private final ActivityResultLauncher<Intent> onboardingLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() != RESULT_OK) {
                            finish();
                            return;
                        }
                        AppPreferences.setOnboardingSeen(this);
                        if (PermissionManager.shouldPromptInitialPermissions(this)) {
                            PermissionManager
                                    .finishInitialPermissionFlowFromIntroduction(this);
                        }
                    });

    /**
     * Shown once to everyone, including users updating from a version without the introduction:
     * its permission pages show what is already granted instead of asking again.
     */
    private boolean shouldShowOnboarding() {
        return !AppPreferences.hasSeenOnboarding(this);
    }

    /** This instance's own callback, so destroying it leaves another instance's in place. */
    private final Runnable permissionFlowCompleted = this::notifyVisibleFragmentPermissionFlowCompleted;

    /**
     * Hands every MainViewModel this activity or its fragments ask for the application's
     * {@link com.doubleangels.redact.ui.ProcessingRepository}, which owns the jobs.
     */
    @NonNull
    @Override
    public ViewModelProvider.Factory getDefaultViewModelProviderFactory() {
        return MainViewModel.factory(super.getDefaultViewModelProviderFactory());
    }

    @Override
    protected void onDestroy() {
        PermissionManager.removeInitialFlowCompletedCallback(permissionFlowCompleted);
        PermissionManager.clearRuntimePermissionRequestOnDestroy(this);
        super.onDestroy();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen.installSplashScreen(this);
        // No catch-all: a failure halfway through would leave a screen with no listeners, which is
        // worse than a crash the user and Sentry can see.
        if (savedInstanceState == null && BuildConfig.DEBUG
                && getIntent().getBooleanExtra(EXTRA_SKIP_INTRO, false)) {
            AppPreferences.setOnboardingSeen(this);
            AppPreferences.setInitialPermissionsPromptCompleted(this);
            // Screenshots, profiles and benchmarks go straight to the tabs.
            AppPreferences.setWhatsNewSeenVersion(this, BuildConfig.VERSION_CODE);
        }
        if (savedInstanceState == null
                && PermissionManager.shouldPromptInitialPermissions(this)) {
            PermissionManager.prepareInitialPermissionFlow();
        }

        DynamicColors.applyToActivityIfAvailable(this);
        EdgeToEdge.enable(this);

        super.onCreate(savedInstanceState);
        SecureWindow.apply(this);
        setContentView(R.layout.activity_main);

        setupEdgeToEdgeInsets();
        getLifecycle().addObserver(new FoldTracker(this, this::onFoldPostureChanged));
        setupStatusBarColors();

        SentryManager.logEvent("app.lifecycle", "The MainActivity was created.");

        // Tells Play vitals / Macrobenchmark when the first screen is usable.
        getWindow().getDecorView().post(this::reportFullyDrawn);

        // RedactApplication.onCreate already runs this sweep once per process; this call
        // only matters when MainActivity is recreated without a fresh process (e.g. after a
        // configuration change) and isAnyProcessing requires a live Activity to check, so it
        // can't move into the Application-level call.
        if (!MainViewModel.isAnyProcessing(this)) {
            CacheCleanup.scheduleAutoCleanupIfEnabled(this);
        }

        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .add(R.id.fragment_container, new CleanFragment(), TAG_CLEAN)
                    .commitNow();
        }

        // Added before any tab adds its own, so Censor's full screen and its question about
        // unsaved edits are handled first.
        getOnBackPressedDispatcher().addCallback(backToClean);

        NavigationBarView bottomNavigationView = findViewById(R.id.bottomNavigation);
        updateRailLabels();
        bottomNavigationView.setOnItemSelectedListener(item -> {
            try {
                int itemId = item.getItemId();
                Fragment target = ensureFragmentForTab(itemId);
                if (target == null) {
                    return false;
                }
                FragmentTransaction ft = getSupportFragmentManager().beginTransaction();
                if (animateTabSwitches) {
                    // Material's fade through between top-level destinations. Not for the tab
                    // shown at launch or after a rotation, which should simply be there.
                    ft.setCustomAnimations(R.animator.fade_through_enter, R.animator.fade_through_exit);
                } else if (target.getView() != null) {
                    // A tab faded out earlier keeps the fade's end values; show it whole.
                    target.getView().setAlpha(1f);
                    target.getView().setScaleX(1f);
                    target.getView().setScaleY(1f);
                }
                for (String tag : new String[] {TAG_CLEAN, TAG_SCAN, TAG_CONVERT, TAG_CENSOR, TAG_SETTINGS}) {
                    Fragment f = getSupportFragmentManager().findFragmentByTag(tag);
                    if (f != null) {
                        if (f == target) {
                            ft.show(f);
                        } else {
                            ft.hide(f);
                        }
                    }
                }
                ft.commit();
                backToClean.setEnabled(itemId != R.id.navigation_clean);
                return true;
            } catch (Exception e) {
                SentryManager.recordException(e);
            }
            return false;
        });

        if (savedInstanceState != null) {
            int restoredTab = savedInstanceState.getInt(KEY_SELECTED_TAB, R.id.navigation_clean);
            bottomNavigationView.setSelectedItemId(restoredTab);
            restoreTabVisibility(restoredTab);
        } else {
            bottomNavigationView.setSelectedItemId(
                    queueConvertShareIntent(getIntent())
                            ? R.id.navigation_convert
                            : queueCensorShareIntent(getIntent())
                                    ? R.id.navigation_censor
                                    : queueViewIntent(getIntent())
                                            ? R.id.navigation_scan
                                            : tabFromIntent(getIntent()));
        }

        animateTabSwitches = true;
        showJobNotices();

        PermissionManager.addInitialFlowCompletedCallback(permissionFlowCompleted);
        if (savedInstanceState == null && shouldShowOnboarding()) {
            // The introduction asks for the permissions itself.
            onboardingLauncher.launch(new Intent(this, OnboardingActivity.class));
        } else if (PermissionManager.isInitialPermissionFlowInProgress()) {
            PermissionManager.startInitialPermissionFlow(this);
        } else if (shouldShowWhatsNew(savedInstanceState)) {
            startActivity(new Intent(this, WhatsNewActivity.class));
        }
    }

    /** Shows what the jobs have to say beside their tabs, such as why a change was refused. */
    private void showJobNotices() {
        MainViewModel viewModel = new ViewModelProvider(this).get(MainViewModel.class);
        viewModel.getNotice().observe(this, waiting -> {
            Integer message = waiting != null ? viewModel.takeNotice() : null;
            if (message != null) {
                Notice.show(this, message, true);
            }
        });
    }

    /** What's New opens by itself once per announced update, only on a plain launcher start. */
    private boolean shouldShowWhatsNew(@Nullable Bundle savedInstanceState) {
        if (savedInstanceState == null && BuildConfig.DEBUG
                && getIntent().getBooleanExtra(EXTRA_SHOW_WHATS_NEW, false)) {
            return true;
        }
        return WhatsNewGate.shouldShow(
                AppPreferences.hasSeenOnboarding(this),
                AppPreferences.getWhatsNewSeenVersion(this),
                BuildConfig.VERSION_CODE,
                WhatsNew.announces(this),
                WhatsNew.isForThisVersion(this),
                isPlainLaunch(getIntent()),
                savedInstanceState != null,
                PermissionManager.isInitialPermissionFlowInProgress()
                        || PermissionManager.shouldPromptInitialPermissions(this));
    }

    /**
     * A start from the launcher icon: not a share, view, tile or shortcut, which each mean a task
     * is underway. Shares arrive through the aliases, tiles and shortcuts carry a tab.
     */
    static boolean isPlainLaunch(@Nullable Intent intent) {
        return intent != null
                && Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
                && !intent.hasExtra(EXTRA_TAB)
                && (intent.getComponent() == null
                        || MainActivity.class.getName().equals(intent.getComponent().getClassName()));
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (queueConvertShareIntent(intent)) {
            selectTab(R.id.navigation_convert);
        } else if (queueCensorShareIntent(intent)) {
            selectTab(R.id.navigation_censor);
        } else if (queueViewIntent(intent)) {
            selectTab(R.id.navigation_scan);
        } else if (intent.hasExtra(EXTRA_TAB)) {
            selectTab(tabFromIntent(intent));
        }
    }

    /**
     * Selects shared images/videos in Convert when they were shared to Redact › Convert
     * (ACTION_SEND or ACTION_SEND_MULTIPLE). Returns whether the share was for Convert.
     */
    private boolean queueConvertShareIntent(@Nullable Intent intent) {
        if (intent == null || intent.getComponent() == null
                || !intent.getComponent().getClassName().endsWith(CONVERT_SHARE_TARGET)) {
            return false;
        }
        if (!Intent.ACTION_SEND.equals(intent.getAction())
                && !Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            return false;
        }
        List<Uri> media = sharedMedia(intent, MediaPickerContracts.MAX_SHARE_ITEMS);
        if (media.isEmpty()) {
            Notice.show(this, R.string.share_error_unsupported_media, true);
            return true;
        }
        MainViewModel viewModel = new ViewModelProvider(this)
                .get(MainViewModel.class);
        // While a convert runs these are refused with a message, and the tab shows its progress.
        new MediaSelector(this)
                .processMediaUrisAsync(media, viewModel::setConvertSelectedItems);
        return true;
    }

    /**
     * Opens a photo or video shared to Redact › Censor in the Censor tab. Returns whether the share
     * was for Censor, including one that could not be used (which shows a message).
     */
    private boolean queueCensorShareIntent(@Nullable Intent intent) {
        if (intent == null || intent.getComponent() == null
                || !intent.getComponent().getClassName().endsWith(CENSOR_SHARE_TARGET)) {
            return false;
        }
        Uri uri = Intent.ACTION_SEND.equals(intent.getAction())
                ? IntentCompat.getParcelableExtra(
                        intent, Intent.EXTRA_STREAM, Uri.class)
                : null;
        if (!isForeignContentUri(uri) || !isImageOrVideo(uri, intent.getType())) {
            Notice.show(this, R.string.share_error_unsupported_media, true);
            return true;
        }
        new ViewModelProvider(this)
                .get(CensorViewModel.class).requestOpen(uri);
        return true;
    }

    /**
     * The photos and videos a share (ACTION_SEND or ACTION_SEND_MULTIPLE) brings that Redact may
     * open, the first {@code max} of them with a message when there are more.
     */
    @NonNull
    private List<Uri> sharedMedia(@NonNull Intent intent, int max) {
        List<Uri> shared = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            List<Uri> uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri.class);
            if (uris != null) {
                shared.addAll(uris);
            }
        } else {
            shared.add(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class));
        }
        List<Uri> media = new ArrayList<>();
        for (Uri uri : shared) {
            if (isForeignContentUri(uri) && isImageOrVideo(uri, intent.getType())) {
                media.add(uri);
            }
        }
        if (media.size() > max) {
            Notice.show(this, getString(R.string.media_picker_selection_capped, max), true);
        }
        return MediaPickerContracts.trimToMax(media, max);
    }

    private boolean isImageOrVideo(@NonNull Uri uri, @Nullable String intentType) {
        String type = typeOf(uri, intentType);
        return type != null && (type.startsWith("image/") || type.startsWith("video/"));
    }

    /** The provider's type for {@code uri}, or the sender's {@code intentType} when it has none. */
    @Nullable
    private String typeOf(@NonNull Uri uri, @Nullable String intentType) {
        String type;
        try {
            type = getContentResolver().getType(uri);
        } catch (Exception e) {
            SentryManager.recordException(e);
            type = null;
        }
        return type != null ? type : intentType;
    }

    /**
     * Queues an image/video for Scan when it was opened from another app (ACTION_VIEW) or shared
     * to Redact › Scan (ACTION_SEND), or several shared there (ACTION_SEND_MULTIPLE). Returns
     * whether any was queued.
     */
    private boolean queueViewIntent(@Nullable Intent intent) {
        if (intent == null) {
            return false;
        }
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            List<Uri> media = sharedMedia(intent, MediaPickerContracts.MAX_PICK_ITEMS);
            if (media.isEmpty()) {
                return false;
            }
            new ViewModelProvider(this).get(ScanViewModel.class).setPendingUris(media);
            return true;
        }
        Uri data;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            data = intent.getData();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            data = IntentCompat.getParcelableExtra(
                    intent, Intent.EXTRA_STREAM, Uri.class);
        } else {
            return false;
        }
        if (!isForeignContentUri(data)) {
            return false;
        }
        try {
            String type = getContentResolver().getType(data);
            if (type == null) {
                type = intent.getType();
            }
            if (type == null || !(type.startsWith("image/") || type.startsWith("video/"))) {
                return false;
            }
            new ViewModelProvider(this)
                    .get(ScanViewModel.class).setPendingUri(data);
            return true;
        } catch (Exception e) {
            SentryManager.recordException(e);
            return false;
        }
    }

    /**
     * Only content from another app's provider: a file:// path or one of Redact's own providers
     * would let the sender point Scan at files that are private to Redact.
     */
    private boolean isForeignContentUri(@Nullable Uri uri) {
        return InboundUriPolicy.isForeignContentUri(this, uri);
    }

    private static int tabFromIntent(@Nullable Intent intent) {
        String tab = intent == null ? null : intent.getStringExtra(EXTRA_TAB);
        if (TAG_SCAN.equals(tab)) {
            return R.id.navigation_scan;
        }
        if (TAG_CENSOR.equals(tab)) {
            return R.id.navigation_censor;
        }
        return TAG_CONVERT.equals(tab) ? R.id.navigation_convert : R.id.navigation_clean;
    }

    /**
     * Hides the bottom navigation and the system bars so a tab can fill the screen, or brings them
     * back. The system bars return for a moment with a swipe from the edge.
     */
    public void setImmersive(boolean immersive) {
        View nav = findViewById(R.id.bottomNavigation);
        if (nav != null) {
            nav.setVisibility(immersive ? View.GONE : View.VISIBLE);
        }
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
    }

    /** Switches bottom navigation and shows the tab fragment. */
    public void selectTab(int navigationItemId) {
        NavigationBarView nav = findViewById(R.id.bottomNavigation);
        if (nav != null) {
            nav.setSelectedItemId(navigationItemId);
        }
    }

    @Nullable
    private Fragment ensureFragmentForTab(int itemId) {
        String tag;
        Fragment newFragment;
        if (itemId == R.id.navigation_scan) {
            tag = TAG_SCAN;
            newFragment = new ScanFragment();
        } else if (itemId == R.id.navigation_convert) {
            tag = TAG_CONVERT;
            newFragment = new ConvertFragment();
        } else if (itemId == R.id.navigation_censor) {
            tag = TAG_CENSOR;
            newFragment = new CensorFragment();
        } else if (itemId == R.id.navigation_settings) {
            tag = TAG_SETTINGS;
            newFragment = new SettingsFragment();
        } else if (itemId == R.id.navigation_clean) {
            tag = TAG_CLEAN;
            newFragment = new CleanFragment();
        } else {
            return null;
        }
        Fragment existing = getSupportFragmentManager().findFragmentByTag(tag);
        if (existing != null) {
            return existing;
        }
        getSupportFragmentManager().beginTransaction()
                .add(R.id.fragment_container, newFragment, tag)
                .hide(newFragment)
                .commitNow();
        return getSupportFragmentManager().findFragmentByTag(tag);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        NavigationBarView nav = findViewById(R.id.bottomNavigation);
        if (nav != null) {
            outState.putInt(KEY_SELECTED_TAB, nav.getSelectedItemId());
        }
    }

    /** How the device is folded, so the app stays off the hinge. */
    private FoldPosture foldPosture = FoldPosture.NONE;

    /**
     * Keeps everything on one side of the hinge when the screen is folded like a book, or in the
     * top half when it stands on a table, and tells the tabs so they size their content for the
     * space they have. Not private so a test can fold the screen without a real fold.
     */
    void onFoldPostureChanged(@NonNull FoldPosture posture) {
        // Set even when this activity already knew the posture: the view model outlives a
        // recreated activity, which starts out flat, and must not keep the posture from before.
        new ViewModelProvider(this).get(MainViewModel.class).setFoldPosture(posture);
        if (posture.equals(foldPosture)) {
            return;
        }
        foldPosture = posture;
        applyRootPadding();
        updateRailLabels();
        View root = findViewById(android.R.id.content);
        if (root != null) {
            ViewCompat.requestApplyInsets(root);
        }
    }

    /**
     * Five labelled tabs need about 400dp of height. Below that (a phone in landscape, or the top
     * half of a screen folded on a table) the rail shows icons only, so the tabs still fit and sit
     * centred like everywhere else instead of filling the whole height from the top.
     */
    private void updateRailLabels() {
        View nav = findViewById(R.id.bottomNavigation);
        if (!(nav instanceof NavigationRailView rail)) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        // The window height includes the status bar, and the navigation bar unless the lower half
        // of a tabletop, which the app leaves empty anyway, already covers it.
        int bottomPx = foldPosture.type() == FoldPosture.Type.TABLETOP
                ? foldPosture.bottomInset() : systemBars.bottom;
        float usableHeightDp = getResources().getConfiguration().screenHeightDp
                - (systemBars.top + bottomPx) / density;
        boolean shortRail = usableHeightDp < 400;
        int mode = shortRail
                ? NavigationBarView.LABEL_VISIBILITY_UNLABELED
                : NavigationBarView.LABEL_VISIBILITY_LABELED;
        if (rail.getLabelVisibilityMode() != mode) {
            rail.setLabelVisibilityMode(mode);
        }
        // Unlabelled, each tab still takes about 64dp (a 56dp round indicator plus padding), so five
        // of them fill a short rail from top to bottom. A 40dp pill with tight padding makes each
        // tab 48dp, still a full touch target, and leaves room above and below to centre them.
        if (railMetrics == null) {
            railMetrics = new int[] {rail.getCollapsedItemMinimumHeight(), rail.getItemSpacing(),
                    rail.getItemPaddingTop(), rail.getItemPaddingBottom(),
                    rail.getItemActiveIndicatorHeight(), rail.getItemActiveIndicatorExpandedHeight(),
                    rail.getItemMinimumHeight(), rail.getItemActiveIndicatorWidth()};
        }
        int dp4 = Math.round(4 * density);
        rail.setCollapsedItemMinimumHeight(shortRail ? Math.round(48 * density) : railMetrics[0]);
        rail.setItemMinimumHeight(shortRail ? Math.round(48 * density) : railMetrics[6]);
        rail.setCollapsedItemSpacing(shortRail ? 0 : railMetrics[1]);
        rail.setItemPaddingTop(shortRail ? dp4 : railMetrics[2]);
        rail.setItemPaddingBottom(shortRail ? dp4 : railMetrics[3]);
        rail.setItemActiveIndicatorHeight(shortRail ? Math.round(40 * density) : railMetrics[4]);
        // Without labels the indicator is a circle as wide as the indicator width, and that circle
        // sets the tab's height, so the width has to shrink too.
        rail.setItemActiveIndicatorExpandedHeight(shortRail ? Math.round(40 * density) : railMetrics[5]);
        rail.setItemActiveIndicatorWidth(shortRail ? Math.round(40 * density) : railMetrics[7]);
    }

    /**
     * The rail's own tab heights, spacing, top and bottom padding and indicator sizes,
     * read before {@link #updateRailLabels} first shortened them; null until then.
     */
    @Nullable
    private int[] railMetrics;

    /** The system bars and cutout as last applied, kept so a fold can be applied without new insets. */
    @NonNull
    private Insets systemBars = Insets.NONE;

    /**
     * Pads the root for the system bars and, when folded, for the half the app leaves empty. The
     * root is the snackbars' parent, so they stay in the used half too. The fold insets are measured
     * from the window edges like the system bars, so the larger of the two applies on each side.
     */
    private void applyRootPadding() {
        View coordinatorLayout = findViewById(R.id.root_layout);
        if (coordinatorLayout != null) {
            coordinatorLayout.setPadding(
                    Math.max(systemBars.left, foldPosture.leftInset()),
                    systemBars.top,
                    Math.max(systemBars.right, foldPosture.rightInset()),
                    foldPosture.bottomInset()
            );
        }
    }

    private void setupEdgeToEdgeInsets() {
        try {
            View rootView = findViewById(android.R.id.content);
            if (rootView != null) {
                final int barsAndCutout = WindowInsetsCompat.Type.systemBars()
                        | WindowInsetsCompat.Type.displayCutout();
                ViewCompat.setOnApplyWindowInsetsListener(rootView, (v, insets) -> {
                    Insets outer = insets.getInsets(barsAndCutout);
                    Insets nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
                    Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
                    // On a table the app ends at the hinge, above the system bar, so it is not padded for it.
                    int bottomOverlap = foldPosture.type() == FoldPosture.Type.TABLETOP
                            ? 0 : Math.max(nav.bottom, ime.bottom);

                    boolean barsChanged = !outer.equals(systemBars);
                    systemBars = outer;
                    applyRootPadding();
                    if (barsChanged) {
                        updateRailLabels();
                    }

                    NavigationBarView bottomNav = findViewById(R.id.bottomNavigation);
                    if (bottomNav != null) {
                        bottomNav.setPadding(
                                bottomNav.getPaddingLeft(),
                                bottomNav.getPaddingTop(),
                                bottomNav.getPaddingRight(),
                                bottomOverlap
                        );
                    }
                    // With the tabs in a side rail the content runs to the bottom of the window, so
                    // it has to clear the system bar and the keyboard itself.
                    View container = findViewById(R.id.fragment_container);
                    if (container != null && bottomNav instanceof
                            NavigationRailView) {
                        container.setPadding(0, 0, 0, bottomOverlap);
                    }

                    return insets;
                });
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    private void setupStatusBarColors() {
        try {
            int nightModeFlags = getResources().getConfiguration().uiMode &
                    Configuration.UI_MODE_NIGHT_MASK;

            WindowInsetsController insetsController = getWindow().getInsetsController();
            if (insetsController != null) {
                if (nightModeFlags == Configuration.UI_MODE_NIGHT_YES) {
                    insetsController.setSystemBarsAppearance(
                            0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    SentryManager.setCustomKey("ui.theme", "dark");
                } else {
                    insetsController.setSystemBarsAppearance(
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    SentryManager.setCustomKey("ui.theme", "light");
                }
            } else {
                SentryManager.logEvent("ui", "The insets controller is null.");
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }

    private void restoreTabVisibility(int selectedItemId) {
        Fragment target = ensureFragmentForTab(selectedItemId);
        if (target == null) {
            return;
        }
        FragmentTransaction ft = getSupportFragmentManager().beginTransaction();
        for (String tag : new String[] {TAG_CLEAN, TAG_SCAN, TAG_CONVERT, TAG_CENSOR, TAG_SETTINGS}) {
            Fragment f = getSupportFragmentManager().findFragmentByTag(tag);
            if (f != null) {
                if (f == target) {
                    ft.show(f);
                } else {
                    ft.hide(f);
                }
            }
        }
        ft.commit();
    }

    @Nullable
    private Fragment resolvePermissionResultTarget(int requestCode) {
        if (requestCode
                == PermissionManager.LOCATION_PERMISSION_REQUEST_CODE) {
            return getSupportFragmentManager().findFragmentByTag(TAG_SCAN);
        }
        if (requestCode
                == PermissionManager.NOTIFICATION_PERMISSION_REQUEST_CODE) {
            return getSupportFragmentManager().findFragmentByTag(TAG_SETTINGS);
        }
        if (requestCode
                == PermissionManager.STORAGE_PERMISSION_REQUEST_CODE) {
            return getVisibleTabFragment();
        }
        return null;
    }

    /**
     * Ctrl+V on a keyboard pastes the photos and videos on the clipboard into the tab showing,
     * when the focus isn't in a text field (Scan's search box keeps its own paste).
     */
    @Override
    public boolean onKeyShortcut(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_V && event.isCtrlPressed()
                && !(getCurrentFocus() instanceof EditText)
                && getVisibleTabFragment() instanceof TabFragment tab && tab.pasteMedia()) {
            return true;
        }
        return super.onKeyShortcut(keyCode, event);
    }

    private void notifyVisibleFragmentPermissionFlowCompleted() {
        if (getVisibleTabFragment() instanceof TabFragment tab) {
            tab.onHostPermissionFlowCompleted();
        }
    }

    @Nullable
    private Fragment getVisibleTabFragment() {
        NavigationBarView nav = findViewById(R.id.bottomNavigation);
        if (nav == null) {
            return null;
        }
        int selectedItemId = nav.getSelectedItemId();
        String tag;
        if (selectedItemId == R.id.navigation_scan) {
            tag = TAG_SCAN;
        } else if (selectedItemId == R.id.navigation_convert) {
            tag = TAG_CONVERT;
        } else if (selectedItemId == R.id.navigation_censor) {
            tag = TAG_CENSOR;
        } else if (selectedItemId == R.id.navigation_settings) {
            tag = TAG_SETTINGS;
        } else {
            tag = TAG_CLEAN;
        }
        return getSupportFragmentManager().findFragmentByTag(tag);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        try {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            SentryManager.logEvent("permission", "The app received a permission result.");
            SentryManager.setCustomKey("permission.request_code", requestCode);
            AppMetrics.permissionResults(permissions, grantResults);

            PermissionManager.storeActivityPermissionResult(
                    requestCode, permissions, grantResults);

            if (PermissionManager.handleInitialPermissionFlowResult(
                    this, requestCode, permissions, grantResults)) {
                return;
            }

            if (resolvePermissionResultTarget(requestCode) instanceof TabFragment tab) {
                tab.handlePermissionResult(requestCode, permissions, grantResults);
            }
        } catch (Exception e) {
            SentryManager.recordException(e);
        }
    }
}
