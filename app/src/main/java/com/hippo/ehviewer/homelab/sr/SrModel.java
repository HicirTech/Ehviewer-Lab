/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import com.hippo.ehviewer.R;

/** The companion's models (#223); this device always runs the small one. */
public enum SrModel {
    SMALL("small", R.string.settings_homelab_sr_model_small),
    LARGE("large", R.string.settings_homelab_sr_model_large);

    /** Also what the companion calls it. */
    @NonNull
    public final String value;
    @StringRes
    public final int label;

    SrModel(@NonNull String value, @StringRes int label) {
        this.value = value;
        this.label = label;
    }

    /** {@link #SMALL} for a value it does not know. */
    @NonNull
    public static SrModel fromValue(@Nullable String value) {
        return LARGE.value.equals(value) ? LARGE : SMALL;
    }
}
