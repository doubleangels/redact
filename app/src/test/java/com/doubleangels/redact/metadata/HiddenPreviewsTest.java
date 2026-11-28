package com.doubleangels.redact.metadata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;

import org.robolectric.RuntimeEnvironment;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.util.Arrays;
import java.util.List;

/** Finding, decoding and comparing the previews hidden inside a photo. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HiddenPreviewsTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Context context = RuntimeEnvironment.getApplication();

    private File photo(String name, byte[] bytes) throws Exception {
        return PreviewFixtures.write(folder.getRoot(), name, bytes);
    }

    @Test
    public void exifThumbnail_isFoundWithItsSize() throws Exception {
        Bitmap main = PreviewFixtures.pattern(400, 300);
        byte[] thumb = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(main, 160, 120, true));
        File f = photo("exif.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(main),
                PreviewFixtures.exifWithThumbnail(thumb)));

        List<HiddenPreviews.Preview> found = HiddenPreviews.find(f);

        assertEquals(1, found.size());
        HiddenPreviews.Preview p = found.get(0);
        assertEquals(HiddenPreviews.SOURCE_EXIF, p.source);
        assertEquals(HiddenPreviews.Kind.THUMBNAIL, p.kind);
        assertEquals(160, p.width);
        assertEquals(120, p.height);
        Bitmap decoded = HiddenPreviews.decode(p, 1000);
        assertNotNull(decoded);
        assertEquals(160, decoded.getWidth());
    }

    @Test
    public void jfifRgbThumbnail_decodesToItsPixels() throws Exception {
        File f = photo("jfif.jpg", PreviewFixtures.withSegments(
                PreviewFixtures.jpeg(PreviewFixtures.pattern(64, 48)),
                PreviewFixtures.jfifWithThumbnail(8, 6, Color.rgb(200, 10, 30))));

        HiddenPreviews.Preview p = only(HiddenPreviews.find(f), HiddenPreviews.SOURCE_JFIF);

        assertEquals(8, p.width);
        assertEquals(6, p.height);
        Bitmap decoded = HiddenPreviews.decode(p, 100);
        assertNotNull(decoded);
        assertEquals(Color.rgb(200, 10, 30), decoded.getPixel(3, 3));
    }

    @Test
    public void photoshopThumbnail_isFound() throws Exception {
        Bitmap main = PreviewFixtures.pattern(200, 100);
        byte[] thumb = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(main, 80, 40, true));
        File f = photo("ps.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(main),
                PreviewFixtures.photoshopWithThumbnail(thumb, 80, 40)));

        HiddenPreviews.Preview p = only(HiddenPreviews.find(f), HiddenPreviews.SOURCE_PHOTOSHOP);

        assertEquals(80, p.width);
        assertNotNull(HiddenPreviews.decode(p, 100));
    }

    @Test
    public void portraitOriginal_inExtendedXmp_isMarkedAsTheOriginal() throws Exception {
        Bitmap main = PreviewFixtures.pattern(120, 90);
        byte[] original = PreviewFixtures.jpeg(PreviewFixtures.pattern(120, 90));
        File f = photo("portrait.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(main),
                PreviewFixtures.extendedXmpWithOriginal(original)));

        HiddenPreviews.Preview p = only(HiddenPreviews.find(f), HiddenPreviews.SOURCE_XMP);

        assertEquals(HiddenPreviews.Kind.ORIGINAL_BEFORE_EDIT, p.kind);
        assertTrue(Arrays.equals(original, p.data));
    }

    @Test
    public void extraPicturesAfterTheEnd_areFound_andAGainMapIsMarkedAsOne() throws Exception {
        Bitmap main = PreviewFixtures.pattern(200, 150);
        byte[] extra = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(main, 100, 75, true));
        byte[] gain = PreviewFixtures.gainMap(Bitmap.createScaledBitmap(main, 50, 38, true));
        File f = photo("mpf.jpg", PreviewFixtures.then(PreviewFixtures.jpeg(main), extra, gain));

        List<HiddenPreviews.Preview> found = HiddenPreviews.find(f);

        assertEquals(2, found.size());
        assertEquals(HiddenPreviews.Kind.EXTRA_PICTURE, found.get(0).kind);
        assertEquals(100, found.get(0).width);
        assertEquals(HiddenPreviews.Kind.HDR_LAYER, found.get(1).kind);
    }

    @Test
    public void aPhotoWithoutPreviews_hasNone() throws Exception {
        File f = photo("plain.jpg", PreviewFixtures.jpeg(PreviewFixtures.pattern(64, 64)));
        assertTrue(HiddenPreviews.find(f).isEmpty());
    }

    @Test
    public void damagedOrMissingFiles_giveNothing_neverAnException() throws Exception {
        assertTrue(HiddenPreviews.find(new File(folder.getRoot(), "missing.jpg")).isEmpty());
        assertTrue(HiddenPreviews.find(photo("junk.jpg", new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3})).isEmpty());
        // A JFIF thumbnail that claims more pixels than the segment holds.
        byte[] shortJfif = {'J', 'F', 'I', 'F', 0, 1, 2, 0, 0, 1, 0, 1, 50, 50, 1, 2, 3};
        assertNull(HiddenPreviews.jfif(shortJfif));
        assertNull(HiddenPreviews.jfxx(new byte[] {'J', 'F', 'X', 'X', 0, 0x13, 10, 10, 1}));
        assertNull(HiddenPreviews.jfxx(new byte[] {'J', 'F', 'X', 'X', 0, 0x42, 1, 1}));
        assertNull(HiddenPreviews.photoshop(new byte[40], 0, 40));
    }

    @Test
    public void aPreviewThatCantBeDecoded_givesNull() {
        HiddenPreviews.Preview garbage = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXTRA,
                HiddenPreviews.Kind.EXTRA_PICTURE, new byte[] {(byte) 0xFF, (byte) 0xD8, 9, 9, 9}, false, 0, 0);
        assertNull(HiddenPreviews.decode(garbage, 100));
        HiddenPreviews.Preview shortRgb = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_JFIF,
                HiddenPreviews.Kind.THUMBNAIL, new byte[5], true, 10, 10);
        assertNull(HiddenPreviews.decode(shortRgb, 100));
    }

    @Test
    public void jfxxPaletteAndRgbThumbnails_decode() {
        byte[] rgb = new byte[8 + 2 * 2 * 3];
        System.arraycopy(new byte[] {'J', 'F', 'X', 'X', 0, 0x13, 2, 2}, 0, rgb, 0, 8);
        Arrays.fill(rgb, 8, rgb.length, (byte) 0x7F);
        assertEquals(2, HiddenPreviews.jfxx(rgb).width);

        byte[] palette = new byte[8 + 768 + 4];
        System.arraycopy(new byte[] {'J', 'F', 'X', 'X', 0, 0x11, 2, 2}, 0, palette, 0, 8);
        palette[8 + 3] = (byte) 255;  // entry 1 is red
        Arrays.fill(palette, 8 + 768, palette.length, (byte) 1);
        Bitmap b = HiddenPreviews.decode(HiddenPreviews.jfxx(palette), 10);
        assertEquals(Color.RED, b.getPixel(1, 1));
    }

    @Test
    public void tooManyOrTooLargePreviews_areLeftOut() {
        HiddenPreviews.Collector c = new HiddenPreviews.Collector();
        for (int i = 0; i < HiddenPreviews.MAX_PREVIEWS + 3; i++) {
            c.add(new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXTRA, HiddenPreviews.Kind.EXTRA_PICTURE,
                    new byte[10], false, 10, 10));
        }
        assertEquals(HiddenPreviews.MAX_PREVIEWS, c.previews.size());
        HiddenPreviews.Collector huge = new HiddenPreviews.Collector();
        huge.add(new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXTRA, HiddenPreviews.Kind.EXTRA_PICTURE,
                new byte[10], false, HiddenPreviews.MAX_SIDE + 1, 10));
        huge.add(null);
        assertTrue(huge.previews.isEmpty());
    }

    // ---- the whole analysis -------------------------------------------------------------------

    @Test
    public void theCamerasOwnThumbnail_isNotFlagged() throws Exception {
        Bitmap main = PreviewFixtures.pattern(512, 384);
        byte[] thumb = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(main, 160, 120, true));
        File f = photo("camera.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(main),
                PreviewFixtures.exifWithThumbnail(thumb)));

        HiddenPreviews.Analysis a = HiddenPreviews.analyze(context, Uri.fromFile(f));

        assertEquals(1, a.previews.size());
        assertFalse(a.anyMismatch());
        assertNotNull(a.thumb(0));
        assertTrue(a.thumb(0).getWidth() <= HiddenPreviews.THUMB_SIDE);
        assertEquals(0, a.firstFor(HiddenPreviews.SOURCE_EXIF));
        assertEquals(-1, a.firstFor(HiddenPreviews.SOURCE_JFIF));
    }

    @Test
    public void aCropThatKeptTheOldThumbnail_isFlagged() throws Exception {
        Bitmap original = PreviewFixtures.pattern(512, 384);
        Bitmap cropped = Bitmap.createBitmap(original, 0, 0, 384, 384);
        byte[] oldThumb = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(original, 160, 120, true));
        File f = photo("cropped.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(cropped),
                PreviewFixtures.exifWithThumbnail(oldThumb)));

        HiddenPreviews.Analysis a = HiddenPreviews.analyze(context, Uri.fromFile(f));

        assertTrue(a.mismatched(0));
        assertTrue(a.mismatchedFor(HiddenPreviews.SOURCE_EXIF));
        assertEquals(1, a.mismatchCount());
    }

    @Test
    public void aBlurThatLeftTheThumbnailAlone_isFlagged() throws Exception {
        Bitmap original = PreviewFixtures.pattern(512, 384);
        Bitmap edited = PreviewFixtures.blurred(original, 160, 96, 192, 16);
        byte[] oldThumb = PreviewFixtures.jpeg(Bitmap.createScaledBitmap(original, 160, 120, true));
        File f = photo("blurred.jpg", PreviewFixtures.withSegments(PreviewFixtures.jpeg(edited),
                PreviewFixtures.exifWithThumbnail(oldThumb)));

        assertTrue(HiddenPreviews.analyze(context, Uri.fromFile(f)).anyMismatch());
    }

    @Test
    public void thePortraitOriginal_isAlwaysFlagged_andAGainMapNever() throws Exception {
        Bitmap main = PreviewFixtures.pattern(200, 150);
        byte[] gain = PreviewFixtures.gainMap(PreviewFixtures.covered(main, 0, 0, 200));
        File f = photo("portrait2.jpg", PreviewFixtures.then(PreviewFixtures.withSegments(
                PreviewFixtures.jpeg(main), PreviewFixtures.extendedXmpWithOriginal(PreviewFixtures.jpeg(main))), gain));

        HiddenPreviews.Analysis a = HiddenPreviews.analyze(context, Uri.fromFile(f));

        int original = a.firstFor(HiddenPreviews.SOURCE_XMP);
        int map = a.firstFor(HiddenPreviews.SOURCE_EXTRA);
        assertTrue(a.mismatched(original));
        assertFalse(a.mismatched(map));
    }

    @Test
    public void aFileWithNothingHidden_givesTheEmptyAnalysis() throws Exception {
        File f = photo("none.jpg", PreviewFixtures.jpeg(PreviewFixtures.pattern(32, 32)));
        HiddenPreviews.Analysis a = HiddenPreviews.analyze(context, Uri.fromFile(f));
        assertTrue(a.previews.isEmpty());
        assertFalse(a.anyMismatch());
        assertEquals(0, a.mismatchCount());
    }

    @Test
    public void sampleSize_halvesUntilItFits() {
        assertEquals(1, HiddenPreviews.sampleSize(500, 300, 512));
        assertEquals(2, HiddenPreviews.sampleSize(1100, 300, 512));
        assertEquals(8, HiddenPreviews.sampleSize(4400, 3000, 512));
    }

    private static HiddenPreviews.Preview only(List<HiddenPreviews.Preview> found, String source) {
        HiddenPreviews.Preview match = null;
        for (HiddenPreviews.Preview p : found) {
            if (p.source.equals(source)) {
                assertNull("more than one from " + source, match);
                match = p;
            }
        }
        assertNotNull("none from " + source + " in " + found, match);
        return match;
    }
}
