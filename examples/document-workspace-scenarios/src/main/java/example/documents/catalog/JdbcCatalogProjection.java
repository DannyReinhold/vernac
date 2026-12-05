package example.documents.catalog;

import example.documents.catalog.domain.CatalogCard;
import example.documents.catalog.domain.CatalogDocumentId;
import example.documents.catalog.domain.CatalogProjection;
import example.documents.catalog.domain.CatalogRevision;
import example.documents.catalog.domain.CatalogTitle;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.vernac.runtime.jdbc.tenancy.JdbcTenantCoordinator;

/** The catalog context's PostgreSQL read-model adapter. */
@Repository
public final class JdbcCatalogProjection implements CatalogProjection {
    private static final String SCHEMA = "\"example.documents.catalog\".";
    private static final String SOURCE = SCHEMA + "\"CatalogDocument\"";
    private static final String CARDS = SCHEMA + "\"CatalogCard\"";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTenantCoordinator scope;

    public JdbcCatalogProjection(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.scope = new JdbcTenantCoordinator(jdbc.getJdbcTemplate().getDataSource(), java.util.List.of(SOURCE, CARDS), true);
    }

    @Override public Optional<CatalogCard> findCard(CatalogDocumentId id) {
        return jdbc.query("SELECT \"catalogTitle\", \"sourceRevision\" FROM " + CARDS
                        + " WHERE \"@tenantId\" = :tenant AND id = :id",
                Map.of("tenant", scope.requireBound().value(), "id", id.value()),
                (row, index) -> CatalogCard.of(id, CatalogTitle.of(row.getString("catalogTitle")),
                        CatalogRevision.of(row.getLong("sourceRevision")))).stream().findFirst();
    }

    @Override public void refresh(CatalogDocumentId id) {
        synchronize(id.value(), false);
    }

    @Override public void rebuild() {
        synchronize(null, true);
    }

    private void synchronize(UUID id, boolean rebuild) {
        UUID tenant = scope.requireBound().value();
        // Serialize refresh and rebuild for this tenant. Each call then reads one source snapshot.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('workspace.catalog:' || CAST(:tenant AS text), 0))",
                Map.of("tenant", tenant), row -> null);

        var parameters = new HashMap<String, Object>();
        parameters.put("tenant", tenant);
        parameters.put("id", id);
        parameters.put("rebuild", rebuild);
        jdbc.update("""
                WITH source_rows AS MATERIALIZED (
                    SELECT id, "catalogTitle", "@version"
                    FROM %s
                    WHERE "@tenantId" = :tenant AND (CAST(:id AS uuid) IS NULL OR id = :id)
                ), refreshed AS (
                    INSERT INTO %s AS card ("@tenantId", id, "catalogTitle", "sourceRevision")
                    SELECT :tenant, id, "catalogTitle", "@version" FROM source_rows
                    ON CONFLICT ("@tenantId", id) DO UPDATE
                    SET "catalogTitle" = EXCLUDED."catalogTitle", "sourceRevision" = EXCLUDED."sourceRevision"
                    WHERE card."sourceRevision" < EXCLUDED."sourceRevision" OR
                        (:rebuild AND (card."catalogTitle", card."sourceRevision")
                         IS DISTINCT FROM (EXCLUDED."catalogTitle", EXCLUDED."sourceRevision"))
                )
                DELETE FROM %s AS card
                WHERE card."@tenantId" = :tenant AND (CAST(:id AS uuid) IS NULL OR card.id = :id)
                    AND NOT EXISTS (SELECT 1 FROM source_rows WHERE source_rows.id = card.id)
                """.formatted(SOURCE, CARDS, CARDS), parameters);
    }
}
