// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Effective test classpath from the most recent Maven Vernac test compilation. */
public record MavenScenarioClasspath(List<String> entries) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public MavenScenarioClasspath {
        entries = List.copyOf(entries);
    }

    private static Path file(Path root) {
        return root.resolve("target/vernac-scenario-classpath.json");
    }

    public void write(Path root) throws IOException {
        var path = file(root);
        Files.createDirectories(path.getParent());
        var temp = Files.createTempFile(path.getParent(), ".vernac-classpath-", ".json");
        try {
            Files.write(temp, JSON.writeValueAsBytes(this));
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static List<Path> read(Path root) throws IOException {
        var path = file(root);
        try {
            var snapshot = JSON.readValue(Files.readAllBytes(path), MavenScenarioClasspath.class);
            return snapshot.entries().stream().map(Path::of).toList();
        } catch (java.nio.file.NoSuchFileException absent) {
            return List.of();
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
            throw new IOException("Invalid Maven scenario classpath snapshot. Rerun Maven test-compile.", invalid);
        }
    }
}
