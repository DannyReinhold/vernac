package example.documents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import example.documents.domain.DocumentId;
import example.documents.drafts.adapter.inbound.http.DraftWeb;
import example.documents.drafts.adapter.outbound.jdbc.JdbcDraftRepository;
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
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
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
        authenticate();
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

    @Test
    @EnabledIfSystemProperty(named = "vernac.browser.test", matches = "true")
    void browserAutosavesSerializesSubmissionAndRecoversFromConflicts(@TempDir Path temp) throws Exception {
        withDraftDatabase(database -> {
            try (var context = new StaticApplicationContext()) {
                context.refresh();
                var repository = new JdbcDraftRepository(new NamedParameterJdbcTemplate(database));
                var mvc = mvc(repository, PermissionDecision.ALLOW, DocumentWebFixtures.views(context),
                        new DataSourceTransactionManager(database));
                var tenant = TenantId.of(UUID.randomUUID());
                String url;
                authenticate();
                try {
                    try (var selection = TenantContext.openVerified(tenant)) {
                        var created = mvc.perform(post("/drafts/documents/{id}", DocumentId.create().value())).andReturn();
                        assertEquals(303, created.getResponse().getStatus());
                        url = created.getResponse().getRedirectedUrl();
                        assertNotNull(url);
                    }
                    try (var other = TenantContext.openVerified(TenantId.of(UUID.randomUUID()))) {
                        assertEquals(404, mvc.perform(get(url)).andReturn().getResponse().getStatus());
                    }
                } finally {
                    SecurityContextHolder.clearContext();
                }
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/draft-autosave.js", exchange -> {
                    try (var script = getClass().getResourceAsStream("/static/draft-autosave.js")) {
                        reply(exchange, 200, "text/javascript", java.util.Objects.requireNonNull(script).readAllBytes());
                    }
                });
                server.createContext("/drafts/", exchange -> serveDraft(exchange, mvc, tenant));
                server.start();
                try {
                    var log = temp.resolve("browser.log");
                    var browser = new ProcessBuilder("python3", "src/test/browser/draft-autosave.py",
                            "http://127.0.0.1:" + server.getAddress().getPort() + url)
                            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    try {
                        assertTrue(browser.waitFor(45, java.util.concurrent.TimeUnit.SECONDS), "Draft browser test timed out");
                        assertEquals(0, browser.exitValue(), Files.readString(log));
                    } finally {
                        if (browser.isAlive()) browser.destroyForcibly();
                    }
                } finally {
                    server.stop(0);
                }
            }
        });
    }

    @FunctionalInterface
    private interface DatabaseTest {
        void run(javax.sql.DataSource database) throws Exception;
    }

    private static void withDraftDatabase(DatabaseTest test) throws Exception {
        var admin = new org.postgresql.ds.PGSimpleDataSource();
        admin.setUrl(java.util.Objects.requireNonNull(System.getenv("VERNAC_PG_TEST_URL"),
                "Set VERNAC_PG_TEST_URL for the draft browser test"));
        admin.setUser(System.getenv("VERNAC_PG_TEST_USER"));
        admin.setPassword(System.getenv("VERNAC_PG_TEST_PASSWORD"));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "draft_" + suffix;
        String role = "draft_role_" + suffix;
        String password = UUID.randomUUID().toString();
        try (var connection = admin.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + password + "'");
            try {
                sql.execute("CREATE DATABASE " + database);
                try {
                    var owner = new org.postgresql.ds.PGSimpleDataSource();
                    owner.setUrl(admin.getUrl());
                    owner.setDatabaseName(database);
                    owner.setUser(admin.getUser());
                    owner.setPassword(admin.getPassword());
                    try (var target = owner.getConnection(); var ddl = target.createStatement();
                         var schema = DraftMvcTest.class.getResourceAsStream("/draft-postgres.sql")) {
                        ddl.execute(new String(java.util.Objects.requireNonNull(schema).readAllBytes(),
                                java.nio.charset.StandardCharsets.UTF_8));
                        ddl.execute("GRANT USAGE ON SCHEMA \"example.documents.drafts\" TO " + role);
                        ddl.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA "
                                + "\"example.documents.drafts\" TO " + role);
                    }
                    var runtime = new org.postgresql.ds.PGSimpleDataSource();
                    runtime.setUrl(owner.getUrl());
                    runtime.setUser(role);
                    runtime.setPassword(password);
                    test.run(runtime);
                } finally {
                    sql.execute("DROP DATABASE " + database + " WITH (FORCE)");
                }
            } finally {
                sql.execute("DROP ROLE " + role);
            }
        }
    }

    private static void serveDraft(HttpExchange exchange, MockMvc mvc, TenantId tenant) throws IOException {
        authenticate();
        try (var selection = TenantContext.openVerified(tenant)) {
            String path = exchange.getRequestURI().getPath();
            var request = switch (exchange.getRequestMethod()) {
                case "GET" -> get(path);
                case "POST" -> post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .content(exchange.getRequestBody().readAllBytes());
                default -> throw new IllegalArgumentException("Unexpected HTTP method");
            };
            var response = mvc.perform(request).andReturn().getResponse();
            if (response.getRedirectedUrl() != null) {
                exchange.getResponseHeaders().set("Location", response.getRedirectedUrl());
            }
            reply(exchange, response.getStatus(), "text/html; charset=UTF-8", response.getContentAsByteArray());
        } catch (Exception failure) {
            reply(exchange, 500, "text/plain", failure.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static void reply(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static void authenticate() {
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("editor", null, java.util.List.of()));
        SecurityContextHolder.setContext(security);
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
        return mvc(repository, decision, new org.springframework.web.servlet.view.InternalResourceViewResolver(),
                new WorkspaceFixtures.Workspace().transactionManager());
    }

    private static MockMvc mvc(DraftRepository repository, PermissionDecision decision,
                               org.springframework.web.servlet.ViewResolver views, PlatformTransactionManager transactions) {
        var events = new DefaultListableBeanFactory().getBeanProvider(EventHandler.class);
        var actor = new VerifiedActor("draft-test", "editor", VerifiedActor.Kind.HUMAN);
        var guard = new AuthorizationGuard(() -> Optional.of(actor), request -> decision);
        var controller = new DraftWeb(new StartDraft(events, repository, guard), new ReadDraft(events, repository, guard),
                new SaveDraftTitle(events, repository, guard), new SaveDraftNotes(events, repository, guard),
                new AdvanceDraft(events, repository, guard), new SubmitDraft(events, repository, guard));
        return MockMvcBuilders.standaloneSetup(controller)
                .setViewResolvers(views)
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
            long version = drafts.containsKey(draft.id()) ? draft.persistenceState().version() + 1 : 1;
            drafts.put(draft.id(), snapshot(draft, version));
            return drafts.get(draft.id());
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
