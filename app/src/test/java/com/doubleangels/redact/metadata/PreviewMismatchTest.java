package com.doubleangels.redact.metadata;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Matrix;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;

/** The shape, picture and detail checks that tell a stale preview from a faithful one. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PreviewMismatchTest {

    private final Bitmap main = PreviewFixtures.pattern(512, 384);

    private static Bitmap small(Bitmap b) {
        return Bitmap.createScaledBitmap(b, 160, 120, true);
    }

    @Test
    public void aFaithfulThumbnail_passes() {
        assertFalse(PreviewMismatch.differs(main, small(main)));
    }

    @Test
    public void aThumbnailStoredUnrotated_passes() {
        Matrix m = new Matrix();
        m.postRotate(90);
        Bitmap turned = Bitmap.createBitmap(small(main), 0, 0, 160, 120, m, true);
        assertFalse(PreviewMismatch.differs(main, turned));
    }

    @Test
    public void aCrop_isCaughtByShape() {
        assertTrue(PreviewMismatch.shapeDiffers(384, 384, 160, 120));
        assertFalse(PreviewMismatch.shapeDiffers(400, 300, 160, 120));
        assertFalse(PreviewMismatch.shapeDiffers(300, 400, 160, 120));
        assertFalse(PreviewMismatch.shapeDiffers(0, 0, 160, 120));
        assertTrue(PreviewMismatch.differs(Bitmap.createBitmap(main, 0, 0, 384, 384), small(main)));
    }

    @Test
    public void aCoveredArea_isCaughtByPicture() {
        Bitmap edited = PreviewFixtures.covered(main, 192, 128, 128);
        assertTrue(PreviewMismatch.pictureDiffers(edited, small(main)));
        assertTrue(PreviewMismatch.differs(edited, small(main)));
    }

    @Test
    public void aBlurredArea_isCaughtByDetail_thoughNotByPicture() {
        Bitmap edited = PreviewFixtures.blurred(main, 160, 96, 192, 16);
        assertTrue(PreviewMismatch.detailDiffers(edited, small(main)));
        assertTrue(PreviewMismatch.differs(edited, small(main)));
    }

    @Test
    public void aPreviewWithLessDetailThanThePhoto_passes() {
        // A heavily compressed or softened thumbnail loses detail; that is not a mismatch.
        Bitmap soft = small(PreviewFixtures.blurred(main, 0, 0, 384, 6));
        assertFalse(PreviewMismatch.detailDiffers(main, soft));
    }
}
