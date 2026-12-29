/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import java.io.IOException;
import java.net.HttpURLConnection;

/** The companion answered, but with an error. */
final class CompanionRefusal extends IOException {

    private final int mStatus;

    CompanionRefusal(int status) {
        super("companion answered " + status);
        mStatus = status;
    }

    boolean isAboutThePassword() {
        return mStatus == HttpURLConnection.HTTP_UNAUTHORIZED;
    }
}
