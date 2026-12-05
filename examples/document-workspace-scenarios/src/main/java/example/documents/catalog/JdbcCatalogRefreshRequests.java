package example.documents.catalog;

import example.documents.catalog.domain.CatalogRefreshId;
import example.documents.catalog.domain.CatalogRefreshRequests;
import example.documents.catalog.domain.CatalogRefreshStatus;
import example.documents.catalog.domain.CatalogReservation;
import example.documents.catalog.domain.CatalogWorkState;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.vernac.runtime.authorization.AuthorizationGuard;
import org.vernac.runtime.jdbc.tenancy.JdbcTenantCoordinator;

@Repository
public final class JdbcCatalogRefreshRequests implements CatalogRefreshRequests {
    private static final String REQUESTS = "\"example.documents.catalog\".\"CatalogRefreshRequest\"";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTenantCoordinator scope;

    public JdbcCatalogRefreshRequests(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.scope = new JdbcTenantCoordinator(
                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource()), List.of(REQUESTS), true);
    }

    @Override public CatalogReservation reserve(CatalogRefreshId id) {
        return jdbc.update("""
                INSERT INTO "example.documents.catalog"."CatalogRefreshRequest"
                    ("@tenantId", id, realm, subject, kind)
                VALUES (:tenant, :id, :realm, :subject, :kind)
                ON CONFLICT ("@tenantId", id) DO NOTHING
                """, request(id)) == 1 ? CatalogReservation.RESERVED : CatalogReservation.EXISTING;
    }

    @Override public Optional<CatalogRefreshStatus> statusFor(CatalogRefreshId id) {
        return jdbc.query("""
                SELECT CASE
                    WHEN delivery.status = 'PROCESSING' AND delivery."leaseUntil" > clock_timestamp() THEN 'RUNNING'
                    WHEN delivery.status IN ('PENDING','PROCESSING') THEN 'PENDING'
                    WHEN delivery.status IN ('SUCCEEDED','FAILED','BLOCKED') THEN delivery.status
                    ELSE 'UNAVAILABLE'
                END AS state
                FROM "example.documents.catalog"."CatalogRefreshRequest" request
                LEFT JOIN "example.documents.catalog"."@event:CatalogRefreshRequested" event
                    ON event."@tenantId" = request."@tenantId" AND event."catalogRefreshId" = request.id
                LEFT JOIN "vernac"."@delivery" delivery ON delivery."eventId" = event."@eventId"
                    AND delivery."tenantId" = request."@tenantId"
                    AND delivery."eventType" = 'example.documents.catalog.CatalogRefreshRequested'
                    AND delivery."listenerId" = 'example.documents.catalog.RunCatalogRefresh'
                WHERE request."@tenantId" = :tenant AND request.id = :id
                    AND request.realm = :realm AND request.subject = :subject AND request.kind = :kind
                """, request(id), (result, index) ->
                CatalogRefreshStatus.of(id, CatalogWorkState.valueOf(result.getString("state"))))
                .stream().findFirst();
    }

    private Map<String, ?> request(CatalogRefreshId id) {
        var actor = AuthorizationGuard.currentActor().orElseThrow();
        return Map.of("tenant", scope.requireBound().value(), "id", id.value(),
                "realm", actor.realm(), "subject", actor.subject(), "kind", actor.kind().name());
    }
}
