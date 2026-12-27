/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Pages waiting for the companion, nearest to the one being read first (#221). Not thread-safe. */
final class WaitingPages<T> {

    /** Farther back, a page is not bound to the reader's view any more. */
    private static final int BEHIND = 2;
    /** Pages upscaled before the reader gets there: reading on must not wait for the companion. */
    static final int AHEAD = 3;
    private static final int UNKNOWN = -1;

    private final TreeMap<Integer, T> mPages = new TreeMap<>();
    private int mCurrent = UNKNOWN;

    /** Until the reader has told its page, the first one asked about counts as the one being read. */
    boolean isNear(int index) {
        if (mCurrent == UNKNOWN) {
            mCurrent = index;
        }
        return index >= mCurrent - BEHIND && index <= mCurrent + AHEAD;
    }

    boolean contains(int index) {
        return mPages.containsKey(index);
    }

    void add(int index, @NonNull T page) {
        mPages.put(index, page);
    }

    @Nullable
    T remove(int index) {
        return mPages.remove(index);
    }

    /** Moves the reader to {@code index} and returns the pages it has left behind. */
    @NonNull
    List<T> moveTo(int index) {
        mCurrent = index;
        List<T> left = new ArrayList<>();
        for (Integer waiting : new ArrayList<>(mPages.keySet())) {
            if (!isNear(waiting)) {
                left.add(mPages.remove(waiting));
            }
        }
        return left;
    }

    /** The nearest page, the later one of two equally near; null when none waits. */
    @Nullable
    T takeNearest() {
        Integer before = mPages.floorKey(mCurrent);
        Integer after = mPages.ceilingKey(mCurrent);
        if (before == null && after == null) {
            return null;
        }
        boolean takeAfter = before == null || after != null && after - mCurrent <= mCurrent - before;
        return mPages.remove(takeAfter ? after : before);
    }

    @NonNull
    List<T> clear() {
        List<T> all = new ArrayList<>(mPages.values());
        mPages.clear();
        return all;
    }
}
