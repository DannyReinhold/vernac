package example.documents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import example.documents.catalog.adapter.inbound.http.CatalogCardWeb;
import example.documents.catalog.domain.CatalogCard;
import example.documents.catalog.domain.CatalogDocumentId;
import example.documents.catalog.domain.CatalogProjection;
import example.documents.catalog.domain.CatalogRevision;
import example.documents.catalog.domain.CatalogTitle;
import example.documents.catalog.usecase.ReadCatalogCard;
import example.documents.domain.DocumentId;
import example.documents.drafts.adapter.inbound.http.DraftWeb;
import example.documents.drafts.domain.DocumentDraft;
import example.documents.drafts.domain.DraftId;
import example.documents.drafts.domain.DraftNotes;
import example.documents.drafts.domain.DraftStage;
import example.documents.drafts.domain.DraftTitle;
import example.documents.drafts.usecase.AdvanceDraft;
import example.documents.drafts.usecase.ReadDraft;
import example.documents.drafts.usecase.SaveDraftNotes;
import example.documents.drafts.usecase.SaveDraftTitle;
import example.documents.drafts.usecase.StartDraft;
import example.documents.drafts.usecase.SubmitDraft;
import example.documents.workspace.adapter.inbound.http.WorkspaceShell;
import example.documents.workspace.usecase.OpenWorkspace;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.servlet.support.csrf.CsrfRequestDataValueProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.ViewResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.support.RequestDataValueProcessor;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.authorization.PermissionDecision;
import org.vernac.runtime.authorization.VerifiedActor;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Launches one of the independently running, loopback-only browser fixtures. */
public final class WorkspaceFragmentProcess {
    private static final TenantId EDITOR_TENANT = TenantId.of(new UUID(0, 1));
    private static final TenantId OTHER_TENANT = TenantId.of(new UUID(0, 2));
    static final UUID DRAFT_ID = new UUID(0, 3);
    static final UUID CARD_ID = new UUID(0, 4);
    private static final String CATALOG_TITLE = "<strong>Catalog summary</strong>";

    public static void main(String[] args) throws Exception {
        var config = args[0].equals("documents") ? Documents.class : Catalog.class;
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(Web.class, config);
        context.refresh();

        var transactions = new WorkspaceFixtures.Workspace().transactionManager();
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(new CsrfFilter(new CookieCsrfTokenRepository()), (request, response, chain) -> {
                    var status = transactions.getTransaction(null);
                    try {
                        chain.doFilter(request, response);
                    } catch (IOException | jakarta.servlet.ServletException | RuntimeException | Error failure) {
                        transactions.rollback(status);
                        throw failure;
                    }
                    transactions.commit(status);
                }).build();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> serve(exchange, mvc));
        server.start();
        Files.writeString(Path.of(args[1]), Integer.toString(server.getAddress().getPort()));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Web {
        @Bean ViewResolver views(AnnotationConfigWebApplicationContext context) {
            return DocumentWebFixtures.views(context);
        }
        @Bean RequestDataValueProcessor requestDataValueProcessor() {
            return new CsrfRequestDataValueProcessor();
        }
        @Bean AuthorizationGuard guard() {
            return new AuthorizationGuard(() -> {
                var authentication = SecurityContextHolder.getContext().getAuthentication();
                return Optional.of(new VerifiedActor("workspace-fixture", authentication.getName(), VerifiedActor.Kind.HUMAN));
            }, request -> request.actor().subject().equals("viewer")
                    || (!request.tenant().equals(EDITOR_TENANT) && request.operation().contains(".drafts."))
                    ? PermissionDecision.DENY : PermissionDecision.ALLOW);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Documents {
        @Bean DraftWeb drafts(org.springframework.beans.factory.ObjectProvider<EventHandler> events, AuthorizationGuard guard) {
            var drafts = new DraftMvcTest.DraftMemory();
            var now = java.time.Instant.now();
            drafts.save(DocumentDraft.reconstitute(DraftId.of(DRAFT_ID), DocumentId.create(),
                    DraftTitle.of("Draft from Documents"), DraftNotes.of(""), DraftStage.TITLE, now, now, 1));
            return new DraftWeb(new StartDraft(events, drafts, guard), new ReadDraft(events, drafts, guard),
                    new SaveDraftTitle(events, drafts, guard), new SaveDraftNotes(events, drafts, guard),
                    new AdvanceDraft(events, drafts, guard), new SubmitDraft(events, drafts, guard));
        }
        @Bean WorkspaceShell shell(org.springframework.beans.factory.ObjectProvider<EventHandler> events) {
            return new WorkspaceShell(new OpenWorkspace(events));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Catalog {
        @Bean CatalogCardWeb cards(org.springframework.beans.factory.ObjectProvider<EventHandler> events, AuthorizationGuard guard) {
            CatalogProjection view = new CatalogProjection() {
                @Override public void refresh(CatalogDocumentId id) { throw new UnsupportedOperationException(); }
                @Override public void rebuild() { throw new UnsupportedOperationException(); }
                @Override public Optional<CatalogCard> findCard(CatalogDocumentId id) {
                    if (!TenantContext.requireTenant().equals(EDITOR_TENANT)) return Optional.empty();
                    return Optional.of(CatalogCard.of(id, CatalogTitle.of(CATALOG_TITLE), CatalogRevision.of(7)));
                }
            };
            return new CatalogCardWeb(new ReadCatalogCard(events, view, guard));
        }
    }

    private static void serve(HttpExchange exchange, MockMvc mvc) throws IOException {
        var cookies = parseCookies(exchange.getRequestHeaders().getFirst("Cookie"));
        String login = Arrays.stream(cookies).filter(cookie -> cookie.getName().equals("fixture-session"))
                .map(Cookie::getValue).findFirst().orElse("guest");
        if (!List.of("editor", "viewer", "other-tenant").contains(login)) {
            reply(exchange, 401, new byte[0]);
            return;
        }
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(login, null, List.of()));
        SecurityContextHolder.setContext(security);
        try (var tenant = TenantContext.openVerified(login.equals("other-tenant") ? OTHER_TENANT : EDITOR_TENANT)) {
            String path = exchange.getRequestURI().getPath();
            var request = exchange.getRequestMethod().equals("POST") ? post(path) : get(path);
            if (cookies.length > 0) request.cookie(cookies);
            if (exchange.getRequestMethod().equals("POST")) {
                request.contentType(exchange.getRequestHeaders().getFirst("Content-Type"))
                        .content(exchange.getRequestBody().readAllBytes());
            }
            var response = mvc.perform(request).andReturn().getResponse();
            for (String name : List.of("Location", "Set-Cookie", "Content-Type")) {
                for (String value : response.getHeaders(name)) exchange.getResponseHeaders().add(name, value);
            }
            reply(exchange, response.getStatus(), response.getContentAsByteArray());
        } catch (Exception failure) {
            failure.printStackTrace();
            reply(exchange, 500, failure.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static Cookie[] parseCookies(String header) {
        if (header == null) return new Cookie[0];
        return Arrays.stream(header.split(";")).map(String::strip).filter(value -> value.contains("="))
                .map(value -> value.split("=", 2)).map(pair -> new Cookie(pair[0], pair[1])).toArray(Cookie[]::new);
    }

    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
