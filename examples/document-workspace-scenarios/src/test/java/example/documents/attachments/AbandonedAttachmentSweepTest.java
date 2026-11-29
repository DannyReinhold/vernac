// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.*;

import example.documents.attachments.domain.*;
import example.documents.attachments.usecase.AbandonAttachmentReservation;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.pagination.OffsetPage;
import org.vernac.runtime.pagination.OffsetQuery;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

class AbandonedAttachmentSweepTest {
    @Test
    void activeWritersExcludeRecoveryAndAbandonedReservationsAreSweptAfterRelease(@TempDir Path directory)
            throws Exception {
        var tenant = TenantId.of(UUID.randomUUID());
        var attachment = DocumentAttachment.create(WorkspaceDocumentId.create(), UploadVersion.create(),
                AttachmentName.of("example.pdf"), AttachmentPhase.RESERVED);
        var repository = new DocumentAttachments() {
            @Override public DocumentAttachment byId(AttachmentId id) { return attachment; }
            @Override public DocumentAttachment save(DocumentAttachment value) { return value; }
            @Override public void delete(DocumentAttachment value) { throw new AssertionError(); }
            @Override public Optional<DocumentAttachment> byDocumentVersion(WorkspaceDocumentId document,
                    UploadVersion version) { throw new AssertionError(); }
            @Override public OffsetQuery<DocumentAttachment, DocumentAttachmentList> reservations(AttachmentPhase phase) {
                assertEquals(tenant, TenantContext.requireTenant());
                return request -> new OffsetPage<>(attachment.phase() == phase
                        ? DocumentAttachmentList.of(attachment) : DocumentAttachmentList.of(), request, false);
            }
        };
        var events = new DefaultListableBeanFactory().getBeanProvider(EventHandler.class);
        var abandon = new AbandonAttachmentReservation(events, repository) {
            @Override public void execute(AttachmentId id) {
                assertEquals(tenant, TenantContext.requireTenant());
                assertEquals(attachment.id(), id);
                attachment.abandon();
            }
        };
        var transactions = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        };
        var writer = new LocalUploadExclusion(directory);
        var sweep = new AbandonedAttachmentSweep(new LocalUploadExclusion(directory), transactions,
                repository, abandon, tenant.value().toString());
        try (var lease = writer.acquire(tenant.value())) {
            sweep.sweepConfiguredTenants();
            assertEquals(AttachmentPhase.RESERVED, attachment.phase());
        }
        sweep.sweepConfiguredTenants();
        sweep.sweepConfiguredTenants();
        assertEquals(AttachmentPhase.ABANDONED, attachment.phase());
        assertTrue(TenantContext.currentTenant().isEmpty());
    }
}
