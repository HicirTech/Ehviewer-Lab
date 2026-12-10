package com.hippo.ehviewer.smb;

import com.hippo.ehviewer.storage.GalleryTargets;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.hippo.ehviewer.client.data.GalleryInfo;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jcifs.smb.SmbFile;

/** A gallery resolves to an SMB backend only while it is marked as an SMB target (#41). */
@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class,
        shadows = {SmbSpiderStorageTest.ShadowSmbGalleryDirectory.class},
        instrumentedPackages = {"com.hippo.ehviewer.smb"})
public class SmbSpiderStorageTest {

    static boolean listingConsulted;
    /** Interrupted by every request, as a pause does. */
    static volatile Thread paused;
    static final List<Boolean> requestsInterrupted = Collections.synchronizedList(new ArrayList<>());

    private static void request() {
        Thread worker = paused;
        if (worker != null) {
            worker.interrupt();
            requestsInterrupted.add(Thread.currentThread().isInterrupted());
        }
    }

    @Implements(SmbGalleryDirectory.class)
    public static class ShadowSmbGalleryDirectory {
        @Implementation
        protected static java.util.Set<String> galleryFilenames(GalleryInfo info) {
            listingConsulted = true;
            request();
            return new java.util.HashSet<>();
        }

        @Implementation
        protected static boolean prepareGalleryDir(GalleryInfo info) {
            request();
            return true;
        }

        @Implementation
        protected static SmbFile getGalleryDir(GalleryInfo info) {
            request();
            return null;
        }

        @Implementation
        protected static SmbFile resolveGalleryDir(GalleryInfo info) {
            request();
            return null;
        }
    }

    private static final long GID = 4035531L;

    private static GalleryInfo info() {
        GalleryInfo info = new GalleryInfo();
        info.gid = GID;
        info.title = "gating fixture";
        return info;
    }

    @After
    public void tearDown() {
        GalleryTargets.unmark(GID);
        paused = null;
        requestsInterrupted.clear();
    }

    @Test
    public void unmarkedGalleryHasNoBackend() {
        assertNull(SmbSpiderStorage.createIfTarget(info(), GID));
    }

    @Test
    public void markedGalleryResolvesToABackend() {
        GalleryTargets.mark(GID);

        assertNotNull(SmbSpiderStorage.createIfTarget(info(), GID));
    }

    @Test
    public void unmarkingRemovesTheBackendAgain() {
        GalleryTargets.mark(GID);
        GalleryTargets.unmark(GID);

        assertNull(SmbSpiderStorage.createIfTarget(info(), GID));
    }

    @Test
    public void theMarkIsPerGallery() {
        GalleryTargets.mark(GID);

        GalleryInfo other = new GalleryInfo();
        other.gid = GID + 1;
        assertNull(SmbSpiderStorage.createIfTarget(other, other.gid));
    }

    @Test
    public void removeImageConsultsTheListingToDelete() {
        GalleryTargets.mark(GID);
        listingConsulted = false;

        SmbSpiderStorage.createIfTarget(info(), GID).removeImage(0);

        assertTrue("the cleanup must look the published page up", listingConsulted);
    }

    @Test
    public void aPauseReachesNoRequestAndIsNotLost() throws Exception {
        GalleryTargets.mark(GID);
        SmbSpiderStorage storage = SmbSpiderStorage.createIfTarget(info(), GID);
        Map<String, Runnable> accesses = new LinkedHashMap<>();
        accesses.put("prepareDir", storage::prepareDir);
        accesses.put("openSpiderInfoOutputStream", storage::openSpiderInfoOutputStream);
        accesses.put("openSpiderInfoInputStream", storage::openSpiderInfoInputStream);
        accesses.put("containImage", () -> storage.containImage(0));
        accesses.put("removeImage", () -> storage.removeImage(0));
        accesses.put("openImageOutputStreamPipe", () -> storage.openImageOutputStreamPipe(0, ".jpg"));
        accesses.put("openImageInputStreamPipe", () -> storage.openImageInputStreamPipe(0));

        for (Map.Entry<String, Runnable> access : accesses.entrySet()) {
            requestsInterrupted.clear();
            boolean[] seen = new boolean[1];
            Thread worker = new Thread(() -> {
                access.getValue().run();
                seen[0] = Thread.currentThread().isInterrupted();
            });
            paused = worker;
            worker.start();
            worker.join();
            assertEquals(access.getKey() + " sent its request where the pause reaches it",
                    Arrays.asList(false), requestsInterrupted);
            assertTrue(access.getKey() + " lost the pause", seen[0]);
        }
    }
}
