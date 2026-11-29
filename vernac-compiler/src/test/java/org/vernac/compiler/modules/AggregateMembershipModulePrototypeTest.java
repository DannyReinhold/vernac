// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.modules;

import com.palantir.javapoet.JavaFile;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.persistence.SchemaModel;
import org.vernac.compiler.pipeline.VernacCompiler;

import static org.junit.jupiter.api.Assertions.*;

class AggregateMembershipModulePrototypeTest {
    @TempDir Path root;

    @Test void separatelyCompiledConsumerCanUseGuardedProducerWithoutReplacingChild() throws Exception {
        var compiler = new VernacCompiler();
        Path producer = root.resolve("producer");
        writeModel(producer, "shipping", """
                namespace shipping;
                id StopId;
                value Units(int);
                entity Stop[StopId](mut Units) behavior {
                    modify void change(Units units) { self.units(units); }
                };
                """);
        var resolved = compiler.analyzeProject(producer);
        var producerFiles = compiler.generate(resolved, SchemaModel.empty(), java.util.Map.of()).generatedFiles();
        var declaration = ModuleDefinition.parse(root.resolve("vernac-module.vmodule"), """
                module shipping.model { export shipping.Stop; export shipping.StopId; export shipping.Units; }
                """);
        var descriptor = ModuleContracts.publish(declaration, resolved, producerFiles, "sample", "shipping", "1", List.of());

        Path consumer = root.resolve("consumer");
        writeModel(consumer, "delivery", """
                namespace delivery;
                import shipping.Stop;
                import shipping.Units;
                id TourId;
                aggregate Tour[TourId](Stop stop) behavior {
                    modify void deliver(Units units) { self.stop().change(units); }
                };
                """);
        var application = compiler.analyzeProject(consumer, List.of(descriptor));
        var consumerFiles = compiler.generate(application, SchemaModel.empty(), java.util.Map.of()).generatedFiles();
        assertTrue(consumerFiles.stream().noneMatch(file -> file.packageName().startsWith("shipping")));

        Path legacy = jar("legacy", javac("legacy", producerFiles, null, false));
        Path guarded = jar("guarded", javac("guarded", producerFiles, null, true));
        Path app = javac("app", consumerFiles, guarded, false);
        var parent = getClass().getClassLoader();
        try (var oldLoader = new URLClassLoader(new URL[]{legacy.toUri().toURL()}, parent)) {
            assertThrows(NoSuchMethodException.class,
                    () -> oldLoader.loadClass("shipping.domain.Stop").getMethod("__prototypeBind", Object.class));
        }
        try (var loader = new URLClassLoader(new URL[]{guarded.toUri().toURL(), app.toUri().toURL()}, parent)) {
            var stopType = loader.loadClass("shipping.domain.Stop");
            var unitsType = loader.loadClass("shipping.domain.Units");
            var tourType = loader.loadClass("delivery.domain.Tour");
            var of = unitsType.getMethod("of", int.class);
            var stop = stopType.getMethod("create", unitsType).invoke(null, of.invoke(null, 30));
            var tour = tourType.getMethod("create", stopType).invoke(null, stop);
            stopType.getMethod("__prototypeBind", Object.class).invoke(stop, tour);
            var next = of.invoke(null, 35);
            var rejected = assertThrows(InvocationTargetException.class,
                    () -> stopType.getMethod("change", unitsType).invoke(stop, next));
            assertInstanceOf(IllegalStateException.class, rejected.getCause());
            tourType.getMethod("deliver", unitsType).invoke(tour, next);
            assertSame(stop, tourType.getMethod("stop").invoke(tour));
            assertEquals(next, stopType.getMethod("units").invoke(stop));
        }
    }

    private static void writeModel(Path workspace, String namespace, String text) throws Exception {
        Files.writeString(Files.createDirectories(workspace.resolve(namespace)).resolve("model.vernac"), text);
    }

    private Path jar(String name, Path classes) {
        Path archive = root.resolve(name + ".jar");
        var jar = java.util.spi.ToolProvider.findFirst("jar").orElseThrow();
        assertEquals(0, jar.run(System.out, System.err,
                "--create", "--file", archive.toString(), "-C", classes.toString(), "."));
        return archive;
    }

    private Path javac(String name, List<JavaFile> files, Path dependency, boolean prototype) throws Exception {
        Path output = Files.createDirectories(root.resolve(name));
        String classpath = System.getProperty("java.class.path");
        if (dependency != null) classpath += java.io.File.pathSeparator + dependency;
        var args = new ArrayList<>(List.of("--release", "21", "-classpath", classpath, "-d", output.toString()));
        for (var file : files) {
            Path source = Files.createDirectories(root.resolve(name + "-src").resolve(file.packageName().replace('.', '/')))
                    .resolve(file.typeSpec().name() + ".java");
            String java = file.toString();
            if (prototype && file.typeSpec().name().equals("Stop")) {
                // Inject the experimental producer hook at the generated public entry point.
                String signature = "public void change(Units units) {";
                assertTrue(java.contains(signature), java);
                int end = java.lastIndexOf('}');
                java = java.substring(0, end) + """
                        private Object prototypeOwner;
                        public void __prototypeBind(Object owner) { prototypeOwner = owner; }
                        }
                        """;
                java = java.replace(signature, """
                        public void change(Units units) {
                            if (prototypeOwner != null && !org.vernac.runtime.BehaviorModification.read(
                                    prototypeOwner, "prototypeAuthority", false)) {
                                throw new IllegalStateException("Missing owning tour command");
                            }
                        """);
            }
            if (name.equals("app") && file.typeSpec().name().equals("Tour")) {
                String boundary = "BehaviorModification.run(this,";
                assertTrue(java.contains(boundary), java);
                int body = java.indexOf("() -> {", java.indexOf(boundary)) + "() -> {".length();
                java = java.substring(0, body)
                        + " BehaviorModification.stage(this, \"prototypeAuthority\", true, ignored -> {});"
                        + java.substring(body);
            }
            Files.writeString(source, java);
            args.add(source.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return output;
    }
}
