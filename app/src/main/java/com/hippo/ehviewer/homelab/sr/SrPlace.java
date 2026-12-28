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

/** Where pages are upscaled (#224). */
public enum SrPlace {
    /** The homelab while it answers, else this device. */
    AUTO("auto", R.string.settings_homelab_sr_place_auto),
    DEVICE("device", R.string.settings_homelab_sr_place_device),
    HOMELAB("homelab", R.string.settings_homelab_sr_place_homelab);

    @NonNull
    public final String value;
    @StringRes
    public final int label;

    SrPlace(@NonNull String value, @StringRes int label) {
        this.value = value;
        this.label = label;
    }

    /** {@link #AUTO} for a value it does not know. */
    @NonNull
    public static SrPlace fromValue(@Nullable String value) {
        for (SrPlace place : values()) {
            if (place.value.equals(value)) {
                return place;
            }
        }
        return AUTO;
    }
}
