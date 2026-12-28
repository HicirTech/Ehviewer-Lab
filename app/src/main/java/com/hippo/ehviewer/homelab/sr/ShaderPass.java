/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** One compute shader of the small model and the textures it reads and writes, from the model's passes.txt (#208). */
final class ShaderPass {

    static final String PAGE = "page";
    static final String RESULT = "result";

    @NonNull final String shader;
    @NonNull final List<String> inputs;
    @NonNull final List<String> outputs;

    private ShaderPass(@NonNull String shader, @NonNull List<String> inputs, @NonNull List<String> outputs) {
        this.shader = shader;
        this.inputs = inputs;
        this.outputs = outputs;
    }

    /** Lines of {@code shader | inputs | outputs}; a line that starts with # is a comment. */
    @NonNull
    static List<ShaderPass> parse(@NonNull String text) {
        List<ShaderPass> passes = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\\|");
            passes.add(new ShaderPass(parts[0].trim(), names(parts[1]), names(parts[2])));
        }
        return passes;
    }

    @NonNull
    private static List<String> names(@NonNull String part) {
        return Collections.unmodifiableList(Arrays.asList(part.trim().split(" ")));
    }
}
