// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.maven;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.ExecutionListener;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.vernac.compiler.debug.BehaviorSourceMap;
import org.vernac.compiler.debug.JavaSourceDiagnostics;
import org.vernac.compiler.pipeline.GeneratedSourceOwnership;

/** Adds source locations to Maven compiler failures without changing javac or its exit status. */
final class MavenJavaDiagnostics implements InvocationHandler {
    private static final Pattern JAVAC = Pattern.compile("^\\h*(?:\\[ERROR\\]\\h*)?(.+?\\.java):\\[(\\d+),(\\d+)\\]\\h*(.*)$", Pattern.MULTILINE);

    record Sources(Path vernac, Path output, BehaviorSourceMap map, Set<Path> generated) {
        static Sources read(Path vernac, Path output, BehaviorSourceMap map) throws IOException {
            return new Sources(vernac.toAbsolutePath().normalize(), output.toAbsolutePath().normalize(),
                    map, GeneratedSourceOwnership.sources(output));
        }
    }

    private record Module(Map<Path, Sources> outputs, Log log) { }

    private final ExecutionListener delegate;
    private final Map<Path, Module> modules = new ConcurrentHashMap<>();

    private MavenJavaDiagnostics(ExecutionListener delegate) {
        this.delegate = delegate;
    }

    static void register(MavenSession session, Path project, Sources sources, Log log) {
        if (session == null) return;
        var request = session.getRequest();
        synchronized (request) {
            var current = request.getExecutionListener();
            MavenJavaDiagnostics listener;
            if (current != null && Proxy.isProxyClass(current.getClass())
                    && Proxy.getInvocationHandler(current) instanceof MavenJavaDiagnostics installed) {
                listener = installed;
            } else {
                listener = new MavenJavaDiagnostics(current);
                request.setExecutionListener((ExecutionListener) Proxy.newProxyInstance(
                        ExecutionListener.class.getClassLoader(), new Class<?>[]{ExecutionListener.class}, listener));
            }
            var module = listener.modules.computeIfAbsent(project.toAbsolutePath().normalize(),
                    ignored -> new Module(new ConcurrentHashMap<>(), log));
            module.outputs().put(sources.output(), sources);
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> getClass().getName();
            };
        }
        if (method.getName().equals("mojoFailed") && args[0] instanceof ExecutionEvent event) report(event);
        if (delegate == null) return null;
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }

    private void report(ExecutionEvent event) {
        var mojo = event.getMojoExecution();
        if (mojo == null || !mojo.getArtifactId().equals("maven-compiler-plugin")
                || !mojo.getGroupId().equals("org.apache.maven.plugins")
                || !Set.of("compile", "testCompile").contains(mojo.getGoal())
                || event.getProject() == null || event.getProject().getBasedir() == null) return;
        var project = event.getProject().getBasedir().toPath().toAbsolutePath().normalize();
        var module = modules.get(project);
        if (module == null) return;
        try {
            var messages = new LinkedHashSet<String>();
            for (Throwable failure = event.getException(); failure != null; failure = failure.getCause()) {
                String detail = failure instanceof AbstractMojoExecutionException mojoFailure
                        ? mojoFailure.getLongMessage() : null;
                if (detail == null || detail.isBlank()) detail = failure.getMessage();
                if (detail == null) continue;
                for (var sources : module.outputs().values())
                    messages.addAll(diagnostics(project, sources, detail));
            }
            messages.forEach(module.log()::error);
        } catch (RuntimeException unavailable) {
            module.log().debug("Could not annotate Maven compiler diagnostics", unavailable);
        }
    }

    static List<String> diagnostics(Path project, Sources sources, String message) {
        var result = new ArrayList<String>();
        var diagnostics = JAVAC.matcher(message);
        while (diagnostics.find()) {
            Path java;
            int line;
            int column;
            try {
                java = project.resolve(diagnostics.group(1).strip()).normalize();
                line = Integer.parseInt(diagnostics.group(2));
                column = Integer.parseInt(diagnostics.group(3));
            } catch (IllegalArgumentException unknown) {
                continue;
            }
            if (!sources.generated().contains(java)) continue;
            String file = sources.output().relativize(java).toString().replace('\\', '/');
            var origin = JavaSourceDiagnostics.locate(sources.output(), file, line, column, 0,
                    sources.vernac(), sources.map());
            String generated = java + ":" + line + ":" + column;
            if (origin.location() == null) {
                result.add("[vernac.java.generated] " + generated + " - " + diagnostics.group(4));
            } else {
                result.add("[vernac.java.compile] " + origin.location() + " - " + diagnostics.group(4)
                        + " (generated Java " + generated + ")");
            }
        }
        return result;
    }
}
