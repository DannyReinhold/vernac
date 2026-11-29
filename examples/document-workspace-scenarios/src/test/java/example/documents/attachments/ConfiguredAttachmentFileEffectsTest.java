// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.*;

import example.documents.attachments.domain.AttachmentScanFinding;
import example.documents.attachments.domain.UploadVersion;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.runtime.http.inbound.AttachmentStorage;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

class ConfiguredAttachmentFileEffectsTest {
    @Test
    void retriesScanningPromotionAndDeletionForTheSelectedTenant(@TempDir Path root) throws IOException {
        var tenant = TenantId.of(UUID.randomUUID());
        var other = TenantId.of(UUID.randomUUID());
        var version = UploadVersion.create();
        var storage = new FileUploadStorage(root);
        byte[] bytes = {1, 2, 3};
        for (var owner : new TenantId[] {tenant, other}) {
            try (var stage = storage.staging(owner.value(), version.value()).open()) {
                stage.write(new ByteArrayInputStream(bytes));
                stage.complete();
            }
        }
        var attempts = new AtomicInteger();
        var effects = new ConfiguredAttachmentFileEffects(storage, content -> {
            if (attempts.incrementAndGet() == 1) throw new IOException("Scanner unavailable");
            assertArrayEquals(bytes, content.readAllBytes());
            return AttachmentStorage.ScanVerdict.CLEAN;
        });
        try (var scope = TenantContext.openVerified(tenant)) {
            assertThrows(UncheckedIOException.class, () -> effects.scan(version));
            assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant.value(), version.value()));
            assertEquals(AttachmentScanFinding.CLEAN, effects.scan(version));
            effects.promote(version);
            effects.promote(version);
            try (var approved = storage.openApproved(tenant.value(), version.value())) {
                assertArrayEquals(bytes, approved.readAllBytes());
            }
            effects.discard(version);
            effects.discard(version);
        }
        assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant.value(), version.value()));
        try (var quarantined = storage.openForReview(other.value(), version.value())) {
            assertArrayEquals(bytes, quarantined.readAllBytes());
        }
    }
}
