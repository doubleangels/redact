package com.doubleangels.redact.ui;

import static org.junit.Assert.assertEquals;

import android.content.res.Resources;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class ReplaceSummaryTest {

    private final Resources res = RuntimeEnvironment.getApplication().getResources();

    @Test
    public void saysWhatHappenedToEachGroup_andLeavesOutEmptyOnes() {
        assertEquals("Replaced 3 originals with their clean versions. 1 kept as a new copy.",
                ReplaceSummary.describe(res, 3, 1, 0));
        assertEquals("Replaced 1 original with its clean version. 2 couldn't be replaced and were put back as they were.",
                ReplaceSummary.describe(res, 1, 0, 2));
        assertEquals("2 kept as new copies.", ReplaceSummary.describe(res, 0, 2, 0));
        assertEquals("", ReplaceSummary.describe(res, 0, 0, 0));
    }
}
