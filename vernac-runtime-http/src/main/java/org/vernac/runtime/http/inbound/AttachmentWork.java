// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import org.jspecify.annotations.NullMarked;
import org.vernac.runtime.tenancy.TenantContext;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/**
 * Storage operations for application workers running in a verified tenant scope.
 * The listener must load the attachment or reservation and verify the expected
 * version and lifecycle state before invoking an operation.
 */
@NullMarked
public final class AttachmentWork {
    private final AttachmentStorage storage;

    public AttachmentWork(AttachmentStorage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    public AttachmentStorage.ScanVerdict scan(UUID version, AttachmentStorage.Scanner scanner) throws IOException {
        return storage.scan(tenant(), version, scanner);
    }

    public void approve(UUID version) throws IOException {
        storage.approve(tenant(), version);
    }

    public boolean discardRetired(UUID version) throws IOException {
        return storage.discardVersion(tenant(), version);
    }

    public boolean recoverCompletedUpload(UUID version) throws IOException {
        return storage.recoverCompletedUpload(tenant(), version);
    }

    public void discardAbandonedUpload(UUID version) throws IOException {
        storage.discardAbandonedUpload(tenant(), version);
    }

    private static UUID tenant() {
        return TenantContext.requireTenant().value();
    }
}
