// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import org.jspecify.annotations.NullMarked;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** S3 storage using immutable content and a separate approval marker. */
@NullMarked
public final class S3AttachmentStorage implements AttachmentStorage {
    private final S3Client client;
    private final String bucket;
    private final String prefix;
    private final Path stagingDirectory;

    public S3AttachmentStorage(S3Client client, String bucket, String prefix, Path stagingDirectory) {
        this.client = Objects.requireNonNull(client);
        if (bucket.isBlank()) throw new IllegalArgumentException("An S3 bucket is required.");
        this.bucket = bucket;
        this.prefix = prefix.isEmpty() || prefix.endsWith("/") ? prefix : prefix + "/";
        this.stagingDirectory = stagingDirectory.toAbsolutePath().normalize();
    }

    @Override
    public MultipartUpload.Staging<UUID> staging(UUID tenant, UUID version) {
        return () -> {
            Path pending = pending(tenant, version);
            Files.createDirectories(pending.getParent());
            Files.createFile(pending);
            String key = key(tenant, version);
            return new MultipartUpload.Stage<>() {
                private boolean published;

                @Override
                public void write(InputStream source) throws IOException {
                    if (published) throw new IOException("Upload version is already published.");
                    try (var target = Files.newOutputStream(pending)) {
                        source.transferTo(target);
                    }
                }

                @Override
                public UUID complete() throws IOException {
                    if (exists(approval(key))) throw new FileAlreadyExistsException("Approved upload version");
                    if (!putIfAbsent(key, RequestBody.fromFile(pending))) {
                        throw new FileAlreadyExistsException("Quarantined upload version");
                    }
                    published = true;
                    return version;
                }

                @Override
                public void close() throws IOException {
                    Files.deleteIfExists(pending);
                }
            };
        };
    }

    @Override
    public boolean recoverCompletedUpload(UUID tenant, UUID version) throws IOException {
        String key = key(tenant, version);
        if (exists(approval(key)) || !exists(key)) return false;
        Files.deleteIfExists(pending(tenant, version));
        return true;
    }

    @Override
    public InputStream openForReview(UUID tenant, UUID version) throws IOException {
        String key = key(tenant, version);
        if (exists(approval(key))) throw new NoSuchFileException("Quarantined upload version");
        return open(key);
    }

    @Override
    public void approve(UUID tenant, UUID version) throws IOException {
        String key = key(tenant, version);
        if (!exists(key)) throw new NoSuchFileException("Upload version");
        putIfAbsent(approval(key), RequestBody.empty());
    }

    @Override
    public boolean discardVersion(UUID tenant, UUID version) throws IOException {
        String key = key(tenant, version);
        boolean contentRemoved = deleteIfPresent(key);
        boolean markerRemoved = deleteIfPresent(approval(key));
        return contentRemoved || markerRemoved;
    }

    @Override
    public void discardAbandonedUpload(UUID tenant, UUID version) throws IOException {
        Files.deleteIfExists(pending(tenant, version));
        String key = key(tenant, version);
        if (!exists(approval(key))) deleteIfPresent(key);
    }

    @Override
    public InputStream openApproved(UUID tenant, UUID version) throws IOException {
        String key = key(tenant, version);
        if (!exists(approval(key))) throw new NoSuchFileException("Approved upload version");
        return open(key);
    }

    private Path pending(UUID tenant, UUID version) {
        return stagingDirectory.resolve(tenant.toString()).resolve(version.toString());
    }

    private String key(UUID tenant, UUID version) {
        return prefix + tenant.toString() + "/" + version.toString();
    }

    private static String approval(String key) {
        return key + ".approved";
    }

    private boolean putIfAbsent(String key, RequestBody body) throws IOException {
        return request(() -> {
            try {
                client.putObject(builder -> builder.bucket(bucket).key(key).ifNoneMatch("*"), body);
                return true;
            } catch (S3Exception failure) {
                if (failure.statusCode() == 412) return false;
                throw failure;
            }
        });
    }

    private boolean exists(String key) throws IOException {
        return request(() -> {
            try {
                client.headObject(builder -> builder.bucket(bucket).key(key));
                return true;
            } catch (S3Exception failure) {
                if (failure.statusCode() == 404) return false;
                throw failure;
            }
        });
    }

    private InputStream open(String key) throws IOException {
        return request(() -> client.getObject(builder -> builder.bucket(bucket).key(key)));
    }

    private boolean deleteIfPresent(String key) throws IOException {
        if (!exists(key)) return false;
        request(() -> client.deleteObject(builder -> builder.bucket(bucket).key(key)));
        return true;
    }

    private static <T> T request(Supplier<T> operation) throws IOException {
        try {
            return operation.get();
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) throw new NoSuchFileException("Upload version");
            throw new IOException("S3 attachment request failed with status " + failure.statusCode(), failure);
        } catch (SdkException failure) {
            throw new IOException("S3 attachment request failed.", failure);
        }
    }
}
