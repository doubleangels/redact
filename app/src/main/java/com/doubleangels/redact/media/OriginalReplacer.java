package com.doubleangels.redact.media;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.doubleangels.redact.sentry.AppMetrics;
import com.doubleangels.redact.sentry.SentryManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

/**
 * Writes a clean copy over its original, for Replace Originals With Clean Version, so the gallery
 * keeps one file in its album instead of the original plus a duplicate.
 *
 * <p>It only ever writes bytes that passed every clean check: the clean copy it reads is the one
 * Clean already saved and confirmed byte for byte ({@link OutputDestination#requireSameContent}).
 * And it never leaves a file half written. For each file:
 * <ol>
 *   <li>the formats must match, or the clean copy stays as a new file;</li>
 *   <li>the original is copied to a private backup, with a note of both files' SHA-256, so a
 *       process killed in the middle can be sorted out at the next start ({@link #recover});</li>
 *   <li>the clean bytes are written over the original and read back; their hash must match;</li>
 *   <li>on success the backup is overwritten and deleted ({@link SecureDelete}) and the clean copy
 *       removed, since the original now holds it;</li>
 *   <li>on any failure the backup is written back and checked the same way. If even that fails,
 *       the backup is saved as a new file in the output folder: it is the person's own original,
 *       so this shows nothing new, and nothing is lost.</li>
 * </ol>
 * Backups live in the app's private files folder, not its cache, so no cache sweep can remove one
 * before it is sorted out.
 */
public final class OriginalReplacer {

    /** What happened to one original. */
    public enum Outcome {
        /** The original now holds the clean version. */
        REPLACED,
        /** Not replaced; the clean copy stays as a new file. The original is untouched. */
        KEPT_NEW_COPY,
        /** Writing failed and the original was put back as it was. The clean copy stays. */
        RESTORED,
        /** Writing and putting back both failed; the original's bytes were saved as a new file. */
        BACKUP_SAVED
    }

    /** Why an original was not replaced. */
    public static final String REASON_FORMAT_CHANGED = "format_changed";
    public static final String REASON_LOW_SPACE = "low_space";
    public static final String REASON_WRITE_FAILED = "write_failed";
    public static final String REASON_NOT_MEDIA_STORE = "not_media_store";
    public static final String REASON_DECLINED = "declined";

    static final String BACKUP_DIR = "replace-backups";
    private static final String BACKUP_SUFFIX = ".bak";
    private static final String NOTE_SUFFIX = ".note";
    /** Room kept free beyond a backup's own size. */
    private static final long SPACE_MARGIN = 16L * 1024 * 1024;

    /** One original's result. */
    public record Result(@NonNull Uri original, @NonNull Uri cleanCopy, @NonNull Outcome outcome,
                         @Nullable String reason) {
    }

    /** The reads and writes a replace needs, so tests can make any of them fail. */
    @VisibleForTesting
    public interface Store {
        @Nullable String type(@NonNull Uri uri);

        @NonNull InputStream read(@NonNull Uri uri) throws IOException;

        /** Opens {@code uri} for writing from the start, cutting off whatever was longer. */
        @NonNull OutputStream overwrite(@NonNull Uri uri) throws IOException;

        /** Removes Redact's own clean copy once the original holds it. */
        void delete(@NonNull Uri uri);

        /** Saves {@code backup} as a new file named like {@code original}, the last resort. */
        void saveAsNewFile(@NonNull File backup, @NonNull Uri original, @Nullable String mime) throws IOException;

        /** The date the gallery sorts {@code uri} by, or 0. */
        long dateTaken(@NonNull Uri uri);

        /** Puts the gallery's sort date back after a replace, where Android allows it. */
        void restoreDateTaken(@NonNull Uri uri, long dateTaken);
    }

    private final Store store;
    private final File backupDir;

    @VisibleForTesting
    public OriginalReplacer(@NonNull Store store, @NonNull File backupDir) {
        this.store = store;
        this.backupDir = backupDir;
    }

    /** A replacer over the phone's media store, keeping backups in the app's private files. */
    @NonNull
    public static OriginalReplacer forApp(@NonNull Context context) {
        Context app = context.getApplicationContext();
        return new OriginalReplacer(new ResolverStore(app), new File(app.getFilesDir(), BACKUP_DIR));
    }

    /** Whether {@code original} and {@code cleanCopy} are the same format, so one can replace the other. */
    public static boolean sameFormat(@Nullable String original, @Nullable String cleanCopy) {
        String a = normalize(original);
        return a != null && a.equals(normalize(cleanCopy));
    }

    @Nullable
    private static String normalize(@Nullable String mime) {
        if (mime == null) {
            return null;
        }
        String m = mime.toLowerCase(Locale.ROOT).trim();
        return switch (m) {
            case "image/jpg", "image/pjpeg" -> "image/jpeg";
            case "image/x-png" -> "image/png";
            default -> m;
        };
    }

    /** Writes {@code cleanCopy} over {@code original}, safely; never throws. */
    @NonNull
    public Result replace(@NonNull Uri original, @NonNull Uri cleanCopy) {
        String mime = store.type(original);
        if (!sameFormat(mime, store.type(cleanCopy))) {
            return report(new Result(original, cleanCopy, Outcome.KEPT_NEW_COPY, REASON_FORMAT_CHANGED));
        }
        if (!backupDir.isDirectory() && !backupDir.mkdirs() || backupDir.getUsableSpace() < SPACE_MARGIN) {
            return report(new Result(original, cleanCopy, Outcome.KEPT_NEW_COPY, REASON_LOW_SPACE));
        }
        String id = UUID.randomUUID().toString();
        File backup = new File(backupDir, id + BACKUP_SUFFIX);
        File note = new File(backupDir, id + NOTE_SUFFIX);
        byte[] backupHash;
        byte[] cleanHash;
        try {
            backupHash = copyToFile(original, backup);
            if (backupDir.getUsableSpace() < SPACE_MARGIN) {
                throw new LowSpace();
            }
            cleanHash = hash(cleanCopy);
            writeNote(note, original, cleanHash, backupHash);
        } catch (IOException | RuntimeException e) {
            removeBackup(backup, note);
            return report(new Result(original, cleanCopy, Outcome.KEPT_NEW_COPY,
                    e instanceof LowSpace ? REASON_LOW_SPACE : REASON_WRITE_FAILED));
        }
        long dateTaken = store.dateTaken(original);
        try {
            writeAndCheck(cleanCopy, original, cleanHash);
        } catch (IOException | RuntimeException e) {
            SentryManager.logEvent("clean", "Writing the clean version over an original failed: "
                    + e.getClass().getSimpleName() + ".");
            return report(putBack(original, cleanCopy, backup, note, backupHash, mime));
        }
        removeBackup(backup, note);
        store.delete(cleanCopy);
        if (dateTaken > 0) {
            store.restoreDateTaken(original, dateTaken);
        }
        return report(new Result(original, cleanCopy, Outcome.REPLACED, null));
    }

    /** Writes the backup back over a failed write; saves it as a new file if even that fails. */
    @NonNull
    private Result putBack(@NonNull Uri original, @NonNull Uri cleanCopy, @NonNull File backup,
                           @NonNull File note, @NonNull byte[] backupHash, @Nullable String mime) {
        try {
            writeAndCheck(Uri.fromFile(backup), original, backupHash);
            removeBackup(backup, note);
            return new Result(original, cleanCopy, Outcome.RESTORED, REASON_WRITE_FAILED);
        } catch (IOException | RuntimeException restoreFailed) {
            try {
                store.saveAsNewFile(backup, original, mime);
                removeBackup(backup, note);
            } catch (IOException | RuntimeException saveFailed) {
                // The backup stays in private storage; the next start tries again (recover).
                SentryManager.logEvent("clean", "An original's backup could not be saved as a new file: "
                        + saveFailed.getClass().getSimpleName() + ".");
            }
            return new Result(original, cleanCopy, Outcome.BACKUP_SAVED, REASON_WRITE_FAILED);
        }
    }

    /**
     * Sorts out backups a killed process left behind. A backup whose original already holds the
     * clean version, or its own bytes, is no longer needed. Any other original was cut off
     * partway: its backup is written back if Android still allows it, or saved as a new file.
     * Never throws.
     */
    public void recover() {
        File[] notes = backupDir.listFiles((dir, name) -> name.endsWith(NOTE_SUFFIX));
        if (notes == null) {
            return;
        }
        for (File note : notes) {
            File backup = new File(backupDir,
                    note.getName().substring(0, note.getName().length() - NOTE_SUFFIX.length()) + BACKUP_SUFFIX);
            try {
                String[] lines = new String(Files.readAllBytes(note.toPath()), StandardCharsets.UTF_8).split("\n");
                Uri original = Uri.parse(lines[0]);
                byte[] cleanHash = hex(lines[1]);
                byte[] backupHash = hex(lines[2]);
                byte[] now = hashOrNull(original);
                if (now != null && (MessageDigest.isEqual(now, cleanHash) || MessageDigest.isEqual(now, backupHash))) {
                    removeBackup(backup, note);
                    continue;
                }
                if (backup.isFile()) {
                    putBack(original, original, backup, note, backupHash, store.type(original));
                } else {
                    removeBackup(backup, note);
                }
            } catch (IOException | RuntimeException e) {
                SentryManager.logEvent("clean", "A leftover original backup could not be sorted out: "
                        + e.getClass().getSimpleName() + ".");
            }
        }
        // A backup without a note was cut off before its note was written: the original was
        // never touched, so the backup is only a copy.
        File[] backups = backupDir.listFiles((dir, name) -> name.endsWith(BACKUP_SUFFIX));
        if (backups != null) {
            for (File backup : backups) {
                File note = new File(backupDir, backup.getName().replace(BACKUP_SUFFIX, NOTE_SUFFIX));
                if (!note.exists()) {
                    removeBackup(backup, note);
                }
            }
        }
    }

    /** {@link #recover} for the app's own backups, in the background. */
    public static void scheduleRecovery(@NonNull Context context) {
        Context app = context.getApplicationContext();
        File dir = new File(app.getFilesDir(), BACKUP_DIR);
        String[] left = dir.list();
        if (left == null || left.length == 0) {
            return;
        }
        new Thread(() -> SentryManager.runHousekeeping("clean.original_backup_recovery",
                () -> forApp(app).recover()), "redact-replace-recovery").start();
    }

    // ---- steps --------------------------------------------------------------------------------

    private byte[] copyToFile(@NonNull Uri from, @NonNull File to) throws IOException {
        try (InputStream in = store.read(from); OutputStream out = new FileOutputStream(to)) {
            return OutputDestination.copyAndDigest(in, out);
        }
    }

    /** Writes {@code from} over {@code target}, then reads {@code target} back and compares. */
    private void writeAndCheck(@NonNull Uri from, @NonNull Uri target, @NonNull byte[] expected) throws IOException {
        MessageDigest written = OutputDestination.sha256();
        try (InputStream in = from.getScheme() != null && from.getScheme().equals("file")
                ? new FileInputStream(from.getPath()) : store.read(from);
             OutputStream out = store.overwrite(target)) {
            MediaSizeLimits.copyStream(in, new DigestOutputStream(out, written));
        }
        if (!MessageDigest.isEqual(expected, written.digest())) {
            throw new IOException("The bytes written are not the ones meant");
        }
        if (!MessageDigest.isEqual(expected, hash(target))) {
            throw new IOException("The file does not hold what was written");
        }
    }

    private byte[] hash(@NonNull Uri uri) throws IOException {
        MessageDigest digest = OutputDestination.sha256();
        try (InputStream in = store.read(uri)) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
        }
        return digest.digest();
    }

    @Nullable
    private byte[] hashOrNull(@NonNull Uri uri) {
        try {
            return hash(uri);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void writeNote(@NonNull File note, @NonNull Uri original, @NonNull byte[] cleanHash,
                                  @NonNull byte[] backupHash) throws IOException {
        try (OutputStream out = new FileOutputStream(note)) {
            out.write((original + "\n" + hex(cleanHash) + "\n" + hex(backupHash) + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void removeBackup(@NonNull File backup, @NonNull File note) {
        if (backup.exists() && !SecureDelete.secureDelete(backup)) {
            //noinspection ResultOfMethodCallIgnored
            backup.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        note.delete();
    }

    @NonNull
    private static Result report(@NonNull Result result) {
        AppMetrics.replaceOriginal(result.outcome().name().toLowerCase(Locale.ROOT), result.reason());
        return result;
    }

    @NonNull
    static String hex(@NonNull byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) {
            b.append(String.format(Locale.ROOT, "%02x", x));
        }
        return b.toString();
    }

    @NonNull
    static byte[] hex(@NonNull String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static final class LowSpace extends IOException {
        LowSpace() {
            super("Not enough room for a backup");
        }
    }

    // ---- the real store -----------------------------------------------------------------------

    /** The phone's media store, through the write grant Android's own dialog gave. */
    static final class ResolverStore implements Store {
        private final Context context;
        private final ContentResolver resolver;

        ResolverStore(@NonNull Context context) {
            this.context = context;
            this.resolver = context.getContentResolver();
        }

        @Nullable
        @Override
        public String type(@NonNull Uri uri) {
            try {
                return resolver.getType(uri);
            } catch (RuntimeException e) {
                return null;
            }
        }

        @NonNull
        @Override
        public InputStream read(@NonNull Uri uri) throws IOException {
            InputStream in = resolver.openInputStream(uri);
            if (in == null) {
                throw new IOException("Cannot open for reading");
            }
            return in;
        }

        @NonNull
        @Override
        public OutputStream overwrite(@NonNull Uri uri) throws IOException {
            OutputStream out = resolver.openOutputStream(uri, "wt");
            if (out == null) {
                throw new IOException("Cannot open for writing");
            }
            return out;
        }

        @Override
        public void delete(@NonNull Uri uri) {
            OutputDestination.discard(resolver, uri);
        }

        @Override
        public void saveAsNewFile(@NonNull File backup, @NonNull Uri original, @Nullable String mime)
                throws IOException {
            String name = OutputDestination.displayName(resolver, original);
            if (name == null) {
                name = "original";
            }
            boolean video = mime != null && mime.startsWith("video/");
            Uri saved = OutputDestination.create(context, video, name,
                    mime != null ? mime : "application/octet-stream");
            try (InputStream in = new FileInputStream(backup); OutputStream out = resolver.openOutputStream(saved, "wt")) {
                if (out == null) {
                    throw new IOException("Cannot open the new file");
                }
                MediaSizeLimits.copyStream(in, out);
            } catch (IOException | RuntimeException e) {
                OutputDestination.discard(resolver, saved);
                throw e;
            }
            OutputDestination.publish(resolver, saved);
        }

        @Override
        public long dateTaken(@NonNull Uri uri) {
            try (Cursor c = resolver.query(uri, new String[] {MediaStore.MediaColumns.DATE_TAKEN}, null, null, null)) {
                return c != null && c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : 0;
            } catch (RuntimeException e) {
                return 0;
            }
        }

        @Override
        public void restoreDateTaken(@NonNull Uri uri, long dateTaken) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DATE_TAKEN, dateTaken);
                resolver.update(uri, values, null, null);
            } catch (RuntimeException e) {
                // Android keeps its own date; the photo may move to the day it was cleaned.
                SentryManager.logEvent("clean", "The gallery date of a replaced original could not be kept: "
                        + e.getClass().getSimpleName() + ".");
            }
        }
    }
}
