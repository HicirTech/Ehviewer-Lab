/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.ui.fragment;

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
import com.hippo.lib.yorozuya.SimpleHandler;
import com.hippo.preference.ListPreference;
import com.hippo.preference.SwitchPreference;
import com.hippo.util.IoThreadPoolExecutor;

/** The homelab page (#207): one password for every homelab service, and super-resolution while reading. */
public class HomelabSettingsFragment extends BasePreferenceFragmentCompat
        implements Preference.OnPreferenceChangeListener {

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        addPreferencesFromResource(R.xml.homelab_settings);
        Preference password = findPreference(HomelabSettings.KEY_PASSWORD);
        Preference url = findPreference(HomelabSettings.KEY_SR_URL);
        ListPreference target = findPreference(HomelabSettings.KEY_SR_TARGET);
        if (password != null) {
            password.setOnPreferenceChangeListener(this);
            showPassword(password, HomelabSettings.getPassword());
        }
        if (url != null) {
            url.setOnPreferenceChangeListener(this);
            showUrl(url, Settings.getString(HomelabSettings.KEY_SR_URL, ""));
        }
        if (target != null) {
            bindTargets(target);
        }
        SwitchPreference local = findPreference(HomelabSettings.KEY_SR_LOCAL);
        if (local != null) {
            checkDevice(local);
        }
    }

    /** The first check takes about a second; a switch that is on can still be turned off. */
    private void checkDevice(@NonNull SwitchPreference local) {
        DeviceUpscaler device = DeviceUpscaler.get(requireContext());
        IoThreadPoolExecutor.Companion.getInstance().execute(() -> {
            DeviceUpscaler.Status status = device.status();
            SimpleHandler.getInstance().post(() -> {
                if (status != DeviceUpscaler.Status.READY) {
                    local.setSummary(reasonOf(status));
                    local.setEnabled(local.isChecked());
                }
            });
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
    private void bindTargets(@NonNull ListPreference preference) {
        ScaleTarget[] targets = ScaleTarget.values();
        CharSequence[] entries = new CharSequence[targets.length];
        CharSequence[] values = new CharSequence[targets.length];
        for (int i = 0; i < targets.length; i++) {
            entries[i] = targets[i].label(requireContext());
            values[i] = targets[i].value;
        }
        preference.setEntries(entries);
        preference.setEntryValues(values);
        preference.setValue(HomelabSettings.getScaleTarget().value);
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
