package com.doubleangels.redact.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.Uri;
import android.os.Bundle;

import com.doubleangels.redact.media.CensorEffects;
import com.doubleangels.redact.media.CensorRegion;
import com.doubleangels.redact.media.VideoCensorRegion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
public class CensorSavedStateTest {

    private static final List<Uri> FILES = List.of(Uri.parse("content://media/1"), Uri.parse("content://media/2"));
    private static final CensorRegion BOX =
            CensorRegion.rect(0.1f, 0.2f, 0.3f, 0.4f).withEffect(CensorEffects.Effect.BLUR);

    @Test
    public void everyEdit_comesBackTheSame() {
        CensorRegion moved = CensorRegion.rect(0.5f, 0.5f, 0.7f, 0.7f).withEffect(CensorEffects.Effect.BLUR);
        CensorViewModel.Edit edit = new CensorViewModel.Edit(
                List.of(BOX, CensorRegion.stroke(new float[] {0.1f, 0.1f, 0.2f, 0.3f}, 0.05f)),
                List.of(new CensorViewModel.Span(1L, 2L), CensorViewModel.Span.WHOLE),
                List.of(List.of(new VideoCensorRegion.Keyframe(0L, BOX), new VideoCensorRegion.Keyframe(9L, moved)),
                        List.of()),
                CensorRegion.rect(0f, 0f, 0.5f, 1f));

        CensorSavedState.Restored back =
                CensorSavedState.fromBundle(CensorSavedState.toBundle(FILES, 1, edit, true));

        assertNotNull(back);
        assertEquals(FILES, back.files());
        assertEquals(1, back.index());
        assertEquals(edit, back.edit());
        assertTrue(back.saved());
    }

    /** With some areas missing, a copy could be saved with something left uncovered. */
    @Test
    public void editsTooLargeToKeep_areLeftOutWhole() {
        CensorRegion drawing = CensorRegion.stroke(new float[20_000], 0.05f);
        CensorViewModel.Edit edit = new CensorViewModel.Edit(List.of(BOX, drawing),
                List.of(CensorViewModel.Span.WHOLE, CensorViewModel.Span.WHOLE), List.of(List.of(), List.of()), null);

        CensorSavedState.Restored back =
                CensorSavedState.fromBundle(CensorSavedState.toBundle(FILES, 0, edit, false));

        assertNotNull(back);
        assertNull(back.edit());
        assertFalse(back.saved());
    }

    @Test
    public void nothingOpen_orAStateFromAnotherVersion_bringsNoEditsBack() {
        assertNull(CensorSavedState.fromBundle(null));
        assertNull(CensorSavedState.fromBundle(new Bundle()));

        CensorViewModel.Edit edit = new CensorViewModel.Edit(
                List.of(BOX), List.of(CensorViewModel.Span.WHOLE), List.of(List.of()), null);
        Bundle state = CensorSavedState.toBundle(FILES, 0, edit, false);
        state.<Bundle>getParcelableArrayList("regions").get(0).putString("effect", "SPARKLE");
        CensorSavedState.Restored back = CensorSavedState.fromBundle(state);
        assertNotNull(back);
        assertNull(back.edit());
    }
}
