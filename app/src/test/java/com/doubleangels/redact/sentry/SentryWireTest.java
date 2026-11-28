package com.doubleangels.redact.sentry;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.annotation.NonNull;

import com.doubleangels.redact.AppPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.sentry.Hint;
import io.sentry.ISerializer;
import io.sentry.Sentry;
import io.sentry.SentryEnvelope;
import io.sentry.android.core.SentryAndroid;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;

/**
 * Runs the real SDK with the app's own configuration ({@link SentryInitializer#configure}) and a
 * transport that keeps every envelope in memory, then reads what would have gone on the wire. No
 * network is opened. A Sentry upgrade that adds a field, or a scrub call that goes missing, shows
 * up here, not only in the changelog.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SentryWireTest {

    private static final String UNREACHABLE_DSN = "https://publickey@127.0.0.1:9/1";

    /** What must never reach Sentry: a file's URI and path, a place, and typed text. */
    private static final String[] PLANTED = {
            "content://media/external/images/media/42",
            "/storage/emulated/0/DCIM/IMG_2024.jpg",
            "IMG_2024",
            "40.7128",
            "-74.0060",
            "my landlord's address is"};

    /** Keys that could tie a report to one phone or person, or carry a picture of the screen. */
    private static final String[] FORBIDDEN_KEYS = {
            "\"boot_time\"", "\"timezone\"", "\"kernel_version\"", "\"ip_address\"", "\"user\"",
            "\"screenshot\"", "replay_event", "replay_recording", "\"username\"", "\"email\""};

    private Application app;
    private final List<SentryEnvelope> sent = new ArrayList<>();
    private ISerializer serializer;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        SentryInitializer.shutdown();
        SentryInitializer.testDsnOverride = UNREACHABLE_DSN;
        AppPreferences.setCrashReportingEnabled(app, true);
        SentryManager.init(app);
        SentryAndroid.init(app, options -> {
            assertTrue(SentryInitializer.configure(app, options));
            options.setTransportFactory((o, request) -> new Capturing());
            serializer = options.getSerializer();
        });
    }

    @After
    public void tearDown() {
        Sentry.close();
        SentryInitializer.shutdown();
        SentryInitializer.testDsnOverride = null;
        AppPreferences.setCrashReportingEnabled(app, false);
    }

    @Test
    public void nothingAboutAFileOrThePhone_reachesTheWire() throws Exception {
        String path = PLANTED[1];
        String uri = PLANTED[0];
        String place = PLANTED[3] + "," + PLANTED[4];
        String typed = PLANTED[5];
        SentryManager.logEvent("clean", "Working on " + path + " (" + uri + ") at " + place + ": " + typed);
        SentryManager.setCustomKey("clean.selected_count", uri);
        SentryManager.count("job.file_outcome", 1, "outcome", path);
        SentryManager.recordException(new IOException("open failed: " + path + " " + uri + " " + place + " " + typed));
        Sentry.flush(5000);

        String wire = wire();
        assertFalse("nothing was sent at all", wire.isEmpty());
        for (String planted : PLANTED) {
            assertFalse("sent " + planted + ": " + excerpt(wire, planted),
                    wire.toLowerCase(Locale.ROOT).contains(planted.toLowerCase(Locale.ROOT)));
        }
        for (String key : FORBIDDEN_KEYS) {
            assertFalse("sent " + key + ": " + excerpt(wire, key), wire.contains(key));
        }
        // What Section 6 says is sent is there, so the test can't pass by sending nothing.
        assertTrue("the exception's kind", wire.contains("IOException"));
        assertTrue("the breadcrumb's category", wire.contains("\"clean\""));
        assertTrue("the release", wire.contains("\"release\""));
    }

    private String wire() throws Exception {
        StringBuilder all = new StringBuilder();
        for (SentryEnvelope envelope : new ArrayList<>(sent)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            serializer.serialize(envelope, out);
            all.append(out.toString(StandardCharsets.UTF_8.name())).append('\n');
        }
        return all.toString();
    }

    private static String excerpt(String wire, String needle) {
        int at = wire.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT));
        return at < 0 ? "" : wire.substring(Math.max(0, at - 80), Math.min(wire.length(), at + 80));
    }

    /** Keeps each envelope; never sends anything. */
    private final class Capturing implements ITransport {
        @Override
        public void send(@NonNull SentryEnvelope envelope, @NonNull Hint hint) {
            synchronized (sent) {
                sent.add(envelope);
            }
        }

        @Override
        public void flush(long timeoutMillis) {
            // Nothing is queued.
        }

        @Override
        public RateLimiter getRateLimiter() {
            return null;
        }

        @Override
        public void close(boolean isRestarting) {
            // Nothing to close.
        }

        @Override
        public void close() {
            // Nothing to close.
        }
    }
}
