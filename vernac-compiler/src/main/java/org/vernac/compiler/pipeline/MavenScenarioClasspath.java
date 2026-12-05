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
public record MavenScenarioClasspath(List<String> entries, List<String> outputDirectories, String mainSourceDirectory,
                                     String testSourceDirectory, String generatedSourceDirectory, String generatedTestSourceDirectory) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public MavenScenarioClasspath {
        entries = List.copyOf(entries);
        outputDirectories = outputDirectories == null ? List.of() : List.copyOf(outputDirectories);
    }

    public MavenScenarioClasspath(List<String> entries, List<String> outputDirectories) {
        this(entries, outputDirectories, null, null);
    }

    public MavenScenarioClasspath(List<String> entries, List<String> outputDirectories,
                                  String mainSourceDirectory, String testSourceDirectory) {
        this(entries, outputDirectories, mainSourceDirectory, testSourceDirectory, null, null);
    }

    public Path generatedSources(Path root) {
        return root.resolve(generatedSourceDirectory == null ? "target/generated-sources/vernac" : generatedSourceDirectory).normalize();
    }

    public Path generatedTests(Path root) {
        return root.resolve(generatedTestSourceDirectory == null ? "target/generated-test-sources/vernac" : generatedTestSourceDirectory).normalize();
    }

    public record SourceRoots(Path main, Path tests) { }

    public SourceRoots sourceRoots(Path root) throws IOException {
        var main = root.resolve(mainSourceDirectory == null ? "src/main/vernac" : mainSourceDirectory).normalize();
        var tests = root.resolve(testSourceDirectory == null ? "src/test/vernac" : testSourceDirectory).normalize();
        if (!main.startsWith(root) || !tests.startsWith(root) || main.startsWith(tests) || tests.startsWith(main))
            throw new IOException("Vernac scenario source roots must be distinct, non-overlapping directories inside " + root);
        for (var directory : List.of(main, tests)) {
            for (var candidate = directory; !candidate.equals(root); candidate = candidate.getParent()) {
                if (Files.isSymbolicLink(candidate))
                    throw new IOException("Vernac scenario source root traverses a symbolic link: " + candidate);
            }
        }
        return new SourceRoots(main, tests);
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

    public static MavenScenarioClasspath read(Path root) throws IOException {
        var path = file(root);
        try {
            var snapshot = JSON.readValue(Files.readAllBytes(path), MavenScenarioClasspath.class);
            snapshot.classpath();
            snapshot.outputs(root);
            snapshot.generatedSources(root);
            snapshot.generatedTests(root);
            return snapshot;
        } catch (java.nio.file.NoSuchFileException absent) {
            return new MavenScenarioClasspath(List.of(), List.of());
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
            throw new IOException("Invalid Maven scenario classpath snapshot. Rerun Maven test-compile.", invalid);
        }
    }

    void requireCurrentBuild(Path root) throws IOException {
        var snapshot = file(root);
        var pom = root.resolve("pom.xml");
        if (!equals(read(root)) || Files.isRegularFile(snapshot) && Files.isRegularFile(pom)
                && Files.getLastModifiedTime(pom).compareTo(Files.getLastModifiedTime(snapshot)) > 0) {
            throw new IOException("The Maven project inputs changed. Run Maven test-compile and reconnect the Vernac workspace.");
        }
        var outputs = outputs(root).stream().map(path -> path.toAbsolutePath().normalize()).toList();
        var missing = classpath().stream().map(path -> path.toAbsolutePath().normalize())
                .filter(path -> !outputs.contains(path) && !Files.exists(path)).findFirst();
        if (missing.isPresent())
            throw new IOException("Missing Maven test classpath entry " + missing.get() + ". Rerun Maven test-compile.");
    }

    List<Path> classpath() {
        return entries.stream().map(Path::of).toList();
    }

    List<Path> outputs(Path root) {
        if (outputDirectories.isEmpty())
            return List.of(root.resolve("target/test-classes"), root.resolve("target/classes"));
        return outputDirectories.stream().map(Path::of).distinct().toList();
    }
}
