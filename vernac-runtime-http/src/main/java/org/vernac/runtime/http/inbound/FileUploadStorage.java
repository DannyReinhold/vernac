// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.UUID;

/** Private local storage for immutable uploaded versions. The caller authorizes each operation. */
@NullMarked
public final class FileUploadStorage {
    private final Path root;

    public FileUploadStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public MultipartUpload.Staging<UUID> staging(UUID tenant) {
        return () -> staging(tenant, UUID.randomUUID()).open();
    }

    /**
     * Stages a fresh version reserved by the application before streaming.
     * The application must serialize lifecycle operations for that reservation.
     */
    public MultipartUpload.Staging<UUID> staging(UUID tenant, UUID version) {
        return () -> {
            Path directory = root.resolve(tenant.toString());
            Files.createDirectories(directory);
            Path pending = Files.createFile(path(tenant, version, ".pending"));
            return new MultipartUpload.Stage<>() {
                private boolean published;

                @Override
                public void write(InputStream source) throws IOException {
                    if (published) throw new IOException("Upload version is already published.");
                    try (var target = Files.newOutputStream(pending, StandardOpenOption.WRITE)) {
                        source.transferTo(target);
                    }
                }

                @Override
                public UUID complete() throws IOException {
                    if (Files.exists(path(tenant, version, ".approved"), LinkOption.NOFOLLOW_LINKS)) {
                        throw new FileAlreadyExistsException("Approved upload version already exists.");
                    }
                    Files.createLink(path(tenant, version, ".quarantine"), pending);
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

    /**
     * Recovers a completed upload whose reservation is still awaiting registration.
     * Call only after excluding writers and while holding the application's reservation
     * lock. A partial upload remains private and must be abandoned separately.
     */
    public boolean recoverCompletedUpload(UUID tenant, UUID version) throws IOException {
        Path quarantined = path(tenant, version, ".quarantine");
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(quarantined, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return false;
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Quarantined upload is not a regular file.");
        }
        // An interrupted writer may have published the hard link without closing the stage.
        Files.deleteIfExists(path(tenant, version, ".pending"));
        return true;
    }

    public InputStream openForReview(UUID tenant, UUID version) throws IOException {
        return Files.newInputStream(path(tenant, version, ".quarantine"));
    }

    public enum ScanVerdict { CLEAN, REJECTED }

    /** A clean verdict requires consuming the entire version. Rejection can stop early. */
    @FunctionalInterface
    public interface Scanner {
        ScanVerdict scan(InputStream content) throws IOException;
    }

    /** Scans one quarantined version. The application records the result before approving or discarding it. */
    public ScanVerdict scan(UUID tenant, UUID version, Scanner scanner) throws IOException {
        Objects.requireNonNull(scanner);
        try (var content = openForReview(tenant, version)) {
            var verdict = Objects.requireNonNull(scanner.scan(content));
            if (verdict == ScanVerdict.CLEAN && content.read() != -1) {
                throw new IOException("A clean scan must consume the complete file version.");
            }
            return verdict;
        }
    }

    /** Repeating approval for the same tenant and version succeeds if it is already approved. */
    public void approve(UUID tenant, UUID version) throws IOException {
        Path approved = path(tenant, version, ".approved");
        try {
            Files.move(path(tenant, version, ".quarantine"), approved, StandardCopyOption.ATOMIC_MOVE);
        } catch (NoSuchFileException missing) {
            if (!Files.isRegularFile(approved, LinkOption.NOFOLLOW_LINKS)) throw missing;
        }
    }

    public boolean discardQuarantined(UUID tenant, UUID version) throws IOException {
        return Files.deleteIfExists(path(tenant, version, ".quarantine"));
    }

    /** Deletes an exact version after the application has durably retired it. */
    public boolean discardVersion(UUID tenant, UUID version) throws IOException {
        // A concurrent approval can move content only from quarantine to approved.
        // Delete in that order, so either the move or the removal wins at the source.
        boolean quarantined = discardQuarantined(tenant, version);
        boolean approved = Files.deleteIfExists(path(tenant, version, ".approved"));
        return quarantined || approved;
    }

    /**
     * Cleans up an abandoned reservation after the application has excluded all writers.
     * The application must never reuse this version after abandonment.
     */
    public void discardAbandonedUpload(UUID tenant, UUID version) throws IOException {
        Files.deleteIfExists(path(tenant, version, ".pending"));
        Files.deleteIfExists(path(tenant, version, ".quarantine"));
    }

    public InputStream openApproved(UUID tenant, UUID version) throws IOException {
        return Files.newInputStream(path(tenant, version, ".approved"));
    }

    private Path path(UUID tenant, UUID version, String state) {
        return root.resolve(tenant.toString()).resolve(version + state);
    }
}
