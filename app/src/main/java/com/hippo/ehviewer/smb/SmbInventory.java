package com.hippo.ehviewer.smb;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.alibaba.fastjson.JSONObject;
import com.hippo.ehviewer.client.data.GalleryInfo;

import com.hippo.ehviewer.spider.SpiderInfo;
import com.hippo.ehviewer.storage.GalleryCheck;
import com.hippo.ehviewer.storage.GalleryRef;
import com.hippo.ehviewer.storage.NetworkStorageInventory;
import com.hippo.ehviewer.storage.SortMode;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jcifs.CIFSContext;
import jcifs.smb.SmbFile;

/** Nothing is cached locally by design; every call asks the share. */
public final class SmbInventory {

    private static final String TAG = "SmbStorage";

    private static final java.util.concurrent.ThreadPoolExecutor INVENTORY_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    SmbConcurrency.DEFAULT_METADATA, SmbConcurrency.DEFAULT_METADATA,
                    10L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "smb-inventory-read");
                        t.setDaemon(true);
                        return t;
                    });

    static {
        INVENTORY_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    /** The pool, resized to the current setting. */
    @NonNull
    static java.util.concurrent.ThreadPoolExecutor inventoryExecutor() {
        SmbConcurrency.resize(INVENTORY_EXECUTOR, SmbConcurrency.metadata());
        return INVENTORY_EXECUTOR;
    }

    private SmbInventory() {}

    @NonNull
    public static List<GalleryInfo> loadInventory() throws IOException {
        return loadInventory(SortMode.DOWNLOAD_DATE_DESC);
    }

    @NonNull
    public static List<GalleryInfo> loadInventory(@NonNull SortMode mode) throws IOException {
        if (!SmbConnection.isConfigured()) {
            return new ArrayList<>();
        }

        long tLoad = SystemClock.elapsedRealtime();
        int reads = 0;
        List<SortMode.Entry> entries = new ArrayList<>();
        try {
            CIFSContext cifs = SmbConnection.buildContext();
            SmbFile galleryRoot = new SmbFile(SmbConnection.galleryRootUrl(), cifs);
            if (!galleryRoot.exists() || !galleryRoot.isDirectory()) {
                return new ArrayList<>();
            }
            SmbFile[] children = galleryRoot.listFiles();
            if (children == null) {
                return new ArrayList<>();
            }
            List<SmbFile> folders = new ArrayList<>();
            for (SmbFile child : children) {
                if (!child.isDirectory()) {
                    continue;
                }
                if (!SmbPaths.isGalleryFolderName(trimTrailingSlash(child.getName()))) {
                    continue;
                }
                folders.add(child);
            }

            java.util.concurrent.ThreadPoolExecutor pool = inventoryExecutor();
            List<java.util.concurrent.Future<SortMode.Entry>> pending =
                    new ArrayList<>(folders.size());
            for (SmbFile child : folders) {
                pending.add(pool.submit(() -> readEntry(child)));
            }
            // Collected in submission order so comparator ties stay deterministic.
            for (java.util.concurrent.Future<SortMode.Entry> f : pending) {
                SortMode.Entry entry;
                try {
                    entry = f.get();
                } catch (Throwable e) {
                    // One unreadable gallery must not lose the rest.
                    Log.w(TAG, "Skipping a gallery whose metadata could not be read", e);
                    continue;
                }
                if (entry != null) {
                    reads++;
                    entries.add(entry);
                }
            }
        } catch (Throwable e) {
            Log.w("SmbPerf", "inventory.load mode=" + mode + " reads=" + reads
                    + " FAILED after " + (SystemClock.elapsedRealtime() - tLoad) + "ms thr="
                    + Thread.currentThread().getName());
            throw shareFailure(e);
        }

        long tSort = SystemClock.elapsedRealtime();
        Collections.sort(entries, mode.comparator());
        Log.i("SmbPerf", "inventory.load mode=" + mode + " n=" + entries.size()
                + " reads=" + reads + " " + (SystemClock.elapsedRealtime() - tLoad) + "ms"
                + " sort=" + (SystemClock.elapsedRealtime() - tSort) + "ms"
                + " thr=" + Thread.currentThread().getName());
        return toGalleryList(entries);
    }

    /** One folder's metadata, or null. Runs pooled; shares nothing with this class. */
    @Nullable
    private static SortMode.Entry readEntry(@NonNull SmbFile folder) throws IOException {
        SmbFile metadata = new SmbFile(folder, SmbMetadata.METADATA_FILE);
        if (!metadata.exists()) {
            return null;
        }
        String json;
        try (InputStream is = metadata.getInputStream()) {
            json = SmbGalleryFiles.readAll(is);
        }
        JSONObject object = JSONObject.parseObject(json);
        if (object == null) {
            return null;
        }
        GalleryInfo info = GalleryInfo.galleryInfoFromJson(object);
        long mtime;
        try {
            mtime = metadata.lastModified();
        } catch (Throwable ignored) {
            mtime = 0L;
        }
        return new SortMode.Entry(info, mtime);
    }

    @NonNull
    private static List<GalleryInfo> toGalleryList(@NonNull List<SortMode.Entry> entries) {
        List<GalleryInfo> out = new ArrayList<>(entries.size());
        for (SortMode.Entry e : entries) {
            out.add(e.info);
        }
        return out;
    }

    /** All gallery folders in one listing, no metadata reads — first-paint cheap. */
    @NonNull
    public static List<GalleryRef> listGalleryRefs() throws IOException {
        List<GalleryRef> refs = new ArrayList<>();
        if (!SmbConnection.isConfigured()) {
            return refs;
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            CIFSContext cifs = SmbConnection.buildContext();
            SmbFile galleryRoot = new SmbFile(SmbConnection.galleryRootUrl(), cifs);
            if (!galleryRoot.exists() || !galleryRoot.isDirectory()) {
                return refs;
            }
            SmbFile[] children = galleryRoot.listFiles();
            if (children == null) {
                return refs;
            }
            for (SmbFile child : children) {
                // Attributes ride the enumeration; these calls cost no extra round-trips.
                if (!child.isDirectory()) {
                    continue;
                }
                String name = trimTrailingSlash(child.getName());
                if (!SmbPaths.isGalleryFolderName(name)) {
                    continue;
                }
                // createTime, not mtime: saving reading progress bumps the folder's mtime.
                long mtime;
                try {
                    mtime = child.createTime();
                } catch (Throwable ignored) {
                    mtime = 0L;
                }
                if (mtime == 0L) {
                    try {
                        mtime = child.lastModified();
                    } catch (Throwable ignored) {
                        mtime = 0L;
                    }
                }
                refs.add(new GalleryRef(name, mtime));
            }
        } catch (Throwable e) {
            Log.w("SmbPerf", "inventory.refs FAILED after " + (SystemClock.elapsedRealtime() - t0)
                    + "ms thr=" + Thread.currentThread().getName());
            throw shareFailure(e);
        }
        Log.i("SmbPerf", "inventory.refs n=" + refs.size() + " "
                + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                + Thread.currentThread().getName());
        return refs;
    }

    /** The jcifs chain stays attached as the cause. */
    @NonNull
    private static IOException shareFailure(@NonNull Throwable e) {
        return new IOException(SmbErrors.describe(e), e);
    }

    /** One folder's metadata.json as a GalleryInfo, or null. Off the main thread. */
    @Nullable
    public static GalleryInfo readGalleryInfo(@NonNull GalleryRef ref) {
        if (!SmbConnection.isConfigured()) {
            return null;
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            CIFSContext cifs = SmbConnection.buildContext();
            SmbFile galleryRoot = new SmbFile(SmbConnection.galleryRootUrl(), cifs);
            SmbFile folder = new SmbFile(galleryRoot, ref.folderName + "/");
            SmbFile metadata = new SmbFile(folder, SmbMetadata.METADATA_FILE);
            if (!metadata.exists()) {
                Log.i("SmbPerf", "inventory.info " + ref.folderName + " missing "
                        + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                        + Thread.currentThread().getName());
                return null;
            }
            String json;
            try (InputStream is = metadata.getInputStream()) {
                json = SmbGalleryFiles.readAll(is);
            }
            JSONObject object = JSONObject.parseObject(json);
            if (object == null) {
                return null;
            }
            GalleryInfo info = GalleryInfo.galleryInfoFromJson(object);
            Log.i("SmbPerf", "inventory.info gid=" + info.gid + " bytes=" + json.length()
                    + " " + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                    + Thread.currentThread().getName());
            return info;
        } catch (Throwable e) {
            Log.e(TAG, "Failed to read SMB gallery metadata: " + ref.folderName, e);
            Log.w("SmbPerf", "inventory.info " + ref.folderName + " EXCEPTION after "
                    + (SystemClock.elapsedRealtime() - t0) + "ms: " + e);
            return null;
        }
    }

    /** Skips folders without readable metadata, as loadInventory does. */
    @NonNull
    public static List<GalleryInfo> readGalleryInfos(@NonNull List<GalleryRef> refs, long stallMillis)
            throws InterruptedException, java.util.concurrent.TimeoutException {
        long t0 = SystemClock.elapsedRealtime();
        java.util.concurrent.CompletionService<GalleryInfo> reads =
                new java.util.concurrent.ExecutorCompletionService<>(inventoryExecutor());
        List<java.util.concurrent.Future<GalleryInfo>> pending = new ArrayList<>(refs.size());
        for (GalleryRef ref : refs) {
            pending.add(reads.submit(() -> readGalleryInfo(ref)));
        }
        awaitAll(reads, pending, stallMillis, "inventory.infos", t0);
        List<GalleryInfo> infos = new ArrayList<>(pending.size());
        for (java.util.concurrent.Future<GalleryInfo> f : pending) {
            GalleryInfo info;
            try {
                info = f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                Log.w(TAG, "Skipping a gallery whose metadata could not be read", e);
                continue;
            }
            if (info != null) {
                infos.add(info);
            }
        }
        Log.i("SmbPerf", "inventory.infos n=" + refs.size() + " read=" + infos.size() + " "
                + (SystemClock.elapsedRealtime() - t0) + "ms thr=" + Thread.currentThread().getName());
        return infos;
    }

    @NonNull
    public static Map<String, Long> readMetadataMtimes(@NonNull List<GalleryRef> refs, long stallMillis)
            throws InterruptedException, java.util.concurrent.TimeoutException {
        long t0 = SystemClock.elapsedRealtime();
        java.util.concurrent.CompletionService<Long> checks =
                new java.util.concurrent.ExecutorCompletionService<>(inventoryExecutor());
        List<java.util.concurrent.Future<Long>> pending = new ArrayList<>(refs.size());
        for (GalleryRef ref : refs) {
            pending.add(checks.submit(() -> metadataMtime(ref)));
        }
        awaitAll(checks, pending, stallMillis, "inventory.mtimes", t0);
        Map<String, Long> mtimes = new HashMap<>();
        for (int i = 0; i < pending.size(); i++) {
            try {
                mtimes.put(refs.get(i).folderName, pending.get(i).get());
            } catch (java.util.concurrent.ExecutionException e) {
                Log.w(TAG, "Skipping a gallery whose metadata could not be checked", e);
            }
        }
        Log.i("SmbPerf", "inventory.mtimes n=" + refs.size() + " checked=" + mtimes.size() + " "
                + (SystemClock.elapsedRealtime() - t0) + "ms thr=" + Thread.currentThread().getName());
        return mtimes;
    }

    private static long metadataMtime(@NonNull GalleryRef ref) throws IOException {
        CIFSContext cifs = SmbConnection.buildContext();
        SmbFile galleryRoot = new SmbFile(SmbConnection.galleryRootUrl(), cifs);
        SmbFile metadata = new SmbFile(new SmbFile(galleryRoot, ref.folderName + "/"),
                SmbMetadata.METADATA_FILE);
        return metadata.exists() ? metadata.lastModified() : NetworkStorageInventory.NO_METADATA;
    }

    @NonNull
    public static List<GalleryCheck> checkGalleries(@NonNull List<GalleryRef> refs, long stallMillis,
                                                    @NonNull NetworkStorageInventory.CheckProgress progress)
            throws InterruptedException, java.util.concurrent.TimeoutException {
        long t0 = SystemClock.elapsedRealtime();
        java.util.concurrent.CompletionService<GalleryCheck> checks =
                new java.util.concurrent.ExecutorCompletionService<>(inventoryExecutor());
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<GalleryCheck>> pending = new ArrayList<>(refs.size());
        for (GalleryRef ref : refs) {
            pending.add(checks.submit(() -> {
                try {
                    return checkGallery(ref);
                } finally {
                    progress.onChecked(done.incrementAndGet(), refs.size());
                }
            }));
        }
        awaitAll(checks, pending, stallMillis, "inventory.checks", t0);
        List<GalleryCheck> out = new ArrayList<>(pending.size());
        for (java.util.concurrent.Future<GalleryCheck> f : pending) {
            try {
                out.add(f.get());
            } catch (java.util.concurrent.ExecutionException e) {
                Log.w(TAG, "Skipping a gallery whose files could not be checked", e);
            }
        }
        Log.i("SmbPerf", "inventory.checks n=" + refs.size() + " checked=" + out.size() + " "
                + (SystemClock.elapsedRealtime() - t0) + "ms thr=" + Thread.currentThread().getName());
        return out;
    }

    /** One listing of the folder, then its records: metadata.json, else .ehviewer. */
    @NonNull
    static GalleryCheck checkGallery(@NonNull GalleryRef ref) throws IOException {
        CIFSContext cifs = SmbConnection.buildContext();
        SmbFile folder = new SmbFile(new SmbFile(SmbConnection.galleryRootUrl(), cifs),
                ref.folderName + "/");
        Set<String> stored = SmbGalleryDirectory.storedNames(folder);
        GalleryInfo info = stored.contains(SmbMetadata.METADATA_FILE) ? readGalleryInfo(ref) : null;
        boolean recordMissing = info == null;
        int expected = info != null && info.pages > 0 ? info.pages : GalleryCheck.UNKNOWN_PAGES;
        if (info == null || expected == GalleryCheck.UNKNOWN_PAGES) {
            SpiderInfo header = SmbGalleryFiles.readSpiderInfoHeader(folder, SmbPaths.parseGid(ref.folderName));
            if (header != null) {
                if (info == null) {
                    info = recordFromHeader(header, ref.folderName);
                }
                if (expected == GalleryCheck.UNKNOWN_PAGES && header.pages > 0) {
                    expected = header.pages;
                }
            }
        }
        int missing = expected == GalleryCheck.UNKNOWN_PAGES
                ? 0 : expected - SmbGalleryLifecycle.countStoredPages(stored, expected);
        String title = info != null && info.title != null ? info.title : SmbPaths.parseTitle(ref.folderName);
        return new GalleryCheck(ref.folderName, title != null ? title : ref.folderName, info,
                expected, missing, recordMissing, !SmbGalleryFiles.hasCover(stored));
    }

    /** The gid, token and page count a folder without metadata.json still keeps in .ehviewer. */
    @NonNull
    private static GalleryInfo recordFromHeader(@NonNull SpiderInfo header, @NonNull String folderName) {
        GalleryInfo info = new GalleryInfo();
        info.gid = header.gid;
        info.token = header.token;
        info.title = SmbPaths.parseTitle(folderName);
        info.pages = header.pages;
        return info;
    }

    /** Drops the queued ones once none finishes for stallMillis; the running ones are never interrupted. */
    private static <T> void awaitAll(@NonNull java.util.concurrent.CompletionService<T> done,
                                     @NonNull List<java.util.concurrent.Future<T>> pending,
                                     long stallMillis, @NonNull String what, long t0)
            throws InterruptedException, java.util.concurrent.TimeoutException {
        try {
            for (int finished = 0; finished < pending.size(); finished++) {
                if (done.poll(stallMillis, java.util.concurrent.TimeUnit.MILLISECONDS) == null) {
                    Log.w("SmbPerf", what + " n=" + pending.size() + " done=" + finished
                            + " STALLED after " + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                            + Thread.currentThread().getName());
                    throw new java.util.concurrent.TimeoutException();
                }
            }
        } catch (InterruptedException | java.util.concurrent.TimeoutException e) {
            for (java.util.concurrent.Future<T> f : pending) {
                f.cancel(false);
            }
            throw e;
        }
    }

    /** By gid and title alone; worker thread, and the caller should cache the result. */
    @Nullable
    public static GalleryInfo readGalleryMetadata(@NonNull GalleryInfo hint) {
        if (!SmbConnection.isConfigured()) {
            return null;
        }
        try {
            SmbFile metadata = new SmbFile(SmbGalleryDirectory.resolveGalleryDir(hint), SmbMetadata.METADATA_FILE);
            if (!metadata.exists()) {
                return null;
            }
            String json;
            try (InputStream is = metadata.getInputStream()) {
                json = SmbGalleryFiles.readAll(is);
            }
            JSONObject object = JSONObject.parseObject(json);
            return object == null ? null : GalleryInfo.galleryInfoFromJson(object);
        } catch (Throwable e) {
            Log.w(TAG, "Failed to read metadata for gid=" + hint.gid, e);
            return null;
        }
    }

    /** jcifs reports directory names with a trailing slash; the gallery folder name has none. */
    @NonNull
    private static String trimTrailingSlash(@NonNull String name) {
        return name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
    }
}
