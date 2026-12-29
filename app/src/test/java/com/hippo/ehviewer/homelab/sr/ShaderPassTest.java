/*
 * Copyright 2026 Ehviewer SMB Saver fork
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.hippo.ehviewer.homelab.sr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The files of the small model that go into the app fit together (#208). */
public class ShaderPassTest {

    private static final Path MODEL = Paths.get("../companion/sr/shaders/artcnn");

    private static String read(String name) throws IOException {
        return new String(Files.readAllBytes(MODEL.resolve(name)), StandardCharsets.UTF_8);
    }

    @Test
    public void aLineNamesTheShaderAndItsTextures() {
        List<ShaderPass> passes = ShaderPass.parse("# comment\n1.comp | page a0 | b0 b1\n\n");

        assertEquals(1, passes.size());
        assertEquals("1.comp", passes.get(0).shader);
        assertEquals(Arrays.asList("page", "a0"), passes.get(0).inputs);
        assertEquals(Arrays.asList("b0", "b1"), passes.get(0).outputs);
    }

    @Test
    public void everyPassReadsOnlyWhatWasWrittenBeforeAndTheLastOneWritesTheResult() throws IOException {
        List<ShaderPass> passes = ShaderPass.parse(read("passes.txt"));
        Set<String> written = new HashSet<>();
        written.add(ShaderPass.PAGE);

        for (ShaderPass pass : passes) {
            String source = read(pass.shader);
            assertTrue(pass.shader, written.containsAll(pass.inputs));
            assertEquals(pass.shader, pass.inputs.size(), source.split("uniform mediump sampler2D", -1).length - 1);
            assertEquals(pass.shader, pass.outputs.size(), source.split("writeonly uniform", -1).length - 1);
            // OpenGL ES 3.1 promises no more than this.
            assertTrue(pass.shader, pass.inputs.size() <= 16 && pass.outputs.size() <= 4);
            written.addAll(pass.outputs);
        }

        assertTrue(written.contains(ShaderPass.RESULT));
        assertEquals(ShaderPass.RESULT, passes.get(passes.size() - 1).outputs.get(0));
    }

    @Test
    public void theModelsLicenceShipsWithIt() throws IOException {
        assertTrue(read("LICENSE").startsWith("MIT License"));
    }
}
