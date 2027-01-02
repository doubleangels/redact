package com.doubleangels.redact.metadata;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;

import com.doubleangels.redact.AppPreferences;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Which of the rows Scan shows a clean would keep with the current settings, from the rules the
 * cleaner itself follows ({@link MetadataStripper#tagsToPreserve}, {@link KeptPrecision}). A row
 * whose fate isn't certain is left out: Scan then says nothing about it, never that it is kept.
 */
public final class KeptFields {

    /** {@link #PARTLY}: written back less exactly, such as a rounded location or a date without its time. */
    public enum Kept { WHOLE, PARTLY }

    private KeptFields() {
    }

    /**
     * The kept rows of one file, by the key Scan shows them under.
     *
     * @param rows every row but those of the embedded data, which a clean never keeps
     */
    @NonNull
    public static Map<String, Kept> of(@NonNull Context context, boolean video, @NonNull Map<String, String> rows) {
        Map<String, Kept> kept = new HashMap<>();
        if (video) {
            addVideoFields(context, rows, kept);
        } else {
            addImageFields(context, rows, kept);
        }
        return kept;
    }

    private static void addImageFields(@NonNull Context context, @NonNull Map<String, String> rows,
                                       @NonNull Map<String, Kept> kept) {
        String mime = rows.get("MIME_TYPE");
        if (!AlreadyCleanCheck.isExifReadableMime(mime)) {
            return; // the other formats can't have EXIF written back
        }
        // A HEIF keeps its orientation and colours in boxes of its own, not in these tags.
        boolean heif = mime != null && mime.toLowerCase(Locale.ROOT).startsWith("image/hei");
        for (String tag : MetadataStripper.tagsToPreserve(context, false)) {
            String key = displayKey(tag);
            if (rows.containsKey(key) && !(heif && MetadataStripper.ALWAYS_KEPT_TAGS.contains(tag))) {
                kept.put(key, Kept.WHOLE);
            }
        }
        if (!rows.containsKey(displayKey(ExifInterface.TAG_COLOR_SPACE))) {
            kept.remove(displayKey(ExifInterface.TAG_INTEROPERABILITY_INDEX));
        }
        String takenKey = displayKey(ExifInterface.TAG_DATETIME_ORIGINAL);
        String changedKey = displayKey(ExifInterface.TAG_DATETIME);
        if (rows.containsKey(takenKey) && !Objects.equals(rows.get(takenKey), rows.get(changedKey))) {
            // The date taken is written over the date changed.
            kept.remove(changedKey);
        }
        for (String key : new String[] {takenKey, changedKey}) {
            if (kept.containsKey(key) && KeptPrecision.dateOnly(context)) {
                String value = rows.get(key);
                if (KeptPrecision.dateOnly(value) == null) {
                    kept.remove(key); // not a date the cleaner can cut to the day
                } else if (!KeptPrecision.isDateOnly(value)) {
                    kept.put(key, Kept.PARTLY);
                }
            }
        }
        setCoordinates(context, rows, kept, kept.containsKey("GPS_LATITUDE") && kept.containsKey("GPS_LONGITUDE"));
    }

    private static void addVideoFields(@NonNull Context context, @NonNull Map<String, String> rows,
                                       @NonNull Map<String, Kept> kept) {
        boolean strict = AppPreferences.isStrictClean(context);
        setCoordinates(context, rows, kept, !strict && AppPreferences.isPreserveLocation(context));
        String date = rows.get("DATE");
        // 1904 is how a video without a recording time reads.
        if (!strict && AppPreferences.isPreserveDateTaken(context) && date != null && !date.startsWith("1904")) {
            kept.put("DATE", KeptPrecision.dateOnly(context) ? Kept.PARTLY : Kept.WHOLE);
        }
    }

    /** The two coordinates Scan shows in degrees: kept together or not at all. */
    private static void setCoordinates(@NonNull Context context, @NonNull Map<String, String> rows,
                                       @NonNull Map<String, Kept> kept, boolean keep) {
        kept.remove("GPS_LATITUDE");
        kept.remove("GPS_LONGITUDE");
        Double latitude = degrees(rows.get("GPS_LATITUDE"));
        Double longitude = degrees(rows.get("GPS_LONGITUDE"));
        if (!keep || latitude == null || longitude == null) {
            return;
        }
        Kept how = KeptPrecision.approximateLocation(context)
                && !(KeptPrecision.onGrid(latitude) && KeptPrecision.onGrid(longitude)) ? Kept.PARTLY : Kept.WHOLE;
        kept.put("GPS_LATITUDE", how);
        kept.put("GPS_LONGITUDE", how);
    }

    @Nullable
    private static Double degrees(@Nullable String value) {
        try {
            return value != null ? Double.valueOf(value) : null;
        } catch (NumberFormatException e) {
            return null; // shown as the file holds it, so not one the cleaner can be sure to read
        }
    }

    /** The key Scan shows an EXIF tag under. */
    @NonNull
    private static String displayKey(@NonNull String tag) {
        return MetadataDisplayer.convertToSnakeCase(tag).toUpperCase(Locale.ROOT);
    }
}
