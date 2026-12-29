/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;

/** A strip of a page that is computed at once: whole pages would need a gigabyte of textures (#208). */
final class Band {

    /** Rows the graphics card gets at once. */
    static final int HEIGHT = 512;
    /** Rows next to a cut that come out wrong: one for each of the seven convolutions and one for the colours. */
    static final int MARGIN = 8;

    /** The first row the card gets; it always gets {@link #heightFor} rows. */
    final int top;
    /** The rows whose result counts: from here on, up to the next band. */
    final int from;
    final int to;

    private Band(int top, int from, int to) {
        this.top = top;
        this.from = from;
        this.to = to;
    }

    static int heightFor(int pageHeight) {
        return Math.min(HEIGHT, pageHeight);
    }

    @NonNull
    static List<Band> cut(int pageHeight) {
        int height = heightFor(pageHeight);
        List<Band> bands = new ArrayList<>();
        int from = 0;
        while (from < pageHeight) {
            int top = Math.max(0, Math.min(from - MARGIN, pageHeight - height));
            int end = top + height;
            int to = end == pageHeight ? end : end - MARGIN;
            bands.add(new Band(top, from, to));
            from = to;
        }
        return bands;
    }
}
