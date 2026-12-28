/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.homelab.HomelabSettings;
import com.hippo.lib.glview.image.ImageWrapper;
import com.hippo.lib.image.Image;
import com.hippo.lib.yorozuya.SimpleHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Super-resolution while reading (#207): a decoded page goes to the homelab at the scale its {@link ScaleTarget}
 * asks for, or through the small model on this device (#208), as {@link SrPlace} says, and the sharper copy comes back to
 * the {@link Reader}. The page being read goes first, then the next
 * ones, and what has been upscaled stays in memory for as long as the reader is open (#221). Nothing is written to
 * disk.
 */
public final class PageUpscaler {

    private static final String TAG = "PageUpscaler";
    private static final int WORKERS = 2;
    /** Pages flipped past must not keep the companion busy, so nothing is sent while the reader keeps turning. */
    private static final long SETTLE_MS = 400;
    /** The share of the heap the kept answers may take on a device with little memory. */
    private static final int HEAP_FRACTION = 8;

    /** The reader the pages come from and go back to. */
    public interface Reader {
        void show(int index, @NonNull Image image);

        /** Decodes a page that is stored already; null when it is not, or out of range. Worker thread. */
        @Nullable
        Image decodeStored(int index);
    }

    /** Upscales on this device: fast enough to do a page again rather than keep it, or to work ahead. */
    interface Device {
        /** The page at twice its size; throws when this device cannot do it. Worker thread. */
        @NonNull
        Bitmap upscale(@NonNull Bitmap page) throws IOException;

        /** The reader has closed: frees the memory that only its pages needed. */
        void trim();
    }

    private final Reader mReader;
    private final WaitingPages<Job> mWaiting = new WaitingPages<>();
    /** Pages on their way to the companion or being decoded. */
    private final Map<Integer, Job> mRunning = new HashMap<>();
    private final Map<Integer, WeakReference<Image>> mOriginals = new HashMap<>();
    /** Pages looked at ahead of the reader that stay as they are: large enough, or animated. */
    private final Set<Integer> mUnchanged = new HashSet<>();
    private final UpscaledPages mAnswers;
    private Resources mResources;
    private CompanionClient mClient;
    private Device mDevice;
    private HomelabPresence mPresence;
    private ScheduledExecutorService mWorkers;
    /** Apart from the workers: a kept answer must not wait for the companion. */
    private ExecutorService mDecoder;
    private int mLongSide;
    private final long mSettleMs;
    private long mSettledAt;
    private boolean mStopped;

    public PageUpscaler(@NonNull Reader reader) {
        this(reader, SETTLE_MS);
    }

    private PageUpscaler(@NonNull Reader reader, long settleMs) {
        mReader = reader;
        mSettleMs = settleMs;
        mAnswers = new UpscaledPages(
                (int) Math.min(UpscaledPages.MAX_BYTES, Runtime.getRuntime().maxMemory() / HEAP_FRACTION));
    }

    PageUpscaler(@NonNull Reader reader, @NonNull Resources resources, @NonNull CompanionClient client,
                 @NonNull Device device, @NonNull HomelabPresence presence,
                 @NonNull ScheduledExecutorService workers, @NonNull ExecutorService decoder, int longSide,
                 long settleMs) {
        this(reader, settleMs);
        mResources = resources;
        mClient = client;
        mDevice = device;
        mPresence = presence;
        mWorkers = workers;
        mDecoder = decoder;
        mLongSide = longSide;
    }

    /** Called with every page the reader decodes, before {@link #onPageShown}. */
    public synchronized void onPageDecoded(int index, @NonNull Image image) {
        mOriginals.put(index, new WeakReference<>(image));
    }

    /** Called with every page handed to the reader, also with one from its cache and one of ours. */
    public synchronized void onPageShown(int index, @NonNull ImageWrapper shown) {
        if (mStopped || !HomelabSettings.upscalesPages() || shown.getAnimated()) {
            return;
        }
        Image original = originalOf(index, shown);
        Job running = mRunning.get(index);
        if (original == null || !mWaiting.isNear(index) || running != null && !running.mLookingUp) {
            return;
        }
        startIfNeeded();
        byte[] answer = mAnswers.get(index);
        if (answer != null) {
            Job job = new Job(index, null);
            job.mLookingUp = false;
            mRunning.put(index, job);
            mDecoder.execute(() -> job.show(answer));
            return;
        }
        Bitmap page = scaleOf(original) == ScaleRule.NONE ? null : copyOf(original);
        if (page == null) {
            return;
        }
        if (running != null) {
            running.drop();
            running.mPage = page;
        } else {
            enqueue(new Job(index, page));
        }
    }

    /** The reader turned to this page: pages it has left behind are not sent any more. */
    public synchronized void onCurrentPage(int index) {
        mSettledAt = SystemClock.elapsedRealtime() + mSettleMs;
        for (Job left : mWaiting.moveTo(index)) {
            left.drop();
        }
        lookAhead(index);
    }

    private void lookAhead(int current) {
        if (mStopped || !HomelabSettings.upscalesPages()) {
            return;
        }
        startIfNeeded();
        if (!expectsHomelab()) {
            return;
        }
        for (int index = current; index <= current + WaitingPages.AHEAD; index++) {
            if (mAnswers.get(index) == null && !mUnchanged.contains(index) && !mWaiting.contains(index)
                    && !mRunning.containsKey(index)) {
                enqueue(new Job(index, null));
            }
        }
    }

    /** Takes the place of a job already waiting for the same page. */
    private void enqueue(@NonNull Job job) {
        Job waiting = mWaiting.remove(job.mIndex);
        if (waiting != null) {
            waiting.drop();
        }
        mWaiting.add(job.mIndex, job);
        sendOnceSettled();
    }

    private int scaleOf(@NonNull Image page) {
        return HomelabSettings.getScaleTarget().scaleFor(mLongSide, page.getWidth(), page.getHeight());
    }

    /** The user refreshes the page: what is known of the old one no longer counts. */
    public synchronized void forget(int index) {
        mAnswers.remove(index);
        mOriginals.remove(index);
        mUnchanged.remove(index);
        mRunning.remove(index);
        Job waiting = mWaiting.remove(index);
        if (waiting != null) {
            waiting.drop();
        }
    }

    /** The reader is closing: cancel the calls in flight and drop what waits. */
    public synchronized void stop() {
        mStopped = true;
        for (Job waiting : mWaiting.clear()) {
            waiting.drop();
        }
        mAnswers.evictAll();
        if (mWorkers != null) {
            // Not shutdownNow: an interrupt inside a request to the share drops the app's connection (#216).
            mWorkers.shutdown();
            mDecoder.shutdown();
            mClient.cancelAll();
            mDevice.trim();
        }
    }

    private void startIfNeeded() {
        if (mWorkers != null) {
            return;
        }
        Context app = EhApplication.getInstance();
        mResources = app.getResources();
        mLongSide = DeviceScreen.longSide(app);
        mClient = new CompanionClient();
        mDevice = DeviceUpscaler.get(app);
        ConnectivityManager networks = app.getSystemService(ConnectivityManager.class);
        mPresence = new HomelabPresence(() -> mClient.offersSmallModel(HomelabSettings.getSuperResolutionUrl(),
                HomelabSettings.getPassword()), networks::getActiveNetwork, () -> SimpleHandler.getInstance().post(() ->
                Toast.makeText(app, R.string.homelab_password_refused, Toast.LENGTH_LONG).show()));
        mWorkers = Executors.newScheduledThreadPool(WORKERS);
        mDecoder = Executors.newSingleThreadExecutor();
    }

    /** Null when the page shown is our upscaled copy: it differs from the original in size. */
    @Nullable
    private Image originalOf(int index, @NonNull ImageWrapper shown) {
        WeakReference<Image> reference = mOriginals.get(index);
        Image original = reference == null ? null : reference.get();
        return original != null && original.getWidth() == shown.getWidth()
                && original.getHeight() == shown.getHeight() ? original : null;
    }

    private void sendOnceSettled() {
        mWorkers.schedule(this::upscaleNearest, millisUntilSettled(), TimeUnit.MILLISECONDS);
    }

    /** Only the homelab is worth waiting for: the device is done with a page before the reader has turned the next. */
    private long millisUntilSettled() {
        return expectsHomelab() ? Math.max(0, mSettledAt - SystemClock.elapsedRealtime()) : 0;
    }

    /** Where the next page will probably go; never waits, so it may be wrong until the homelab has been asked. */
    private boolean expectsHomelab() {
        switch (HomelabSettings.getPlace()) {
            case DEVICE:
                return false;
            case HOMELAB:
                return true;
            default:
                HomelabPresence.State state = mPresence.current();
                return !HomelabSettings.getSuperResolutionUrl().isEmpty()
                        && (state == HomelabPresence.State.HERE || state == HomelabPresence.State.UNKNOWN);
        }
    }

    /** Asks the homelab when it is not known whether it is there. Worker thread. */
    private boolean goesToHomelab() {
        SrPlace place = HomelabSettings.getPlace();
        return place == SrPlace.HOMELAB || place == SrPlace.AUTO
                && !HomelabSettings.getSuperResolutionUrl().isEmpty()
                && mPresence.ask() == HomelabPresence.State.HERE;
    }

    private void upscaleNearest() {
        Job job;
        synchronized (this) {
            if (!mStopped && millisUntilSettled() > 0) {
                sendOnceSettled();
                return;
            }
            job = mWaiting.takeNearest();
            if (job == null) {
                return;
            }
            mRunning.put(job.mIndex, job);
        }
        job.upscale();
    }

    /** Whether the reader still wants this page; it does not after a refresh or once it is closing. */
    private synchronized boolean isWanted(@NonNull Job job) {
        return !mStopped && mRunning.get(job.mIndex) == job;
    }

    private synchronized void finish(@NonNull Job job) {
        if (mRunning.get(job.mIndex) == job) {
            mRunning.remove(job.mIndex);
        }
    }

    /** The page found ahead of the reader, else the one the reader has shown while we looked. */
    @Nullable
    private synchronized Bitmap settlePage(@NonNull Job job, @Nullable Bitmap found) {
        job.mLookingUp = false;
        if (found != null) {
            job.drop();
            return found;
        }
        if (job.mPage == null) {
            // In the same step: a page shown from now on needs a job of its own.
            finish(job);
        }
        return job.mPage;
    }

    private synchronized void leaveUnchanged(@NonNull Job job) {
        if (isWanted(job)) {
            mUnchanged.add(job.mIndex);
        }
    }

    /** Keeps the answer; false when the reader does not have the page in view, so it need not see it now. */
    private synchronized boolean keep(@NonNull Job job, @NonNull byte[] answer) {
        if (!isWanted(job)) {
            return false;
        }
        mAnswers.put(job.mIndex, answer);
        return isInView(job);
    }

    private synchronized boolean isInView(@NonNull Job job) {
        WeakReference<Image> original = mOriginals.get(job.mIndex);
        return mWaiting.isNear(job.mIndex) && original != null && original.get() != null;
    }

    private void deliver(@NonNull Job job, @NonNull Image image) {
        synchronized (this) {
            if (isWanted(job)) {
                mReader.show(job.mIndex, image);
                return;
            }
        }
        image.recycle();
    }

    /** A copy of the page's pixels: the reader may recycle its own bitmap while the page is on its way. */
    @Nullable
    private static Bitmap copyOf(@NonNull Image image) {
        try {
            Drawable drawable = image.getDrawable();
            return drawable instanceof BitmapDrawable
                    ? ((BitmapDrawable) drawable).getBitmap().copy(Bitmap.Config.ARGB_8888, false) : null;
        } catch (IllegalStateException | NullPointerException recycled) {
            // The reader's cache may drop the page at any moment, and Image does not say so (U23).
            return null;
        }
    }

    @NonNull
    private static byte[] encodeLossless(@NonNull Bitmap page) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(page.getByteCount() / 4);
        // Four times as fast as PNG at its lowest effort, and smaller.
        boolean encoded = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? page.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 0, out)
                : page.compress(Bitmap.CompressFormat.PNG, 100, out);
        if (!encoded) {
            throw new IOException("cannot encode the page");
        }
        return out.toByteArray();
    }

    @NonNull
    private Image decode(@NonNull byte[] bytes) throws IOException {
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) {
            throw new IOException("the companion did not answer with an image");
        }
        return imageOf(bitmap);
    }

    @NonNull
    private Image imageOf(@NonNull Bitmap bitmap) throws IOException {
        Image image = Image.decode(new BitmapDrawable(mResources, bitmap), false);
        if (image == null) {
            throw new IOException("the reader does not take the upscaled page");
        }
        return image;
    }

    private final class Job {

        private final int mIndex;
        /** Null for a page the reader has not decoded yet. */
        @Nullable
        private Bitmap mPage;
        private boolean mLookingUp;

        Job(int index, @Nullable Bitmap page) {
            mIndex = index;
            mPage = page;
            mLookingUp = page == null;
        }

        void upscale() {
            try {
                boolean toHomelab = goesToHomelab();
                // The device does no work ahead, but the reader may have shown the page while we asked.
                Bitmap page = mLookingUp ? settlePage(this, toHomelab ? decodeAhead() : null) : mPage;
                if (page == null) {
                    return;
                }
                try {
                    if (toHomelab) {
                        upscaleOnHomelab(page);
                    } else {
                        upscaleOnDevice(page);
                    }
                } finally {
                    page.recycle();
                }
            } catch (IOException e) {
                Log.w(TAG, "Page " + (mIndex + 1) + " stays as it is: " + e.getMessage());
            } finally {
                finish(this);
            }
        }

        /** In automatic mode this device takes over a page the homelab did not deliver. */
        private void upscaleOnHomelab(@NonNull Bitmap page) throws IOException {
            byte[] answer;
            try {
                answer = askHomelab(page);
            } catch (IOException e) {
                if (!(e instanceof CompanionRefusal)) {
                    mPresence.lost();
                }
                if (HomelabSettings.getPlace() != SrPlace.AUTO || !isWanted(this)) {
                    throw e;
                }
                Log.i(TAG, "Page " + (mIndex + 1) + " is done on the device: " + e.getMessage());
                upscaleOnDevice(page);
                return;
            }
            if (answer != null && keep(this, answer)) {
                deliver(this, decode(answer));
            }
        }

        /** Null when the reader stopped wanting the page before it was sent. */
        @Nullable
        private byte[] askHomelab(@NonNull Bitmap page) throws IOException {
            if (mPresence.ask() == HomelabPresence.State.AWAY) {
                throw new IOException("the homelab does not answer");
            }
            boolean small = HomelabSettings.getModel() == SrModel.SMALL && mPresence.offersSmallModel();
            int scale = small ? SmallModel.SCALE
                    : HomelabSettings.getScaleTarget().scaleFor(mLongSide, page.getWidth(), page.getHeight());
            byte[] pixels = encodeLossless(page);
            return isWanted(this) ? mClient.upscale(HomelabSettings.getSuperResolutionUrl(),
                    HomelabSettings.getPassword(), pixels, scale, small ? SrModel.SMALL : SrModel.LARGE) : null;
        }

        private void upscaleOnDevice(@NonNull Bitmap page) throws IOException {
            if (!isInView(this)) {
                return;
            }
            Bitmap doubled = mDevice.upscale(page);
            if (isInView(this)) {
                deliver(this, imageOf(doubled));
            } else {
                doubled.recycle();
            }
        }

        @Nullable
        private Bitmap decodeAhead() {
            Image image = mReader.decodeStored(mIndex);
            if (image == null) {
                return null;
            }
            try {
                if (image.getAnimated() || scaleOf(image) == ScaleRule.NONE) {
                    leaveUnchanged(this);
                    return null;
                }
                return copyOf(image);
            } finally {
                image.recycle();
            }
        }

        /** An answer kept from before. */
        void show(@NonNull byte[] answer) {
            try {
                deliver(this, decode(answer));
            } catch (IOException e) {
                Log.w(TAG, "Page " + (mIndex + 1) + " stays as it is: " + e.getMessage());
            } finally {
                finish(this);
            }
        }

        void drop() {
            if (mPage != null) {
                mPage.recycle();
            }
        }
    }
}
