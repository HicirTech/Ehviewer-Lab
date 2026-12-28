/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.homelab.sr.ScaleTarget;
import com.hippo.ehviewer.homelab.sr.SrModel;
import com.hippo.ehviewer.homelab.sr.SrPlace;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** When pages go to the homelab, which URLs it may use, and what it aims for (#207). */
@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class HomelabSettingsTest {

    @Before
    public void setUp() {
        Settings.initialize(RuntimeEnvironment.getApplication());
    }

    @Test
    public void pagesAreUpscaledOnlyWhenOnAndWithSomethingToDoIt() {
        assertFalse("off by default", HomelabSettings.upscalesPages());

        Settings.putBoolean(HomelabSettings.KEY_SR_ENABLED, true);
        assertTrue("automatic has this device", HomelabSettings.upscalesPages());

        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.HOMELAB.value);
        assertFalse("no URL", HomelabSettings.upscalesPages());

        Settings.putString(HomelabSettings.KEY_SR_URL, "http://10.0.0.5:8790");
        assertTrue(HomelabSettings.upscalesPages());

        Settings.putString(HomelabSettings.KEY_SR_URL, "   ");
        assertFalse("blank URL", HomelabSettings.upscalesPages());

        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.DEVICE.value);
        assertTrue("this device needs no URL", HomelabSettings.upscalesPages());
    }

    @Test
    public void placeAndModelAreAutomaticAndSmallUntilChosen() {
        assertEquals(SrPlace.AUTO, HomelabSettings.getPlace());
        assertEquals(SrModel.SMALL, HomelabSettings.getModel());

        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.HOMELAB.value);
        Settings.putString(HomelabSettings.KEY_SR_MODEL, SrModel.LARGE.value);
        assertEquals(SrPlace.HOMELAB, HomelabSettings.getPlace());
        assertEquals(SrModel.LARGE, HomelabSettings.getModel());

        Settings.putString(HomelabSettings.KEY_SR_PLACE, "moon");
        Settings.putString(HomelabSettings.KEY_SR_MODEL, "huge");
        assertEquals(SrPlace.AUTO, HomelabSettings.getPlace());
        assertEquals(SrModel.SMALL, HomelabSettings.getModel());
    }

    @Test
    public void theUrlLosesSpacesAndTrailingSlashes() {
        Settings.putString(HomelabSettings.KEY_SR_URL, "  http://10.0.0.5:8790// ");

        assertEquals("http://10.0.0.5:8790", HomelabSettings.getSuperResolutionUrl());
    }

    @Test
    public void plainHttpIsAllowedOnlyForALanAddress() {
        String[] allowed = {
                "http://10.0.0.5:8790",
                "http://172.16.0.1",
                "http://172.31.255.254:8790",
                "http://192.168.1.10:8790/",
                "https://sr.example.com",
                "https://8.8.8.8:8790",
        };
        String[] refused = {
                "http://172.15.255.254",
                "http://172.32.0.1",
                "http://192.167.1.1",
                "http://192.169.1.1",
                "http://8.8.8.8:8790",
                "http://sr.example.com:8790",
                "http://[fd00::1]:8790",
                "ftp://192.168.1.10",
                "192.168.1.10:8790",
        };
        for (String url : allowed) {
            assertTrue(url, HomelabSettings.isAllowedUrl(url));
        }
        for (String url : refused) {
            assertFalse(url, HomelabSettings.isAllowedUrl(url));
        }
    }

    @Test
    public void aStoredUrlThatBreaksTheRuleIsNotUsed() {
        Settings.putBoolean(HomelabSettings.KEY_SR_ENABLED, true);
        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.HOMELAB.value);
        Settings.putString(HomelabSettings.KEY_SR_URL, "http://sr.example.com:8790");

        assertEquals("", HomelabSettings.getSuperResolutionUrl());
        assertFalse(HomelabSettings.upscalesPages());
    }

    @Test
    public void theTargetIsTheDeviceUntilAnotherIsChosen() {
        assertEquals(ScaleTarget.DEVICE, HomelabSettings.getScaleTarget());

        Settings.putString(HomelabSettings.KEY_SR_TARGET, ScaleTarget.X4.value);

        assertEquals(ScaleTarget.X4, HomelabSettings.getScaleTarget());
    }
}
