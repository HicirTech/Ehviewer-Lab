package com.hippo.ehviewer.smb;

import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.spider.SpiderDen;
import com.hippo.ehviewer.spider.SpiderInfo;
import com.hippo.streampipe.InputStreamPipe;
import com.hippo.streampipe.OutputStreamPipe;
import com.hippo.lib.yorozuya.IOUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import jcifs.smb.SmbFile;

/** Local bytes are decode shims that die with their pipe; the share is the only durable copy. */
public final class SmbGalleryFiles {

    private static final String TAG = "SmbStorage";

    private static final String SPIDER_INFO_FILE = ".ehviewer";

    /** The cover's file name before its image extension. */
    static final String COVER_NAME = "cover";

    /** jcifs sizes each SMB2 request from the caller's buffer, so this size sets throughput. */
    static final int SMB_IO_BUFFER = 256 * 1024;

    /** SpiderQueen re-reads each page it writes; a one-shot echo serves that read from memory. */
    private static final int ECHO_MAX_BYTES = 32 * 1024 * 1024;
    private static final java.util.LinkedHashMap<String, byte[]> RECENT_WRITES =
            new java.util.LinkedHashMap<>(8, 0.75f, false);
    private static int sEchoBytes;

    private static void rememberWrite(long gid, int index, @NonNull byte[] bytes) {
        synchronized (RECENT_WRITES) {
            byte[] previous = RECENT_WRITES.put(gid + ":" + index, bytes);
            if (previous != null) {
                sEchoBytes -= previous.length;
            }
            sEchoBytes += bytes.length;
            java.util.Iterator<java.util.Map.Entry<String, byte[]>> it =
                    RECENT_WRITES.entrySet().iterator();
            while (sEchoBytes > ECHO_MAX_BYTES && it.hasNext()) {
                sEchoBytes -= it.next().getValue().length;
                it.remove();
            }
        }
    }

    @Nullable
    private static byte[] consumeWrite(long gid, int index) {
        synchronized (RECENT_WRITES) {
            byte[] bytes = RECENT_WRITES.remove(gid + ":" + index);
            if (bytes != null) {
                sEchoBytes -= bytes.length;
            }
            return bytes;
        }
    }

    private SmbGalleryFiles() {}

    /** Temp-then-rename: truncate-opening .ehviewer is ACCESS_DENIED on the reference NAS. */
    @Nullable
    public static OutputStream openSpiderInfoOutputStream(@NonNull GalleryInfo info) {
        try {
            SmbFile dir = SmbGalleryDirectory.getGalleryDir(info);
            final SmbFile target = new SmbFile(dir, SPIDER_INFO_FILE);
            final SmbFile temp = new SmbFile(dir, SPIDER_INFO_FILE + ".tmp");
            final OutputStream out = new java.io.BufferedOutputStream(
                    temp.getOutputStream(), SMB_IO_BUFFER);
            return new OutputStream() {
                private boolean closed;

                @Override
                public void write(int b) throws IOException {
                    out.write(b);
                }

                @Override
                public void write(@NonNull byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                }

                @Override
                public void flush() throws IOException {
                    SmbUninterrupted.run(out::flush);
                }

                @Override
                public void close() throws IOException {
                    if (closed) {
                        return;
                    }
                    closed = true;
                    SmbUninterrupted.run(this::publish);
                }

                private void publish() throws IOException {
                    out.close();
                    long tPub = SystemClock.elapsedRealtime();
                    try {
                        temp.renameTo(target, true);
                        Log.i("SmbPerf", "spiderInfo.publish gid=" + info.gid + " " + (SystemClock.elapsedRealtime() - tPub) + "ms");
                    } catch (Throwable e) {
                        Log.e(TAG, "Failed to publish SMB spider_info gid=" + info.gid, e);
                        try {
                            temp.delete();
                        } catch (Throwable ignored) {
                            // Best effort; a stale temp file is harmless.
                        }
                        throw new IOException("Failed to publish spider info", e);
                    }
                }
            };
        } catch (Throwable e) {
            Log.e(TAG, "Failed to open SMB spider_info output gid=" + info.gid, e);
            return null;
        }
    }

    /** Without pTokens; null when missing, unreadable or another gallery's. */
    @Nullable
    public static SpiderInfo readSpiderInfoHeader(@NonNull GalleryInfo info) {
        return readHeader(openSpiderInfoInputStream(info), info.gid);
    }

    /** As above, for a folder already in hand. */
    @Nullable
    static SpiderInfo readSpiderInfoHeader(@NonNull SmbFile galleryDir, long gid) {
        return readHeader(openSpiderInfoInputStream(galleryDir, gid), gid);
    }

    @Nullable
    private static SpiderInfo readHeader(@Nullable InputStream is, long gid) {
        try {
            SpiderInfo header = SpiderInfo.readHeader(is);
            return header != null && header.gid == gid ? header : null;
        } finally {
            IOUtils.closeQuietly(is);
        }
    }

    @Nullable
    public static InputStream openSpiderInfoInputStream(@NonNull GalleryInfo info) {
        try {
            return openSpiderInfoInputStream(SmbGalleryDirectory.resolveGalleryDir(info), info.gid);
        } catch (Throwable e) {
            Log.i("SmbPerf", "spiderInfo.read gid=" + info.gid + " FAILED: " + e);
            return null;
        }
    }

    @Nullable
    private static InputStream openSpiderInfoInputStream(@NonNull SmbFile galleryDir, long gid) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            SmbFile file = new SmbFile(galleryDir, SPIDER_INFO_FILE);
            if (!file.exists()) {
                Log.i("SmbPerf", "spiderInfo.read gid=" + gid + " missing " + (SystemClock.elapsedRealtime() - t0) + "ms");
                return null;
            }
            // SpiderInfo.read() parses byte by byte; unbuffered, each byte is an SMB round trip.
            InputStream in = new java.io.BufferedInputStream(file.getInputStream(), 64 * 1024);
            Log.i("SmbPerf", "spiderInfo.read gid=" + gid + " " + (SystemClock.elapsedRealtime() - t0) + "ms");
            return in;
        } catch (Throwable e) {
            Log.i("SmbPerf", "spiderInfo.read gid=" + gid + " FAILED " + (SystemClock.elapsedRealtime() - t0) + "ms: " + e);
            return null;
        }
    }

    static boolean hasCover(@NonNull Set<String> names) {
        for (String extension : com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
            if (names.contains(COVER_NAME + extension)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static SmbFile findSmbImageFile(@NonNull GalleryInfo info, int index) throws IOException {
        Set<String> names = SmbGalleryDirectory.galleryFilenames(info);
        for (String extension : com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
            String filename = SpiderDen.generateImageFilename(index, extension);
            if (names.contains(filename)) {
                return new SmbFile(SmbGalleryDirectory.resolveGalleryDir(info), filename);
            }
        }
        return null;
    }

    /** Drops every echo of this gallery — deletion must not leave bytes to serve. */
    static void forgetGallery(long gid) {
        String prefix = gid + ":";
        synchronized (RECENT_WRITES) {
            java.util.Iterator<java.util.Map.Entry<String, byte[]>> it =
                    RECENT_WRITES.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, byte[]> e = it.next();
                if (e.getKey().startsWith(prefix)) {
                    sEchoBytes -= e.getValue().length;
                    it.remove();
                }
            }
        }
    }

    /** Failed-download cleanup: SpiderQueen rejects a text error page only after storing it. */
    public static boolean deleteImage(@NonNull GalleryInfo info, int index) {
        consumeWrite(info.gid, index);
        try {
            // Every extension: a format-changing re-publish leaves two names for one page.
            Set<String> names = SmbGalleryDirectory.galleryFilenames(info);
            boolean deleted = false;
            for (String extension : com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
                String filename = SpiderDen.generateImageFilename(index, extension);
                if (names.contains(filename)) {
                    new SmbFile(SmbGalleryDirectory.resolveGalleryDir(info), filename).delete();
                    deleted = true;
                }
            }
            if (deleted) {
                // Deletion is rare; re-listing on the next read beats patching the cache.
                SmbGalleryDirectory.invalidateListing(info.gid);
            }
            return deleted;
        } catch (Throwable e) {
            SmbGalleryDirectory.invalidateListing(info.gid);
            Log.e(TAG, "Failed to delete page gid=" + info.gid + ", index=" + index, e);
            return false;
        }
    }

    @Nullable
    static SmbFile findSmbImageFileForPreview(@NonNull GalleryInfo info, int index) {
        try {
            return findSmbImageFile(info, index);
        } catch (IOException e) {
            return null;
        }
    }

    /** Probes exists() per extension: a listing measured slower on this cold-cache path. */
    @Nullable
    private static SmbFile findSmbCoverFile(@NonNull GalleryInfo info) throws IOException {
        long t0 = SystemClock.elapsedRealtime();
        SmbFile galleryDir = SmbGalleryDirectory.resolveGalleryDir(info);
        int probes = 0;
        for (String extension : com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
            SmbFile file = new SmbFile(galleryDir, COVER_NAME + extension);
            probes++;
            if (file.exists()) {
                Log.i("SmbPerf", "cover.find gid=" + info.gid + " probes=" + probes
                        + " hit=" + extension + " " + (SystemClock.elapsedRealtime() - t0)
                        + "ms thr=" + Thread.currentThread().getName());
                return file;
            }
        }
        Log.i("SmbPerf", "cover.find gid=" + info.gid + " MISSING "
                + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                + Thread.currentThread().getName());
        return null;
    }

    @Nullable
    static byte[] readCoverBytes(@NonNull GalleryInfo info) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            SmbFile file = findSmbCoverFile(info);
            if (file == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = new java.io.BufferedInputStream(
                    file.getInputStream(), SMB_IO_BUFFER)) {
                IOUtils.copy(in, out);
            }
            byte[] bytes = out.toByteArray();
            Log.i("SmbPerf", "cover.fetch gid=" + info.gid + " bytes=" + bytes.length
                    + " " + (SystemClock.elapsedRealtime() - t0) + "ms thr="
                    + Thread.currentThread().getName());
            return bytes.length > 0 ? bytes : null;
        } catch (Throwable e) {
            Log.w(TAG, "Failed to read cover bytes gid=" + info.gid, e);
            return null;
        }
    }

    /** Cover as a decode shim: the native decoder needs a real fd, so stage to a temp file. */
    @Nullable
    public static InputStreamPipe openSmbCoverInputStreamPipe(@NonNull GalleryInfo info) {
        try {
            final SmbFile file = findSmbCoverFile(info);
            if (file == null) {
                return null;
            }
            return new InputStreamPipe() {
                private java.io.FileInputStream fis;
                private java.io.File tempFile;

                @Override public void obtain() {}

                @Override public void release() {}

                @Override
                public InputStream open() throws IOException {
                    if (fis != null) {
                        throw new IllegalStateException("Please close it first");
                    }
                    java.io.File dir = SmbShims.dir();
                    tempFile = java.io.File.createTempFile("smb_cover_", null, dir);
                    InputStream remote = null;
                    OutputStream local = null;
                    long tCopy = SystemClock.elapsedRealtime();
                    try {
                        remote = new java.io.BufferedInputStream(file.getInputStream(), SMB_IO_BUFFER);
                        local = new java.io.FileOutputStream(tempFile);
                        IOUtils.copy(remote, local);
                    } finally {
                        IOUtils.closeQuietly(remote);
                        IOUtils.closeQuietly(local);
                    }
                    Log.i("SmbPerf", "cover.read gid=" + info.gid + " bytes=" + tempFile.length()
                            + " " + (SystemClock.elapsedRealtime() - tCopy) + "ms thr="
                            + Thread.currentThread().getName());
                    fis = new java.io.FileInputStream(tempFile);
                    return fis;
                }

                @Override
                public void close() {
                    IOUtils.closeQuietly(fis);
                    fis = null;
                    if (tempFile != null) {
                        //noinspection ResultOfMethodCallIgnored
                        tempFile.delete();
                        tempFile = null;
                    }
                }
            };
        } catch (Throwable e) {
            Log.e(TAG, "Failed to open SMB cover pipe gid=" + info.gid, e);
            return null;
        }
    }

    public static boolean containImage(@NonNull GalleryInfo info, int index) {
        Set<String> names = SmbGalleryDirectory.galleryFilenames(info);
        for (String extension : com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
            if (names.contains(SpiderDen.generateImageFilename(index, extension))) {
                return true;
            }
        }
        return false;
    }

    /** Publishes on close(), replacing any existing file. */
    @NonNull
    static OutputStream openAtomicOutputStream(@NonNull SmbFile dir, @NonNull String name,
                                               long gid) throws IOException {
        final SmbFile temp = new SmbFile(dir, SmbTempFiles.nameFor(name));
        final OutputStream out =
                new java.io.BufferedOutputStream(temp.getOutputStream(), SMB_IO_BUFFER);
        return new OutputStream() {
            private boolean closed;

            @Override
            public void write(int b) throws IOException {
                out.write(b);
            }

            @Override
            public void write(@NonNull byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }

            @Override
            public void close() throws IOException {
                if (closed) {
                    return;
                }
                closed = true;
                out.close();
                publish(temp, dir, name, gid);
            }
        };
    }

    /** A failed write throws before the rename, so the name never holds part of a file. */
    private static void writeAtomically(@NonNull SmbFile dir, @NonNull String name, long gid,
                                        @NonNull byte[] bytes) throws IOException {
        SmbFile temp = new SmbFile(dir, SmbTempFiles.nameFor(name));
        SmbUninterrupted.run(() -> {
            try (OutputStream out = temp.getOutputStream()) {
                out.write(bytes);
            }
        });
        if (Thread.currentThread().isInterrupted()) {
            // SpiderQueen would delete the page, and a resumed download may already count on it.
            SmbUninterrupted.run(() -> SmbTempFiles.delete(temp));
            throw new InterruptedIOException("Paused before storing " + name);
        }
        SmbUninterrupted.run(() -> publish(temp, dir, name, gid));
    }

    private static void publish(@NonNull SmbFile temp, @NonNull SmbFile dir, @NonNull String name,
                                long gid) throws IOException {
        try {
            temp.renameTo(new SmbFile(dir, name), true);
            // Patched, not re-listed: this runs once per page.
            SmbGalleryDirectory.noteWritten(gid, name);
        } catch (Throwable e) {
            // Uncertain what the folder holds now — forget, do not guess.
            SmbGalleryDirectory.invalidateListing(gid);
            try {
                temp.delete();
            } catch (Throwable ignored) {
                // Stale temporaries are skipped by readers and swept later.
            }
            throw new IOException("Failed to publish " + name, e);
        }
    }

    @Nullable
    public static OutputStreamPipe openSmbOutputStreamPipe(@NonNull GalleryInfo info, int index, @Nullable String extension) {
        try {
            String ext = extension;
            if (TextUtils.isEmpty(ext)) {
                ext = com.hippo.ehviewer.gallery.GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[0];
            }
            if (!ext.startsWith(".")) {
                ext = "." + ext;
            }
            final SmbFile finalGalleryDir = SmbGalleryDirectory.getGalleryDir(info);
            final String finalName = SpiderDen.generateImageFilename(index, ext);
            return new OutputStreamPipe() {
                @Override
                public void obtain() {
                }

                @Override
                public void release() {
                }

                @Override
                public OutputStream open() {
                    // In memory until flush(): SpiderQueen times out a download that waits for the share.
                    return new ByteArrayOutputStream() {
                        @Override
                        public void flush() throws IOException {
                            // A pause makes SpiderQueen flush the part it has.
                            if (Thread.currentThread().isInterrupted()) {
                                throw new InterruptedIOException("Paused before the end of " + finalName);
                            }
                            byte[] page = toByteArray();
                            writeAtomically(finalGalleryDir, finalName, info.gid, page);
                            rememberWrite(info.gid, index, page);
                        }
                    };
                }

                @Override
                public void close() {
                }
            };
        } catch (Throwable e) {
            Log.e(TAG, "Failed to open SMB output pipe gid=" + info.gid + ", index=" + index, e);
            return null;
        }
    }

    @Nullable
    public static InputStreamPipe openSmbInputStreamPipe(@NonNull GalleryInfo info, int index) {
        final byte[] echo = consumeWrite(info.gid, index);
        if (echo != null) {
            Log.i("SmbPerf", "echo idx=" + index + " gid=" + info.gid + " bytes=" + echo.length);
            return new InputStreamPipe() {
                @Override public void obtain() {}

                @Override public void release() {}

                @Override
                public InputStream open() {
                    return new java.io.ByteArrayInputStream(echo);
                }

                @Override public void close() {}
            };
        }
        try {
            final SmbFile file = findSmbImageFile(info, index);
            if (file == null) {
                return null;
            }
            return new InputStreamPipe() {
                private java.io.FileInputStream fis;
                private java.io.File tempFile;

                @Override
                public void obtain() {
                }

                @Override
                public void release() {
                }

                @Override
                public InputStream open() throws IOException {
                    if (fis != null) {
                        throw new IllegalStateException("Please close it first");
                    }
                    SmbUninterrupted.run(this::materialize);
                    fis = new java.io.FileInputStream(tempFile);
                    return fis;
                }

                private void materialize() throws IOException {
                    java.io.File dir = SmbShims.dir();
                    tempFile = java.io.File.createTempFile("smb_img_", null, dir);
                    InputStream remote = null;
                    OutputStream local = null;
                    long t0 = SystemClock.elapsedRealtime();
                    long tOpen;
                    try {
                        remote = new java.io.BufferedInputStream(file.getInputStream(), SMB_IO_BUFFER);
                        tOpen = SystemClock.elapsedRealtime();
                        local = new java.io.FileOutputStream(tempFile);
                        IOUtils.copy(remote, local);
                    } finally {
                        IOUtils.closeQuietly(remote);
                        IOUtils.closeQuietly(local);
                    }
                    Log.i("SmbPerf", "materialize idx=" + index + " bytes=" + tempFile.length()
                            + " open=" + (tOpen - t0) + "ms copy=" + (SystemClock.elapsedRealtime() - tOpen) + "ms thr=" + Thread.currentThread().getName());
                }

                @Override
                public void close() {
                    IOUtils.closeQuietly(fis);
                    fis = null;
                    if (tempFile != null) {
                        //noinspection ResultOfMethodCallIgnored
                        tempFile.delete();
                        tempFile = null;
                    }
                }
            };
        } catch (Throwable e) {
            Log.e(TAG, "Failed to open SMB input pipe gid=" + info.gid + ", index=" + index, e);
            return null;
        }
    }

    /** Whole stream as UTF-8, byte-exact. */
    static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[SMB_IO_BUFFER];
        int read;
        while ((read = is.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8.name());
    }
}
