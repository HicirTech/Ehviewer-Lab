/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

/** The small model on a real graphics chip (#208). */
@RunWith(AndroidJUnit4.class)
public class DeviceUpscalerTest {

    private final Context mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();

    private static Bitmap page(int width, int height) {
        Bitmap page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(page);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStrokeWidth(3);
        for (int y = 0; y < height; y += 37) {
            paint.setColor(Color.rgb(y % 200, y / 3 % 200, 60));
            canvas.drawLine(0, y, width, y + 90, paint);
        }
        return page;
    }

    @Test
    public void theCheckPassesOnThisDevice() {
        assertEquals(DeviceUpscaler.Status.READY, DeviceUpscaler.get(mContext).status());
    }

    /** Cut differently, the same rows must come out the same: the seams are where a wrong margin would show. */
    @Test
    public void theBandsLeaveNoSeams() throws Exception {
        DeviceUpscaler device = DeviceUpscaler.get(mContext);
        Bitmap page = page(640, 1300);
        int cut = 200;
        Bitmap lower = Bitmap.createBitmap(page, 0, cut, 640, 1300 - cut);

        Bitmap whole = device.upscale(page);
        Bitmap part = device.upscale(lower);

        int top = Band.MARGIN * 2;
        Bitmap expected = Bitmap.createBitmap(whole, 0, cut * 2 + top, 1280, part.getHeight() - top);
        Bitmap actual = Bitmap.createBitmap(part, 0, top, 1280, part.getHeight() - top);
        assertTrue(DeviceUpscaler.levelsOff(expected, actual) <= 1);
    }

    @Test
    public void aCommonPageIsQuick() throws Exception {
        DeviceUpscaler device = DeviceUpscaler.get(mContext);
        Bitmap page = page(1280, 1810);
        device.upscale(page).recycle();
        long start = SystemClock.elapsedRealtime();
        for (int i = 0; i < 10; i++) {
            device.upscale(page).recycle();
        }
        long ms = (SystemClock.elapsedRealtime() - start) / 10;
        Log.i("DeviceUpscalerTest", ms + " ms a page of 1280x1810");
        assertTrue(ms + " ms", ms < 500);
    }
}
