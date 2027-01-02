package com.doubleangels.redact.ui;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;

import com.doubleangels.redact.R;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.navigationrail.NavigationRailView;
import com.google.android.material.snackbar.Snackbar;

/**
 * Brief messages about what just happened ("Copied", "Saved", "No app can open this"), shown as a
 * Material snackbar above the floating buttons, or the bottom navigation when none show. With no
 * screen to show it on (the app is closing or in the background) it falls back to a toast, which
 * Android draws over whatever is on screen.
 */
public final class Notice {

    /** The last message shown, snackbar or toast, for tests to check. */
    @Nullable
    private static CharSequence lastShown;

    private Notice() {
    }

    @VisibleForTesting
    @Nullable
    public static String lastShownForTests() {
        return lastShown != null ? lastShown.toString() : null;
    }

    @VisibleForTesting
    public static void resetForTests() {
        lastShown = null;
    }

    public static void show(@Nullable View view, @NonNull CharSequence text, boolean longer) {
        if (view == null) {
            return;
        }
        lastShown = text;
        if (!view.isAttachedToWindow()) {
            Toast.makeText(view.getContext().getApplicationContext(), text,
                    longer ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            return;
        }
        Snackbar bar = Snackbar.make(view, text, longer ? Snackbar.LENGTH_LONG : Snackbar.LENGTH_SHORT);
        View anchor = anchorFor(view.getRootView());
        if (anchor != null) {
            bar.setAnchorView(anchor);
        }
        bar.show();
    }

    /**
     * A notice with a button, on {@code activity}'s screen, kept up until the user acts on it or
     * swipes it away. Nothing is shown when the activity has gone.
     */
    public static void showWithAction(@NonNull Activity activity, @NonNull CharSequence text,
                                      @NonNull CharSequence action, @NonNull Runnable onAction) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View content = activity.findViewById(android.R.id.content);
        if (content == null || !content.isAttachedToWindow()) {
            return;
        }
        lastShown = text;
        Snackbar bar = Snackbar.make(content, text, Snackbar.LENGTH_INDEFINITE)
                .setAction(action, v -> onAction.run());
        View anchor = anchorFor(content.getRootView());
        if (anchor != null) {
            bar.setAnchorView(anchor);
        }
        bar.show();
    }

    /**
     * A notice with Undo that goes by itself. {@code onGone} runs when it went without Undo being
     * tapped, whatever took it away, so what Undo needs can be let go; at once when there is no
     * screen to show it on.
     */
    public static void showWithUndo(@NonNull Activity activity, @NonNull CharSequence text,
                                    @NonNull Runnable onUndo, @NonNull Runnable onGone) {
        View root = activity.findViewById(R.id.root_layout);
        if (root == null || !root.isAttachedToWindow()) {
            onGone.run();
            return;
        }
        lastShown = text;
        Snackbar bar = Snackbar.make(root, text, Snackbar.LENGTH_LONG)
                .setAction(R.string.censor_undo, v -> onUndo.run());
        bar.addCallback(new Snackbar.Callback() {
            @Override
            public void onDismissed(Snackbar snackbar, int event) {
                if (event != DISMISS_EVENT_ACTION) {
                    onGone.run();
                }
            }
        });
        View anchor = anchorFor(root.getRootView());
        if (anchor != null) {
            bar.setAnchorView(anchor);
        }
        bar.show();
    }

    public static void show(@NonNull Context context, @StringRes int text) {
        show(context, context.getString(text), false);
    }

    public static void show(@NonNull Context context, @StringRes int text, boolean longer) {
        show(context, context.getString(text), longer);
    }

    /** For code that only has a context: the activity's screen when it has one, else a toast. */
    public static void show(@NonNull Context context, @NonNull CharSequence text, boolean longer) {
        Activity activity = activityOf(context);
        View content = null;
        if (activity != null && !activity.isFinishing()) {
            // MainActivity's root is padded off the hinge of a folded screen; the window's content
            // frame above it is not, and a snackbar made from it would sit across the hinge.
            content = activity.findViewById(R.id.root_layout);
            if (content == null) {
                content = activity.findViewById(android.R.id.content);
            }
        }
        if (content != null && content.isAttachedToWindow()) {
            show(content, text, longer);
        } else {
            lastShown = text;
            Toast.makeText(context.getApplicationContext(), text,
                    longer ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The view a snackbar sits above: the highest floating button showing, so it clears a stack of
     * them (Share above Clean, say), else the bottom navigation.
     */
    @Nullable
    static View anchorFor(@NonNull View root) {
        View best = highestFab(root, null);
        return best != null ? best : bottomBar(root);
    }

    /**
     * The bottom navigation bar, or null when the tabs are in a side rail (wide windows), which a
     * snackbar must not be anchored to: it would jump to the rail's top.
     */
    @Nullable
    static View bottomBar(@NonNull View root) {
        View nav = root.findViewById(R.id.bottomNavigation);
        return nav instanceof NavigationRailView ? null : nav;
    }

    @Nullable
    private static View highestFab(@NonNull View view, @Nullable View best) {
        if ((view instanceof FloatingActionButton || view instanceof ExtendedFloatingActionButton)
                && view.isShown()) {
            int[] at = new int[2];
            view.getLocationInWindow(at);
            if (best == null) {
                return view;
            }
            int[] bestAt = new int[2];
            best.getLocationInWindow(bestAt);
            return at[1] < bestAt[1] ? view : best;
        }
        if (view instanceof ViewGroup group && view.getVisibility() == View.VISIBLE) {
            for (int i = 0; i < group.getChildCount(); i++) {
                best = highestFab(group.getChildAt(i), best);
            }
        }
        return best;
    }

    @Nullable
    static Activity activityOf(@NonNull Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }
}
