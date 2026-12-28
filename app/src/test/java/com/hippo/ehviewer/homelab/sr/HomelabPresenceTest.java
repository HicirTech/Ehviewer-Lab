/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.homelab.sr.HomelabPresence.State;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.net.SocketTimeoutException;

/** The homelab is asked once per network, and again after a call got no answer (#224). */
@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class HomelabPresenceTest {

    private int mAsked;
    private int mRefusals;
    private IOException mFailure;
    private boolean mSmall = true;
    private Object mNetwork = "home";

    private final HomelabPresence mPresence = new HomelabPresence(() -> {
        mAsked++;
        if (mFailure != null) {
            throw mFailure;
        }
        return mSmall;
    }, () -> mNetwork, () -> mRefusals++);

    @Test
    public void anAnswerCountsUntilTheNetworkChanges() {
        assertEquals(State.UNKNOWN, mPresence.current());

        assertEquals(State.HERE, mPresence.ask());
        assertEquals(State.HERE, mPresence.ask());
        assertEquals(State.HERE, mPresence.current());
        assertTrue(mPresence.offersSmallModel());
        assertEquals(1, mAsked);

        mNetwork = "mobile data";
        mFailure = new SocketTimeoutException("no answer");
        assertEquals(State.UNKNOWN, mPresence.current());
        assertEquals(State.AWAY, mPresence.ask());
        assertEquals(State.AWAY, mPresence.ask());
        assertEquals(2, mAsked);

        mNetwork = "home";
        mFailure = null;
        assertEquals(State.HERE, mPresence.ask());
    }

    @Test
    public void noNetworkIsOneToo() {
        mNetwork = null;
        mFailure = new IOException("no route");

        assertEquals(State.AWAY, mPresence.ask());
        assertEquals(State.AWAY, mPresence.ask());
        assertEquals(1, mAsked);
    }

    @Test
    public void itIsAskedAgainAfterACallWithoutAnAnswer() {
        mPresence.ask();

        mPresence.lost();
        assertEquals(State.UNKNOWN, mPresence.current());
        mPresence.ask();

        assertEquals(2, mAsked);
    }

    @Test
    public void onlyTheWrongPasswordIsARefusal() {
        mFailure = new CompanionRefusal(503);
        assertEquals("busy, but there", State.HERE, mPresence.ask());
        assertEquals(0, mRefusals);

        mPresence.lost();
        mFailure = new CompanionRefusal(401);
        assertEquals(State.REFUSED, mPresence.ask());
        assertEquals(State.REFUSED, mPresence.ask());
        assertEquals("said once", 1, mRefusals);
    }

    @Test
    public void aCompanionFromBeforeHasNoSmallModel() {
        mSmall = false;

        assertEquals(State.HERE, mPresence.ask());
        assertFalse(mPresence.offersSmallModel());
    }
}
