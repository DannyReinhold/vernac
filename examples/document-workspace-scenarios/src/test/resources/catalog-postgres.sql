-- Catalog aggregate, event and control-plane DDL from the Vernac schema candidate.
CREATE SCHEMA IF NOT EXISTS "example.documents.catalog";

CREATE SCHEMA IF NOT EXISTS "vernac";

CREATE TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" (
    "@eventId" UUID NOT NULL,
    "@nanoRemainder:@occurredAt" SMALLINT NOT NULL,
    "@occurredAt" TIMESTAMPTZ(6) NOT NULL,
    "@scopeKey" TEXT NOT NULL,
    "@tenantId" UUID,
    "catalogDocumentId" UUID NOT NULL,
    CONSTRAINT "@pk:@event:CatalogDocumentChanged" PRIMARY KEY ("@eventId")
);

CREATE TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" (
    "@eventId" UUID NOT NULL,
    "@nanoRemainder:@occurredAt" SMALLINT NOT NULL,
    "@occurredAt" TIMESTAMPTZ(6) NOT NULL,
    "@scopeKey" TEXT NOT NULL,
    "@tenantId" UUID,
    "catalogRefreshId" UUID NOT NULL,
    CONSTRAINT "@pk:@event:CatalogRefreshRequested" PRIMARY KEY ("@eventId")
);

CREATE TABLE "example.documents.catalog"."CatalogDocument" (
    "@createdAt" TIMESTAMPTZ(6) NOT NULL,
    "@nanoRemainder:@createdAt" SMALLINT NOT NULL,
    "@nanoRemainder:@updatedAt" SMALLINT NOT NULL,
    "@tenantId" UUID NOT NULL,
    "@updatedAt" TIMESTAMPTZ(6) NOT NULL,
    "@version" BIGINT NOT NULL,
    "catalogTitle" TEXT NOT NULL,
    "id" UUID NOT NULL,
    CONSTRAINT "@pk:CatalogDocument" PRIMARY KEY ("id")
);

CREATE TABLE "vernac"."@delivery" (
    "attempts" INTEGER NOT NULL,
    "claimToken" UUID,
    "completedAt" TIMESTAMPTZ(6),
    "createdAt" TIMESTAMPTZ(6) NOT NULL,
    "eventId" UUID NOT NULL,
    "eventType" TEXT NOT NULL,
    "id" UUID NOT NULL,
    "lastAttemptAt" TIMESTAMPTZ(6),
    "lastError" TEXT,
    "leaseUntil" TIMESTAMPTZ(6),
    "listenerId" TEXT NOT NULL,
    "nextAttemptAt" TIMESTAMPTZ(6) NOT NULL,
    "status" TEXT NOT NULL,
    "tenantId" UUID,
    CONSTRAINT "@pk:@delivery" PRIMARY KEY ("id")
);

ALTER TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" ADD CONSTRAINT "@check:event-origin" CHECK ("@scopeKey" = CASE WHEN "@tenantId" IS NULL THEN 'GLOBAL' ELSE 'TENANT:' || "@tenantId"::text END);

ALTER TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" ADD CONSTRAINT "@check:range:@nanoRemainder:@occurredAt" CHECK ("@nanoRemainder:@occurredAt" BETWEEN 0 AND 999);

ALTER TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" ADD CONSTRAINT "@unique:event-origin:@event:CatalogDocumentChanged" UNIQUE ("@scopeKey", "@eventId");

ALTER TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" ADD CONSTRAINT "@check:event-origin" CHECK ("@scopeKey" = CASE WHEN "@tenantId" IS NULL THEN 'GLOBAL' ELSE 'TENANT:' || "@tenantId"::text END);

ALTER TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" ADD CONSTRAINT "@check:range:@nanoRemainder:@occurredAt" CHECK ("@nanoRemainder:@occurredAt" BETWEEN 0 AND 999);

ALTER TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" ADD CONSTRAINT "@unique:event-origin:@event:CatalogRefreshRequested" UNIQUE ("@scopeKey", "@eventId");

ALTER TABLE "example.documents.catalog"."CatalogDocument" ADD CONSTRAINT "@check:range:@nanoRemainder:@createdAt" CHECK ("@nanoRemainder:@createdAt" BETWEEN 0 AND 999);

ALTER TABLE "example.documents.catalog"."CatalogDocument" ADD CONSTRAINT "@check:range:@nanoRemainder:@updatedAt" CHECK ("@nanoRemainder:@updatedAt" BETWEEN 0 AND 999);

ALTER TABLE "example.documents.catalog"."CatalogDocument" ADD CONSTRAINT "@unique:tenant:CatalogDocument" UNIQUE ("@tenantId", "id");

ALTER TABLE "vernac"."@delivery" ADD CONSTRAINT "@check:attempts" CHECK ("attempts" >= 0);

ALTER TABLE "vernac"."@delivery" ADD CONSTRAINT "@check:claim" CHECK (("status" = 'PROCESSING' AND "claimToken" IS NOT NULL AND "leaseUntil" IS NOT NULL) OR ("status" <> 'PROCESSING' AND "claimToken" IS NULL AND "leaseUntil" IS NULL));

ALTER TABLE "vernac"."@delivery" ADD CONSTRAINT "@check:status" CHECK ("status" IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'BLOCKED'));

ALTER TABLE "vernac"."@delivery" ADD CONSTRAINT "@unique:delivery" UNIQUE ("eventType", "eventId", "listenerId");

ALTER TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" ENABLE ROW LEVEL SECURITY;

ALTER TABLE "example.documents.catalog"."@event:CatalogDocumentChanged" FORCE ROW LEVEL SECURITY;

CREATE POLICY "@event-origin" ON "example.documents.catalog"."@event:CatalogDocumentChanged" USING ("@tenantId" IS NULL OR "@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid) WITH CHECK ("@tenantId" IS NOT DISTINCT FROM NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);

ALTER TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" ENABLE ROW LEVEL SECURITY;

ALTER TABLE "example.documents.catalog"."@event:CatalogRefreshRequested" FORCE ROW LEVEL SECURITY;

CREATE POLICY "@event-origin" ON "example.documents.catalog"."@event:CatalogRefreshRequested" USING ("@tenantId" IS NULL OR "@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid) WITH CHECK ("@tenantId" IS NOT DISTINCT FROM NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);

ALTER TABLE "example.documents.catalog"."CatalogDocument" ENABLE ROW LEVEL SECURITY;

ALTER TABLE "example.documents.catalog"."CatalogDocument" FORCE ROW LEVEL SECURITY;

CREATE POLICY "@tenant" ON "example.documents.catalog"."CatalogDocument" USING ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid) WITH CHECK ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);
