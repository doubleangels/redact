package com.doubleangels.redact.metadata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.doubleangels.redact.AppPreferences;
import com.doubleangels.redact.metadata.KeptFields.Kept;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
public class KeptFieldsTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        AppPreferences.setStrictClean(context, false);
    }

    private static Map<String, String> photo() {
        Map<String, String> rows = new HashMap<>();
        rows.put("MIME_TYPE", "image/jpeg");
        rows.put("MAKE", "Acme");
        rows.put("F_NUMBER", "1.8");
        rows.put("ARTIST", "Somebody");
        rows.put("BODY_SERIAL_NUMBER", "SN1");
        rows.put("ORIENTATION", "1");
        rows.put("DATE_TIME_ORIGINAL", "2024:01:02 03:04:05");
        rows.put("DATE_TIME", "2024:01:02 03:04:05");
        rows.put("GPS_LATITUDE", "40.512345");
        rows.put("GPS_LONGITUDE", "-73.987654");
        rows.put("GPS_ALTITUDE", "12/1");
        return rows;
    }

    private Map<String, Kept> photo(Map<String, String> rows) {
        return KeptFields.of(context, false, rows);
    }

    @Test
    public void strictClean_keepsOnlyHowThePictureIsShown() {
        AppPreferences.setPreserveLocation(context, true);
        AppPreferences.setPreserveDateTaken(context, true);
        AppPreferences.setPreserveCameraSettings(context, true);
        AppPreferences.setStrictClean(context, true);
        assertEquals(Set.of("ORIENTATION"), photo(photo()).keySet());
        assertTrue(KeptFields.of(context, true, Map.of("DATE", "20240102T030405.000Z",
                "GPS_LATITUDE", "40.5", "GPS_LONGITUDE", "-73.9")).isEmpty());
    }

    @Test
    public void eachKeepSetting_marksItsRows_andNothingThatSaysWho() {
        AppPreferences.setPreserveCameraSettings(context, true);
        assertEquals(Set.of("ORIENTATION", "MAKE", "F_NUMBER"), photo(photo()).keySet());

        AppPreferences.setPreserveCameraSettings(context, false);
        AppPreferences.setPreserveLocation(context, true);
        AppPreferences.setApproximateLocation(context, false);
        Map<String, Kept> kept = photo(photo());
        assertEquals(Set.of("ORIENTATION", "GPS_LATITUDE", "GPS_LONGITUDE", "GPS_ALTITUDE"), kept.keySet());
        assertEquals(Kept.WHOLE, kept.get("GPS_LATITUDE"));
    }

    @Test
    public void whatIsRounded_isOnlyPartlyKept() {
        AppPreferences.setPreserveLocation(context, true);
        AppPreferences.setApproximateLocation(context, true);
        AppPreferences.setPreserveDateTaken(context, true);
        AppPreferences.setDateOnly(context, true);
        Map<String, Kept> kept = photo(photo());
        assertEquals(Kept.PARTLY, kept.get("GPS_LATITUDE"));
        assertEquals(Kept.PARTLY, kept.get("DATE_TIME_ORIGINAL"));
        assertNull("the height goes with an approximate location", kept.get("GPS_ALTITUDE"));

        // Already as rough as the settings: nothing more goes.
        Map<String, String> rough = photo();
        rough.put("GPS_LATITUDE", "40.5");
        rough.put("GPS_LONGITUDE", "-73.9");
        rough.put("DATE_TIME_ORIGINAL", "2024:01:02 00:00:00");
        kept = photo(rough);
        assertEquals(Kept.WHOLE, kept.get("GPS_LATITUDE"));
        assertEquals(Kept.WHOLE, kept.get("DATE_TIME_ORIGINAL"));
        assertFalse("another date than the one taken is replaced by it", kept.containsKey("DATE_TIME"));
    }

    @Test
    public void whatIsNotCertain_isNotMarked() {
        AppPreferences.setPreserveLocation(context, true);
        AppPreferences.setPreserveDateTaken(context, true);
        AppPreferences.setDateOnly(context, true);
        Map<String, String> odd = photo();
        odd.put("GPS_LATITUDE", "40/0,x");
        odd.put("DATE_TIME_ORIGINAL", "last summer");
        odd.put("INTEROPERABILITY_INDEX", "R03");
        Map<String, Kept> kept = photo(odd);
        assertFalse(kept.containsKey("GPS_LATITUDE"));
        assertFalse(kept.containsKey("GPS_LONGITUDE"));
        assertFalse(kept.containsKey("DATE_TIME_ORIGINAL"));
        assertFalse("kept only beside a colour space", kept.containsKey("INTEROPERABILITY_INDEX"));

        Map<String, String> gif = photo();
        gif.put("MIME_TYPE", "image/gif");
        assertTrue("a GIF has nowhere to keep it", photo(gif).isEmpty());
        Map<String, String> heic = photo();
        heic.put("MIME_TYPE", "image/heic");
        assertFalse(photo(heic).containsKey("ORIENTATION"));
    }

    @Test
    public void aVideo_keepsItsPlaceAndDate() {
        Map<String, String> rows = new HashMap<>(Map.of("DATE", "20240102T030405.000Z", "MAKE", "Acme",
                "GPS_LATITUDE", "40.512345", "GPS_LONGITUDE", "-73.9"));
        assertTrue(KeptFields.of(context, true, rows).isEmpty());
        AppPreferences.setPreserveLocation(context, true);
        AppPreferences.setPreserveDateTaken(context, true);
        assertEquals(Map.of("DATE", Kept.WHOLE, "GPS_LATITUDE", Kept.PARTLY, "GPS_LONGITUDE", Kept.PARTLY),
                KeptFields.of(context, true, rows));
        AppPreferences.setDateOnly(context, true);
        assertEquals(Kept.PARTLY, KeptFields.of(context, true, rows).get("DATE"));
        rows.put("DATE", "19040101T000000.000Z");
        assertFalse("no recording time", KeptFields.of(context, true, rows).containsKey("DATE"));
    }
}
