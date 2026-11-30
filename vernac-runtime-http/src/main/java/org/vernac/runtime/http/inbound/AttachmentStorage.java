// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.UUID;

/**
 * Storage port for private, immutable attachment versions. Identity is scoped to
 * the tenant. The application authorizes and serializes lifecycle operations.
 */
@NullMarked
public interface AttachmentStorage {
    /** Publish a fresh reserved version to quarantine only after staging completes. */
    MultipartUpload.Staging<UUID> staging(UUID tenant, UUID version);

    /** Recover a complete quarantined version and clear any leftover staging data. */
    boolean recoverCompletedUpload(UUID tenant, UUID version) throws IOException;

    /** Open only the exact quarantined version. The caller closes the stream. */
    InputStream openForReview(UUID tenant, UUID version) throws IOException;

    /** Promote the exact version. A retry after successful promotion must succeed. */
    void approve(UUID tenant, UUID version) throws IOException;

    /** Remove a retired version. Return false if there was nothing to remove. */
    boolean discardVersion(UUID tenant, UUID version) throws IOException;

    /** Remove staged and quarantined data after the reservation is durably abandoned. */
    void discardAbandonedUpload(UUID tenant, UUID version) throws IOException;

    /** Open only the exact approved version. The caller closes the stream. */
    InputStream openApproved(UUID tenant, UUID version) throws IOException;

    enum ScanVerdict { CLEAN, REJECTED }

    /** A clean verdict requires consuming the entire version. Rejection can stop early. */
    @FunctionalInterface
    interface Scanner {
        ScanVerdict scan(InputStream content) throws IOException;
    }

    /** Scans one quarantined version. The application records the result before approving or discarding it. */
    default ScanVerdict scan(UUID tenant, UUID version, Scanner scanner) throws IOException {
        Objects.requireNonNull(scanner);
        try (var content = openForReview(tenant, version)) {
            var verdict = Objects.requireNonNull(scanner.scan(content));
            if (verdict == ScanVerdict.CLEAN && content.read() != -1) {
                throw new IOException("A clean scan must consume the complete file version.");
            }
            return verdict;
        }
    }

}
