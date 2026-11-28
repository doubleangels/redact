package com.doubleangels.redact.media;

import static com.doubleangels.redact.TestWaits.awaitMain;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.net.Uri;

import com.doubleangels.redact.FakeMediaStoreProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** The replacer over the phone's real content resolver, and its startup recovery. */
@RunWith(RobolectricTestRunner.class)
public class OriginalReplacerStoreTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        FakeMediaStoreProvider.install(context);
    }

    @After
    public void tearDown() {
        FakeMediaStoreProvider.reset();
    }

    private File file(String name, byte[] bytes) throws Exception {
        File f = new File(context.getFilesDir(), name);
        Files.write(f.toPath(), bytes);
        return f;
    }

    @Test
    public void theResolverStore_readsWritesAndSavesThroughTheContentResolver() throws Exception {
        OriginalReplacer.ResolverStore store = new OriginalReplacer.ResolverStore(context);
        File f = file("store.jpg", new byte[] {1, 2, 3, 4, 5});
        Uri uri = Uri.fromFile(f);

        try (InputStream in = store.read(uri)) {
            assertEquals(1, in.read());
        }
        try (OutputStream out = store.overwrite(uri)) {
            out.write(new byte[] {9, 9});
        }
        assertArrayEquals(new byte[] {9, 9}, Files.readAllBytes(f.toPath()));
        assertEquals(0, store.dateTaken(uri));
        store.restoreDateTaken(uri, 1234L);  // not allowed for a plain file: logged, not thrown
        store.delete(Uri.parse("content://media/external/images/media/999999"));

        store.saveAsNewFile(f, uri, "image/jpeg");
        assertArrayEquals(new byte[] {9, 9}, Files.readAllBytes(FakeMediaStoreProvider.only().file.toPath()));
    }

    @Test
    public void forApp_keepsANewCopyWhenTheFormatsCantBeMatched() throws Exception {
        Uri original = Uri.fromFile(file("a.bin", new byte[] {1}));
        Uri clean = Uri.fromFile(file("b.bin", new byte[] {2}));

        OriginalReplacer.Result result = OriginalReplacer.forApp(context).replace(original, clean);

        assertEquals(OriginalReplacer.Outcome.KEPT_NEW_COPY, result.outcome());
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(new File(context.getFilesDir(), "a.bin").toPath()));
    }

    @Test
    public void scheduleRecovery_removesALeftoverBackupAtStart() throws Exception {
        File dir = new File(context.getFilesDir(), OriginalReplacer.BACKUP_DIR);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File leftover = new File(dir, "left.bak");
        Files.write(leftover.toPath(), new byte[] {7});

        OriginalReplacer.scheduleRecovery(context);

        awaitMain(() -> !leftover.exists());
        assertFalse(leftover.exists());
        OriginalReplacer.scheduleRecovery(context);  // nothing left: returns at once
    }

    @Test
    public void theProcessor_runsEachReplaceAndReportsBack() throws Exception {
        MediaProcessor processor = new MediaProcessor(context);
        Uri original = Uri.fromFile(file("c.bin", new byte[] {1}));
        Uri clean = Uri.fromFile(file("d.bin", new byte[] {2}));
        List<OriginalReplacer.Result> got = new ArrayList<>();

        processor.replaceOriginals(List.of(original), List.of(clean), got::addAll);

        awaitMain(() -> !got.isEmpty());
        assertEquals(OriginalReplacer.Outcome.KEPT_NEW_COPY, got.get(0).outcome());
        assertTrue(processor.takeSucceededPairs().isEmpty());
        processor.shutdown();
        processor.replaceOriginals(List.of(original), List.of(clean), got::addAll);  // refused once shut down
    }
}
