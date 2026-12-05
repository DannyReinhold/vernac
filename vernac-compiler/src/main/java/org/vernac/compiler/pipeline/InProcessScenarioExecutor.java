// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import com.palantir.javapoet.JavaFile;
import org.junit.platform.engine.CancellationToken;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.EngineFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherExecutionRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.vernac.compiler.ast.WebViewNode;
import org.vernac.compiler.ast.SourceLocation;
import org.vernac.compiler.debug.BehaviorSourceMap;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.vernac.compiler.persistence.SchemaModel;
import org.vernac.compiler.pipeline.ScenarioRunSession.Outcome;
import org.vernac.runtime.NativeBehaviorSources;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Executes generated Java 25 scenarios in the current JVM, with an isolated classloader for each build. */
public final class InProcessScenarioExecutor implements ScenarioRunSession.Executor {
    private static final String GENERATED_TEMPLATES = "templates/" + WebViewNode.TEMPLATE_PREFIX;
    private final VernacCompiler vernac = new VernacCompiler();
    private final JavaCompiler javac;
    private final Path projectRoot;
    private final MavenScenarioClasspath projectClasspath;
    private final List<Path> classpath;
    private final List<Path> projectOutputs;
    private Compilation application;
    private Compilation tests;
    private long applicationCompilations;
    private long compilations;

    private record Compilation(Map<String, String> sources, Map<Path, byte[]> classes) { }

    @Override
    public synchronized void invalidate() {
        application = null;
        tests = null;
    }

    public synchronized long compilationCount() {
        return compilations;
    }

    public synchronized long applicationCompilationCount() {
        return applicationCompilations;
    }

    public InProcessScenarioExecutor(List<Path> classpath) {
        this(classpath, List.of());
    }

    InProcessScenarioExecutor(List<Path> classpath, List<Path> projectOutputs) {
        this(classpath, projectOutputs, null, null);
    }

    InProcessScenarioExecutor(List<Path> classpath, List<Path> projectOutputs, Path projectRoot,
                              MavenScenarioClasspath projectClasspath) {
        this.projectRoot = projectRoot;
        this.projectClasspath = projectClasspath;
        this.projectOutputs = projectOutputs.stream().map(path -> path.toAbsolutePath().normalize()).toList();
        this.classpath = java.util.stream.Stream.concat(this.projectOutputs.stream(),
                classpath.stream().map(path -> path.toAbsolutePath().normalize())).distinct().toList();
        javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new IllegalStateException("Scenario execution requires a JDK");
    }

    @Override
    public synchronized Map<String, Outcome> execute(ScenarioRunSession.Execution request) throws IOException {
        if (projectClasspath != null) {
            try {
                projectClasspath.requireCurrentBuild(projectRoot);
            } catch (IOException changed) {
                throw new CompilationFailure(changed);
            }
        }
        var workspace = Files.createTempDirectory("vernac-scenarios-");
        try {
            var applicationClasses = Files.createDirectory(workspace.resolve("application"));
            var testClasses = Files.createDirectory(workspace.resolve("tests"));
            var sources = new LinkedHashMap<String, String>();
            var generated = vernac.generate(request.project(), SchemaModel.empty(), Map.of());
            var vernacRoot = request.project().project().sourceRoot();
            for (var file : generated.generatedFiles())
                sources.put(className(file), file.toString());

            String bridge = className(request.bridge());
            if (sources.containsKey(bridge))
                throw new IOException("Generated application and scenario bridge declare the same class: " + bridge);
            if (application != null && application.sources().equals(sources)) {
                restore(application, applicationClasses);
            } else {
                tests = null;
                application = build(sources, workspace.resolve("app-sources"), applicationClasses, classpath, vernacRoot, generated.debugMap());
                if (!sources.isEmpty()) applicationCompilations++;
            }

            var testSources = Map.of(bridge, request.bridge().toString());
            if (tests != null && tests.sources().equals(testSources)) {
                restore(tests, testClasses);
            } else {
                var testClasspath = new ArrayList<Path>();
                testClasspath.add(applicationClasses);
                testClasspath.addAll(classpath);
                tests = build(testSources, workspace.resolve("test-sources"), testClasses, testClasspath, vernacRoot, BehaviorSourceMap.empty());
            }

            NativeBehaviorSourceMaps.write(request.project(), applicationClasses);
            for (var template : request.project().webTemplates().entrySet()) {
                var resource = applicationClasses.resolve("templates").resolve(template.getKey());
                Files.createDirectories(resource.getParent());
                Files.writeString(resource, template.getValue());
            }

            var names = new java.util.HashSet<>(sources.keySet());
            names.add(bridge);
            var urls = new ArrayList<java.net.URL>();
            urls.add(applicationClasses.toUri().toURL());
            urls.add(testClasses.toUri().toURL());
            for (var dependency : classpath) urls.add(dependency.toUri().toURL());
            try (var loader = new GeneratedClassLoader(urls.toArray(URL[]::new), names, projectOutputs)) {
                return run(loader, bridge, request.cancellation());
            }
        } finally {
            try (var paths = Files.walk(workspace)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private Compilation build(Map<String, String> sources, Path sourceDirectory, Path classes,
                              List<Path> dependencies, Path vernacRoot, BehaviorSourceMap sourceMap) throws IOException {
        if (sources.isEmpty()) return new Compilation(Map.of(), Map.of());
        compile(sources, Files.createDirectory(sourceDirectory), classes, dependencies, vernacRoot, sourceMap);
        var bytecode = new LinkedHashMap<Path, byte[]>();
        try (var paths = Files.walk(classes)) {
            for (var path : paths.filter(Files::isRegularFile).toList())
                bytecode.put(classes.relativize(path), Files.readAllBytes(path));
        }
        compilations++;
        return new Compilation(Map.copyOf(sources), Map.copyOf(bytecode));
    }

    private static void restore(Compilation compilation, Path classes) throws IOException {
        for (var entry : compilation.classes().entrySet()) {
            var output = classes.resolve(entry.getKey());
            Files.createDirectories(output.getParent());
            Files.write(output, entry.getValue());
        }
    }

    private void compile(Map<String, String> files, Path sources, Path classes, List<Path> classpath,
                         Path vernacRoot, BehaviorSourceMap sourceMap) throws IOException {
        var javaPaths = new ArrayList<Path>();
        for (var entry : files.entrySet()) {
            var path = sources.resolve(entry.getKey().replace('.', '/') + ".java");
            Files.createDirectories(path.getParent());
            javaPaths.add(Files.writeString(path, entry.getValue()));
        }
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = javac.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            String dependencies = classpath.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
            var options = List.of("--release", "25", "-proc:none", "-classpath", dependencies, "-d", classes.toString());
            if (!Boolean.TRUE.equals(javac.getTask(null, manager, diagnostics, options, null,
                    manager.getJavaFileObjectsFromPaths(javaPaths)).call()))
                throw new CompilationFailure(sources, diagnostics.getDiagnostics(), vernacRoot, sourceMap);
        }
    }

    record JavaDiagnostic(String source, long line, long column, String code, String message,
                          String origin, @JsonInclude(JsonInclude.Include.NON_NULL) SourceLocation location,
                          @JsonInclude(JsonInclude.Include.NON_NULL) SourceLocation end) { }

    private record JavaOrigin(SourceLocation location, SourceLocation end) { }

    private static JavaOrigin locateJavaError(Path root, String file, Diagnostic<? extends JavaFileObject> problem,
                                             Path vernacRoot, BehaviorSourceMap sourceMap) {
        var entries = sourceMap.entries().stream().filter(entry -> entry.javaFile().equals(file)
                && entry.javaLine() == problem.getLineNumber()).distinct().toList();
        if (entries.size() != 1) return new JavaOrigin(null, null);
        var entry = entries.getFirst();
        Path original = vernacRoot.resolve(entry.source());
        try {
            String text = Files.readString(original);
            if (!BehaviorSourceMap.hash(text).equals(entry.sourceHash())) return new JavaOrigin(null, null);
            String sourceLine = text.lines().toList().get(entry.sourceLine() - 1);
            String javaLine = Files.readAllLines(root.resolve(file)).get(entry.javaLine() - 1);
            String copied = javaLine.stripLeading();
            long start = problem.getColumnNumber() - 1 - (javaLine.length() - copied.length());
            if (!sourceLine.stripLeading().equals(copied) || start < 0 || start > copied.length())
                return new JavaOrigin(new SourceLocation(original.toString(), entry.sourceLine(), 0), null);
            int indent = sourceLine.length() - copied.length();
            var location = new SourceLocation(original.toString(), entry.sourceLine(),
                    sourceLine.codePointCount(0, indent + (int) start) + 1);
            long end = start + (problem.getEndPosition() - problem.getPosition());
            return new JavaOrigin(location, end > start && end <= copied.length()
                    ? new SourceLocation(original.toString(), entry.sourceLine(),
                            sourceLine.codePointCount(0, indent + (int) end) + 1) : null);
        } catch (IOException | IndexOutOfBoundsException unavailable) {
            return new JavaOrigin(null, null);
        }
    }

    static final class CompilationFailure extends IOException {
        private final List<JavaDiagnostic> diagnostics;

        CompilationFailure(IOException buildInputs) {
            super(buildInputs.getMessage(), buildInputs);
            diagnostics = List.of(new JavaDiagnostic("", 0, 0, "vernac.build.inputs",
                    buildInputs.getMessage(), "build_inputs", null, null));
        }

        String phase() {
            return getCause() == null ? "java_compile" : "build_inputs";
        }

        CompilationFailure(Path root, List<Diagnostic<? extends JavaFileObject>> problems,
                           Path vernacRoot, BehaviorSourceMap sourceMap) {
            super("Scenario was not executed: could not compile generated "
                    + (root.getFileName().toString().equals("app-sources") ? "application" : "test") + " classes.");
            diagnostics = problems.stream().filter(problem -> problem.getKind() == Diagnostic.Kind.ERROR)
                    .map(problem -> {
                        String file = problem.getSource() == null ? ""
                                : root.relativize(Path.of(problem.getSource().toUri())).toString().replace(File.separatorChar, '/');
                        var mapped = locateJavaError(root, file, problem, vernacRoot, sourceMap);
                        return new JavaDiagnostic(file, problem.getLineNumber(), problem.getColumnNumber(),
                                problem.getCode(), problem.getMessage(Locale.ROOT), file.isEmpty() ? "compiler" : "generated_java",
                                mapped.location(), mapped.end());
                    })
                    .toList();
        }

        List<JavaDiagnostic> diagnostics() { return diagnostics; }

        String explanation(String profile) {
            var message = getMessage() + " Profile: " + (profile == null ? "default" : profile) + ".";
            if (diagnostics.stream().anyMatch(problem -> problem.code().equals("compiler.err.doesnt.exist")
                    || problem.code().equals("compiler.err.cant.access"))) {
                message += " Check the project dependencies and compiled outputs. "
                        + "Supply the Maven test classpath via VERNAC_PROJECT_CLASSPATH if needed.";
            }
            return message;
        }
    }

    private static Map<String, Outcome> run(ClassLoader loader, String bridge, CancellationToken cancellation)
            throws IOException {
        var thread = Thread.currentThread();
        var original = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            Class<?> tests = Class.forName(bridge, false, loader);
            var outcomes = new ConcurrentHashMap<String, Outcome>();
            var request = LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(tests))
                    .filters(EngineFilter.includeEngines("junit-jupiter")).build();
            var listener = new TestExecutionListener() {
                @Override
                public void executionFinished(TestIdentifier test, TestExecutionResult result) {
                    if (!test.isTest()) return;
                    outcomes.put(test.getDisplayName(), switch (result.getStatus()) {
                        case SUCCESSFUL -> Outcome.PASSED;
                        case FAILED -> Outcome.FAILED;
                        case ABORTED -> Outcome.SKIPPED;
                    });
                }

                @Override
                public void executionSkipped(TestIdentifier test, String reason) {
                    if (test.isTest()) outcomes.put(test.getDisplayName(), Outcome.SKIPPED);
                }
            };
            LauncherFactory.create().execute(LauncherExecutionRequestBuilder.executionRequest(request)
                    .cancellationToken(cancellation).listeners(listener).build());
            return Map.copyOf(outcomes);
        } catch (ClassNotFoundException e) {
            throw new IOException("Generated scenario bridge could not be loaded", e);
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    private static String className(JavaFile file) {
        return file.packageName() + "." + file.typeSpec().name();
    }

    private static final class GeneratedClassLoader extends URLClassLoader {
        private final Set<String> generated;
        private final List<Path> projectOutputs;
        private final String generatedOutput;
        private final List<String> previousOutputs;

        private GeneratedClassLoader(URL[] urls, Set<String> generated, List<Path> projectOutputs) throws IOException {
            super(urls, InProcessScenarioExecutor.class.getClassLoader());
            this.generated = generated;
            this.projectOutputs = projectOutputs;
            generatedOutput = urls[0].toExternalForm();
            var previous = new ArrayList<String>();
            for (var output : projectOutputs) {
                String prefix = output.toUri().toURL().toExternalForm();
                previous.add(prefix.endsWith("/") ? prefix : prefix + "/");
            }
            previousOutputs = List.copyOf(previous);
        }

        @Override
        public URL getResource(String name) {
            if (!isOwnedResource(name)) return super.getResource(name);
            try {
                var resources = getResources(name);
                return resources.hasMoreElements() ? resources.nextElement() : null;
            } catch (IOException failure) {
                return null;
            }
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            var inherited = super.getResources(name);
            if (!isOwnedResource(name)) return inherited;
            var current = new LinkedHashSet<URL>();
            var dependencies = new LinkedHashSet<URL>();
            while (inherited.hasMoreElements()) {
                var url = inherited.nextElement();
                String path = url.toExternalForm();
                if (path.startsWith(generatedOutput)) current.add(url);
                else if (previousOutputs.stream().noneMatch(path::startsWith)) dependencies.add(url);
            }
            current.addAll(dependencies);
            return Collections.enumeration(current);
        }

        private static boolean isOwnedResource(String name) {
            return name.startsWith(GENERATED_TEMPLATES) || name.startsWith(NativeBehaviorSources.PREFIX);
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!owns(name)) return super.loadClass(name, resolve);
            var loaded = findLoadedClass(name);
            if (loaded == null) loaded = findClass(name);
            if (resolve) resolveClass(loaded);
            return loaded;
        }

        private boolean owns(String name) {
            if (generated.contains(name)) return true;
            for (int nested = name.lastIndexOf('$'); nested >= 0; nested = name.lastIndexOf('$', nested - 1)) {
                if (generated.contains(name.substring(0, nested))) return true;
            }
            // Fixtures and handwritten application classes must link to the same generated types as the bridge.
            String classFile = name.replace('.', '/') + ".class";
            return projectOutputs.stream().anyMatch(directory -> Files.isRegularFile(directory.resolve(classFile)));
        }
    }
}
