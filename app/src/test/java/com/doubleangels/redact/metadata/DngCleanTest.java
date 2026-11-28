package com.doubleangels.redact.metadata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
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
import java.io.FileInputStream;
import java.nio.ByteOrder;
import java.nio.file.Files;

/** A DNG cleaned through the whole Clean path comes out a DNG, rebuilt and checked. */
@RunWith(RobolectricTestRunner.class)
public class DngCleanTest {

    private Context app;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        FakeMediaStoreProvider.install(app);
    }

    @After
    public void tearDown() {
        FakeMediaStoreProvider.reset();
    }

    @Test
    public void aDng_isCleanedIntoADng_withNothingIdentifyingLeft() throws Exception {
        File source = new File(app.getFilesDir(), "PXL_raw.dng");
        Files.write(source.toPath(), TiffContainerMetadataTest.dng(ByteOrder.LITTLE_ENDIAN).build());

        CleanResult result = new MetadataStripper(app).cleanImage(Uri.fromFile(source), "PXL_raw.dng");

        assertNotNull("the clean was refused", result.uri());
        FakeMediaStoreProvider.Entry saved = FakeMediaStoreProvider.only();
        assertEquals("image/x-adobe-dng", saved.mimeType());
        assertTrue(TiffContainerMetadata.isDng(saved.file));
        try (FileInputStream in = new FileInputStream(saved.file)) {
            assertTrue(TiffContainerMetadata.scan(in.getChannel()).isClean());
        }
        String text = new String(Files.readAllBytes(saved.file.toPath()), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(!text.contains("Pixel") && !text.contains("SERIAL") && !text.contains("Jordan"));
    }

    @Test
    public void formatSpecs_keepDngAndTiff() throws Exception {
        assertEquals(".dng", com.doubleangels.redact.media.FormatConverter.resolveCleanFormat(".dng", null).extension);
        assertEquals(".tif", com.doubleangels.redact.media.FormatConverter.resolveCleanFormat(null, "image/tiff").extension);
    }
}
