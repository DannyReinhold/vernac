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
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.pipeline.VernacCompiler;

import static org.junit.jupiter.api.Assertions.*;

class AggregateMembershipModulePrototypeTest {
    @TempDir Path root;

    @Test void separatelyCompiledConsumerUsesGeneratedProducerGuard() throws Exception {
        var compiler = new VernacCompiler();
        Path producer = root.resolve("producer");
        writeModel(producer, "shipping", """
                namespace shipping;
                id StopId;
                value Units(int);
                entity Stop[StopId](mut Units) behavior {
                    modify void change(Units units) java { self.units(units); }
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
                    modify void deliver(Units units) java { self.stop().change(units); }
                };
                """);
        var legacy = ModuleDescriptor.JSON.valueToTree(descriptor);
        for (var definition : legacy.path("exports")) {
            if (!definition.path("kind").asText().equals("ENTITY")) continue;
            var old = (tools.jackson.databind.node.ObjectNode) definition;
            ((tools.jackson.databind.node.ObjectNode) old.path("javaMembers")).remove("@aggregateMembership");
            var unsigned = ModuleDescriptor.JSON.treeToValue(old, ModuleDescriptor.Definition.class);
            old.put("fingerprint", ModuleContracts.fingerprint(unsigned));
        }
        var oldDescriptor = ModuleDescriptor.JSON.treeToValue(legacy, ModuleDescriptor.class);
        var diagnostic = assertThrows(SemanticValidationException.class,
                () -> compiler.analyzeProject(consumer, List.of(oldDescriptor)));
        assertTrue(diagnostic.getMessage().contains("Rebuild the module exporting shipping.Stop"));

        var application = compiler.analyzeProject(consumer, List.of(descriptor));
        var consumerFiles = compiler.generate(application, SchemaModel.empty(), java.util.Map.of()).generatedFiles();
        assertTrue(consumerFiles.stream().noneMatch(file -> file.packageName().startsWith("shipping")));

        Path guarded = jar("guarded", javac("guarded", producerFiles, null));
        Path app = javac("app", consumerFiles, guarded);
        var parent = getClass().getClassLoader();
        try (var loader = new URLClassLoader(new URL[]{guarded.toUri().toURL(), app.toUri().toURL()}, parent)) {
            var stopType = loader.loadClass("shipping.domain.Stop");
            var unitsType = loader.loadClass("shipping.domain.Units");
            var tourType = loader.loadClass("delivery.domain.Tour");
            var of = unitsType.getMethod("of", int.class);
            var stop = stopType.getMethod("create", unitsType).invoke(null, of.invoke(null, 30));
            var tour = tourType.getMethod("create", stopType).invoke(null, stop);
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

    private Path javac(String name, List<JavaFile> files, Path dependency) throws Exception {
        Path output = Files.createDirectories(root.resolve(name));
        String classpath = System.getProperty("java.class.path");
        if (dependency != null) classpath += java.io.File.pathSeparator + dependency;
        var args = new ArrayList<>(List.of("--release", "21", "-classpath", classpath, "-d", output.toString()));
        for (var file : files) {
            Path source = Files.createDirectories(root.resolve(name + "-src").resolve(file.packageName().replace('.', '/')))
                    .resolve(file.typeSpec().name() + ".java");
            Files.writeString(source, file.toString());
            args.add(source.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return output;
    }
}
