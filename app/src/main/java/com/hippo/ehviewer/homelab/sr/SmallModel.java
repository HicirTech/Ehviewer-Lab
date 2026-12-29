/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.GLES31;
import android.opengl.GLUtils;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ArtCNN C4F16 as compute shaders (#208): doubles pages. It has a context of its own, apart from the reader's,
 * and every call must come from the thread that made it.
 */
final class SmallModel {

    static final int SCALE = 2;
    private static final int GROUP = 8;

    /** Reads a file of the model. */
    interface Files {
        @NonNull
        String read(@NonNull String name) throws IOException;
    }

    private final List<ShaderPass> mPasses;
    private final Map<String, Integer> mPrograms = new HashMap<>();
    private final Map<String, Integer> mTextures = new HashMap<>();
    private final int mFramebuffer;
    private final int mMaxSide;
    private int mWidth;
    private int mHeight;
    /** One band of the page and of the result, on their way to and from the card. */
    private Bitmap mPageBand;
    private Canvas mPageCanvas;
    private Bitmap mResultBand;
    private ByteBuffer mPixels;
    private final Paint mCopy = new Paint();

    /** Throws when this device has no OpenGL ES 3.1 or refuses a shader. */
    SmallModel(@NonNull Files files) throws IOException {
        mCopy.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        openContext();
        mPasses = ShaderPass.parse(files.read("passes.txt"));
        for (ShaderPass pass : mPasses) {
            mPrograms.put(pass.shader, compile(pass.shader, files.read(pass.shader)));
        }
        int[] value = new int[1];
        GLES20.glGenFramebuffers(1, value, 0);
        mFramebuffer = value[0];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, value, 0);
        mMaxSide = value[0];
    }

    /** What the driver calls the graphics chip. */
    @NonNull
    String renderer() {
        return String.valueOf(GLES20.glGetString(GLES20.GL_RENDERER));
    }

    /** The page at twice its size; ARGB_8888 in, ARGB_8888 out. */
    @NonNull
    Bitmap run(@NonNull Bitmap page) throws IOException {
        int width = page.getWidth();
        int height = page.getHeight();
        if (width * SCALE > mMaxSide) {
            throw new IOException("a page " + width + " wide is too large for the graphics chip");
        }
        allocate(width, Band.heightFor(height));
        Bitmap result = Bitmap.createBitmap(width * SCALE, height * SCALE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        for (Band band : Band.cut(height)) {
            upload(page, band.top);
            for (ShaderPass pass : mPasses) {
                dispatch(pass);
            }
            download();
            Rect rows = new Rect(0, (band.from - band.top) * SCALE, width * SCALE, (band.to - band.top) * SCALE);
            Rect target = new Rect(0, band.from * SCALE, width * SCALE, band.to * SCALE);
            canvas.drawBitmap(mResultBand, rows, target, mCopy);
        }
        checkError("run");
        result.setHasAlpha(page.hasAlpha());
        return result;
    }

    private void upload(@NonNull Bitmap page, int top) {
        mPageCanvas.drawBitmap(page, 0, -top, mCopy);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture(ShaderPass.PAGE));
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, mPageBand);
    }

    private void download() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFramebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D,
                texture(ShaderPass.RESULT), 0);
        mPixels.rewind();
        GLES20.glReadPixels(0, 0, mWidth * SCALE, mHeight * SCALE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, mPixels);
        mPixels.rewind();
        mResultBand.copyPixelsFromBuffer(mPixels);
    }

    /** Frees what depends on the page's size; the shaders stay. */
    void trim() {
        deleteTextures();
        mPixels = null;
        mPageBand = null;
        mPageCanvas = null;
        mResultBand = null;
    }

    private static void openContext() throws IOException {
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IOException("no EGL display");
        }
        int[] wanted = {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new IOException("no EGL config");
        }
        EGLContext context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        EGLSurface surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new IOException("no OpenGL ES 3 context");
        }
        int[] major = new int[1];
        int[] minor = new int[1];
        GLES20.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0);
        GLES20.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0);
        if (major[0] < 3 || major[0] == 3 && minor[0] < 1) {
            throw new IOException("OpenGL ES " + major[0] + "." + minor[0] + ", needs 3.1");
        }
    }

    private static int compile(@NonNull String name, @NonNull String source) throws IOException {
        int shader = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(shader);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            throw new IOException(name + " does not compile: " + GLES20.glGetShaderInfoLog(shader)
                    + GLES20.glGetProgramInfoLog(program));
        }
        return program;
    }

    private void dispatch(@NonNull ShaderPass pass) {
        GLES20.glUseProgram(mPrograms.get(pass.shader));
        for (int i = 0; i < pass.inputs.size(); i++) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture(pass.inputs.get(i)));
        }
        boolean last = pass.outputs.contains(ShaderPass.RESULT);
        for (int i = 0; i < pass.outputs.size(); i++) {
            GLES31.glBindImageTexture(i, texture(pass.outputs.get(i)), 0, false, 0, GLES31.GL_WRITE_ONLY,
                    last ? GLES30.GL_RGBA8 : GLES30.GL_RGBA16F);
        }
        int scale = last ? SCALE : 1;
        GLES31.glDispatchCompute(groups(mWidth * scale), groups(mHeight * scale), 1);
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT | GLES31.GL_FRAMEBUFFER_BARRIER_BIT);
    }

    private static int groups(int size) {
        return (size + GROUP - 1) / GROUP;
    }

    private void allocate(int width, int height) throws IOException {
        if (width == mWidth && height == mHeight) {
            return;
        }
        deleteTextures();
        createTexture(ShaderPass.PAGE, GLES30.GL_RGBA8, width, height);
        for (ShaderPass pass : mPasses) {
            for (String output : pass.outputs) {
                if (mTextures.containsKey(output)) {
                    continue;
                }
                if (output.equals(ShaderPass.RESULT)) {
                    createTexture(output, GLES30.GL_RGBA8, width * SCALE, height * SCALE);
                } else {
                    createTexture(output, GLES30.GL_RGBA16F, width, height);
                }
            }
        }
        checkError("textures of " + width + "x" + height);
        mPageBand = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        mPageCanvas = new Canvas(mPageBand);
        mResultBand = Bitmap.createBitmap(width * SCALE, height * SCALE, Bitmap.Config.ARGB_8888);
        mPixels = ByteBuffer.allocateDirect(mResultBand.getByteCount()).order(ByteOrder.nativeOrder());
        mWidth = width;
        mHeight = height;
    }

    private void createTexture(@NonNull String name, int format, int width, int height) {
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        mTextures.put(name, id[0]);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, format, width, height);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void deleteTextures() {
        for (int id : mTextures.values()) {
            GLES20.glDeleteTextures(1, new int[]{id}, 0);
        }
        mTextures.clear();
        mWidth = 0;
        mHeight = 0;
    }

    private int texture(@NonNull String name) {
        return mTextures.get(name);
    }

    private static void checkError(@NonNull String what) throws IOException {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            throw new IOException("OpenGL error 0x" + Integer.toHexString(error) + " at " + what);
        }
    }
}
