/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;

import androidx.annotation.NonNull;

import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.homelab.HomelabSettings;
import com.hippo.lib.glview.image.ImageWrapper;
import com.hippo.lib.image.Image;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Pages go to the homelab and the sharper copies come back to the reader, in memory only (#207). */
@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PageUpscalerTest {

    private static final int LONG_SIDE = 200;
    private static final long SETTLE_MS = 200;

    private final List<Integer> mDelivered = Collections.synchronizedList(new ArrayList<>());
    private final List<Image> mImages = Collections.synchronizedList(new ArrayList<>());
    /** The reader's view keeps its pages alive. */
    private final List<ImageWrapper> mInView = Collections.synchronizedList(new ArrayList<>());
    private final List<Integer> mLookedUp = Collections.synchronizedList(new ArrayList<>());
    private final Map<Integer, Integer> mStoredWidths = new ConcurrentHashMap<>();
    private final CountDownLatch mDelivery = new CountDownLatch(1);
    private Resources mResources;
    private FakeCompanion mCompanion;
    private ScheduledExecutorService mWorkers;
    private ExecutorService mDecoder;

    @Before
    public void setUp() throws IOException {
        Settings.initialize(RuntimeEnvironment.getApplication());
        mResources = RuntimeEnvironment.getApplication().getResources();
        mCompanion = new FakeCompanion();
        mCompanion.answer = jpeg(200, 320);
        Settings.putBoolean(HomelabSettings.KEY_SR_ENABLED, true);
        Settings.putString(HomelabSettings.KEY_SR_URL, mCompanion.lanUrl());
        Settings.putString(HomelabSettings.KEY_PASSWORD, "pass-1234");
        mWorkers = Executors.newSingleThreadScheduledExecutor();
        mDecoder = Executors.newSingleThreadExecutor();
    }

    @After
    public void tearDown() throws IOException {
        mWorkers.shutdownNow();
        mDecoder.shutdownNow();
        mCompanion.close();
    }

    private PageUpscaler upscaler() {
        return upscaler(0);
    }

    private PageUpscaler upscaler(long settleMs) {
        return new PageUpscaler(mReader, mResources, new CompanionClient(FakeCompanion.LOOPBACK_DNS), mDevice, mPresence, mWorkers,
                mDecoder, LONG_SIDE, settleMs);
    }

    private final AtomicInteger mDeviceRuns = new AtomicInteger();
    private volatile boolean mDeviceFails;
    private final AtomicInteger mTrims = new AtomicInteger();
    private final PageUpscaler.Device mDevice = new PageUpscaler.Device() {
        @NonNull
        @Override
        public Bitmap upscale(@NonNull Bitmap page) throws IOException {
            mDeviceRuns.incrementAndGet();
            if (mDeviceFails) {
                throw new IOException("not on this device");
            }
            return Bitmap.createScaledBitmap(page, page.getWidth() * 2, page.getHeight() * 2, false);
        }

        @Override
        public void trim() {
            mTrims.incrementAndGet();
        }
    };
    private volatile IOException mAway;
    private volatile boolean mSmallModel;
    private final HomelabPresence mPresence = new HomelabPresence(() -> {
        if (mAway != null) {
            throw mAway;
        }
        return mSmallModel;
    }, () -> "network", () -> {});
    private volatile Runnable mOnLookUp = () -> {};
    private final PageUpscaler.Reader mReader = new PageUpscaler.Reader() {
        @Override
        public void show(int index, @NonNull Image image) {
            mDelivered.add(index);
            mImages.add(image);
            mDelivery.countDown();
        }

        @Override
        public Image decodeStored(int index) {
            mLookedUp.add(index);
            int width = mStoredWidths.getOrDefault(index, 0);
            mOnLookUp.run();
            return width == 0 ? null : page(width, 320);
        }
    };

    private Image page(int width, int height) {
        return Image.decode(new BitmapDrawable(mResources, Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)),
                false);
    }

    private static byte[] jpeg(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, out);
        return out.toByteArray();
    }

    /** Waits until the jobs queued so far have run. */
    private void flush() throws Exception {
        mWorkers.submit(() -> {}).get(30, TimeUnit.SECONDS);
        mDecoder.submit(() -> {}).get(30, TimeUnit.SECONDS);
    }

    /** What the reader does with a page it has just decoded; returns it for a later look from its cache. */
    private ImageWrapper read(PageUpscaler upscaler, int index, Image image) {
        ImageWrapper shown = new ImageWrapper(image);
        mInView.add(shown);
        upscaler.onPageDecoded(index, image);
        upscaler.onPageShown(index, shown);
        return shown;
    }

    /** Page {@code index} is on its way to a companion that does not answer yet. */
    private PageUpscaler upscalerBusyWith(int index) throws Exception {
        mCompanion.holdAnswer = true;
        PageUpscaler upscaler = upscaler();
        upscaler.onCurrentPage(index);
        read(upscaler, index, page(50, 80));
        assertTrue(mCompanion.requested.await(30, TimeUnit.SECONDS));
        return upscaler;
    }

    @Test
    public void aSmallPageComesBackUpscaledForTheSameIndex() throws Exception {
        read(upscaler(), 7, page(50, 80));

        assertTrue(mDelivery.await(30, TimeUnit.SECONDS));
        assertEquals(Collections.singletonList(7), mDelivered);
        assertEquals(200, mImages.get(0).getWidth());
        assertEquals(320, mImages.get(0).getHeight());
        assertEquals("/v1/upscale?scale=4&model=large", mCompanion.target);
        assertEquals("Bearer pass-1234", mCompanion.authorization);
    }

    @Test
    public void nothingIsSentWhenSuperResolutionIsOff() throws Exception {
        Settings.putBoolean(HomelabSettings.KEY_SR_ENABLED, false);

        read(upscaler(), 0, page(50, 80));
        flush();

        assertEquals(0, mCompanion.requests.get());
        assertTrue(mDelivered.isEmpty());
    }

    @Test
    public void aPageAsLargeAsTheScreenIsNotSent() throws Exception {
        read(upscaler(), 0, page(LONG_SIDE, 300));
        flush();

        assertEquals(0, mCompanion.requests.get());
        assertTrue(mDelivered.isEmpty());
    }

    @Test
    public void aFixedTargetSendsEvenAPageAsLargeAsTheScreen() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_TARGET, ScaleTarget.X2.value);

        read(upscaler(), 0, page(LONG_SIDE, 300));

        assertTrue(mDelivery.await(30, TimeUnit.SECONDS));
        assertEquals("/v1/upscale?scale=2&model=large", mCompanion.target);
    }

    @Test
    public void closingTheReaderCancelsThePageOnItsWay() throws Exception {
        PageUpscaler upscaler = upscalerBusyWith(3);

        upscaler.stop();
        mCompanion.release.countDown();
        assertTrue(mWorkers.awaitTermination(30, TimeUnit.SECONDS));

        assertTrue(mDelivered.isEmpty());
    }

    @Test
    public void aPageReadBeforeComesBackWithoutAskingAgain() throws Exception {
        PageUpscaler upscaler = upscaler();
        read(upscaler, 0, page(50, 80));
        flush();

        upscaler.onCurrentPage(9);
        upscaler.onCurrentPage(0);
        read(upscaler, 0, page(50, 80));
        flush();

        assertEquals(1, mCompanion.requests.get());
        assertEquals(Arrays.asList(0, 0), mDelivered);
        assertEquals(200, mImages.get(1).getWidth());
    }

    @Test
    public void ourOwnCopyIsNotTakenForAPageToUpscale() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_TARGET, ScaleTarget.X2.value);
        PageUpscaler upscaler = upscaler();
        read(upscaler, 0, page(50, 80));
        flush();

        upscaler.onPageShown(0, new ImageWrapper(mImages.get(0)));
        flush();

        assertEquals(1, mCompanion.requests.get());
        assertEquals(Collections.singletonList(0), mDelivered);
    }

    @Test
    public void thePageBeingReadGoesFirst() throws Exception {
        PageUpscaler upscaler = upscalerBusyWith(4);
        read(upscaler, 6, page(50, 80));
        read(upscaler, 5, page(50, 80));

        upscaler.onCurrentPage(5);
        mCompanion.release.countDown();
        flush();

        assertEquals(Arrays.asList(4, 5, 6), mDelivered);
    }

    @Test
    public void pagesLeftBehindAreNotSent() throws Exception {
        PageUpscaler upscaler = upscalerBusyWith(0);
        read(upscaler, 1, page(50, 80));

        upscaler.onCurrentPage(12);
        read(upscaler, 12, page(50, 80));
        mCompanion.release.countDown();
        flush();

        assertEquals(2, mCompanion.requests.get());
        assertEquals(Collections.singletonList(12), mDelivered);
    }

    @Test
    public void aPageLeftBehindBeforeItWasSentIsSentWhenTheReaderReturns() throws Exception {
        PageUpscaler upscaler = upscalerBusyWith(0);
        ImageWrapper cached = read(upscaler, 1, page(50, 80));
        upscaler.onCurrentPage(12);
        mCompanion.release.countDown();
        flush();

        upscaler.onCurrentPage(1);
        upscaler.onPageShown(1, cached);
        flush();

        assertEquals(Collections.singletonList(1), mDelivered);
    }

    /** The app's clock stands still until the test moves it; the workers run in real time. */
    @Test
    public void nothingIsSentUntilTheReaderStopsTurning() throws Exception {
        PageUpscaler upscaler = upscaler(SETTLE_MS);
        upscaler.onCurrentPage(0);
        read(upscaler, 0, page(50, 80));
        read(upscaler, 1, page(50, 80));
        upscaler.onCurrentPage(1);

        mWorkers.schedule(() -> {}, 2 * SETTLE_MS, TimeUnit.MILLISECONDS).get(30, TimeUnit.SECONDS);
        assertEquals(0, mCompanion.requests.get());

        ShadowSystemClock.advanceBy(Duration.ofMillis(SETTLE_MS));
        assertTrue(mDelivery.await(30, TimeUnit.SECONDS));
        assertEquals(Integer.valueOf(1), mDelivered.get(0));
    }

    private void store(int width, int... pages) {
        for (int page : pages) {
            mStoredWidths.put(page, width);
        }
    }

    @Test
    public void theNextPagesAreUpscaledBeforeTheReaderGetsThere() throws Exception {
        store(50, 0, 1, 2, 3, 4);
        PageUpscaler upscaler = upscaler();

        upscaler.onCurrentPage(0);
        flush();
        assertEquals(4, mCompanion.requests.get());
        assertTrue("shown before the reader asked", mDelivered.isEmpty());

        read(upscaler, 3, page(50, 80));
        flush();
        assertEquals(4, mCompanion.requests.get());
        assertEquals(Collections.singletonList(3), mDelivered);
    }

    @Test
    public void aPageNotStoredYetIsTriedAgainAtTheNextTurn() throws Exception {
        PageUpscaler upscaler = upscaler();
        upscaler.onCurrentPage(0);
        flush();
        assertEquals(0, mCompanion.requests.get());

        store(50, 2);
        upscaler.onCurrentPage(1);
        flush();

        assertEquals(1, mCompanion.requests.get());
    }

    @Test
    public void aPageShownWhileItIsLookedUpIsSent() throws Exception {
        PageUpscaler upscaler = upscaler();
        mOnLookUp = () -> {
            if (mLookedUp.size() == 1) {
                read(upscaler, 0, page(50, 80));
            }
        };

        upscaler.onCurrentPage(0);
        flush();

        assertEquals(Collections.singletonList(0), mDelivered);
    }

    /** An interrupt inside a request to the share drops the app's connection (#216). */
    @Test
    public void closingTheReaderDoesNotInterruptALookUp() throws Exception {
        CountDownLatch lookingUp = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        mOnLookUp = () -> {
            lookingUp.countDown();
            try {
                closed.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        };
        PageUpscaler upscaler = upscaler();
        upscaler.onCurrentPage(0);
        assertTrue(lookingUp.await(30, TimeUnit.SECONDS));

        upscaler.stop();
        closed.countDown();

        assertTrue(mWorkers.awaitTermination(30, TimeUnit.SECONDS));
        assertFalse(interrupted.get());
    }

    @Test
    public void aLargePageAheadIsLookedAtOnce() throws Exception {
        store(LONG_SIDE, 2);
        PageUpscaler upscaler = upscaler();

        upscaler.onCurrentPage(0);
        flush();
        upscaler.onCurrentPage(1);
        flush();

        assertEquals(0, mCompanion.requests.get());
        assertEquals(1, Collections.frequency(mLookedUp, 2));
    }

    @Test
    public void aPageTheReaderCannotLookUpIsStillSentOnceShown() throws Exception {
        PageUpscaler upscaler = upscaler(SETTLE_MS);
        upscaler.onCurrentPage(0);
        read(upscaler, 0, page(50, 80));

        ShadowSystemClock.advanceBy(Duration.ofMillis(SETTLE_MS));

        assertTrue(mDelivery.await(30, TimeUnit.SECONDS));
        assertEquals(Collections.singletonList(0), mDelivered);
    }

    @Test
    public void aRefreshedPageIsAskedForAgain() throws Exception {
        PageUpscaler upscaler = upscaler();
        read(upscaler, 0, page(50, 80));
        flush();

        upscaler.forget(0);
        read(upscaler, 0, page(50, 80));
        flush();

        assertEquals(2, mCompanion.requests.get());
    }

    @Test
    public void theAnswerForAPageRefreshedMeanwhileIsNotUsed() throws Exception {
        PageUpscaler upscaler = upscalerBusyWith(0);

        upscaler.forget(0);
        mCompanion.release.countDown();
        flush();
        assertTrue(mDelivered.isEmpty());

        read(upscaler, 0, page(50, 80));
        flush();
        assertEquals(2, mCompanion.requests.get());
    }

    @Test
    public void onTheDeviceAPageComesBackDoubledWithoutTheHomelab() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.DEVICE.value);
        Settings.putString(HomelabSettings.KEY_SR_URL, "");
        store(50, 1, 2, 3);
        // The clock stands still: the device does not wait for the reader to stop turning.
        PageUpscaler upscaler = upscaler(SETTLE_MS);
        upscaler.onCurrentPage(0);

        read(upscaler, 0, page(50, 80));
        flush();

        assertEquals(Collections.singletonList(0), mDelivered);
        assertEquals(100, mImages.get(0).getWidth());
        assertEquals(0, mCompanion.requests.get());
        assertEquals("nothing is done ahead", 1, mDeviceRuns.get());
    }

    @Test
    public void aPageTheDeviceCannotDoStaysAsItIs() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.DEVICE.value);
        mDeviceFails = true;

        read(upscaler(), 0, page(50, 80));
        flush();

        assertEquals(1, mDeviceRuns.get());
        assertTrue(mDelivered.isEmpty());
        assertEquals(0, mCompanion.requests.get());
    }

    @Test
    public void automaticUsesTheHomelabWhileItAnswers() throws Exception {
        read(upscaler(), 0, page(50, 80));
        flush();

        assertEquals(1, mCompanion.requests.get());
        assertEquals(0, mDeviceRuns.get());
        assertEquals(Collections.singletonList(0), mDelivered);
    }

    @Test
    public void automaticUsesTheDeviceAwayFromHomeAndDoesNothingAhead() throws Exception {
        mAway = new IOException("no answer");
        store(50, 1, 2, 3);
        PageUpscaler upscaler = upscaler();
        upscaler.onCurrentPage(0);

        read(upscaler, 0, page(50, 80));
        flush();

        assertEquals(0, mCompanion.requests.get());
        assertEquals(1, mDeviceRuns.get());
        assertEquals(100, mImages.get(0).getWidth());
    }

    @Test
    public void automaticWithoutAUrlUsesTheDevice() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_URL, "");

        read(upscaler(), 0, page(50, 80));
        flush();

        assertEquals(1, mDeviceRuns.get());
        assertEquals(Collections.singletonList(0), mDelivered);
    }

    @Test
    public void inAutomaticTheDeviceTakesOverWhatTheHomelabDoesNotDeliver() throws Exception {
        mCompanion.status = 503;

        read(upscaler(), 0, page(50, 80));
        flush();

        assertEquals(1, mCompanion.requests.get());
        assertEquals(1, mDeviceRuns.get());
        assertEquals(100, mImages.get(0).getWidth());
    }

    @Test
    public void onlyTheHomelabMeansThePageStaysWhenItIsAway() throws Exception {
        Settings.putString(HomelabSettings.KEY_SR_PLACE, SrPlace.HOMELAB.value);
        mAway = new IOException("no answer");
        PageUpscaler upscaler = upscaler();

        read(upscaler, 0, page(50, 80));
        flush();
        assertTrue(mDelivered.isEmpty());
        assertEquals(0, mDeviceRuns.get());

        mAway = null;
        read(upscaler, 1, page(50, 80));
        flush();
        assertEquals("asked again for the next page", Collections.singletonList(1), mDelivered);
    }

    @Test
    public void theHomelabGetsTheChosenModelAndTheSmallOneOnlyDoubles() throws Exception {
        mSmallModel = true;
        read(upscaler(), 0, page(50, 80));
        flush();
        assertEquals("/v1/upscale?scale=2&model=small", mCompanion.target);

        Settings.putString(HomelabSettings.KEY_SR_MODEL, SrModel.LARGE.value);
        read(upscaler(), 0, page(50, 80));
        flush();
        assertEquals("/v1/upscale?scale=4&model=large", mCompanion.target);
    }

    @Test
    public void closingTheReaderFreesTheMemoryOfTheDevice() {
        upscaler().stop();

        assertEquals(1, mTrims.get());
    }

    @Test
    public void theAnswersKeptStayWithinTheirLimit() {
        UpscaledPages answers = new UpscaledPages(100);

        answers.put(0, new byte[60]);
        answers.put(1, new byte[60]);

        assertNull(answers.get(0));
        assertEquals(60, answers.size());
    }
}
