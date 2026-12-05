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
import org.vernac.compiler.debug.JavaSourceDiagnostics;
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
    private ResolvedProject applicationProject;
    private ScenarioPlanningSession.Prepared applicationInputs;
    private DevelopmentBundleCompiler.Artifacts applicationResources;
    private long applicationGenerations;
    private long applicationCompilations;
    private long compilations;

    private record Compilation(Map<String, String> sources, Map<Path, byte[]> classes) { }

    @Override
    public synchronized void invalidate() {
        application = null;
        tests = null;
        applicationProject = null;
        applicationInputs = null;
        applicationResources = null;
    }

    synchronized long applicationGenerationCount() {
        return applicationGenerations;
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
        return execute(request, null);
    }

    @Override
    public synchronized Map<String, Outcome> execute(ScenarioRunSession.Execution request,
                                                       ScenarioPlanningSession.Prepared inputs) throws IOException {
        if (inputs != null && inputs.project() != request.project()) {
            throw new IllegalArgumentException("Prepared scenario snapshot does not match the execution project");
        }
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
            String bridge = className(request.bridge());
            prepareApplication(request.project(), inputs, workspace.resolve("app-sources"), applicationClasses, bridge);
            var sources = application.sources();

            var testSources = Map.of(bridge, request.bridge().toString());
            if (tests != null && tests.sources().equals(testSources)) {
                restore(tests, testClasses);
            } else {
                var testClasspath = new ArrayList<Path>();
                testClasspath.add(applicationClasses);
                testClasspath.addAll(classpath);
                tests = build(testSources, workspace.resolve("test-sources"), testClasses, testClasspath,
                        request.project().project().sourceRoot(), BehaviorSourceMap.empty());
            }

            if (applicationResources == null) {
                NativeBehaviorSourceMaps.write(request.project(), applicationClasses);
            } else {
                NativeBehaviorSourceMaps.writePrograms(applicationResources.programs(), applicationClasses);
            }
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

    private void prepareApplication(ResolvedProject project, ScenarioPlanningSession.Prepared inputs,
                                    Path sourceDirectory, Path classes, String bridge) throws IOException {
        boolean sameWorkspace = inputs != null && applicationInputs != null && inputs.sameWorkspaceAs(applicationInputs);
        boolean unchanged = applicationProject == project && (inputs == null || sameWorkspace);
        if (unchanged) {
            requireSeparateBridge(application.sources(), bridge);
            restore(application, classes);
            return;
        }

        var resources = resourceCandidate(project, inputs, sameWorkspace);
        if (sameWorkspace && applicationResources != null && resources != null
                && applicationResources.compatibleWith(resources)) {
            requireSeparateBridge(application.sources(), bridge);
            restore(application, classes);
        } else {
            var generated = vernac.generate(project, SchemaModel.empty(), Map.of());
            applicationGenerations++;
            var sources = new LinkedHashMap<String, String>();
            for (var file : generated.generatedFiles()) sources.put(className(file), file.toString());
            requireSeparateBridge(sources, bridge);
            if (application != null && application.sources().equals(sources)) {
                restore(application, classes);
            } else {
                var compiled = build(sources, sourceDirectory, classes, classpath,
                        project.project().sourceRoot(), generated.debugMap());
                application = compiled;
                tests = null;
                if (!sources.isEmpty()) applicationCompilations++;
            }
        }
        applicationProject = project;
        applicationInputs = inputs;
        applicationResources = resources;
    }

    private DevelopmentBundleCompiler.Artifacts resourceCandidate(ResolvedProject project,
            ScenarioPlanningSession.Prepared inputs, boolean sameWorkspace) {
        if (inputs == null) return null;
        try {
            var previous = sameWorkspace ? applicationResources : null;
            return DevelopmentBundleCompiler.artifacts(inputs.mainSources(), project,
                    previous == null ? Map.of() : applicationInputs.mainSources().sources(),
                    previous == null ? Map.of() : previous.bridgeInputs());
        } catch (IOException | RuntimeException unavailable) {
            // An unproven resource edit must use the ordinary generator and diagnostics.
            return null;
        }
    }

    private static void requireSeparateBridge(Map<String, String> sources, String bridge) throws IOException {
        if (sources.containsKey(bridge)) {
            throw new IOException("Generated application and scenario bridge declare the same class: " + bridge);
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
                        var mapped = JavaSourceDiagnostics.locate(root, file, problem.getLineNumber(), problem.getColumnNumber(),
                                problem.getEndPosition() - problem.getPosition(), vernacRoot, sourceMap);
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
            if (diagnostics.stream().anyMatch(problem -> problem.code().equals("compiler.err.doesnt.exist")
                    && problem.message().contains("package org.springframework.jdbc"))) {
                message += " Generated JDBC adapters need spring-jdbc and vernac-runtime-jdbc. "
                        + "Run Maven test-compile with the project's profile to refresh the scenario classpath.";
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
