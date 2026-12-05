-- Apply after the reviewed Vernac catalog event migration.
CREATE TABLE "example.documents.catalog"."CatalogRefreshRequest" (
    "@tenantId" UUID NOT NULL,
    id UUID NOT NULL,
    realm TEXT NOT NULL,
    subject TEXT NOT NULL,
    kind TEXT NOT NULL,
    PRIMARY KEY ("@tenantId", id)
);

ALTER TABLE "example.documents.catalog"."CatalogRefreshRequest" ENABLE ROW LEVEL SECURITY;
ALTER TABLE "example.documents.catalog"."CatalogRefreshRequest" FORCE ROW LEVEL SECURITY;
CREATE POLICY "@tenant" ON "example.documents.catalog"."CatalogRefreshRequest"
    USING ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid)
    WITH CHECK ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);

CREATE UNIQUE INDEX "catalog_refresh_event_per_operation"
    ON "example.documents.catalog"."@event:CatalogRefreshRequested" ("@tenantId", "catalogRefreshId");
