// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0

package org.vernac.maven;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VernacCompileMojoTest {

    @Test void rolesAreGeneratedAndRemovedWithoutManualResourceMaintenance(@TempDir Path root) throws Exception {
        Path source=root.resolve("src/main/vernac/app/model.vernac");Files.createDirectories(source.getParent());
        Files.writeString(source,"namespace app; permission Rights {VIEW;} role app.reader {permission Rights.VIEW;}");
        var project=new MavenProject();project.setFile(root.resolve("pom.xml").toFile());
        var mojo=new VernacCompileMojo();mojo.setProject(project);mojo.setSourceDirectory(root.resolve("src/main/vernac").toFile());
        mojo.setOutputDirectory(root.resolve("target/generated-sources/vernac").toFile());mojo.execute();
        Path catalog=root.resolve("target/generated-resources/vernac-roles/META-INF/vernac/roles.json");
        assertThat(Files.readString(catalog)).contains("app.reader","app.Rights.VIEW");
        assertThat(project.getResources()).anyMatch(r->r.getDirectory().endsWith("vernac-roles"));
        Files.writeString(source,"namespace app; permission Rights {VIEW;}");mojo.execute();
        assertThat(org.vernac.compiler.modules.ModuleDescriptor.JSON.readTree(Files.readString(catalog)).path("roles").size()).isZero();
    }

    @Test void auditOnlyCompositionPublishesAndRemovesItsSpringImports(@TempDir Path temporary) throws Exception {
        Path source=temporary.resolve("src/main/vernac/example/model.vernac");Files.createDirectories(source.getParent());
        Files.writeString(source,"namespace example; usecase Work() requires public behavior {execute java {}}");
        Path application=temporary.resolve("vernac-application.vapplication");
        Files.writeString(application,"application example.app {authorization explicit;}");
        var project=new MavenProject();project.setFile(temporary.resolve("pom.xml").toFile());
        var mojo=new VernacCompileMojo();mojo.setProject(project);mojo.setSourceDirectory(temporary.resolve("src/main/vernac").toFile());
        Path output=temporary.resolve("target/generated-sources/vernac");mojo.setOutputDirectory(output.toFile());mojo.execute();
        Path imports=temporary.resolve("target/generated-resources/vernac-application").resolve(org.vernac.compiler.application.ApplicationBindings.IMPORTS);
        assertThat(Files.readString(imports)).contains("example.app.configuration.__VernacApplication");
        assertThat(Files.readString(output.resolve("example/app/configuration/__VernacApplication.java"))).contains("UseCaseAccessAudit.verify");
        Files.writeString(application,"application example.app {}");mojo.execute();assertThat(Files.exists(imports)).isFalse();
        assertThat(Files.exists(output.resolve("example/app/configuration/__VernacApplication.java"))).isFalse();
    }

    @Test
    void debuggerExampleKeepsAdapterAndListenerMappingsThroughMavenComposition(@TempDir Path temporary) throws Exception {
        Path input=Path.of("../examples/debugger/src/main/vernac");
        Path source=temporary.resolve("src/main/vernac");
        try(var paths=Files.walk(input)) {
            for(var file:paths.filter(Files::isRegularFile).toList()) {
                Path target=source.resolve(input.relativize(file));Files.createDirectories(target.getParent());Files.copy(file,target);
            }
        }
        var mojo=new VernacCompileMojo();mojo.setSourceDirectory(source.toFile());
        Path output=temporary.resolve("target/generated-sources/vernac");
        mojo.setOutputDirectory(output.toFile());mojo.setProject(new MavenProject());mojo.execute();
        var entries=org.vernac.compiler.debug.BehaviorSourceMap.read(output).entries();
        assertThat(entries).anyMatch(e->e.javaClass().contains(".adapter.inbound.event.__VernacBehavior_"));
        assertThat(entries).anyMatch(e->e.javaClass().endsWith(".adapter.outbound.mapping.LocalLabelArchiveMappings"));
        assertThat(entries).anyMatch(e->e.javaClass().endsWith(".adapter.inbound.http.LabelApi"));
        assertThat(entries).anyMatch(e->e.javaClass().endsWith(".__VernacValidation_LabelChecked"));
        for(var entry:entries)assertThat(org.vernac.compiler.debug.BehaviorSourceMap.hash(
                Files.readString(output.resolve(entry.javaFile())))).isEqualTo(entry.javaHash());
    }

    @Test
    void applicationCompositionPreservesUsableBehaviorDebugMappings(@TempDir Path temporary) throws Exception {
        Path source=temporary.resolve("src/main/vernac/example/demo/model.vernac");Files.createDirectories(source.getParent());
        Files.writeString(source,"namespace example.demo; value Name(String) behavior {public String display() java {return self.string();}};");
        var mojo=new VernacCompileMojo();mojo.setSourceDirectory(temporary.resolve("src/main/vernac").toFile());
        Path output=temporary.resolve("target/generated-sources/vernac");mojo.setOutputDirectory(output.toFile());mojo.setProject(new MavenProject());mojo.execute();
        var map=org.vernac.compiler.debug.BehaviorSourceMap.read(output);assertThat(map.entries()).isNotEmpty();
        for(var entry:map.entries())assertThat(org.vernac.compiler.debug.BehaviorSourceMap.hash(Files.readString(output.resolve(entry.javaFile())))).isEqualTo(entry.javaHash());
    }

    @Test
    @DisplayName("Kompiliert gefundene .vernac-Dateien und legt Java-Klassen im Zielordner ab")
    void shouldCompileVernacFiles(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src/main/vernac");
        Path outDir = tempDir.resolve("target/generated-sources/vernac");
        Files.createDirectories(srcDir.resolve("com/example/demo"));

        String sampleDsl = """
                namespace com.example.demo;
                
                id OrderId;
                value OrderReference(OrderId id, Title title);
                """;

        Files.writeString(srcDir.resolve("com/example/demo/orders.vernac"), sampleDsl);

        Files.writeString(srcDir.resolve("com/example/demo/title.vernac"),
                "namespace com.example.demo; value Title(String value);");

        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(srcDir.toFile());
        mojo.setOutputDirectory(outDir.toFile());
        MavenProject project = new MavenProject();
        mojo.setProject(project);

        mojo.execute();

        assertThat(project.getCompileSourceRoots()).contains(outDir.toString());

        Path packageDir = outDir.resolve("com/example/demo/domain");
        assertThat(Files.exists(packageDir.resolve("OrderId.java"))).isTrue();
        assertThat(Files.exists(packageDir.resolve("Title.java"))).isTrue();
        assertThat(Files.exists(packageDir.resolve("OrderReference.java"))).isTrue();
    }

    @Test
    @DisplayName("Wirft MojoFailureException bei Syntaxfehlern in der DSL")
    void shouldFailOnSyntaxError(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src/main/vernac");
        Path outDir = tempDir.resolve("target/generated-sources/vernac");
        Files.createDirectories(srcDir);

        Files.writeString(srcDir.resolve("broken.vernac"), "this is not valid vernac syntax !!!");

        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(srcDir.toFile());
        mojo.setOutputDirectory(outDir.toFile());
        mojo.setProject(new MavenProject());

        assertThatThrownBy(mojo::execute)
                .isInstanceOf(MojoFailureException.class)
                .hasMessageContaining("Failed to compile Vernac project");
    }

    @Test
    void rejectsInvalidProjectBeforeWritingAnySources(@TempDir Path root) throws Exception {
        Path source = root.resolve("src");
        Files.createDirectories(source.resolve("example"));
        Files.writeString(source.resolve("example/good.vernac"),
                "namespace example; id TaskId;");
        Files.writeString(source.resolve("example/bad.vernac"),
                "namespace example; value Broken(Missing value);");
        Path output = root.resolve("generated");
        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(source.toFile());
        mojo.setOutputDirectory(output.toFile());
        MavenProject project = new MavenProject();
        mojo.setProject(project);
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class)
                .hasMessageContaining("bad.vernac").hasMessageContaining("Missing");
        assertThat(output).doesNotExist();
        assertThat(project.getCompileSourceRoots()).isEmpty();
    }

    @Test
    void distinguishesFilesystemFailureFromInvalidDsl(@TempDir Path root) throws Exception {
        Path source = root.resolve("not-a-directory");
        Files.writeString(source, "placeholder");
        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(source.toFile());
        mojo.setOutputDirectory(root.resolve("generated").toFile());
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoExecutionException.class)
                .hasMessageContaining("not a directory");
    }

    @Test
    void reconcilesRemovedLastFileAndRemovedSourceDirectory(@TempDir Path root) throws Exception {
        Path source = root.resolve("src");
        Path namespace = source.resolve("example");
        Path output = root.resolve("generated");
        Files.createDirectories(namespace);
        Path input = namespace.resolve("model.vernac");
        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(source.toFile());
        mojo.setOutputDirectory(output.toFile());
        Files.writeString(input, "namespace example; id TaskId;");
        mojo.execute();
        Path generated = output.resolve("example/domain/TaskId.java");
        assertThat(generated).exists();
        Files.delete(input);
        mojo.execute();
        assertThat(generated).doesNotExist();
        Files.writeString(input, "namespace example; id TaskId;");
        mojo.execute();
        Files.delete(input);
        Files.delete(namespace);
        Files.delete(source);
        mojo.execute();
        assertThat(generated).doesNotExist();
    }

    @Test
    void compilerFailurePreservesPreviousOutputAndManifest(@TempDir Path root) throws Exception {
        Path source = root.resolve("src");
        Files.createDirectories(source.resolve("example"));
        Path input = source.resolve("example/model.vernac");
        Path output = root.resolve("generated");
        VernacCompileMojo mojo = new VernacCompileMojo();
        mojo.setSourceDirectory(source.toFile());
        mojo.setOutputDirectory(output.toFile());
        Files.writeString(input, "namespace example; id TaskId;");
        mojo.execute();
        String previous = Files.readString(output.resolve("example/domain/TaskId.java"));
        String manifest = Files.readString(output.resolve(".vernac-generated-sources"));
        Files.writeString(input, "namespace example; value Broken(Missing value);");
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class);
        assertThat(Files.readString(output.resolve("example/domain/TaskId.java"))).isEqualTo(previous);
        assertThat(Files.readString(output.resolve(".vernac-generated-sources"))).isEqualTo(manifest);
    }
    @Test
    void applicationDefinitionMustBeValidAndExecutableBeforeWritingSources(@TempDir Path root) throws Exception {
        Path sources=root.resolve("src/main/vernac/example");Files.createDirectories(sources);
        Files.writeString(sources.resolve("model.vernac"),"namespace example; value Name(String);");
        Path file=root.resolve("vernac-application.vapplication");
        Files.writeString(file,"application example.shop {bind example.Unknown to example.Other;}");
        VernacCompileMojo mojo=new VernacCompileMojo();
        mojo.setSourceDirectory(root.resolve("src/main/vernac").toFile());
        mojo.setOutputDirectory(root.resolve("target/generated-sources/vernac").toFile());
        MavenProject project=new MavenProject();project.setFile(root.resolve("pom.xml").toFile());mojo.setProject(project);
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class).hasMessageContaining("Binding requires");
        assertThat(Files.exists(root.resolve("target/generated-sources/vernac/example/domain/Name.java"))).isFalse();
        Files.writeString(file,"application example.shop {}");mojo.execute();
        assertThat(Files.exists(root.resolve("target/generated-sources/vernac/example/domain/Name.java"))).isTrue();
    }
}
