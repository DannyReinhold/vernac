// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package example.documents.attachments;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import example.documents.attachments.adapter.inbound.event.*;
import example.documents.attachments.adapter.inbound.http.AttachmentWeb;
import example.documents.attachments.domain.*;
import example.documents.attachments.usecase.*;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockPart;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.vernac.runtime.DomainEvent;
import org.vernac.runtime.EventId;
import org.vernac.runtime.authorization.*;
import org.vernac.runtime.events.*;
import org.vernac.runtime.http.inbound.AttachmentStorage;
import org.vernac.runtime.http.inbound.FileUploadStorage;
import org.vernac.runtime.pagination.OffsetQuery;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

class AttachmentLifecycleHttpTest {
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}

    @Test
    void multipartUploadBecomesDownloadableAndRetirementDeletesTheExactVersion(@TempDir Path root) throws Exception {
        var owner = WorkspaceDocument.create();
        var tenant = TenantId.of(UUID.randomUUID());
        var repository = new Attachments();
        var storage = new FileUploadStorage(root);
        byte[] bytes = {1, 2, 3};
        var queue = new ArrayDeque<DomainEvent>();
        var manager = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected boolean isExistingTransaction(Object transaction) {
                return TransactionSynchronizationManager.isActualTransactionActive();
            }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        };
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class, AttachmentWeb.class, ShowAttachmentPage.class,
                    ReserveAttachment.class, RegisterAttachment.class, DownloadAttachment.class, RetireAttachment.class,
                    RecordCleanAttachmentScan.class, RecordRejectedAttachmentScan.class, ScanRegisteredAttachment.class,
                    PromoteClearedAttachment.class, DiscardRetiredAttachment.class, RandomUploadVersionAllocator.class);
            context.registerBean("transactionManager", AbstractPlatformTransactionManager.class, () -> manager);
            context.registerBean(AuthorizationGuard.class, () -> new AuthorizationGuard(
                    () -> Optional.of(new VerifiedActor("fixture", "editor", VerifiedActor.Kind.HUMAN)),
                    request -> PermissionDecision.ALLOW));
            context.registerBean(WorkspaceDocuments.class, () -> new WorkspaceDocuments() {
                @Override public WorkspaceDocument byId(WorkspaceDocumentId id) {
                    assertEquals(owner.id(), id);
                    return owner;
                }
                @Override public WorkspaceDocument save(WorkspaceDocument document) { throw new AssertionError(); }
                @Override public void delete(WorkspaceDocument document) { throw new AssertionError(); }
            });
            context.registerBean(DocumentAttachments.class, () -> repository);
            context.registerBean(AttachmentStorage.class, () -> storage);
            context.registerBean(AttachmentFileEffects.class, () -> new ConfiguredAttachmentFileEffects(storage, stream -> {
                var daemon = System.getenv("VERNAC_CLAMAV_TEST_HOST");
                if (daemon != null) return new ClamAvAttachmentScanner(daemon, 3310, 30000).scan(stream);
                assertArrayEquals(bytes, stream.readAllBytes());
                return AttachmentStorage.ScanVerdict.CLEAN;
            }));
            for (var type : List.of(AttachmentRegistered.class, AttachmentCleared.class, AttachmentRetired.class)) {
                context.registerBean(type.getSimpleName() + "Storage", EventStorage.class,
                        () -> new FixtureEvents(type, queue));
            }
            context.refresh();
            var transactions = new TransactionTemplate(manager);
            var web = MockMvcBuilders.standaloneSetup(context.getBean(AttachmentWeb.class)).build();
            SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "fixture", null, AuthorityUtils.createAuthorityList("ROLE_USER")));
            try (var scope = TenantContext.openVerified(tenant)) {
                var route = "/workspace/documents/" + owner.id().value() + "/attachments";
                web.perform(multipart(route).param("filename", "Minutes.pdf")
                                .part(new MockPart("file", "minutes.pdf", bytes)))
                        .andExpect(status().isSeeOther());
                var attachment = repository.values.values().iterator().next();
                var version = attachment.uploadVersion().value();
                var download = route + "/" + version;
                assertEquals(AttachmentPhase.QUARANTINED, attachment.phase());
                web.perform(get(download)).andExpect(status().isNotFound());

                transactions.executeWithoutResult(status ->
                        context.getBean(ScanRegisteredAttachment.class).handle(queue.remove()));
                assertEquals(AttachmentPhase.CLEAN, attachment.phase());
                transactions.executeWithoutResult(status ->
                        context.getBean(PromoteClearedAttachment.class).handle(queue.remove()));
                web.perform(get(download)).andExpect(status().isOk()).andExpect(content().bytes(bytes));

                context.getBean(RetireAttachment.class).execute(attachment.id());
                web.perform(get(download)).andExpect(status().isNotFound());
                transactions.executeWithoutResult(status ->
                        context.getBean(DiscardRetiredAttachment.class).handle(queue.remove()));
                assertThrows(NoSuchFileException.class, () -> storage.openApproved(tenant.value(), version));
                assertTrue(queue.isEmpty());
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
    }

    private static final class Attachments implements DocumentAttachments {
        private final Map<AttachmentId, DocumentAttachment> values = new HashMap<>();
        @Override public DocumentAttachment byId(AttachmentId id) { return Objects.requireNonNull(values.get(id)); }
        @Override public DocumentAttachment save(DocumentAttachment value) { values.put(value.id(), value); return value; }
        @Override public void delete(DocumentAttachment value) { throw new AssertionError(); }
        @Override public OffsetQuery<DocumentAttachment, DocumentAttachmentList> reservations(AttachmentPhase phase) {
            throw new AssertionError();
        }
        @Override public Optional<DocumentAttachment> byDocumentVersion(WorkspaceDocumentId document, UploadVersion version) {
            return values.values().stream().filter(value -> value.document().equals(document)
                    && value.uploadVersion().equals(version)).findFirst();
        }
    }

    private record FixtureEvents(Class<? extends DomainEvent> eventClass, Queue<DomainEvent> queue)
            implements EventStorage {
        @Override public String listenerId() { return eventClass.getName() + ".fixtureStorage"; }
        @Override public String eventType() { return eventClass.getName(); }
        @Override public int tenantDeliveryVersion() { return 1; }
        @Override public void persist(DomainEvent event, List<String> listeners) { throw new AssertionError(); }
        @Override public void persist(DomainEvent event, List<String> listeners, EventOrigin origin) {
            origin.requireCurrent();
            assertEquals(1, listeners.size());
            queue.add(event);
        }
        @Override public DomainEvent load(EventId id) { throw new AssertionError(); }
    }
}
