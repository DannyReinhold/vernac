package example.documents;

import example.documents.domain.DocumentId;
import example.documents.drafts.adapter.inbound.http.DraftWeb;
import example.documents.drafts.domain.DocumentDraft;
import example.documents.drafts.domain.DraftId;
import example.documents.drafts.domain.DraftPageData;
import example.documents.drafts.domain.DraftRepository;
import example.documents.drafts.domain.DraftStage;
import example.documents.drafts.usecase.AdvanceDraft;
import example.documents.drafts.usecase.ReadDraft;
import example.documents.drafts.usecase.SaveDraftNotes;
import example.documents.drafts.usecase.SaveDraftTitle;
import example.documents.drafts.usecase.StartDraft;
import example.documents.drafts.usecase.SubmitDraft;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.authorization.PermissionDecision;
import org.vernac.runtime.authorization.VerifiedActor;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class DraftMvcTest {
    @Test
    void resumeRejectsStaleWritesAndUsesCurrentRevisionToAdvance() throws Exception {
        var memory = new DraftMemory();
        var mvc = mvc(memory, PermissionDecision.ALLOW);
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("editor", null, java.util.List.of()));
        SecurityContextHolder.setContext(security);
        try (var selection = TenantContext.openVerified(TenantId.of(UUID.randomUUID()))) {
            var start = mvc.perform(post("/drafts/documents/{id}", DocumentId.create().value())).andReturn();
            assertEquals(303, start.getResponse().getStatus());
            String url = start.getResponse().getRedirectedUrl();
            var initial = draft(mvc, url);
            assertEquals(DraftStage.TITLE, initial.draftStage());

            assertEquals(303, save(mvc, url + "/title", initial, "title", "Minutes")
                    .andReturn().getResponse().getStatus());
            var resumed = draft(mvc, url);
            assertEquals("Minutes", resumed.draftTitle().string());
            assertNotEquals(initial.draftRevision(), resumed.draftRevision());

            var conflict = save(mvc, url + "/title", initial, "title", "Stale edit").andReturn();
            assertEquals(409, conflict.getResponse().getStatus());
            assertTrue(conflict.getModelAndView().getViewName().endsWith("/DraftConflict"));
            assertEquals(resumed, draft(mvc, url));

            var denied = mvc(memory, PermissionDecision.DENY);
            assertEquals(403, save(denied, url + "/title", resumed, "title", "Forbidden edit")
                    .andReturn().getResponse().getStatus());
            assertEquals(resumed, draft(mvc, url));

            assertEquals(303, save(mvc, url + "/advance", resumed, "title", "Minutes")
                    .andReturn().getResponse().getStatus());
            var details = draft(mvc, url);
            assertEquals(DraftStage.DETAILS, details.draftStage());
            assertEquals(303, save(mvc, url + "/submit", details, "notes", "Final notes")
                    .andReturn().getResponse().getStatus());
            var submitted = draft(mvc, url);
            assertEquals(DraftStage.SUBMITTED, submitted.draftStage());
            assertEquals("Final notes", submitted.draftNotes().string());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static DraftPageData draft(MockMvc mvc, String url) throws Exception {
        var result = mvc.perform(get(url)).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return assertInstanceOf(DraftPageData.class, result.getModelAndView().getModel().get("draft"));
    }

    private static ResultActions save(MockMvc mvc, String url, DraftPageData draft, String field, String value)
            throws Exception {
        return mvc.perform(post(url).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .formField("revision", Long.toString(draft.draftRevision().longValue()))
                .formField(field, value));
    }

    private static MockMvc mvc(DraftRepository repository, PermissionDecision decision) {
        var events = new DefaultListableBeanFactory().getBeanProvider(EventHandler.class);
        var actor = new VerifiedActor("draft-test", "editor", VerifiedActor.Kind.HUMAN);
        var guard = new AuthorizationGuard(() -> Optional.of(actor), request -> decision);
        var controller = new DraftWeb(new StartDraft(events, repository, guard), new ReadDraft(events, repository, guard),
                new SaveDraftTitle(events, repository, guard), new SaveDraftNotes(events, repository, guard),
                new AdvanceDraft(events, repository, guard), new SubmitDraft(events, repository, guard));
        var transactions = new WorkspaceFixtures.Workspace().transactionManager();
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters((request, response, chain) -> {
                    var status = transactions.getTransaction(null);
                    try {
                        chain.doFilter(request, response);
                    } catch (java.io.IOException | jakarta.servlet.ServletException | RuntimeException | Error failure) {
                        transactions.rollback(status);
                        throw failure;
                    }
                    transactions.commit(status);
                }).build();
    }

    private static final class DraftMemory implements DraftRepository {
        private final Map<DraftId, DocumentDraft> drafts = new HashMap<>();

        @Override public DocumentDraft byId(DraftId id) {
            var saved = drafts.get(id);
            if (saved == null) throw new org.vernac.runtime.AggregateNotFoundException(DocumentDraft.class, id.value());
            return snapshot(saved, saved.persistenceState().version());
        }

        @Override public DocumentDraft save(DocumentDraft draft) {
            long version = drafts.containsKey(draft.id()) ? draft.persistenceState().version() + 1 : 0;
            drafts.put(draft.id(), snapshot(draft, version));
            return draft;
        }

        @Override public void delete(DocumentDraft draft) {
            drafts.remove(draft.id());
        }

        private static DocumentDraft snapshot(DocumentDraft draft, long version) {
            return DocumentDraft.reconstitute(draft.id(), draft.documentId(), draft.draftTitle(), draft.draftNotes(),
                    draft.draftStage(), draft.createdAt(), draft.updatedAt(), version);
        }
    }
}
