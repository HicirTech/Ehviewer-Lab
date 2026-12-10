/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.smb;

import androidx.annotation.NonNull;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** For threads that get interrupted: jcifs then drops the connection all threads share (#216). */
final class SmbUninterrupted {

    interface Access<T, E extends Exception> {
        T run() throws E;
    }

    interface Action<E extends Exception> {
        void run() throws E;
    }

    private static final ExecutorService THREADS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "smb-uninterrupted");
        t.setDaemon(true);
        return t;
    });

    private SmbUninterrupted() {}

    /** Always waits for the result; an interrupt meanwhile is set again on the caller afterwards. */
    static <T, E extends Exception> T call(@NonNull Access<T, E> access) throws E {
        Callable<T> task = access::run;
        Future<T> result = THREADS.submit(task);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return result.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } catch (ExecutionException e) {
            throw SmbUninterrupted.<E>causeOf(e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static <E extends Exception> void run(@NonNull Action<E> action) throws E {
        SmbUninterrupted.<Void, E>call(() -> {
            action.run();
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> E causeOf(@NonNull ExecutionException e) {
        if (e.getCause() instanceof Error) {
            throw (Error) e.getCause();
        }
        return (E) e.getCause();
    }
}
