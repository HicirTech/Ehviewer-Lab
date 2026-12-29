/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Whether the companion can be reached (#224). It is asked once, and again after the device has changed its network or
 * a call got no answer. That also works from outside through a VPN, and needs no name of a Wi-Fi network.
 */
final class HomelabPresence {

    private static final String TAG = "HomelabPresence";

    enum State {
        /** Not asked since the network changed. */
        UNKNOWN,
        HERE,
        AWAY,
        /** It answers, but not to this password. */
        REFUSED
    }

    /** Asks the companion which models it has. */
    interface Probe {
        boolean offersSmallModel() throws IOException;
    }

    private final Probe mProbe;
    private final Supplier<Object> mNetwork;
    private final Runnable mOnRefused;
    private final Object mAsking = new Object();
    private volatile State mState = State.UNKNOWN;
    private volatile Object mAskedOn;
    private volatile boolean mSmallModel;

    /** {@code network} identifies the network in use; {@code onRefused} runs when the password turns out wrong. */
    HomelabPresence(@NonNull Probe probe, @NonNull Supplier<Object> network, @NonNull Runnable onRefused) {
        mProbe = probe;
        mNetwork = network;
        mOnRefused = onRefused;
    }

    /** What is known right now; never waits. */
    @NonNull
    State current() {
        return isAskedOn(mNetwork.get()) ? mState : State.UNKNOWN;
    }

    /** Asks when it is not known. Worker thread. */
    @NonNull
    State ask() {
        synchronized (mAsking) {
            Object network = mNetwork.get();
            if (mState == State.UNKNOWN || !isAskedOn(network)) {
                mState = probe();
                mAskedOn = network;
            }
            return mState;
        }
    }

    /** A call got no answer: ask again before the next one. */
    void lost() {
        mState = State.UNKNOWN;
    }

    /** False for a companion from before it had two models. */
    boolean offersSmallModel() {
        return mSmallModel;
    }

    private boolean isAskedOn(@Nullable Object network) {
        return Objects.equals(network, mAskedOn);
    }

    @NonNull
    private State probe() {
        try {
            mSmallModel = mProbe.offersSmallModel();
            return State.HERE;
        } catch (CompanionRefusal e) {
            if (e.isAboutThePassword()) {
                mOnRefused.run();
                return State.REFUSED;
            }
            // Busy or in trouble, but there.
            return State.HERE;
        } catch (IOException e) {
            Log.i(TAG, "The homelab does not answer: " + e.getMessage());
            return State.AWAY;
        }
    }
}
