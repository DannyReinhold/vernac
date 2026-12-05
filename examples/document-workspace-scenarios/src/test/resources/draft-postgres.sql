-- Draft-only DDL from the Vernac schema candidate used by the browser fixture.
CREATE SCHEMA IF NOT EXISTS "example.documents.drafts";
CREATE TABLE "example.documents.drafts"."DocumentDraft" (
    "@createdAt" TIMESTAMPTZ(6) NOT NULL,
    "@nanoRemainder:@createdAt" SMALLINT NOT NULL,
    "@nanoRemainder:@updatedAt" SMALLINT NOT NULL,
    "@tenantId" UUID NOT NULL,
    "@updatedAt" TIMESTAMPTZ(6) NOT NULL,
    "@version" BIGINT NOT NULL,
    "documentId" UUID NOT NULL,
    "draftNotes" TEXT NOT NULL,
    "draftStage" TEXT NOT NULL,
    "draftTitle" TEXT NOT NULL,
    "id" UUID NOT NULL,
    CONSTRAINT "@pk:DocumentDraft" PRIMARY KEY ("id")
);
ALTER TABLE "example.documents.drafts"."DocumentDraft" ADD CONSTRAINT "@check:enum:draftStage" CHECK ("draftStage" IN ('DETAILS', 'SUBMITTED', 'TITLE'));
ALTER TABLE "example.documents.drafts"."DocumentDraft" ADD CONSTRAINT "@check:range:@nanoRemainder:@createdAt" CHECK ("@nanoRemainder:@createdAt" BETWEEN 0 AND 999);
ALTER TABLE "example.documents.drafts"."DocumentDraft" ADD CONSTRAINT "@check:range:@nanoRemainder:@updatedAt" CHECK ("@nanoRemainder:@updatedAt" BETWEEN 0 AND 999);
ALTER TABLE "example.documents.drafts"."DocumentDraft" ADD CONSTRAINT "@unique:tenant:DocumentDraft" UNIQUE ("@tenantId", "id");
ALTER TABLE "example.documents.drafts"."DocumentDraft" ENABLE ROW LEVEL SECURITY;
ALTER TABLE "example.documents.drafts"."DocumentDraft" FORCE ROW LEVEL SECURITY;
CREATE POLICY "@tenant" ON "example.documents.drafts"."DocumentDraft" USING ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid) WITH CHECK ("@tenantId" = NULLIF(current_setting('vernac.tenant_id', true), '')::uuid);
