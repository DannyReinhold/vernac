// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.Part;
import org.jspecify.annotations.NullMarked;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.vernac.runtime.tenancy.TenantContext;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** Coordinates the application transactions on either side of bounded upload staging. */
@NullMarked
public final class AttachmentUpload {
    private AttachmentUpload() {}

    @FunctionalInterface
    public interface Reserve {
        /** Authorize the operation and commit the fresh version reservation before returning. */
        UUID commit() throws IOException;
    }

    @FunctionalInterface
    public interface Register<T> {
        /** Commit the application association and its scan event for the staged version. */
        T commit(UUID version) throws IOException;
    }

    /**
     * Invokes reservation and registration in the verified tenant scope.
     * If registration fails or its outcome is uncertain, the durable reservation
     * allows the application to resume or abandon it without deleting committed content.
     */
    public static <T> T submit(Part part, long maximumBytes, AttachmentStorage storage,
                               Reserve reserve, Register<T> register) throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Attachment upload needs separate reservation and registration transactions.");
        }
        var tenant = TenantContext.requireTenant();
        MultipartUpload.checkSize(part, maximumBytes);
        UUID version = Objects.requireNonNull(reserve.commit());
        requireSameTenant(tenant.value());
        UUID staged = MultipartUpload.stage(part, maximumBytes, storage.staging(tenant.value(), version));
        if (!version.equals(staged)) throw new IOException("Storage published a different upload version.");
        requireSameTenant(tenant.value());
        return register.commit(version);
    }

    private static void requireSameTenant(UUID tenant) throws IOException {
        if (!tenant.equals(TenantContext.requireTenant().value())) {
            throw new IOException("The upload reservation tenant changed.");
        }
    }
}
