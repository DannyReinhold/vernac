// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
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

    /** Select exactly one named file part. Form fields and duplicate parts are rejected. */
    public static Part requiredPart(HttpServletRequest request, String name) throws IOException, ServletException {
        Part selected = null;
        for (Part part : request.getParts()) {
            if (!part.getName().equals(name)) continue;
            if (selected != null || part.getSubmittedFileName() == null || part.getSubmittedFileName().isBlank()) {
                throw new WireValueException("file part");
            }
            selected = part;
        }
        if (selected == null) throw new WireValueException("file part");
        return selected;
    }

    @FunctionalInterface
    public interface Exclusion {
        /** Acquire before reservation and hold until registration returns. */
        Lease acquire(UUID tenant) throws IOException;
    }

    @FunctionalInterface
    public interface Lease extends AutoCloseable {
        @Override void close() throws IOException;
    }

    public static final class Busy extends IOException {
        public Busy() { super("An attachment upload or recovery is in progress."); }
    }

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
        return submit(part, maximumBytes, storage, tenant -> () -> {}, reserve, register);
    }

    public static <T> T submit(Part part, long maximumBytes, AttachmentStorage storage,
                               Exclusion exclusion, Reserve reserve, Register<T> register) throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Attachment upload needs separate reservation and registration transactions.");
        }
        var tenant = TenantContext.requireTenant();
        MultipartUpload.checkSize(part, maximumBytes);
        try (var lease = exclusion.acquire(tenant.value())) {
            UUID version = Objects.requireNonNull(reserve.commit());
            requireSameTenant(tenant.value());
            UUID staged = MultipartUpload.stage(part, maximumBytes, storage.staging(tenant.value(), version));
            if (!version.equals(staged)) throw new IOException("Storage published a different upload version.");
            requireSameTenant(tenant.value());
            return register.commit(version);
        }
    }

    private static void requireSameTenant(UUID tenant) throws IOException {
        if (!tenant.equals(TenantContext.requireTenant().value())) {
            throw new IOException("The upload reservation tenant changed.");
        }
    }
}
