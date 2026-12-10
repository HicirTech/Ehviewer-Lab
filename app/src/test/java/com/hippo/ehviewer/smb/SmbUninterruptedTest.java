package com.hippo.ehviewer.smb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;

/** An interrupt neither reaches a request nor gets lost (#216). */
public class SmbUninterruptedTest {

    @After
    public void tearDown() {
        Thread.interrupted();
    }

    @Test(timeout = 10_000)
    public void anInterruptDuringTheAccessReachesOnlyTheCaller() {
        Thread caller = Thread.currentThread();
        boolean reached = SmbUninterrupted.call(() -> {
            caller.interrupt();
            while (caller.isInterrupted()) {
                Thread.yield();
            }
            return Thread.currentThread().isInterrupted();
        });
        assertFalse("the interrupt reached the request", reached);
        assertTrue("the interrupt got lost", caller.isInterrupted());
    }

    @Test
    public void aCallerInterruptedBeforehandStillGetsTheResult() {
        Thread.currentThread().interrupt();
        assertEquals("page", SmbUninterrupted.call(() -> "page"));
        assertTrue("the interrupt got lost", Thread.currentThread().isInterrupted());
    }

    @Test
    public void theAccessFailsAsItWouldOnTheCaller() {
        IOException refused = new IOException("refused");
        assertSame(refused, assertThrows(IOException.class, () -> SmbUninterrupted.run(() -> {
            throw refused;
        })));
        IllegalStateException closed = new IllegalStateException("closed");
        assertSame(closed, assertThrows(IllegalStateException.class, () -> SmbUninterrupted.run(() -> {
            throw closed;
        })));
        OutOfMemoryError full = new OutOfMemoryError("full");
        assertSame(full, assertThrows(OutOfMemoryError.class, () -> SmbUninterrupted.run(() -> {
            throw full;
        })));
    }
}
