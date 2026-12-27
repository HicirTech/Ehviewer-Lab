/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import android.util.LruCache;

import androidx.annotation.NonNull;

/** The companion's answers of one reading session, still compressed: decoded, the reader keeps only one or two (#221). */
final class UpscaledPages extends LruCache<Integer, byte[]> {

    /** About ten pages of 3 to 8 MB. */
    static final int MAX_BYTES = 64 * 1024 * 1024;

    UpscaledPages(int maxBytes) {
        super(maxBytes);
    }

    @Override
    protected int sizeOf(@NonNull Integer index, @NonNull byte[] answer) {
        return answer.length;
    }
}
