/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import androidx.annotation.NonNull;

import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** The super-resolution API of the homelab companion (#206). A client of its own: no E-Hentai cookies or proxy. */
final class CompanionClient {

    /** PNG or WebP: the companion looks at the bytes. */
    private static final MediaType PAGE = MediaType.parse("application/octet-stream");
    private static final int CONNECT_TIMEOUT_SECONDS = 3;
    private static final int TRANSFER_TIMEOUT_SECONDS = 30;
    /** Away from home nothing answers, and the first page waits for this long. */
    private static final int PRESENCE_TIMEOUT_SECONDS = 2;

    private final OkHttpClient mClient;

    CompanionClient() {
        this(Dns.SYSTEM);
    }

    /** Tests resolve a LAN address to their local fake. */
    CompanionClient(@NonNull Dns dns) {
        mClient = new OkHttpClient.Builder()
                .dns(dns)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TRANSFER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TRANSFER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
    }

    /**
     * The page upscaled {@code scale} times, as image bytes; throws {@link CompanionRefusal} when the companion
     * refuses and another IOException when it does not answer.
     */
    @NonNull
    byte[] upscale(@NonNull String baseUrl, @NonNull String password, @NonNull byte[] page, int scale,
                   @NonNull SrModel model) throws IOException {
        HttpUrl url = endpoint(baseUrl, "/v1/upscale").newBuilder()
                .addQueryParameter("scale", Integer.toString(scale))
                .addQueryParameter("model", model.value)
                .build();
        return call(mClient, new Request.Builder().url(url).post(RequestBody.create(PAGE, page)), password);
    }

    /** Whether the companion has the small model (#223); throws like {@link #upscale}. */
    boolean offersSmallModel(@NonNull String baseUrl, @NonNull String password) throws IOException {
        OkHttpClient quick = mClient.newBuilder()
                .connectTimeout(PRESENCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(PRESENCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
        byte[] info = call(quick, new Request.Builder().url(endpoint(baseUrl, "/v1/info")), password);
        try {
            JSONObject answer = JSONObject.parseObject(new String(info, StandardCharsets.UTF_8));
            if (answer == null || answer.getString("model") == null) {
                throw new IOException("not a companion");
            }
            JSONObject models = answer.getJSONObject("models");
            return models != null && models.containsKey(SrModel.SMALL.value);
        } catch (JSONException e) {
            // For example the login page of a hotel's Wi-Fi.
            throw new IOException("not a companion", e);
        }
    }

    @NonNull
    private static HttpUrl endpoint(@NonNull String baseUrl, @NonNull String path) throws IOException {
        HttpUrl url = HttpUrl.parse(baseUrl + path);
        if (url == null) {
            throw new IOException("not an http(s) URL");
        }
        return url;
    }

    @NonNull
    private static byte[] call(@NonNull OkHttpClient client, @NonNull Request.Builder request,
                               @NonNull String password) throws IOException {
        request.header("Authorization", "Bearer " + password);
        try (Response response = client.newCall(request.build()).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                throw new CompanionRefusal(response.code());
            }
            return body.bytes();
        }
    }

    /** Aborts the calls in flight, for a reader that is closing. */
    void cancelAll() {
        mClient.dispatcher().cancelAll();
    }
}
