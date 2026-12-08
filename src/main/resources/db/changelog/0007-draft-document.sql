--liquibase formatted sql

-- PRI-31: the Form 14A document model of a completed draft, stored as JSON next to its plain-text body. The DOCX
-- download renders from it, so it always matches what the lawyer read and certified, even after a template changes.
-- NOT VALID: drafts completed before this change have no document (development data only); new ones must.

--changeset core-api:0007-draft-document
ALTER TABLE draft
    ADD COLUMN document jsonb,
    ADD CONSTRAINT draft_completed_has_document CHECK (status <> 'completed' OR document IS NOT NULL) NOT VALID;
--rollback ALTER TABLE draft DROP CONSTRAINT draft_completed_has_document, DROP COLUMN document;
