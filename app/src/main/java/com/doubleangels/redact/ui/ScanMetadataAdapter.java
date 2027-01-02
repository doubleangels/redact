package com.doubleangels.redact.ui;

import android.content.res.ColorStateList;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.doubleangels.redact.R;
import com.doubleangels.redact.metadata.KeptFields;
import com.doubleangels.redact.metadata.MetadataDisplayer;
import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * List for Scan tab metadata displaying categorized section headers and interactive rows, with a red
 * tint and "Location" badge on location metadata.
 */
public final class ScanMetadataAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    /** How a section header shows: with its rows, without them, or all open during a search. */
    private enum Fold { OPEN, CLOSED, FIXED }

    public static final class Entry {
        public static final int VIEW_TYPE_HEADER = 0;
        public static final int VIEW_TYPE_ROW = 1;

        public final int viewType;
        @Nullable
        public final String sectionId;
        @Nullable
        public final String headerTitle;
        public final int headerIconRes;
        public final int itemCount;
        @Nullable
        public final String key;
        @Nullable
        public final String value;
        /** True for location metadata (GPS coordinates and the like); shown with a red "Location" badge. */
        public final boolean isLocation;
        /** Rows only: what a clean keeps of it with the current settings; null for nothing, or not known. */
        @Nullable
        public KeptFields.Kept kept;
        /** Headers only. */
        private Fold fold = Fold.OPEN;
        /** The title, name and value as {@link #normalize} gives them, worked out on the first search. */
        @Nullable
        private String searchTitle;
        @Nullable
        private String searchKey;
        @Nullable
        private String searchValue;

        private Entry(int viewType, @Nullable String sectionId, @Nullable String headerTitle,
                      int headerIconRes, int itemCount, @Nullable String key, @Nullable String value,
                      boolean isLocation) {
            this.viewType = viewType;
            this.sectionId = sectionId;
            this.headerTitle = headerTitle;
            this.headerIconRes = headerIconRes;
            this.itemCount = itemCount;
            this.key = key;
            this.value = value;
            this.isLocation = isLocation;
        }

        // Values can be long (an XMP packet), so each is normalized once rather than on every keystroke.
        boolean titleMatches(@NonNull String query) {
            if (headerTitle == null) {
                return false;
            }
            if (searchTitle == null) {
                searchTitle = normalize(headerTitle);
            }
            return searchTitle.contains(query);
        }

        boolean keyMatches(@NonNull String query) {
            if (key == null) {
                return false;
            }
            if (searchKey == null) {
                searchKey = normalize(key);
            }
            return searchKey.contains(query);
        }

        boolean valueMatches(@NonNull String query) {
            if (value == null) {
                return false;
            }
            if (searchValue == null) {
                searchValue = normalize(value);
            }
            return searchValue.contains(query);
        }

        public static Entry header(@Nullable String sectionId, @NonNull String title, int iconRes, int itemCount) {
            return new Entry(VIEW_TYPE_HEADER, sectionId, title, iconRes, itemCount, null, null, false);
        }

        public static Entry row(@Nullable String key, @Nullable String value) {
            return new Entry(VIEW_TYPE_ROW, null, null, 0, 0, key, value, isLocationMetadata(null, key));
        }

        public static Entry row(@Nullable String sectionId, @Nullable String key, @Nullable String value) {
            return new Entry(VIEW_TYPE_ROW, sectionId, null, 0, 0, key, value, isLocationMetadata(sectionId, key));
        }

        public static Entry row(@Nullable String sectionId, @Nullable String key, @Nullable String value, boolean isLocation) {
            return new Entry(VIEW_TYPE_ROW, sectionId, null, 0, 0, key, value, isLocation);
        }

        /** Location metadata: everything in the Location section, plus any GPS/location key outside it. */
        public static boolean isLocationMetadata(@Nullable String sectionId, @Nullable String key) {
            if (sectionId != null && MetadataDisplayer.SECTION_LOCATION.equalsIgnoreCase(sectionId)) {
                return true;
            }
            return MetadataDisplayer.isLocationMetadataKey(key);
        }
    }

    private final List<Entry> allEntries = new ArrayList<>();
    private final List<Entry> displayedEntries = new ArrayList<>();
    /** The sections whose rows are hidden, by ID; the owner keeps it, so it outlives this list. */
    @NonNull
    private Set<String> closedSections = new HashSet<>();
    /** Normalized search text (see {@link #normalize}); empty shows everything. */
    @NonNull
    private String query = "";

    /** Keeps which sections are closed in {@code closed}, which tapping a header changes. */
    public void setClosedSections(@NonNull Set<String> closed) {
        closedSections = closed;
        applyFilter();
    }

    /** Hides or shows the rows under a header. A search shows its matches in every section. */
    private void toggle(@NonNull Entry header) {
        if (!closedSections.remove(header.sectionId)) {
            closedSections.add(header.sectionId);
        }
        applyFilter();
    }

    private void addOpenSections() {
        boolean open = true;
        for (Entry entry : allEntries) {
            if (entry.viewType == Entry.VIEW_TYPE_HEADER) {
                open = entry.sectionId == null || !closedSections.contains(entry.sectionId);
                displayedEntries.add(withFold(entry, entry.itemCount, open ? Fold.OPEN : Fold.CLOSED));
            } else if (open) {
                displayedEntries.add(entry);
            }
        }
    }

    @NonNull
    private static Entry withFold(@NonNull Entry header, int count, @NonNull Fold fold) {
        Entry copy = Entry.header(header.sectionId,
                header.headerTitle != null ? header.headerTitle : "", header.headerIconRes, count);
        copy.fold = fold;
        return copy;
    }

    public void setEntries(@NonNull List<Entry> newEntries) {
        allEntries.clear();
        allEntries.addAll(newEntries);
        applyFilter();
    }

    /**
     * Shows only the rows whose name or value contains {@code text}, under their section headers
     * with the count of matches; a section whose title matches shows in full. Case is ignored and
     * spaces match underscores, so "gps altitude" finds GPS_ALTITUDE. Null or blank shows
     * everything again.
     */
    public void setQuery(@Nullable String text) {
        String normalized = normalize(text);
        if (normalized.equals(query)) {
            return;
        }
        query = normalized;
        applyFilter();
    }

    public boolean hasQuery() {
        return !query.isEmpty();
    }

    private void applyFilter() {
        List<Entry> before = new ArrayList<>(displayedEntries);
        displayedEntries.clear();
        if (query.isEmpty()) {
            addOpenSections();
        } else {
            addMatches(allEntries);
        }
        dispatchChanges(before);
    }

    /**
     * Tells the list which rows changed since {@code before}, so a search keystroke rebinds only
     * the rows it adds, removes or changes rather than every row. Worked out here, at once, so the
     * rows are up to date as soon as this returns.
     */
    private void dispatchChanges(@NonNull List<Entry> before) {
        List<Entry> after = displayedEntries;
        DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return before.size();
            }

            @Override
            public int getNewListSize() {
                return after.size();
            }

            @Override
            public boolean areItemsTheSame(int oldPosition, int newPosition) {
                return sameItem(before.get(oldPosition), after.get(newPosition));
            }

            @Override
            public boolean areContentsTheSame(int oldPosition, int newPosition) {
                return sameContent(before.get(oldPosition), after.get(newPosition));
            }
        }).dispatchUpdatesTo(this);
    }

    /** The same header (by section and title) or the same row (by section and name). */
    static boolean sameItem(@NonNull Entry a, @NonNull Entry b) {
        return a.viewType == b.viewType
                && Objects.equals(a.sectionId, b.sectionId)
                && Objects.equals(a.headerTitle, b.headerTitle)
                && Objects.equals(a.key, b.key);
    }

    /** Everything a row or header shows is the same. */
    static boolean sameContent(@NonNull Entry a, @NonNull Entry b) {
        return sameItem(a, b)
                && a.headerIconRes == b.headerIconRes
                && a.itemCount == b.itemCount
                && a.fold == b.fold
                && a.kept == b.kept
                && a.isLocation == b.isLocation
                && Objects.equals(a.value, b.value);
    }

    /**
     * Adds the rows that match {@link #query}. A row belongs to the header above it. A header
     * whose title matches keeps all of its rows and its full count; otherwise it is kept, with its
     * count narrowed to the matches, only when at least one of its rows matches.
     */
    private void addMatches(@NonNull List<Entry> entries) {
        Entry header = null;
        boolean headerMatches = false;
        List<Entry> matches = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.viewType == Entry.VIEW_TYPE_HEADER) {
                flushGroup(header, headerMatches, matches);
                header = entry;
                headerMatches = entry.titleMatches(query);
                matches = new ArrayList<>();
            } else if (headerMatches || entry.keyMatches(query) || entry.valueMatches(query)) {
                matches.add(entry);
            }
        }
        flushGroup(header, headerMatches, matches);
    }

    private void flushGroup(@Nullable Entry header, boolean headerMatches, @NonNull List<Entry> matches) {
        if (matches.isEmpty()) {
            return;
        }
        if (header != null) {
            int count = headerMatches || header.itemCount == 0 ? header.itemCount : matches.size();
            displayedEntries.add(withFold(header, count, Fold.FIXED));
        }
        displayedEntries.addAll(matches);
    }

    private static final Pattern SPACES = Pattern.compile("\\s+");

    /** Lower-cases, treats underscores as spaces and collapses runs of spaces, for matching. */
    @NonNull
    static String normalize(@Nullable String text) {
        if (text == null) {
            return "";
        }
        return SPACES.matcher(text.toLowerCase(Locale.ROOT).replace('_', ' ')).replaceAll(" ").trim();
    }

    public void clear() {
        if (allEntries.isEmpty() && displayedEntries.isEmpty()) {
            return;
        }
        int removed = displayedEntries.size();
        allEntries.clear();
        displayedEntries.clear();
        notifyItemRangeRemoved(0, removed);
    }

    @Override
    public int getItemViewType(int position) {
        return displayedEntries.get(position).viewType;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == Entry.VIEW_TYPE_HEADER) {
            View view = inflater.inflate(R.layout.item_scan_metadata_header, parent, false);
            return new HeaderHolder(view);
        } else {
            View view = inflater.inflate(R.layout.item_scan_metadata_row, parent, false);
            return new RowHolder(view);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Entry entry = displayedEntries.get(position);
        if (holder instanceof HeaderHolder headerHolder) {
            headerHolder.titleView.setText(entry.headerTitle != null ? entry.headerTitle : "");
            bindFold(headerHolder, entry);
            boolean isLocationHeader = MetadataDisplayer.SECTION_LOCATION.equalsIgnoreCase(entry.sectionId);
            int headerColor = isLocationHeader
                    ? MaterialColors.getColor(headerHolder.itemView, androidx.appcompat.R.attr.colorError,
                            ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.md_theme_error))
                    : MaterialColors.getColor(headerHolder.itemView, androidx.appcompat.R.attr.colorPrimary,
                            ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.md_theme_primary));

            headerHolder.titleView.setTextColor(headerColor);
            if (entry.headerIconRes != 0) {
                headerHolder.iconView.setImageResource(entry.headerIconRes);
                headerHolder.iconView.setImageTintList(ColorStateList.valueOf(headerColor));
                headerHolder.iconView.setVisibility(View.VISIBLE);
            } else {
                headerHolder.iconView.setVisibility(View.GONE);
            }
            if (entry.itemCount > 0) {
                headerHolder.countView.setText(String.valueOf(entry.itemCount));
                if (isLocationHeader) {
                    headerHolder.countView.setBackgroundTintList(ColorStateList.valueOf(
                            MaterialColors.getColor(headerHolder.itemView, com.google.android.material.R.attr.colorErrorContainer,
                                    ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.md_theme_error))));
                    headerHolder.countView.setTextColor(
                            MaterialColors.getColor(headerHolder.itemView, com.google.android.material.R.attr.colorOnErrorContainer,
                                    ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.black)));
                } else {
                    headerHolder.countView.setBackgroundTintList(ColorStateList.valueOf(
                            MaterialColors.getColor(headerHolder.itemView, com.google.android.material.R.attr.colorSurfaceContainerHigh,
                                    ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.md_theme_primary))));
                    headerHolder.countView.setTextColor(
                            MaterialColors.getColor(headerHolder.itemView, com.google.android.material.R.attr.colorOnSurfaceVariant,
                                    ContextCompat.getColor(headerHolder.itemView.getContext(), R.color.black)));
                }
                headerHolder.countView.setVisibility(View.VISIBLE);
            } else {
                headerHolder.countView.setVisibility(View.GONE);
            }
        } else if (holder instanceof RowHolder rowHolder) {
            int primaryColor = MaterialColors.getColor(rowHolder.itemView, androidx.appcompat.R.attr.colorPrimary,
                    ContextCompat.getColor(rowHolder.itemView.getContext(), R.color.md_theme_primary));
            int errorColor = MaterialColors.getColor(rowHolder.itemView, androidx.appcompat.R.attr.colorError,
                    ContextCompat.getColor(rowHolder.itemView.getContext(), R.color.md_theme_error));

            if (rowHolder.tintOverlay != null) {
                rowHolder.tintOverlay.setVisibility(entry.isLocation ? View.VISIBLE : View.GONE);
            }
            if (rowHolder.riskIndicator != null) {
                rowHolder.riskIndicator.setVisibility(entry.isLocation ? View.VISIBLE : View.GONE);
            }

            rowHolder.keptIndicator.setVisibility(entry.kept != null ? View.VISIBLE : View.GONE);
            if (entry.kept != null) {
                boolean whole = entry.kept == KeptFields.Kept.WHOLE;
                String description = rowHolder.itemView.getContext().getString(whole
                        ? R.string.scan_kept_description : R.string.scan_kept_partly_description);
                rowHolder.keptIndicator.setText(whole ? R.string.scan_kept : R.string.scan_kept_partly);
                rowHolder.keptIndicator.setContentDescription(description);
                rowHolder.keptIndicator.setTooltipText(description);
            }

            if (entry.key == null || entry.key.isEmpty()) {
                rowHolder.keyView.setVisibility(View.GONE);
            } else {
                rowHolder.keyView.setVisibility(View.VISIBLE);
                rowHolder.keyView.setText(MetadataLabels.format(entry.key));
                rowHolder.keyView.setTextColor(entry.isLocation ? errorColor : primaryColor);
            }
            rowHolder.valueView.setText(entry.value != null ? entry.value : "");

            View.OnClickListener copyListener = v -> {
                if (entry.value != null && !entry.value.isEmpty()) {
                    String label = entry.key != null && !entry.key.isEmpty()
                            ? MetadataLabels.format(entry.key)
                            : v.getContext().getString(R.string.scan_metadata);
                    if (SensitiveClipboard.copy(v.getContext(), label, entry.value)) {
                        Haptics.confirm(v);
                        Notice.show(v.getContext(), R.string.scan_copied_to_clipboard, false);
                    }
                }
            };
            rowHolder.itemView.setOnClickListener(copyListener);
            if (rowHolder.copyButton != null) {
                rowHolder.copyButton.setOnClickListener(copyListener);
            }

            boolean isLastInGroup = position == getItemCount() - 1
                    || getItemViewType(position + 1) == Entry.VIEW_TYPE_HEADER;
            if (rowHolder.divider != null) {
                rowHolder.divider.setVisibility(isLastInGroup ? View.GONE : View.VISIBLE);
            }
        }
    }

    private void bindFold(@NonNull HeaderHolder holder, @NonNull Entry header) {
        boolean canToggle = header.fold != Fold.FIXED && header.sectionId != null;
        boolean open = header.fold != Fold.CLOSED;
        holder.chevronView.setVisibility(canToggle ? View.VISIBLE : View.GONE);
        holder.chevronView.setRotation(open ? 180f : 0f);
        holder.itemView.setOnClickListener(canToggle ? v -> {
            Haptics.tick(v);
            toggle(header);
        } : null);
        holder.itemView.setClickable(canToggle);
        holder.itemView.setFocusable(canToggle);
        ViewCompat.setAccessibilityHeading(holder.itemView, true);
        ViewCompat.setStateDescription(holder.itemView, canToggle ? holder.itemView.getContext().getString(
                open ? R.string.scan_section_expanded : R.string.scan_section_collapsed) : null);
    }

    @Override
    public int getItemCount() {
        return displayedEntries.size();
    }

    public static final class HeaderHolder extends RecyclerView.ViewHolder {
        public final ImageView iconView;
        public final TextView titleView;
        public final TextView countView;
        public final ImageView chevronView;

        HeaderHolder(@NonNull View itemView) {
            super(itemView);
            iconView = itemView.findViewById(R.id.sectionHeaderIcon);
            titleView = itemView.findViewById(R.id.sectionHeaderTitle);
            countView = itemView.findViewById(R.id.sectionHeaderCount);
            chevronView = itemView.findViewById(R.id.sectionHeaderChevron);
        }
    }

    public static final class RowHolder extends RecyclerView.ViewHolder {
        @Nullable
        public final View tintOverlay;
        public final TextView keyView;
        public final TextView valueView;
        @Nullable
        public final TextView riskIndicator;
        public final TextView keptIndicator;
        @Nullable
        public final View copyButton;
        @Nullable
        public final View divider;

        RowHolder(@NonNull View itemView) {
            super(itemView);
            tintOverlay = itemView.findViewById(R.id.rowTintOverlay);
            keyView = itemView.findViewById(R.id.metadataFieldKey);
            valueView = itemView.findViewById(R.id.metadataFieldValue);
            riskIndicator = itemView.findViewById(R.id.metadataRiskIndicator);
            keptIndicator = itemView.findViewById(R.id.metadataKeptIndicator);
            copyButton = itemView.findViewById(R.id.metadataCopyButton);
            divider = itemView.findViewById(R.id.rowDivider);
        }
    }
}
