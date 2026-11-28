package com.doubleangels.redact.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.net.Uri;

import com.doubleangels.redact.FakeMediaStoreProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** Every frame of an animated GIF is covered, and the check catches a frame that isn't. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class AnimatedGifCensorTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Context context = RuntimeEnvironment.getApplication();

    private static final int W = 96;
    private static final int H = 64;
    private static final int FRAMES = 4;

    /** A detailed frame that changes each time, within 256 colours. */
    private static int[] frame(int f) {
        int[] argb = new int[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int v = ((x / 2 + y / 2 + f) % 2 == 0) ? 30 + (x * 3 + f * 20) % 60 : 190 + (y * 5) % 60;
                argb[y * W + x] = 0xFF000000 | v << 16 | (255 - v) << 8 | (v / 2);
            }
        }
        return argb;
    }

    private File source() throws IOException {
        File gif = folder.newFile("source.gif");
        try (OutputStream out = new FileOutputStream(gif)) {
            GifCodec.Writer writer = new GifCodec.Writer(out, W, H, 0);
            for (int f = 0; f < FRAMES; f++) {
                writer.add(frame(f), 5 + f);
            }
            writer.finish();
        }
        return gif;
    }

    private static List<GifCodec.Frame> read(File gif) throws IOException {
        try (InputStream in = new FileInputStream(gif)) {
            GifCodec.Reader reader = new GifCodec.Reader(in);
            List<GifCodec.Frame> frames = new java.util.ArrayList<>();
            GifCodec.Frame f;
            while ((f = reader.next()) != null) {
                frames.add(f);
            }
            return frames;
        }
    }

    private void coverAndCheck(List<CensorRegion> regions, CensorRegion crop, CensorEffects.Effect effect)
            throws IOException {
        File out = folder.newFile();
        int[] info = AnimatedGifCensor.write(context, Uri.fromFile(source()), regions, crop, effect, out);
        assertEquals(W, info[0]);
        assertEquals(H, info[1]);
        assertEquals(FRAMES, info[2]);
        AnimatedGifCensor.requireCovered(out, W, H, regions, crop, effect, FRAMES);
        List<GifCodec.Frame> frames = read(out);
        assertEquals(FRAMES, frames.size());
        assertEquals(5, frames.get(0).delayCs());
        assertEquals(8, frames.get(3).delayCs());
    }

    @Test
    public void pixelate_coversEveryFrame_andPassesTheCheck() throws IOException {
        coverAndCheck(List.of(CensorRegion.rect(0.2f, 0.2f, 0.7f, 0.8f)), null, CensorEffects.Effect.PIXELATE);
    }

    @Test
    public void blackAndBlur_passTheCheck_withACrop() throws IOException {
        coverAndCheck(List.of(CensorRegion.rect(0.1f, 0.1f, 0.5f, 0.6f).withEffect(CensorEffects.Effect.BLACK),
                        CensorRegion.rect(0.45f, 0.3f, 0.95f, 0.9f).withEffect(CensorEffects.Effect.BLUR)),
                CensorRegion.rect(0.05f, 0f, 1f, 1f), CensorEffects.Effect.PIXELATE);
    }

    @Test
    public void aBrushStroke_passesTheCheck() throws IOException {
        coverAndCheck(List.of(CensorRegion.stroke(new float[] {0.1f, 0.5f, 0.5f, 0.5f, 0.9f, 0.4f}, 0.2f)),
                null, CensorEffects.Effect.BLACK);
    }

    @Test
    public void aFrameLeftUncovered_failsTheCheck() throws IOException {
        List<CensorRegion> regions = List.of(CensorRegion.rect(0.2f, 0.2f, 0.7f, 0.8f));
        File covered = folder.newFile();
        AnimatedGifCensor.write(context, Uri.fromFile(source()), regions, null,
                CensorEffects.Effect.PIXELATE, covered);
        List<GifCodec.Frame> frames = read(covered);
        // A writer bug: frame 2 written as the original.
        File broken = folder.newFile();
        try (OutputStream out = new FileOutputStream(broken)) {
            GifCodec.Writer writer = new GifCodec.Writer(out, W, H, 0);
            for (int f = 0; f < FRAMES; f++) {
                writer.add(f == 2 ? frame(2) : frames.get(f).argb(), 5);
            }
            writer.finish();
        }
        try {
            AnimatedGifCensor.requireCovered(broken, W, H, regions, null, CensorEffects.Effect.PIXELATE, FRAMES);
            fail("an uncovered frame passed the check");
        } catch (IOException expected) {
            // as it should
        }
    }

    @Test
    public void aFrameMissing_failsTheCheck() throws IOException {
        List<CensorRegion> regions = List.of(CensorRegion.rect(0.2f, 0.2f, 0.7f, 0.8f));
        File out = folder.newFile();
        AnimatedGifCensor.write(context, Uri.fromFile(source()), regions, null, CensorEffects.Effect.BLACK, out);
        try {
            AnimatedGifCensor.requireCovered(out, W, H, regions, null, CensorEffects.Effect.BLACK, FRAMES + 1);
            fail("a missing frame passed the check");
        } catch (IOException expected) {
            // as it should
        }
    }

    @Test
    public void aFileThatIsNotAGif_failsTheCheck() throws IOException {
        File junk = folder.newFile();
        try (OutputStream out = new FileOutputStream(junk)) {
            out.write("not a gif at all".getBytes());
        }
        try {
            AnimatedGifCensor.requireCovered(junk, W, H, List.of(), null, CensorEffects.Effect.BLACK, 1);
            fail("junk passed the check");
        } catch (IOException expected) {
            // as it should
        }
    }

    @Test
    public void censorExporter_savesAnAnimatedGifAsAnAnimatedGif() throws IOException {
        FakeMediaStoreProvider.install(context);
        try {
            CensorExporter.Result result = CensorExporter.export(context, Uri.fromFile(source()), "moving.gif",
                    List.of(CensorRegion.rect(0.2f, 0.2f, 0.7f, 0.8f)), CensorEffects.Effect.PIXELATE);

            FakeMediaStoreProvider.Entry saved = FakeMediaStoreProvider.only();
            assertEquals("image/gif", saved.mimeType());
            assertEquals(FRAMES, read(saved.file).size());
            assertFalse(result.downscaled);
        } finally {
            FakeMediaStoreProvider.reset();
        }
    }

    @Test
    public void isAnimatedGif_onlyForGifsWithSeveralFrames() throws IOException {
        Uri gif = Uri.fromFile(source());
        assertTrue(AnimatedGifCensor.isAnimatedGif(context, gif, "image/gif"));
        assertTrue(AnimatedGifCensor.isAnimatedGif(context, gif, null));
        assertFalse(AnimatedGifCensor.isAnimatedGif(context, gif, "image/png"));
        assertFalse(GifCodec.isAnimated(new ByteArrayInputStream(new byte[0])));
    }
}
