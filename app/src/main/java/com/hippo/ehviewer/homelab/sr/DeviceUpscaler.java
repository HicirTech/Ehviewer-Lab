/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;
import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import com.hippo.lib.yorozuya.IOUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Super-resolution on this device with the small model (#208). One for the whole app, on a thread of its own. The
 * first use checks that the graphics chip computes the right picture, and fast enough.
 */
public final class DeviceUpscaler implements PageUpscaler.Device {

    private static final String TAG = "DeviceUpscaler";
    private static final String FILES = "artcnn/";
    /** The shaders compute in half precision: a correct chip stays within a few levels of the stored answer. */
    @VisibleForTesting
    static final int MAX_LEVELS_OFF = 8;
    /** Slower than this for a common page, and flipping on would wait longer than for the plain page. */
    private static final long MAX_PAGE_MS = 500;
    private static final int COMMON_WIDTH = 1280;
    private static final int COMMON_HEIGHT = 1810;
    /** The companion's limit too: a doubled page of this size takes 160 MB. */
    private static final int MAX_OUTPUT_PIXELS = 40_000_000;

    /** What the check found; it stays the same until the app restarts. */
    public enum Status { READY, UNSUPPORTED, WRONG_PICTURE, TOO_SLOW }

    private static DeviceUpscaler sInstance;

    private final Context mContext;
    private final ExecutorService mThread =
            Executors.newSingleThreadExecutor(task -> new Thread(task, "device-upscaler"));
    /** Only on {@link #mThread}, as is {@link #mStatus}. */
    private SmallModel mModel;
    private Status mStatus;

    private DeviceUpscaler(@NonNull Context context) {
        mContext = context;
    }

    @NonNull
    public static synchronized DeviceUpscaler get(@NonNull Context context) {
        if (sInstance == null) {
            sInstance = new DeviceUpscaler(context.getApplicationContext());
        }
        return sInstance;
    }

    /** Runs the check on the first call. Worker thread. */
    @NonNull
    public Status status() {
        try {
            return onThread(this::check);
        } catch (IOException e) {
            return Status.UNSUPPORTED;
        }
    }

    @NonNull
    @Override
    public Bitmap upscale(@NonNull Bitmap page) throws IOException {
        if ((long) page.getWidth() * page.getHeight() * SmallModel.SCALE * SmallModel.SCALE > MAX_OUTPUT_PIXELS) {
            throw new IOException("a page of " + page.getWidth() + "x" + page.getHeight() + " is too large");
        }
        return onThread(() -> {
            Status status = check();
            if (status != Status.READY) {
                throw new IOException("this device cannot upscale: " + status);
            }
            return mModel.run(page);
        });
    }

    @Override
    public void trim() {
        mThread.execute(() -> {
            if (mModel != null) {
                mModel.trim();
            }
        });
    }

    @NonNull
    private Status check() {
        if (mStatus == null) {
            mStatus = open();
        }
        return mStatus;
    }

    @NonNull
    private Status open() {
        try {
            mModel = new SmallModel(this::read);
            int off = levelsOff(mModel.run(decode("check-page.png")), decode("check-result.png"));
            long pageMs = off > MAX_LEVELS_OFF ? 0 : timePage();
            Log.i(TAG, mModel.renderer() + ": " + off + " levels off, " + pageMs + " ms a page");
            mModel.trim();
            return off > MAX_LEVELS_OFF ? Status.WRONG_PICTURE : pageMs > MAX_PAGE_MS ? Status.TOO_SLOW : Status.READY;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "The small model does not run here: " + e.getMessage());
            return Status.UNSUPPORTED;
        }
    }

    /** From one band, the second time: the first one also pays for the textures. */
    private long timePage() throws IOException {
        Bitmap band = Bitmap.createBitmap(COMMON_WIDTH, Band.HEIGHT, Bitmap.Config.ARGB_8888);
        mModel.run(band).recycle();
        long start = SystemClock.elapsedRealtime();
        mModel.run(band).recycle();
        long bandMs = SystemClock.elapsedRealtime() - start;
        band.recycle();
        return bandMs * COMMON_HEIGHT / Band.HEIGHT;
    }

    /** The largest difference in any colour of any pixel. */
    @VisibleForTesting
    static int levelsOff(@NonNull Bitmap one, @NonNull Bitmap other) {
        int[] a = pixels(one);
        int[] b = pixels(other);
        if (a.length != b.length) {
            return 255;
        }
        int most = 0;
        for (int i = 0; i < a.length; i++) {
            for (int shift = 0; shift <= 24; shift += 8) {
                most = Math.max(most, Math.abs((a[i] >> shift & 0xff) - (b[i] >> shift & 0xff)));
            }
        }
        return most;
    }

    @NonNull
    private static int[] pixels(@NonNull Bitmap bitmap) {
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        return pixels;
    }

    @NonNull
    private String read(@NonNull String name) throws IOException {
        try (InputStream in = mContext.getAssets().open(FILES + name, AssetManager.ACCESS_BUFFER)) {
            return IOUtils.readString(in, StandardCharsets.UTF_8.name());
        }
    }

    @NonNull
    private Bitmap decode(@NonNull String name) throws IOException {
        try (InputStream in = mContext.getAssets().open(FILES + name)) {
            Bitmap bitmap = BitmapFactory.decodeStream(in);
            if (bitmap == null) {
                throw new IOException("cannot read " + name);
            }
            return bitmap;
        }
    }

    private <T> T onThread(@NonNull Callable<T> work) throws IOException {
        try {
            return mThread.submit(work).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("the small model failed", cause);
        }
    }
}
