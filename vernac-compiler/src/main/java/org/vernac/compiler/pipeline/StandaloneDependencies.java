// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.http.HttpTransporterFactory;
import org.eclipse.aether.util.filter.DependencyFilterUtils;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Resolves the runtime classpath of a standalone application through Maven Resolver. */
final class StandaloneDependencies {
    private StandaloneDependencies() { }

    static List<Path> resolve(List<String> coordinates) throws IOException {
        if (coordinates == null || coordinates.isEmpty()) return List.of();
        var dependencies = coordinates.stream().map(StandaloneDependencies::dependency).toList();
        var locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.addService(TransporterFactory.class, HttpTransporterFactory.class);
        var system = locator.getService(RepositorySystem.class);
        if (system == null) throw new IOException("Cannot initialize the standalone dependency resolver");
        var session = MavenRepositorySystemUtils.newSession();
        session.setSystemProperties(System.getProperties());
        var cache = Path.of(System.getProperty("user.home"), ".m2", "repository");
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session, new LocalRepository(cache.toString())));
        session.setIgnoreArtifactDescriptorRepositories(true);
        session.setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(false, false));
        var central = new RemoteRepository.Builder("central", "default", "https://repo.maven.apache.org/maven2")
                .setPolicy(new RepositoryPolicy(true, RepositoryPolicy.UPDATE_POLICY_NEVER, RepositoryPolicy.CHECKSUM_POLICY_FAIL))
                .setSnapshotPolicy(new RepositoryPolicy(false, RepositoryPolicy.UPDATE_POLICY_NEVER, RepositoryPolicy.CHECKSUM_POLICY_FAIL))
                .build();
        try {
            var request = new DependencyRequest(new CollectRequest(dependencies, List.of(), List.of(central)),
                    DependencyFilterUtils.classpathFilter("runtime"));
            return system.resolveDependencies(session, request).getArtifactResults().stream()
                    .map(result -> result.getArtifact().getFile().toPath()).toList();
        } catch (DependencyResolutionException failure) {
            Throwable cause = failure;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            throw new IOException("Cannot resolve the standalone dependency classpath: " + failure.getMessage()
                    + " (" + cause.getMessage() + ")", failure);
        }
    }

    private static Dependency dependency(String coordinate) {
        if (!coordinate.matches("[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[A-Za-z0-9_.+-]+")
                || coordinate.endsWith("-SNAPSHOT") || coordinate.endsWith(":LATEST") || coordinate.endsWith(":RELEASE"))
            throw new IllegalArgumentException("Expected an exact released dependency in group:artifact:version form: " + coordinate);
        return new Dependency(new DefaultArtifact(coordinate), "compile");
    }
}
