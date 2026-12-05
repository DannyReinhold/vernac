// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.application.ApplicationBindings;
import org.vernac.compiler.application.ApplicationDefinition;
import org.vernac.compiler.modules.ModuleArtifacts;
import org.vernac.compiler.modules.ModuleContracts;
import org.vernac.compiler.modules.ModuleDefinition;
import org.vernac.compiler.modules.ModuleDescriptor;
import org.vernac.compiler.modules.ModulePersistence;
import org.vernac.compiler.persistence.SchemaBuilder;
import org.vernac.compiler.persistence.SchemaHistory;
import org.vernac.compiler.persistence.SchemaModel;
import org.vernac.compiler.persistence.SqlNames;
import org.vernac.runtime.ValueObject;
import tools.jackson.databind.json.JsonMapper;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Builds conventional source and resource roots with the JDK and an explicit local classpath. */
final class StandaloneProjectBuild {
    static final String DESCRIPTOR = ModuleArtifacts.STANDALONE_BUILD;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Configuration(String mainClass, List<String> jars, String groupId, String artifactId, String version,
                         List<String> dependencies, Boolean development) { }

    private StandaloneProjectBuild() { }

    static Path packageProject(Path root) throws IOException {
        var config = configuration(root);
        if (config.mainClass() != null && !config.mainClass().matches("[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)*"))
            throw new IllegalArgumentException("Expected a Java mainClass in " + DESCRIPTOR);
        var module = root.resolve(ModuleDefinition.FILE);
        if (config.mainClass() == null && !Files.isRegularFile(module))
            throw new IllegalArgumentException("Specify mainClass or provide " + ModuleDefinition.FILE);
        var dependencies = new ArrayList<Path>();
        dependencies.add(library(ValueObject.class));
        dependencies.add(library(org.jspecify.annotations.NullMarked.class));
        var projectDependencies = projectDependencies(root, config);
        dependencies.addAll(projectDependencies);
        var development = Boolean.TRUE.equals(config.development()) ? DevelopmentWorkspace.captureStandalone(root, projectDependencies) : null;
        if (development != null) {
            if (Files.isRegularFile(module)) throw new IOException("Development builds require a runnable application");
            dependencies.add(library(DevelopmentBuildServer.class));
            for (var file : files(library(DevelopmentBuildServer.class).getParent()))
                if (file.toString().endsWith(".jar") && !dependencies.contains(file)) dependencies.add(file);
        }

        Path output = directory(root.resolve("target"));
        Path staging = Files.createTempDirectory(output, ".vernac-package-");
        try {
            Path classes = Files.createDirectory(staging.resolve("classes"));
            Path generated = staging.resolve("generated");
            var classpath = new ArrayList<Path>();
            for (var dependency : dependencies.stream().distinct().toList()) {
                Path copy = Files.createTempFile(staging, "library-", ".jar");
                classpath.add(Files.copy(dependency, copy, REPLACE_EXISTING));
            }
            var sourceRoot = root.resolve("src/main/vernac");
            var modules = ModuleArtifacts.read(classpath);
            var compiler = new VernacCompiler();
            var project = compiler.analyzeProject(sourceRoot, modules);

            Path application = root.resolve(ApplicationDefinition.FILE);
            var definition = Files.isRegularFile(application)
                    ? ApplicationDefinition.parse(application, Files.readString(application))
                    : new ApplicationDefinition("internal", List.of(), List.of());
            boolean publishesModule = Files.isRegularFile(module);
            if (development != null && !modules.isEmpty())
                throw new IOException("Development builds do not support Vernac module dependencies");
            definition.requireBuildSupport();
            var history = root.resolve("src/main/vernac-schema/history");
            var migrations = root.resolve(publishesModule ? "src/main/vernac-schema/migration" : "src/main/resources/db/migration");
            var previous = new SchemaHistory(history, migrations).read();
            var options = new SchemaBuilder.Options(publishesModule,
                    !publishesModule && ApplicationBindings.requiresDelivery(definition, project, modules));
            var result = compiler.generate(project, previous, Map.of(), options);
            var composition = ApplicationBindings.generate(definition, project, modules,
                    result.generatedFiles(), publishesModule);
            GeneratedSourceWriter.write(composition.files(), generated, result.debugMap());
            var javaSources = new ArrayList<Path>();
            javaSources.addAll(files(generated));
            javaSources.removeIf(path -> !path.toString().endsWith(".java"));
            javaSources.addAll(files(root.resolve("src/main/java")).stream()
                    .filter(path -> path.toString().endsWith(".java")).toList());
            if (!compile(javaSources, classes, classpath)) return null;
            if (config.mainClass() != null && !Files.isRegularFile(classes.resolve(config.mainClass().replace('.', '/') + ".class")))
                throw new IOException("Main class was not compiled: " + config.mainClass());

            Path resources = root.resolve("src/main/resources");
            for (var file : files(resources))
                Files.copy(file, asset(classes, resources.relativize(file).toString()));
            if (composition.configuration().isPresent()) {
                Files.writeString(asset(classes, ApplicationBindings.IMPORTS), composition.configuration().get() + "\n");
                if (modules.stream().anyMatch(ModuleDescriptor::persistent)) {
                    var schema = new SchemaBuilder(project, previous, Map.of(), options).build();
                    var owned = new java.util.TreeSet<String>();
                    for (var source : files(history)) {
                        if (source.toString().endsWith(".json"))
                            addOwned(owned, SchemaModel.JSON.readValue(Files.readString(source), SchemaHistory.Snapshot.class).model());
                    }
                    addOwned(owned, schema);
                    ModuleDescriptor.write(asset(classes, ApplicationBindings.schemaResource(definition.name())),
                            Map.of("schema", schema, "ownedTables", owned));
                }
            }
            ModuleDescriptor.write(asset(classes, RoleDeclarations.RESOURCE), new RoleDeclarations().catalog(project));
            for (var view : project.webTemplates().entrySet())
                Files.writeString(asset(classes, "templates/" + view.getKey()), view.getValue());
            NativeBehaviorSourceMaps.write(project, classes);
            if (publishesModule) {
                if (Stream.of(config.groupId(), config.artifactId(), config.version()).anyMatch(value -> value == null || value.isBlank()))
                    throw new IllegalArgumentException("Published modules require groupId, artifactId and version");
                var descriptor = ModuleContracts.publish(ModuleDefinition.parse(module, Files.readString(module)), project,
                        composition.files(), config.groupId(), config.artifactId(), config.version(), modules);
                if (descriptor.persistent() || files(history).stream().anyMatch(path -> path.toString().endsWith(".json"))) {
                    if (Files.exists(resources.resolve("db/migration")))
                        throw new IOException("Published module SQL belongs in src/main/vernac-schema/migration");
                    var schema = new SchemaBuilder(project, previous, Map.of(), options).build();
                    var bundle = ModulePersistence.prepare(descriptor.module(), schema, history, migrations);
                    ModulePersistence.verify(bundle.descriptor(), bundle.resources());
                    for (var file : bundle.resources().entrySet())
                        Files.write(asset(classes, file.getKey()), file.getValue());
                    if (!descriptor.persistent()) descriptor = descriptor.withPersistentHistory();
                }
                ModuleDescriptor.write(asset(classes, ModuleDescriptor.RESOURCE), descriptor);
            }
            if (development != null) {
                if (!development.fingerprint().equals(development.refresh().fingerprint()))
                    throw new IOException("Development inputs changed during packaging. Rebuild and retry.");
                Files.writeString(asset(classes, DevelopmentWorkspace.BASELINE_RESOURCE), development.fingerprint() + "\n");
            }
            var manifest = new Manifest();
            var attributes = manifest.getMainAttributes();
            attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
            if (config.mainClass() != null) attributes.put(Attributes.Name.MAIN_CLASS, config.mainClass());
            var manifestEntries = new java.util.LinkedHashSet<String>();
            Path libraries = directory(output.resolve("vernac-libs"));
            for (var dependency : classpath)
                manifestEntries.add("vernac-libs/" + publishLibrary(dependency, libraries));
            attributes.put(Attributes.Name.CLASS_PATH, String.join(" ", manifestEntries));
            Path archive = staging.resolve("application.jar");
            try (var jar = new JarOutputStream(Files.newOutputStream(archive), manifest);
                 var entries = Files.walk(classes)) {
                for (Path file : entries.filter(path -> !path.equals(classes)).sorted().toList()) {
                    String name = classes.relativize(file).toString().replace('\\', '/');
                    boolean directory = Files.isDirectory(file, NOFOLLOW_LINKS);
                    jar.putNextEntry(new JarEntry(directory ? name + "/" : name));
                    if (!directory) Files.copy(file, jar);
                    jar.closeEntry();
                }
            }
            Path index = staging.resolve("vernac-module-index.json");
            ModuleDescriptor.write(index, modules);
            Files.move(index, output.resolve(index.getFileName()), ATOMIC_MOVE, REPLACE_EXISTING);
            return Files.move(archive, output.resolve("vernac-standalone.jar"), ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            try (var paths = Files.walk(staging)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void addOwned(java.util.Set<String> owned, SchemaModel schema) {
        schema.tables().forEach(table ->
                owned.add(SqlNames.physical(table.namespace()) + "/" + SqlNames.physical(table.name())));
    }

    static Configuration configuration(Path root) throws IOException {
        try {
            var configuration = JSON.readValue(Files.readString(root.resolve(DESCRIPTOR)), Configuration.class);
            if (configuration == null) throw new IOException("Missing standalone build configuration");
            return configuration;
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IOException("Invalid " + DESCRIPTOR + ": " + failure.getOriginalMessage(), failure);
        }
    }

    static List<Path> projectDependencies(Path root, Configuration config) throws IOException {
        var dependencies = new ArrayList<Path>();
        for (String dependency : config.jars() == null ? List.<String>of() : config.jars()) {
            var path = root.resolve(dependency).normalize();
            if (Path.of(dependency).isAbsolute() || !path.startsWith(root) || !path.toString().endsWith(".jar")
                    || !Files.isRegularFile(path) || !path.toRealPath().startsWith(root))
                throw new IllegalArgumentException("Expected a local dependency JAR inside the project: " + dependency);
            dependencies.add(path.toRealPath());
        }
        dependencies.addAll(StandaloneDependencies.resolve(config.dependencies()));
        return List.copyOf(dependencies);
    }

    private static String publishLibrary(Path copy, Path libraries) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
        try (var source = new java.security.DigestInputStream(Files.newInputStream(copy), digest)) {
            source.transferTo(java.io.OutputStream.nullOutputStream());
        }
        String name = HexFormat.of().formatHex(digest.digest()) + ".jar";
        Path destination = libraries.resolve(name);
        if (!Files.isRegularFile(destination, NOFOLLOW_LINKS))
            Files.move(copy, destination, ATOMIC_MOVE, REPLACE_EXISTING);
        return name;
    }

    private static Path directory(Path directory) throws IOException {
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Expected a local build directory: " + directory);
        return directory;
    }

    private static Path library(Class<?> type) throws IOException {
        try {
            var path = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(path)) return path;
            throw new IOException("Use the installed Vernac CLI distribution to run a standalone build");
        } catch (URISyntaxException failure) {
            throw new IOException("Cannot locate the CLI library " + type.getName(), failure);
        }
    }

    private static Path asset(Path root, String name) throws IOException {
        var path = root.resolve(name).normalize();
        if (!path.startsWith(root) || Files.exists(path, NOFOLLOW_LINKS))
            throw new IOException("Conflicting packaged resource: " + name);
        Files.createDirectories(path.getParent());
        return path;
    }

    private static List<Path> files(Path root) throws IOException {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return List.of();
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw new IOException("Expected a source directory: " + root);
        try (var files = Files.walk(root)) {
            return files.filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS)).sorted().toList();
        }
    }

    private static boolean compile(List<Path> sources, Path output, List<Path> classpath) throws IOException {
        if (sources.isEmpty()) throw new IOException("No Java sources to compile");
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IOException("Standalone builds require a JDK");
        var arguments = new ArrayList<>(List.of("--release", "25", "-encoding", "UTF-8", "-parameters", "-proc:none",
                "-d", output.toString(), "-classpath",
                String.join(java.io.File.pathSeparator, classpath.stream().map(Path::toString).toList())));
        sources.forEach(source -> arguments.add(source.toString()));
        return compiler.run(null, System.err, System.err, arguments.toArray(String[]::new)) == 0;
    }
}
