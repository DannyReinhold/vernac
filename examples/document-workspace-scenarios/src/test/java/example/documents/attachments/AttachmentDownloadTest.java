// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import example.documents.attachments.adapter.inbound.http.AttachmentWeb;
import example.documents.attachments.domain.*;
import example.documents.attachments.usecase.DownloadAttachment;
import example.documents.attachments.usecase.RegisterAttachment;
import example.documents.attachments.usecase.ReserveAttachment;
import example.documents.attachments.usecase.ShowAttachmentPage;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.authorization.PermissionDecision;
import org.vernac.runtime.authorization.VerifiedActor;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

class AttachmentDownloadTest {
    @Test
    void generatedDownloadRequiresTheMatchingDocumentAndCommittedAvailability(@TempDir Path root) throws Exception {
        var owner = WorkspaceDocument.create();
        var version = UploadVersion.create();
        var attachment = DocumentAttachment.create(owner.id(), version, AttachmentName.of("Minutes.pdf"),
                AttachmentPhase.RESERVED);
        var repository = new SingleAttachment(attachment);
        var mayDownload = new java.util.concurrent.atomic.AtomicBoolean(true);
        var guard = new AuthorizationGuard(
                () -> Optional.of(new VerifiedActor("fixture", "reader", VerifiedActor.Kind.HUMAN)),
                request -> mayDownload.get() ? PermissionDecision.ALLOW : PermissionDecision.DENY);
        var events = new DefaultListableBeanFactory().getBeanProvider(EventHandler.class);
        var storage = new FileUploadStorage(root);
        var documents = new WorkspaceDocuments() {
            @Override public WorkspaceDocument byId(WorkspaceDocumentId id) { return owner; }
            @Override public WorkspaceDocument save(WorkspaceDocument document) { throw new AssertionError(); }
            @Override public void delete(WorkspaceDocument document) { throw new AssertionError(); }
        };
        var controller = new AttachmentWeb(new ShowAttachmentPage(events, documents, guard),
                new ReserveAttachment(events, documents, repository, new RandomUploadVersionAllocator(), guard),
                new RegisterAttachment(events, repository, guard),
                new DownloadAttachment(events, repository, guard), storage);
        var web = MockMvcBuilders.standaloneSetup(controller).build();

        var tenant = TenantId.of(UUID.randomUUID());
        byte[] bytes = {1, 2, 3};
        try (var stage = storage.staging(tenant.value(), version.value()).open()) {
            stage.write(new ByteArrayInputStream(bytes));
            stage.complete();
        }
        storage.approve(tenant.value(), version.value());

        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "fixture", null, AuthorityUtils.createAuthorityList("ROLE_USER")));
        var transactions = new TransactionTemplate(new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        });
        try (var scope = TenantContext.openVerified(tenant)) {
            download(transactions, web, owner.id(), version).andExpect(status().isNotFound());
            attachment.register(version);
            attachment.recordCleanScan(version);
            attachment.markAvailable();
            download(transactions, web, WorkspaceDocumentId.create(), version)
                    .andExpect(status().isNotFound());
            download(transactions, web, owner.id(), version)
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/octet-stream"))
                    .andExpect(content().bytes(bytes));
            mayDownload.set(false);
            download(transactions, web, owner.id(), version).andExpect(status().isForbidden());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private org.springframework.test.web.servlet.ResultActions download(
            TransactionTemplate transactions, MockMvc web, WorkspaceDocumentId document, UploadVersion version) {
        return transactions.execute(status -> {
            try {
                return web.perform(get("/workspace/documents/{document}/attachments/{version}",
                        document.value(), version.value()));
            } catch (Exception failed) {
                throw new AssertionError("Download request failed", failed);
            }
        });
    }

    private record SingleAttachment(DocumentAttachment attachment) implements DocumentAttachments {
        @Override
        public org.vernac.runtime.pagination.OffsetQuery<DocumentAttachment, DocumentAttachmentList> reservations(AttachmentPhase phase) {
            throw new AssertionError();
        }
        @Override public DocumentAttachment byId(AttachmentId id) { throw new AssertionError(); }
        @Override public DocumentAttachment save(DocumentAttachment value) { throw new AssertionError(); }
        @Override public void delete(DocumentAttachment value) { throw new AssertionError(); }

        @Override
        public Optional<DocumentAttachment> byDocumentVersion(WorkspaceDocumentId document, UploadVersion version) {
            return attachment.document().equals(document) && attachment.uploadVersion().equals(version)
                    ? Optional.of(attachment) : Optional.empty();
        }
    }
}
