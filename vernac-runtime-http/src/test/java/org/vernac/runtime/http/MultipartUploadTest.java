// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http;

import jakarta.servlet.http.Part;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.runtime.http.inbound.InboundHttpErrors;
import org.vernac.runtime.http.inbound.AttachmentStorage;
import org.vernac.runtime.http.inbound.AttachmentWork;
import org.vernac.runtime.http.inbound.AttachmentUpload;
import org.vernac.runtime.tenancy.TenancyException;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.http.inbound.MultipartUpload;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MultipartUploadTest {
    @Test
    void transfersAtTheLimitAndClosesTheStreamEvenIfAReferenceEscapes() throws IOException {
        var source = new Content(3);
        var escaped = new AtomicReference<InputStream>();
        var target = new ByteArrayOutputStream();
        long copied = MultipartUpload.transfer(part(source, 3), 3, stream -> {
            escaped.set(stream);
            return stream.transferTo(target);
        });
        assertEquals(3L, copied);
        assertArrayEquals(new byte[3], target.toByteArray());
        assertTrue(source.closed);
        assertThrows(IOException.class, () -> escaped.get().read());
    }

    @Test
    void rejectsOversizedMetadataBeforeOpeningAndCountsActualBytesWhileCopying() {
        var unopened = part(null, 4);
        assertThrows(MultipartUpload.LimitExceeded.class,
                () -> MultipartUpload.transfer(unopened, 3, stream -> fail("Receiver was called")));

        var source = new Content(4);
        var target = new ByteArrayOutputStream();
        var failure = assertThrows(MultipartUpload.LimitExceeded.class,
                () -> MultipartUpload.transfer(part(source, 2), 3, stream -> stream.transferTo(target)));
        assertEquals(3, target.size());
        assertTrue(source.closed);
        assertEquals(413, InboundHttpErrors.defaultReply(failure).status());
        assertEquals("UPLOAD_TOO_LARGE", InboundHttpErrors.defaultReply(failure).code());
    }

    @Test
    void rejectsPartialConsumptionAndClosesOnStorageFailure() {
        var partial = new Content(2);
        assertThrows(IOException.class, () -> MultipartUpload.transfer(part(partial, 2), 3, InputStream::read));
        assertTrue(partial.closed);

        var aborted = new Content(2);
        var failure = new IOException("Storage unavailable");
        assertSame(failure, assertThrows(IOException.class,
                () -> MultipartUpload.transfer(part(aborted, 2), 3, stream -> { throw failure; })));
        assertTrue(aborted.closed);
    }

    @Test
    void clearsPartialStorageAndCompletesOnlyAfterValidatedTransfer(@TempDir Path directory) throws IOException {
        Path pending = directory.resolve("pending");
        Path quarantined = directory.resolve("quarantine");
        MultipartUpload.Staging<Path> storage = () -> new MultipartUpload.Stage<>() {
            @Override
            public void write(InputStream stream) throws IOException {
                try (var target = Files.newOutputStream(pending)) {
                    stream.transferTo(target);
                }
            }

            @Override
            public Path complete() throws IOException {
                return Files.move(pending, quarantined);
            }

            @Override
            public void close() throws IOException {
                Files.deleteIfExists(pending);
            }
        };
        assertThrows(MultipartUpload.LimitExceeded.class,
                () -> MultipartUpload.stage(part(new Content(4), 2), 3, storage));
        assertFalse(Files.exists(pending));
        assertFalse(Files.exists(quarantined));
        assertEquals(quarantined, MultipartUpload.stage(part(new Content(3), 3), 3, storage));
        assertFalse(Files.exists(pending));
        assertArrayEquals(new byte[3], Files.readAllBytes(quarantined));
    }

    @Test
    void quarantinedVersionsArePrivateUntilApproved(@TempDir Path root) throws IOException {
        var storage = new FileUploadStorage(root);
        var tenant = UUID.randomUUID();
        var otherTenant = UUID.randomUUID();
        var rejected = MultipartUpload.stage(part(new Content(2), 2), 3, storage.staging(tenant));
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant, rejected));
        assertTrue(storage.discardQuarantined(tenant, rejected));
        assertThrows(NoSuchFileException.class, () -> storage.approve(tenant, rejected));

        var version = MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant));
        try (var review = storage.openForReview(tenant, version)) {
            assertArrayEquals(new byte[3], review.readAllBytes());
        }
        assertThrows(NoSuchFileException.class, () -> storage.approve(otherTenant, version));
        storage.approve(tenant, version);
        var reopened = new FileUploadStorage(root);
        assertDoesNotThrow(() -> reopened.approve(tenant, version));
        assertThrows(NoSuchFileException.class, () -> reopened.approve(otherTenant, version));
        assertThrows(NoSuchFileException.class, () -> reopened.approve(tenant, rejected));
        assertFalse(storage.discardQuarantined(tenant, version));
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(otherTenant, version));
        try (var approved = storage.openApproved(tenant, version)) {
            assertArrayEquals(new byte[3], approved.readAllBytes());
        }
        assertThrows(MultipartUpload.LimitExceeded.class,
                () -> MultipartUpload.stage(part(new Content(4), 2), 3, storage.staging(tenant)));
        try (var remaining = Files.list(root.resolve(tenant.toString()))) {
            assertEquals(1, remaining.count());
        }
    }

    @Test
    void cleanupTargetsOneTenantAndVersionAndCanBeRetried(@TempDir Path root) throws IOException {
        var storage = new FileUploadStorage(root);
        var tenant = UUID.randomUUID();
        var otherTenant = UUID.randomUUID();
        var approved = MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant));
        var quarantined = MultipartUpload.stage(part(new Content(2), 2), 3, storage.staging(tenant));
        storage.approve(tenant, approved);

        assertFalse(storage.discardVersion(otherTenant, approved));
        assertTrue(storage.discardVersion(tenant, quarantined));
        assertThrows(NoSuchFileException.class, () -> storage.approve(tenant, quarantined));
        try (var content = storage.openApproved(tenant, approved)) {
            assertArrayEquals(new byte[3], content.readAllBytes());
        }
        assertTrue(storage.discardVersion(tenant, approved));
        assertFalse(new FileUploadStorage(root).discardVersion(tenant, approved));
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant, approved));
    }

    @Test
    void scannerFailureLeavesExactVersionAvailableForRetry(@TempDir Path root) throws IOException {
        var storage = new FileUploadStorage(root);
        UUID tenant = UUID.randomUUID();
        UUID version = MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant));
        var stream = new AtomicReference<InputStream>();
        assertThrows(IOException.class, () -> storage.scan(tenant, version, content -> {
            stream.set(content);
            assertEquals(0, content.read());
            throw new IOException("Scanner temporarily unavailable");
        }));
        assertThrows(IOException.class, () -> stream.get().read());
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant, version));
        assertThrows(NoSuchFileException.class, () -> storage.scan(UUID.randomUUID(), version,
                content -> fail("A foreign tenant's bytes reached the scanner")));
        assertEquals(AttachmentStorage.ScanVerdict.CLEAN, storage.scan(tenant, version, content -> {
            assertEquals(3, content.readAllBytes().length);
            return AttachmentStorage.ScanVerdict.CLEAN;
        }));
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant, version));
        storage.approve(tenant, version);
        assertThrows(NoSuchFileException.class, () -> storage.scan(tenant, version,
                content -> fail("An approved version is no longer in quarantine")));
    }

    @Test
    void aPartialScanCanRejectButCannotClearAVersion(@TempDir Path root) throws IOException {
        var storage = new FileUploadStorage(root);
        UUID tenant = UUID.randomUUID();
        UUID version = MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant));
        assertThrows(IOException.class, () -> storage.scan(tenant, version, content -> {
            assertEquals(0, content.read());
            return AttachmentStorage.ScanVerdict.CLEAN;
        }));
        assertEquals(AttachmentStorage.ScanVerdict.REJECTED, storage.scan(tenant, version, content -> {
            assertEquals(0, content.read());
            return AttachmentStorage.ScanVerdict.REJECTED;
        }));
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant, version));
        assertEquals(AttachmentStorage.ScanVerdict.CLEAN, new FileUploadStorage(root)
                .scan(tenant, version, content -> {
                    assertArrayEquals(new byte[3], content.readNBytes(3));
                    return AttachmentStorage.ScanVerdict.CLEAN;
                }));
    }

    @Test
    void reservedVersionsCanBeCleanedAfterInterruptedStagingOrPublication(@TempDir Path root) throws IOException {
        UUID tenant = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID();
        UUID partial = UUID.randomUUID();
        UUID published = UUID.randomUUID();
        var storage = new FileUploadStorage(root);
        var abandoned = storage.staging(tenant, partial).open();
        abandoned.write(new ByteArrayInputStream(new byte[] {1}));
        assertThrows(IOException.class, () -> storage.staging(tenant, partial).open());

        var staged = storage.staging(tenant, published).open();
        staged.write(new ByteArrayInputStream(new byte[] {2}));
        assertEquals(published, staged.complete());
        assertThrows(IOException.class, () -> staged.write(new ByteArrayInputStream(new byte[] {3})));

        // Simulate restarting after the writer stopped without closing either stage.
        var restarted = new FileUploadStorage(root);
        restarted.discardAbandonedUpload(otherTenant, published);
        try (var input = restarted.openForReview(tenant, published)) {
            assertArrayEquals(new byte[] {2}, input.readAllBytes());
        }
        restarted.discardAbandonedUpload(tenant, partial);
        restarted.discardAbandonedUpload(tenant, published);
        restarted.discardAbandonedUpload(tenant, published);
        try (var remaining = Files.list(root.resolve(tenant.toString()))) {
            assertEquals(0, remaining.count());
        }
    }

    @Test
    void reservedStagingDoesNotOverwriteImmutableVersions(@TempDir Path root) throws IOException {
        UUID tenant = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        var storage = new FileUploadStorage(root);
        assertEquals(version, MultipartUpload.stage(part(new Content(2), 2), 3, storage.staging(tenant, version)));
        assertThrows(IOException.class,
                () -> MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant, version)));
        storage.approve(tenant, version);
        assertThrows(IOException.class,
                () -> MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(tenant, version)));
        try (var input = storage.openApproved(tenant, version)) {
            assertArrayEquals(new byte[2], input.readAllBytes());
        }
    }

    @Test
    void completedReservationCanBeRegisteredAfterRestartWithoutLeakingPendingBytes(@TempDir Path root)
            throws IOException {
        UUID tenant = UUID.randomUUID();
        UUID complete = UUID.randomUUID();
        UUID incomplete = UUID.randomUUID();
        var original = new FileUploadStorage(root);
        var finished = original.staging(tenant, complete).open();
        finished.write(new ByteArrayInputStream(new byte[] {1, 2}));
        finished.complete();
        original.staging(tenant, incomplete).open().write(new ByteArrayInputStream(new byte[] {3}));

        var restarted = new FileUploadStorage(root);
        assertFalse(restarted.recoverCompletedUpload(UUID.randomUUID(), complete));
        assertFalse(restarted.recoverCompletedUpload(tenant, incomplete));
        assertTrue(restarted.recoverCompletedUpload(tenant, complete));
        assertTrue(restarted.recoverCompletedUpload(tenant, complete));
        try (var quarantined = restarted.openForReview(tenant, complete)) {
            assertArrayEquals(new byte[] {1, 2}, quarantined.readAllBytes());
        }
        restarted.discardAbandonedUpload(tenant, incomplete);
        restarted.approve(tenant, complete);
        assertFalse(restarted.recoverCompletedUpload(tenant, complete));
        assertTrue(restarted.discardVersion(tenant, complete));
        try (var remaining = Files.list(root.resolve(tenant.toString()))) {
            assertEquals(0, remaining.count());
        }
    }

    @Test
    void attachmentWorkUsesTheDeliveryTenantAndCanRetryStorageEffects(@TempDir Path root) throws IOException {
        var storage = new FileUploadStorage(root);
        var owner = TenantId.of(UUID.randomUUID());
        var other = TenantId.of(UUID.randomUUID());
        UUID version = MultipartUpload.stage(part(new Content(3), 3), 3, storage.staging(owner.value()));
        var work = new AttachmentWork(storage);
        assertThrows(TenancyException.class, () -> work.approve(version));

        try (var scope = TenantContext.openVerified(other)) {
            assertFalse(work.recoverCompletedUpload(version));
            assertThrows(NoSuchFileException.class, () -> work.scan(version,
                    stream -> fail("Scanner received another tenant's file")));
            assertThrows(NoSuchFileException.class, () -> work.approve(version));
            assertFalse(work.discardRetired(version));
            work.discardAbandonedUpload(version);
        }

        try (var scope = TenantContext.openVerified(owner)) {
            assertTrue(work.recoverCompletedUpload(version));
            assertEquals(AttachmentStorage.ScanVerdict.CLEAN, work.scan(version, content -> {
                assertArrayEquals(new byte[3], content.readAllBytes());
                return AttachmentStorage.ScanVerdict.CLEAN;
            }));
            work.approve(version);
        }
        try (var scope = TenantContext.openVerified(owner)) {
            work.approve(version);
            assertTrue(work.discardRetired(version));
        }
        try (var scope = TenantContext.openVerified(owner)) {
            assertFalse(work.discardRetired(version));
        }
    }

    @Test
    void uploadCoordinatorPreservesCompletedVersionWhenRegistrationOutcomeIsUncertain(@TempDir Path root)
            throws IOException {
        var storage = new FileUploadStorage(root);
        var owner = TenantId.of(UUID.randomUUID());
        UUID version = UUID.randomUUID();
        var source = new Content(3);
        var failure = new IOException("Registration response lost");
        try (var scope = TenantContext.openVerified(owner)) {
            assertThrows(MultipartUpload.LimitExceeded.class, () -> AttachmentUpload.submit(
                    part(null, 4), 3, storage, () -> fail("Oversized part must not reserve a version"),
                    ignored -> fail("Oversized part must not register")));
            assertSame(failure, assertThrows(IOException.class, () -> AttachmentUpload.submit(
                    part(source, 3), 3, storage, () -> {
                        assertEquals(3, source.available());
                        return version;
                    }, staged -> {
                        assertEquals(version, staged);
                        assertTrue(source.closed);
                        throw failure;
                    })));
            assertTrue(new AttachmentWork(storage).recoverCompletedUpload(version));
            assertThrows(NoSuchFileException.class, () -> storage.openApproved(owner.value(), version));
        }
    }

    private static Part part(InputStream stream, long size) {
        return (Part) Proxy.newProxyInstance(Part.class.getClassLoader(), new Class<?>[] {Part.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getSize" -> size;
                    case "getInputStream" -> {
                        assertNotNull(stream, "The oversized part was opened");
                        yield stream;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class Content extends ByteArrayInputStream {
        private boolean closed;

        private Content(int size) {
            super(new byte[size]);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
