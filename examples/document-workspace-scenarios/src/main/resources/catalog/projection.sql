-- Apply after the reviewed Vernac catalog aggregate and event migration.
CREATE TABLE "example.documents.catalog"."CatalogCard" (
    "@tenantId" UUID NOT NULL,
    id UUID NOT NULL,
    "catalogTitle" TEXT NOT NULL,
    "sourceRevision" BIGINT NOT NULL CHECK ("sourceRevision" > 0),
    PRIMARY KEY ("@tenantId", id)
);

ALTER TABLE "example.documents.catalog"."CatalogCard" ENABLE ROW LEVEL SECURITY;
ALTER TABLE "example.documents.catalog"."CatalogCard" FORCE ROW LEVEL SECURITY;
CREATE POLICY "@tenant" ON "example.documents.catalog"."CatalogCard"
    USING ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid)
    WITH CHECK ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);
