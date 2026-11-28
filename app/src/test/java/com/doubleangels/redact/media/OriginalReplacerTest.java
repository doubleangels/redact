package com.doubleangels.redact.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Writing a clean copy over its original never ends with anything but the original or the clean
 * version, whichever step fails.
 */
@RunWith(RobolectricTestRunner.class)
public class OriginalReplacerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final Uri ORIGINAL = Uri.parse("content://media/external/images/media/7");
    private static final Uri CLEAN = Uri.parse("content://media/external/images/media/8");
    private static final byte[] ORIGINAL_BYTES = "original with GPS 51.5 N".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CLEAN_BYTES = "clean".getBytes(StandardCharsets.UTF_8);

    private FakeStore store;
    private File backups;
    private OriginalReplacer replacer;

    @Before
    public void setUp() throws IOException {
        store = new FakeStore();
        store.files.put(ORIGINAL, ORIGINAL_BYTES);
        store.files.put(CLEAN, CLEAN_BYTES);
        store.types.put(ORIGINAL, "image/jpeg");
        store.types.put(CLEAN, "image/jpeg");
        store.dates.put(ORIGINAL, 1_700_000_000_000L);
        backups = folder.newFolder("backups");
        replacer = new OriginalReplacer(store, backups);
    }

    @Test
    public void aMatchingFile_isReplaced_itsCleanCopyRemoved_andNoBackupLeft() {
        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.REPLACED, result.outcome());
        assertNull(result.reason());
        assertArrayEquals(CLEAN_BYTES, store.files.get(ORIGINAL));
        assertTrue(store.deleted.contains(CLEAN));
        assertEquals(0, backups.list().length);
        assertEquals(Long.valueOf(1_700_000_000_000L), store.restoredDates.get(ORIGINAL));
    }

    @Test
    public void anotherFormat_isNotTouched() {
        store.types.put(CLEAN, "image/png");

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.KEPT_NEW_COPY, result.outcome());
        assertEquals(OriginalReplacer.REASON_FORMAT_CHANGED, result.reason());
        assertArrayEquals(ORIGINAL_BYTES, store.files.get(ORIGINAL));
        assertFalse(store.deleted.contains(CLEAN));
    }

    @Test
    public void sameFormat_treatsAliasesAsOne() {
        assertTrue(OriginalReplacer.sameFormat("image/jpg", "image/jpeg"));
        assertTrue(OriginalReplacer.sameFormat("IMAGE/PNG", "image/x-png"));
        assertFalse(OriginalReplacer.sameFormat("video/quicktime", "video/mp4"));
        assertFalse(OriginalReplacer.sameFormat(null, null));
    }

    @Test
    public void anOriginalThatCantBeRead_isLeftAlone() {
        store.failRead.add(ORIGINAL);

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.KEPT_NEW_COPY, result.outcome());
        assertEquals(OriginalReplacer.REASON_WRITE_FAILED, result.reason());
        assertArrayEquals(ORIGINAL_BYTES, store.files.get(ORIGINAL));
        assertEquals(0, backups.list().length);
    }

    @Test
    public void aWriteThatFailsHalfway_putsTheOriginalBack() {
        store.failWritesAfter = 2;  // cut off two bytes into the first write

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.RESTORED, result.outcome());
        assertArrayEquals(ORIGINAL_BYTES, store.files.get(ORIGINAL));
        assertFalse("the clean copy stays as a new file", store.deleted.contains(CLEAN));
        assertEquals(0, backups.list().length);
    }

    @Test
    public void aWriteThatSilentlyLosesBytes_isCaughtByTheReadBack_andPutBack() {
        store.truncateWrites = true;

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.BACKUP_SAVED, result.outcome());
        // Writing back was cut short too, so the original's bytes went to a new file.
        assertArrayEquals(ORIGINAL_BYTES, store.savedAsNew);
        assertEquals(0, backups.list().length);
    }

    @Test
    public void whenPuttingBackFailsToo_theOriginalIsSavedAsANewFile() {
        store.failAllWrites = true;

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.BACKUP_SAVED, result.outcome());
        assertArrayEquals(ORIGINAL_BYTES, store.savedAsNew);
        assertEquals(0, backups.list().length);
    }

    @Test
    public void whenEvenSavingFails_theBackupIsKept_forTheNextStart() {
        store.failAllWrites = true;
        store.failSave = true;

        OriginalReplacer.Result result = replacer.replace(ORIGINAL, CLEAN);

        assertEquals(OriginalReplacer.Outcome.BACKUP_SAVED, result.outcome());
        assertEquals(2, backups.list().length);  // the backup and its note

        // Next start, with writing working again: the original is put back.
        store.failAllWrites = false;
        store.failSave = false;
        store.files.put(ORIGINAL, "half".getBytes(StandardCharsets.UTF_8));
        replacer.recover();
        assertArrayEquals(ORIGINAL_BYTES, store.files.get(ORIGINAL));
        assertEquals(0, backups.list().length);
    }

    @Test
    public void recover_dropsABackupWhoseOriginalAlreadyHoldsTheCleanVersion() throws IOException {
        store.failSave = true;
        store.failAllWrites = true;
        replacer.replace(ORIGINAL, CLEAN);
        store.failAllWrites = false;
        store.files.put(ORIGINAL, CLEAN_BYTES);  // the write did finish before the process died

        replacer.recover();

        assertArrayEquals(CLEAN_BYTES, store.files.get(ORIGINAL));
        assertEquals(0, backups.list().length);
    }

    @Test
    public void recover_dropsABackupWithoutANote_sinceTheOriginalWasNeverTouched() throws IOException {
        Files.write(new File(backups, "x.bak").toPath(), ORIGINAL_BYTES);
        replacer.recover();
        assertEquals(0, backups.list().length);
    }

    @Test
    public void recover_withNoBackups_doesNothing() {
        new OriginalReplacer(store, new File(folder.getRoot(), "none")).recover();
        assertArrayEquals(ORIGINAL_BYTES, store.files.get(ORIGINAL));
    }

    @Test
    public void hex_roundTrips() {
        byte[] bytes = {0, 1, (byte) 0xAB, (byte) 0xFF};
        assertEquals("0001abff", OriginalReplacer.hex(bytes));
        assertArrayEquals(bytes, OriginalReplacer.hex("0001abff"));
    }

    /** Files in memory, with failures switched on per test. */
    private static final class FakeStore implements OriginalReplacer.Store {
        final Map<Uri, byte[]> files = new HashMap<>();
        final Map<Uri, String> types = new HashMap<>();
        final Map<Uri, Long> dates = new HashMap<>();
        final Map<Uri, Long> restoredDates = new HashMap<>();
        final Set<Uri> failRead = new HashSet<>();
        final Set<Uri> deleted = new HashSet<>();
        int failWritesAfter = -1;
        boolean failAllWrites;
        boolean truncateWrites;
        boolean failSave;
        byte[] savedAsNew;

        @Nullable
        @Override
        public String type(@NonNull Uri uri) {
            return types.get(uri);
        }

        @NonNull
        @Override
        public InputStream read(@NonNull Uri uri) throws IOException {
            if (failRead.contains(uri) || !files.containsKey(uri)) {
                throw new IOException("unreadable");
            }
            return new ByteArrayInputStream(files.get(uri));
        }

        @NonNull
        @Override
        public OutputStream overwrite(@NonNull Uri uri) throws IOException {
            if (failAllWrites) {
                files.put(uri, new byte[] {1});  // cut off at the first byte
                throw new IOException("no write");
            }
            int limit = failWritesAfter;
            failWritesAfter = -1;
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            return new FilterOutputStream(sink) {
                int written;

                @Override
                public void write(int b) throws IOException {
                    if (limit >= 0 && written >= limit) {
                        files.put(uri, sink.toByteArray());
                        throw new IOException("disk went away");
                    }
                    written++;
                    super.write(b);
                }

                @Override
                public void write(@NonNull byte[] b, int off, int len) throws IOException {
                    for (int i = 0; i < len; i++) {
                        write(b[off + i]);
                    }
                }

                @Override
                public void close() throws IOException {
                    super.close();
                    byte[] all = sink.toByteArray();
                    files.put(uri, truncateWrites && all.length > 1 ? java.util.Arrays.copyOf(all, all.length - 1) : all);
                }
            };
        }

        @Override
        public void delete(@NonNull Uri uri) {
            deleted.add(uri);
        }

        @Override
        public void saveAsNewFile(@NonNull File backup, @NonNull Uri original, @Nullable String mime) throws IOException {
            if (failSave) {
                throw new IOException("no room");
            }
            savedAsNew = Files.readAllBytes(backup.toPath());
        }

        @Override
        public long dateTaken(@NonNull Uri uri) {
            Long d = dates.get(uri);
            return d == null ? 0 : d;
        }

        @Override
        public void restoreDateTaken(@NonNull Uri uri, long dateTaken) {
            restoredDates.put(uri, dateTaken);
        }
    }
}
