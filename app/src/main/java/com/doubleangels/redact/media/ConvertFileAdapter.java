package com.doubleangels.redact.media;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;

import com.doubleangels.redact.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Displays one line per selected file name on the Convert screen.
 */
public final class ConvertFileAdapter extends RecyclerView.Adapter<ConvertFileAdapter.Holder> {

    public interface OnItemRemoveListener {
        void onItemRemove(int position, @NonNull MediaItem item);
    }

    private final List<MediaItem> items = new ArrayList<>();
    @Nullable
    private OnItemRemoveListener onItemRemoveListener;
    private boolean isRemovable = true;

    /** One thread for every list: a provider that never answers holds up sizes and nothing else. */
    private static final Executor SIZE_READER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "redact-convert-sizes");
        thread.setDaemon(true);
        return thread;
    });
    /** Tells a row that only its size changed, so its thumbnail stays as it is. */
    private static final Object SIZE_CHANGED = new Object();

    private final Executor sizeReader;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** Sizes read so far, by file, in bytes; -1 for one that could not be read. Main thread only. */
    private final Map<Uri, Long> sizes = new HashMap<>();
    /** Files whose size is being read. Main thread only. */
    private final Set<Uri> reading = new HashSet<>();
    /** What each converted file was saved as. */
    private Map<Uri, Uri> outputs = Map.of();

    public ConvertFileAdapter() {
        this(SIZE_READER);
    }

    @VisibleForTesting
    ConvertFileAdapter(@NonNull Executor sizeReader) {
        this.sizeReader = sizeReader;
    }

    /**
     * Shows sizes, read in the background: each file's own, and for the files in {@code converted}
     * (source to saved copy) the copy's after it. An empty map shows the files' own alone.
     */
    public void showSizes(@NonNull Context context, @NonNull Map<Uri, Uri> converted) {
        boolean changed = !outputs.equals(converted);
        outputs = Map.copyOf(converted);
        Set<Uri> wanted = new HashSet<>();
        for (MediaItem item : items) {
            wanted.add(item.uri());
            Uri output = outputs.get(item.uri());
            if (output != null) {
                wanted.add(output);
            }
        }
        sizes.keySet().retainAll(wanted);
        ContentResolver resolver = context.getApplicationContext().getContentResolver();
        for (Uri uri : wanted) {
            if (!sizes.containsKey(uri) && reading.add(uri)) {
                sizeReader.execute(() -> {
                    long bytes = MediaSizeLimits.declaredSizeBytes(resolver, uri);
                    mainHandler.post(() -> onSizeRead(uri, bytes));
                });
            }
        }
        if (changed) {
            notifyItemRangeChanged(0, items.size(), SIZE_CHANGED);
        }
    }

    private void onSizeRead(@NonNull Uri uri, long bytes) {
        reading.remove(uri);
        sizes.put(uri, bytes);
        for (int i = 0; i < items.size(); i++) {
            Uri source = items.get(i).uri();
            if (uri.equals(source) || uri.equals(outputs.get(source))) {
                notifyItemChanged(i, SIZE_CHANGED);
            }
        }
    }

    /** "Photo · 4.2 MB", "Photo · 4.2 MB → 1.1 MB" once converted, or only the type. */
    @NonNull
    private String subtitle(@NonNull Context context, @NonNull MediaItem item) {
        String type = context.getString(item.isVideo()
                ? R.string.convert_item_type_video : R.string.convert_item_type_image);
        long before = sizes.getOrDefault(item.uri(), -1L);
        if (before <= 0) {
            return type;
        }
        String size = Formatter.formatShortFileSize(context, before);
        Uri output = outputs.get(item.uri());
        long after = output != null ? sizes.getOrDefault(output, -1L) : -1L;
        if (after > 0) {
            size = context.getString(R.string.convert_item_size_change,
                    size, Formatter.formatShortFileSize(context, after));
        }
        return type + " · " + size;
    }

    public void setOnItemRemoveListener(@Nullable OnItemRemoveListener listener) {
        this.onItemRemoveListener = listener;
    }

    public void setRemovable(boolean removable) {
        if (this.isRemovable != removable) {
            this.isRemovable = removable;
            notifyItemRangeChanged(0, getItemCount());
        }
    }

    /**
     * Updates the adapter's data set with a new list of media items.
     *
     * <p>Uses DiffUtil (matching {@link MediaAdapter#updateItems}) instead of
     * {@code notifyDataSetChanged()} so unaffected rows keep their already-loaded Glide
     * thumbnail instead of reloading/flickering on every edit to the selection.
     */
    public void setItems(@NonNull List<MediaItem> newItems) {
        final List<MediaItem> oldItems = new ArrayList<>(items);

        DiffUtil.DiffResult diffResult = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return oldItems.size();
            }

            @Override
            public int getNewListSize() {
                return newItems.size();
            }

            @Override
            public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
                return oldItems.get(oldItemPosition).uri().equals(
                        newItems.get(newItemPosition).uri());
            }

            @Override
            public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
                return oldItems.get(oldItemPosition).equals(newItems.get(newItemPosition));
            }
        });

        items.clear();
        items.addAll(newItems);
        diffResult.dispatchUpdatesTo(this);
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_convert_file_row, parent, false);
        return new Holder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position, @NonNull List<Object> payloads) {
        if (payloads.isEmpty() || holder.subtitle == null
                || !payloads.stream().allMatch(payload -> payload == SIZE_CHANGED)) {
            super.onBindViewHolder(holder, position, payloads);
            return;
        }
        holder.subtitle.setText(subtitle(holder.itemView.getContext(), items.get(position)));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MediaItem item = items.get(position);
        holder.text.setText(item.displayName(holder.itemView.getContext()));

        if (holder.subtitle != null) {
            holder.subtitle.setText(subtitle(holder.itemView.getContext(), item));
        }

        if (holder.removeButton != null) {
            holder.removeButton.setVisibility(isRemovable ? View.VISIBLE : View.GONE);
            String removeLabel = holder.itemView.getContext().getString(
                    R.string.convert_remove_item, item.displayName(holder.itemView.getContext()));
            holder.removeButton.setContentDescription(removeLabel);
            holder.removeButton.setTooltipText(removeLabel);
            holder.removeButton.setOnClickListener(v -> {
                int adapterPos = holder.getBindingAdapterPosition();
                int targetPos = adapterPos != RecyclerView.NO_POSITION ? adapterPos : position;
                if (onItemRemoveListener != null) {
                    onItemRemoveListener.onItemRemove(targetPos, item);
                }
            });
        }

        if (holder.divider != null) {
            holder.divider.setVisibility(position == items.size() - 1 ? View.GONE : View.VISIBLE);
        }

        int thumbPx = thumbnailSizePx(holder.thumbnail);
        Glide.with(holder.thumbnail)
                .load(item.uri())
                .override(thumbPx, thumbPx)
                .placeholder(R.drawable.placeholder_image)
                .error(R.drawable.error_image)
                .centerCrop()
                .into(holder.thumbnail);

        holder.videoIndicator.setVisibility(item.isVideo() ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onViewRecycled(@NonNull Holder holder) {
        super.onViewRecycled(holder);
        Glide.with(holder.thumbnail).clear(holder.thumbnail);
        if (holder.removeButton != null) {
            holder.removeButton.setOnClickListener(null);
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    private int thumbnailSizePx(@NonNull ImageView target) {
        int w = target.getWidth();
        if (w > 0) {
            return w;
        }
        return target.getResources().getDimensionPixelSize(R.dimen.media_thumbnail_px);
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final TextView text;
        @Nullable
        final TextView subtitle;
        final ImageView thumbnail;
        final ImageView videoIndicator;
        @Nullable
        final View removeButton;
        @Nullable
        final View divider;

        Holder(@NonNull View itemView) {
            super(itemView);
            text = itemView.findViewById(R.id.convertItemName);
            subtitle = itemView.findViewById(R.id.convertItemSubtitle);
            thumbnail = itemView.findViewById(R.id.convertItemThumbnail);
            videoIndicator = itemView.findViewById(R.id.convertVideoIndicator);
            removeButton = itemView.findViewById(R.id.convertItemRemove);
            divider = itemView.findViewById(R.id.convertItemDivider);
        }
    }
}
