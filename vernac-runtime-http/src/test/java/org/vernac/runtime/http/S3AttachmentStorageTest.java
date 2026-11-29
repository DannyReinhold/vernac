// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.runtime.http.inbound.S3AttachmentStorage;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class S3AttachmentStorageTest {
    @Test
    void stagesRecoversApprovesAndDeletesExactTenantVersion(@TempDir Path spool) throws Exception {
        var objects = new ConcurrentHashMap<String, byte[]>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String key = exchange.getRequestURI().getPath();
                var content = objects.get(key);
                switch (exchange.getRequestMethod()) {
                    case "PUT" -> {
                        if (!"*".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                            exchange.sendResponseHeaders(400, -1);
                            return;
                        }
                        var previous = objects.putIfAbsent(key, exchange.getRequestBody().readAllBytes());
                        exchange.sendResponseHeaders(previous == null ? 200 : 412, -1);
                    }
                    case "HEAD" -> exchange.sendResponseHeaders(content == null ? 404 : 200, -1);
                    case "GET" -> {
                        exchange.sendResponseHeaders(content == null ? 404 : 200, content == null ? -1 : content.length);
                        if (content != null) exchange.getResponseBody().write(content);
                    }
                    case "DELETE" -> {
                        objects.remove(key);
                        exchange.sendResponseHeaders(204, -1);
                    }
                    default -> exchange.sendResponseHeaders(405, -1);
                }
            }
        });
        server.start();
        try (var client = S3Client.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .forcePathStyle(true)
                .serviceConfiguration(S3Configuration.builder().chunkedEncodingEnabled(false).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .build()) {
            verifyLifecycle(client, "attachments", spool);
            assertTrue(objects.isEmpty());
        } finally {
            server.stop(0);
        }
    }
    @Test
    @EnabledIfEnvironmentVariable(named = "VERNAC_S3_TEST_ENDPOINT", matches = ".+")
    void implementsTheLifecycleAgainstAnActualS3CompatibleService(@TempDir Path spool) throws Exception {
        try (var client = S3Client.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create(System.getenv("VERNAC_S3_TEST_ENDPOINT")))
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        System.getenv("VERNAC_S3_TEST_ACCESS_KEY"), System.getenv("VERNAC_S3_TEST_SECRET_KEY"))))
                .build()) {
            String bucket = "vernac-fixture-" + UUID.randomUUID();
            client.createBucket(request -> request.bucket(bucket));
            verifyLifecycle(client, bucket, spool);
            client.deleteBucket(request -> request.bucket(bucket));
        }
    }

    private void verifyLifecycle(S3Client client, String bucket, Path spool) throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        var storage = new S3AttachmentStorage(client, bucket, "test", spool);
        var interrupted = storage.staging(tenant, version).open();
        interrupted.write(new ByteArrayInputStream(new byte[] {1, 2}));
        assertEquals(version, interrupted.complete());
        var recovered = new S3AttachmentStorage(client, bucket, "test", spool);
        assertTrue(recovered.recoverCompletedUpload(tenant, version));
        assertFalse(recovered.recoverCompletedUpload(other, version));
        assertThrows(NoSuchFileException.class, () -> recovered.openApproved(tenant, version));
        try (var duplicate = recovered.staging(tenant, version).open()) {
            duplicate.write(new ByteArrayInputStream(new byte[] {3}));
            assertThrows(FileAlreadyExistsException.class, duplicate::complete);
        }
        recovered.approve(tenant, version);
        recovered.approve(tenant, version);
        assertThrows(NoSuchFileException.class, () -> recovered.openForReview(tenant, version));
        assertThrows(NoSuchFileException.class, () -> recovered.openApproved(other, version));
        try (var approved = recovered.openApproved(tenant, version)) {
            assertArrayEquals(new byte[] {1, 2}, approved.readAllBytes());
        }
        assertFalse(recovered.discardVersion(other, version));
        assertTrue(recovered.discardVersion(tenant, version));
        assertFalse(recovered.discardVersion(tenant, version));
    }
}
