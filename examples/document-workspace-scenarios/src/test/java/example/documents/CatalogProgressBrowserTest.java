package example.documents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import example.documents.catalog.JdbcCatalogProjection;
import example.documents.catalog.JdbcCatalogRefreshRequests;
import example.documents.catalog.adapter.inbound.event.RunCatalogRefresh;
import example.documents.catalog.adapter.inbound.http.CatalogRefreshWeb;
import example.documents.catalog.adapter.outbound.jdbc.event.JdbcCatalogRefreshRequestedEvents;
import example.documents.catalog.domain.CatalogCard;
import example.documents.catalog.domain.CatalogDocumentId;
import example.documents.catalog.domain.CatalogProjection;
import example.documents.catalog.usecase.PrepareCatalogRefresh;
import example.documents.catalog.usecase.ReadCatalogRefresh;
import example.documents.catalog.usecase.StartCatalogRefresh;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.authorization.PermissionDecision;
import org.vernac.runtime.authorization.VerifiedActor;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.jdbc.EventDeliveryOptions;
import org.vernac.runtime.jdbc.JdbcEventWorker;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class CatalogProgressBrowserTest {
    @Test
    @EnabledIfSystemProperty(named = "vernac.browser.test", matches = "true")
    void browserReadsScopedDurableProgressAndStopsPolling(@TempDir Path temp) throws Exception {
        WorkspacePostgresDatabase.run(List.of("/catalog-postgres.sql", "/catalog/projection.sql", "/catalog/refresh-requests.sql"),
                List.of("example.documents.catalog", "vernac"), database -> {
            try (var context = new StaticApplicationContext()) {
                context.refresh();
                var jdbc = new NamedParameterJdbcTemplate(database);
                var manager = new DataSourceTransactionManager(database);
                var requests = new JdbcCatalogRefreshRequests(jdbc);
                var stores = new DefaultListableBeanFactory();
                var provider = stores.getBeanProvider(EventHandler.class);
                var actor = new ThreadLocal<VerifiedActor>();
                var revoked = new AtomicBoolean();
                var guard = new AuthorizationGuard(() -> Optional.ofNullable(actor.get()),
                        request -> revoked.get() ? PermissionDecision.DENY : PermissionDecision.ALLOW);
                var controller = new CatalogRefreshWeb(new PrepareCatalogRefresh(provider, guard),
                        new StartCatalogRefresh(provider, requests, guard), new ReadCatalogRefresh(provider, requests, guard));
                var mvc = MockMvcBuilders.standaloneSetup(controller)
                        .setViewResolvers(DocumentWebFixtures.views(context))
                        .addFilters((request, response, chain) -> {
                            var tx = manager.getTransaction(null);
                            try {
                                chain.doFilter(request, response);
                            } catch (IOException | jakarta.servlet.ServletException | RuntimeException | Error failure) {
                                manager.rollback(tx);
                                throw failure;
                            }
                            manager.commit(tx);
                        }).build();
                var release = new CountDownLatch(1);
                var fail = new AtomicBoolean();
                CatalogProjection work = controlledWork(new JdbcCatalogProjection(jdbc), release, fail);
                var storage = new JdbcCatalogRefreshRequestedEvents(jdbc);
                var listener = new RunCatalogRefresh(provider, work);
                stores.registerSingleton("storage", storage);
                stores.registerSingleton("listener", listener);
                var handlers = List.<EventHandler>of(storage, listener);
                var options = new EventDeliveryOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(1), Duration.ofSeconds(1));
                var tenant = TenantId.of(UUID.randomUUID());
                var otherTenant = TenantId.of(UUID.randomUUID());
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/catalog/refresh", exchange -> serveMvc(exchange, mvc, actor, tenant, otherTenant));
                server.createContext("/catalog-progress.js", exchange -> asset(exchange, "/static/catalog-progress.js"));
                server.createContext("/webjars/htmx.org/2.0.8/dist/htmx.min.js", exchange ->
                        asset(exchange, "/META-INF/resources/webjars/htmx.org/2.0.8/dist/htmx.min.js"));
                var workers = Executors.newVirtualThreadPerTaskExecutor();
                server.createContext("/fixture/worker", exchange -> {
                    var worker = new JdbcEventWorker(jdbc, manager, () -> handlers, options);
                    workers.execute(worker::runOnce);
                    reply(exchange, 204, "text/plain", new byte[0]);
                });
                server.createContext("/fixture/release", exchange -> {
                    release.countDown();
                    reply(exchange, 204, "text/plain", new byte[0]);
                });
                server.createContext("/fixture/fail", exchange -> {
                    fail.set(true);
                    reply(exchange, 204, "text/plain", new byte[0]);
                });
                server.createContext("/fixture/revoke", exchange -> {
                    revoked.set(true);
                    reply(exchange, 204, "text/plain", new byte[0]);
                });
                server.start();
                try {
                    var log = temp.resolve("catalog-browser.log");
                    var browser = new ProcessBuilder("python3", "src/test/browser/catalog-progress.py",
                            "http://127.0.0.1:" + server.getAddress().getPort())
                            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    try {
                        assertTrue(browser.waitFor(45, TimeUnit.SECONDS), "Catalog progress browser test timed out");
                        assertEquals(0, browser.exitValue(), Files.readString(log));
                    } finally {
                        if (browser.isAlive()) browser.destroyForcibly();
                    }
                } finally {
                    release.countDown();
                    server.stop(0);
                    workers.close();
                }
                assertEquals(List.of("FAILED", "PENDING", "SUCCEEDED"), jdbc.getJdbcTemplate().queryForList("""
                        SELECT status FROM "vernac"."@delivery"
                        WHERE "eventType" = 'example.documents.catalog.CatalogRefreshRequested'
                        ORDER BY status
                        """, String.class));
            }
        });
    }

    private static CatalogProjection controlledWork(CatalogProjection delegate, CountDownLatch release, AtomicBoolean fail) {
        return new CatalogProjection() {
            @Override public void refresh(CatalogDocumentId id) { throw new UnsupportedOperationException(); }
            @Override public Optional<CatalogCard> findCard(CatalogDocumentId id) { throw new UnsupportedOperationException(); }
            @Override public void rebuild() {
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Test worker was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                delegate.rebuild();
                if (fail.get()) throw new IllegalStateException("Injected catalog refresh failure");
            }
        };
    }

    private static void serveMvc(HttpExchange exchange, MockMvc mvc, ThreadLocal<VerifiedActor> actor,
                                 TenantId tenant, TenantId otherTenant) throws IOException {
        boolean otherActor = "other".equals(exchange.getRequestHeaders().getFirst("Fixture-Actor"));
        actor.set(new VerifiedActor("catalog-browser", otherActor ? "other" : "editor", VerifiedActor.Kind.HUMAN));
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor.get().subject(), null, List.of()));
        SecurityContextHolder.setContext(security);
        try (var selection = TenantContext.openVerified(
                "other".equals(exchange.getRequestHeaders().getFirst("Fixture-Tenant")) ? otherTenant : tenant)) {
            String path = exchange.getRequestURI().getPath();
            var response = mvc.perform(exchange.getRequestMethod().equals("POST") ? post(path) : get(path))
                    .andReturn().getResponse();
            if (response.getRedirectedUrl() != null) {
                exchange.getResponseHeaders().set("Location", response.getRedirectedUrl());
            }
            reply(exchange, response.getStatus(), "text/html; charset=UTF-8", response.getContentAsByteArray());
        } catch (Exception failure) {
            reply(exchange, 500, "text/plain", failure.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            actor.remove();
            SecurityContextHolder.clearContext();
        }
    }

    private static void asset(HttpExchange exchange, String name) throws IOException {
        try (var script = CatalogProgressBrowserTest.class.getResourceAsStream(name)) {
            reply(exchange, 200, "text/javascript", java.util.Objects.requireNonNull(script, name).readAllBytes());
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, status == 204 ? -1 : body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
