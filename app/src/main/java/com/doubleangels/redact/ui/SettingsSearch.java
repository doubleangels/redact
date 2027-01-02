package com.doubleangels.redact.ui;

import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.textfield.TextInputLayout;

import com.doubleangels.redact.R;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The search field at the top of Settings: shows only the cards and rows whose title or
 * description contains what is typed. A card whose own title matches shows all of its rows.
 *
 * <p>What is typed stays on this screen; nothing reports or keeps it.
 */
public final class SettingsSearch {

    /** On a view in a card that belongs to the one above it, such as a setting's buttons. */
    private static final String WITH_PREVIOUS = "searchWithPrevious";
    /** Accents on Latin letters, so "parametres" finds "Paramètres". Other scripts keep their marks. */
    private static final Pattern LATIN_ACCENTS = Pattern.compile("[\\u0300-\\u036f]");

    private final ViewGroup cards;
    private final TextView input;
    private final View noMatches;
    private final Runnable onRestored;
    /** What the search hid, and so what it shows again; what Settings itself hides is left alone. */
    private final List<View> hidden = new ArrayList<>();

    /** {@code onRestored} sets the rows that come and go with a setting, before each search. */
    public SettingsSearch(@NonNull View root, @NonNull Runnable onRestored) {
        this.cards = root.findViewById(R.id.settingsCards);
        this.input = root.findViewById(R.id.settingsSearchInput);
        this.noMatches = root.findViewById(R.id.settingsNoMatches);
        this.onRestored = onRestored;
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                apply();
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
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

    private void apply() {
        boolean wasFiltered = !hidden.isEmpty();
        for (View view : hidden) {
            view.setVisibility(View.VISIBLE);
        }
        hidden.clear();
        if (wasFiltered) {
            onRestored.run();
        }
        String query = normalize(input.getText());
        boolean any = query.isEmpty();
        if (!query.isEmpty()) {
            for (int i = 0; i < cards.getChildCount(); i++) {
                if (cards.getChildAt(i) instanceof MaterialCardView card) {
                    any |= filter(card, query);
                }
            }
        }
        noMatches.setVisibility(any ? View.GONE : View.VISIBLE);
    }

    /** One setting of a card: its views, and the text that finds it. */
    private static final class Unit {
        final List<View> views = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
    }

    /** Hides what does not match in {@code card}, or all of it; returns whether any of it is left. */
    private boolean filter(@NonNull MaterialCardView card, @NonNull String query) {
        ViewGroup content = (ViewGroup) card.getChildAt(0);
        // The card's own title and description come first, when it has them.
        int titles = 0;
        StringBuilder title = new StringBuilder();
        while (titles < 2 && titles < content.getChildCount()
                && content.getChildAt(titles) instanceof TextView view) {
            appendText(view, title);
            titles++;
        }
        if (titles > 0 && matches(title, query)) {
            return true;
        }
        List<Unit> units = units(content, titles);
        boolean any = false;
        for (Unit unit : units) {
            any |= matches(unit.text, query);
        }
        if (!any) {
            hide(card);
            return false;
        }
        if (titles == 0) {
            return true; // one thing, such as the statistics summary
        }
        for (Unit unit : units) {
            if (!matches(unit.text, query)) {
                unit.views.forEach(this::hide);
            }
        }
        return true;
    }

    @NonNull
    private static List<Unit> units(@NonNull ViewGroup content, int from) {
        List<Unit> units = new ArrayList<>();
        for (int i = from; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            // A row Settings hides for now (Approximate Location while Keep Location is off) is
            // found under the row that brings it back.
            boolean joins = WITH_PREVIOUS.equals(child.getTag()) || child.getVisibility() == View.GONE;
            if (units.isEmpty() || !joins) {
                units.add(new Unit());
            }
            Unit unit = units.get(units.size() - 1);
            unit.views.add(child);
            appendText(child, unit.text);
        }
        return units;
    }

    private void hide(@NonNull View view) {
        if (view.getVisibility() == View.VISIBLE) {
            view.setVisibility(View.GONE);
            hidden.add(view);
        }
    }

    private static boolean matches(@NonNull CharSequence text, @NonNull String query) {
        return normalize(text).contains(query);
    }

    private static void appendText(@NonNull View view, @NonNull StringBuilder out) {
        if (view instanceof TextInputLayout field && field.getHint() != null) {
            out.append(field.getHint()).append('\n');
        }
        if (view instanceof TextView text) {
            out.append(text.getText()).append('\n');
        } else if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                appendText(group.getChildAt(i), out);
            }
        }
    }

    @NonNull
    private static String normalize(@NonNull CharSequence text) {
        String plain = LATIN_ACCENTS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
        return ScanMetadataAdapter.normalize(plain);
    }
}
