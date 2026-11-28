package com.doubleangels.redact.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.R;
import com.doubleangels.redact.metadata.HiddenPreviews;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.util.List;

/** The sheet that shows a row's hidden previews at their own size. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HiddenPreviewSheetTest {

    private final Context context =
            new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Redact);

    private static byte[] jpeg(int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.GRAY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 90, out);
        return out.toByteArray();
    }

    @Test
    public void showsEachPreviewOfTheRow_withWhatItIs_andWhetherItShowsMore() throws Exception {
        HiddenPreviews.Preview thumb = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXTRA,
                HiddenPreviews.Kind.EXTRA_PICTURE, jpeg(40, 30), false, 40, 30);
        HiddenPreviews.Preview broken = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXTRA,
                HiddenPreviews.Kind.HDR_LAYER, new byte[] {1, 2, 3}, false, 0, 0);
        HiddenPreviews.Preview elsewhere = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXIF,
                HiddenPreviews.Kind.THUMBNAIL, jpeg(8, 8), false, 8, 8);
        HiddenPreviews.Analysis analysis = new HiddenPreviews.Analysis(List.of(thumb, broken, elsewhere),
                new Bitmap[3], new boolean[] {true, false, false});

        BottomSheetDialog dialog = HiddenPreviewSheet.show(context, analysis, HiddenPreviews.SOURCE_EXTRA);
        for (int i = 0; i < 50; i++) {
            Thread.sleep(20);
            ShadowLooper.idleMainLooper();
        }

        LinearLayout list = dialog.findViewById(R.id.hiddenPreviewList);
        // Title and intro, then one item per preview under this row.
        assertEquals(4, list.getChildCount());
        View first = list.getChildAt(2);
        assertEquals("Extra picture", ((TextView) first.findViewById(R.id.hiddenPreviewKind)).getText().toString());
        assertEquals("40 × 30 pixels, Stored after the end of the photo",
                ((TextView) first.findViewById(R.id.hiddenPreviewDetails)).getText().toString());
        assertEquals(View.VISIBLE, first.findViewById(R.id.hiddenPreviewMismatch).getVisibility());
        View second = list.getChildAt(3);
        assertEquals("HDR or depth layer", ((TextView) second.findViewById(R.id.hiddenPreviewKind)).getText().toString());
        assertEquals(View.GONE, second.findViewById(R.id.hiddenPreviewMismatch).getVisibility());
        assertEquals(View.VISIBLE, second.findViewById(R.id.hiddenPreviewUnavailable).getVisibility());
        dialog.dismiss();
    }

    @Test
    public void keepsScreenshotsOut_whenTheSettingIsOn() {
        AppPreferences.setSecureWindow(context, true);
        HiddenPreviews.Analysis analysis = new HiddenPreviews.Analysis(List.of(), new Bitmap[0], new boolean[0]);
        BottomSheetDialog dialog = HiddenPreviewSheet.show(context, analysis, HiddenPreviews.SOURCE_EXIF);
        int flags = dialog.getWindow().getAttributes().flags;
        assertTrue((flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        dialog.dismiss();
    }

    @Test
    public void labels_coverEveryKindAndSource() {
        assertEquals(R.string.hidden_preview_kind_thumbnail, HiddenPreviewSheet.kindLabel(HiddenPreviews.Kind.THUMBNAIL));
        assertEquals(R.string.hidden_preview_kind_original,
                HiddenPreviewSheet.kindLabel(HiddenPreviews.Kind.ORIGINAL_BEFORE_EDIT));
        assertEquals(R.string.hidden_preview_where_jfif, HiddenPreviewSheet.whereLabel(HiddenPreviews.SOURCE_JFIF));
        assertEquals(R.string.hidden_preview_where_photoshop,
                HiddenPreviewSheet.whereLabel(HiddenPreviews.SOURCE_PHOTOSHOP));
        assertEquals(R.string.hidden_preview_where_xmp, HiddenPreviewSheet.whereLabel(HiddenPreviews.SOURCE_XMP));
        assertEquals(R.string.hidden_preview_where_exif, HiddenPreviewSheet.whereLabel(HiddenPreviews.SOURCE_EXIF));
        HiddenPreviews.Preview unsized = new HiddenPreviews.Preview(HiddenPreviews.SOURCE_EXIF,
                HiddenPreviews.Kind.THUMBNAIL, new byte[1], false, 0, 0);
        assertEquals("Size not stated", HiddenPreviewSheet.sizeText(context, unsized));
    }
}
