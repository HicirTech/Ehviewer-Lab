/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/** The bands of a page cover every row once, and no row counts that lies too close to a cut (#208). */
public class BandTest {

    @Test
    public void everyRowCountsOnceAndFarEnoughFromACut() {
        for (int height : new int[]{1, 96, Band.HEIGHT - 1, Band.HEIGHT, Band.HEIGHT + 1, 1810, 12000}) {
            int covered = 0;
            for (Band band : Band.cut(height)) {
                int bottom = band.top + Band.heightFor(height);

                assertEquals("height " + height, covered, band.from);
                assertTrue(band.to > band.from);
                assertTrue(band.top >= 0 && bottom <= height);
                assertTrue(band.top == 0 || band.from - band.top >= Band.MARGIN);
                assertTrue(bottom == height || bottom - band.to >= Band.MARGIN);
                covered = band.to;
            }
            assertEquals(height, covered);
        }
    }

    @Test
    public void aShortPageIsOneBand() {
        List<Band> bands = Band.cut(300);

        assertEquals(1, bands.size());
        assertEquals(300, Band.heightFor(300));
    }
}
