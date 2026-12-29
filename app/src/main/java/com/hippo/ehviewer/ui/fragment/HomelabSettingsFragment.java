/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.ui.fragment;

import android.content.Context;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.preference.Preference;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.homelab.HomelabSettings;
import com.hippo.ehviewer.homelab.sr.DeviceUpscaler;
import com.hippo.ehviewer.homelab.sr.ScaleTarget;
import com.hippo.ehviewer.homelab.sr.SrModel;
import com.hippo.ehviewer.homelab.sr.SrPlace;
import com.hippo.lib.yorozuya.SimpleHandler;
import com.hippo.preference.ListPreference;
import com.hippo.util.IoThreadPoolExecutor;

import java.util.Arrays;
import java.util.function.Function;

/** The homelab page (#207): one password for every homelab service, and super-resolution while reading. */
public class HomelabSettingsFragment extends BasePreferenceFragmentCompat
        implements Preference.OnPreferenceChangeListener {

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        addPreferencesFromResource(R.xml.homelab_settings);
        Preference password = findPreference(HomelabSettings.KEY_PASSWORD);
        Preference url = findPreference(HomelabSettings.KEY_SR_URL);
        ListPreference place = findPreference(HomelabSettings.KEY_SR_PLACE);
        ListPreference model = findPreference(HomelabSettings.KEY_SR_MODEL);
        ListPreference target = findPreference(HomelabSettings.KEY_SR_TARGET);
        if (password != null) {
            password.setOnPreferenceChangeListener(this);
            showPassword(password, HomelabSettings.getPassword());
        }
        if (url != null) {
            url.setOnPreferenceChangeListener(this);
            showUrl(url, Settings.getString(HomelabSettings.KEY_SR_URL, ""));
        }
        if (place != null && model != null && target != null) {
            bind(place, SrPlace.values(), choice -> choice.value, choice -> getString(choice.label),
                    HomelabSettings.getPlace());
            bind(model, SrModel.values(), choice -> choice.value, choice -> getString(choice.label),
                    HomelabSettings.getModel());
            bind(target, ScaleTarget.values(), choice -> choice.value, choice -> choice.label(requireContext()),
                    HomelabSettings.getScaleTarget());
            place.setOnPreferenceChangeListener((preference, value) -> {
                enableWhatCounts(SrPlace.fromValue((String) value), HomelabSettings.getModel(), model, target);
                return true;
            });
            model.setOnPreferenceChangeListener((preference, value) -> {
                enableWhatCounts(HomelabSettings.getPlace(), SrModel.fromValue((String) value), model, target);
                return true;
            });
            enableWhatCounts(HomelabSettings.getPlace(), HomelabSettings.getModel(), model, target);
            checkDevice(place);
        }
    }

    /** Only the homelab has a choice of models, and only its large model enlarges by more than two. */
    private static void enableWhatCounts(@NonNull SrPlace place, @NonNull SrModel chosen, @NonNull Preference model,
                                         @NonNull Preference target) {
        boolean homelab = place != SrPlace.DEVICE;
        model.setEnabled(homelab);
        target.setEnabled(homelab && chosen == SrModel.LARGE);
    }

    /** Says why this device cannot upscale, if so. The first check takes about a second. */
    private void checkDevice(@NonNull ListPreference place) {
        Context context = requireContext().getApplicationContext();
        IoThreadPoolExecutor.Companion.getInstance().execute(() -> {
            DeviceUpscaler.Status status = DeviceUpscaler.get(context).status();
            if (status != DeviceUpscaler.Status.READY) {
                SimpleHandler.getInstance().post(() ->
                        place.setSummary("%s\n" + context.getString(reasonOf(status))));
            }
        });
    }

    @StringRes
    private static int reasonOf(@NonNull DeviceUpscaler.Status status) {
        switch (status) {
            case WRONG_PICTURE:
                return R.string.settings_homelab_sr_device_wrong_picture;
            case TOO_SLOW:
                return R.string.settings_homelab_sr_device_too_slow;
            default:
                return R.string.settings_homelab_sr_device_unsupported;
        }
    }

    /** The current value is set here: this ListPreference ignores its XML default. */
    private static <T> void bind(@NonNull ListPreference preference, @NonNull T[] choices,
                                 @NonNull Function<T, String> value, @NonNull Function<T, CharSequence> label,
                                 @NonNull T current) {
        preference.setEntries(Arrays.stream(choices).map(label).toArray(CharSequence[]::new));
        preference.setEntryValues(Arrays.stream(choices).map(value).toArray(CharSequence[]::new));
        preference.setValue(value.apply(current));
    }

    @Override
    public boolean onPreferenceChange(@NonNull Preference preference, Object newValue) {
        String value = newValue == null ? "" : newValue.toString();
        if (HomelabSettings.KEY_SR_URL.equals(preference.getKey())) {
            if (!value.trim().isEmpty() && !HomelabSettings.isAllowedUrl(value)) {
                Toast.makeText(requireContext(), R.string.settings_homelab_sr_url_invalid, Toast.LENGTH_SHORT).show();
                return false;
            }
            showUrl(preference, value);
        } else {
            showPassword(preference, value);
        }
        return true;
    }

    private static void showUrl(@NonNull Preference preference, @NonNull String url) {
        String shown = url.trim();
        if (shown.isEmpty()) {
            preference.setSummary(R.string.settings_homelab_sr_url_unset);
        } else {
            preference.setSummary(shown);
        }
    }

    /** Says whether it is set, never what it is. */
    private static void showPassword(@NonNull Preference preference, @NonNull String password) {
        preference.setSummary(password.isEmpty()
                ? R.string.settings_homelab_password_unset : R.string.settings_homelab_password_set);
    }
}
