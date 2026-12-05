package example.documents;

import example.documents.catalog.JdbcCatalogProjection;
import example.documents.catalog.adapter.inbound.event.RefreshCatalogProjection;
import example.documents.catalog.adapter.outbound.jdbc.JdbcCatalogDocuments;
import example.documents.catalog.adapter.outbound.jdbc.event.JdbcCatalogDocumentChangedEvents;
import example.documents.catalog.domain.CatalogCard;
import example.documents.catalog.domain.CatalogDocumentChanged;
import example.documents.catalog.domain.CatalogDocumentId;
import example.documents.catalog.domain.CatalogProjection;
import example.documents.catalog.domain.CatalogTitle;
import example.documents.catalog.usecase.PublishCatalogDocument;
import example.documents.catalog.usecase.ReadCatalogCard;
import example.documents.catalog.usecase.RebuildCatalogProjection;
import example.documents.catalog.usecase.RemoveCatalogDocument;
import example.documents.catalog.usecase.RenameCatalogDocument;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.authorization.PermissionDecision;
import org.vernac.runtime.authorization.VerifiedActor;
import org.vernac.runtime.events.EventHandler;
import org.vernac.runtime.jdbc.EventDeliveryOptions;
import org.vernac.runtime.jdbc.JdbcEventWorker;
import org.vernac.runtime.tenancy.TenantContext;
import org.vernac.runtime.tenancy.TenantId;

import static org.junit.jupiter.api.Assertions.*;

class CatalogProjectionTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "VERNAC_PG_TEST_URL", matches = ".+")
    void recoversFromRollbackReplaysAndRebuildsWithinTheSelectedTenant() throws Exception {
        WorkspacePostgresDatabase.run(List.of("/catalog-postgres.sql", "/catalog/projection.sql"),
                List.of("example.documents.catalog", "vernac"), data -> {
            var jdbc = new NamedParameterJdbcTemplate(data);
            var manager = new DataSourceTransactionManager(data);
            var tx = new TransactionTemplate(manager);
            var source = new JdbcCatalogDocuments(jdbc);
            var projection = new JdbcCatalogProjection(jdbc);
            var stores = new DefaultListableBeanFactory();
            var provider = stores.getBeanProvider(EventHandler.class);
            var storage = new JdbcCatalogDocumentChangedEvents(jdbc);
            var failOnce = new AtomicBoolean(true);
            CatalogProjection failAfterWrite = new CatalogProjection() {
                @Override public void refresh(CatalogDocumentId id) {
                    projection.refresh(id);
                    if (failOnce.getAndSet(false)) throw new IllegalStateException("Injected delivery rollback");
                }
                @Override public void rebuild() { projection.rebuild(); }
                @Override public Optional<CatalogCard> findCard(CatalogDocumentId id) { return projection.findCard(id); }
            };
            var listener = new RefreshCatalogProjection(provider, failAfterWrite);
            stores.registerSingleton("storage", storage);
            stores.registerSingleton("listener", listener);
            var handlers = List.<EventHandler>of(storage, listener);
            var options = new EventDeliveryOptions(3, Duration.ofMinutes(1), Duration.ofDays(1), Duration.ofDays(1));
            var worker = new JdbcEventWorker(jdbc, manager, () -> handlers, options);

            var actor = new VerifiedActor("catalog-test", "editor", VerifiedActor.Kind.HUMAN);
            var guard = new AuthorizationGuard(() -> Optional.of(actor), request -> PermissionDecision.ALLOW);
            var publish = new PublishCatalogDocument(provider, source, guard);
            var rename = new RenameCatalogDocument(provider, source, guard);
            var remove = new RemoveCatalogDocument(provider, source, guard);
            var read = new ReadCatalogCard(provider, projection, guard);
            var rebuild = new RebuildCatalogProjection(provider, projection, guard);
            var a = TenantId.of(UUID.randomUUID());
            var b = TenantId.of(UUID.randomUUID());

            var id = within(tx, a, () -> publish.execute(CatalogTitle.of("First")));
            assertTrue(within(tx, a, () -> read.execute(id)).isEmpty());
            assertTrue(worker.runOnce());
            assertTrue(within(tx, a, () -> read.execute(id)).isEmpty(), "Worker failure must roll back a projected write");
            assertFalse(worker.runOnce(), "Job is waiting for retry");
            jdbc.getJdbcTemplate().update("""
                    UPDATE "vernac"."@delivery" SET "nextAttemptAt" = clock_timestamp() WHERE status = 'PENDING'
                    """);
            var restarted = new JdbcEventWorker(jdbc, manager, () -> handlers, options);
            assertTrue(restarted.runOnce());
            var original = within(tx, a, () -> read.execute(id)).orElseThrow();
            assertEquals("First", original.catalogTitle().string());

            var duplicate = CatalogDocumentChanged.create(id);
            within(tx, a, () -> {
                listener.handle(duplicate);
                listener.handle(duplicate);
                assertEquals(original, read.execute(id).orElseThrow());
                rename.execute(id, CatalogTitle.of("Renamed"));
                assertEquals(original, read.execute(id).orElseThrow());
                rebuild.execute();
                return null;
            });
            var current = within(tx, a, () -> read.execute(id)).orElseThrow();
            assertEquals("Renamed", current.catalogTitle().string());
            assertTrue(current.catalogRevision().longValue() > original.catalogRevision().longValue());

            var second = within(tx, b, () -> publish.execute(CatalogTitle.of("Other tenant")));
            within(tx, b, () -> {
                rebuild.execute();
                assertEquals("Other tenant", read.execute(second).orElseThrow().catalogTitle().string());
                assertTrue(read.execute(id).isEmpty());
                return null;
            });
            within(tx, a, () -> {
                assertTrue(read.execute(second).isEmpty());
                remove.execute(id);
                assertEquals(current, read.execute(id).orElseThrow());
                rebuild.execute();
                assertTrue(read.execute(id).isEmpty());
                listener.handle(duplicate);
                assertTrue(read.execute(id).isEmpty(), "A delayed event cannot resurrect a removed source");
                return null;
            });
            for (int i = 0; i < 3; i++) assertTrue(restarted.runOnce());
            assertFalse(restarted.runOnce());
            assertEquals(4, jdbc.getJdbcTemplate().queryForObject("""
                    SELECT count(*) FROM "vernac"."@delivery" WHERE status = 'SUCCEEDED'
                    """, Integer.class));
            assertTrue(within(tx, a, () -> read.execute(id)).isEmpty());
            assertEquals("Other tenant", within(tx, b, () -> read.execute(second)).orElseThrow().catalogTitle().string());
        });
    }

    private static <T> T within(TransactionTemplate tx, TenantId tenant, Supplier<T> work) {
        try (var scope = TenantContext.openVerified(tenant)) {
            return tx.execute(status -> work.get());
        }
    }
}
