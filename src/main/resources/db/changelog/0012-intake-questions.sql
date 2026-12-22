--liquibase formatted sql

-- PRI-66: core-web-app owns the intake questionnaire, and question-set versions are gone. Each submission stores the
-- questions the client was shown (`questions`) instead of `answers_schema_version`.

--changeset core-api:0012-purge-test-submissions
-- ONE-TIME TEST-DATA PURGE (product decision of 21 Dec 2026). The product isn't public, and every submission so far is
-- test data, stored without a questions snapshot. This deletes every submission and everything that references one:
-- their audit events and jobs, then certifications, drafts, authorizations, conflict matches, and linked attachments,
-- in foreign-key order. Unlinked uploads are kept (their clean-up job removes them). The files of deleted attachments
-- stay in the bucket: a migration can't reach it.
-- audit_log is append-only (0002). This changeset is the only exception: it disables the delete trigger, deletes the
-- purged rows' events, and enables it again, all in this changeset's transaction. Never do this anywhere else.
-- No rollback: the deleted rows can't be restored.
ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_update_or_delete;
DELETE FROM audit_log WHERE entity_id IN (
    SELECT id FROM submission
    UNION ALL SELECT id FROM draft
    UNION ALL SELECT id FROM conflict_match
    UNION ALL SELECT id FROM attachment WHERE submission_id IS NOT NULL
);
ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_update_or_delete;
DELETE FROM job WHERE entity_id IN (
    SELECT id FROM submission
    UNION ALL SELECT id FROM draft
    UNION ALL SELECT id FROM attachment WHERE submission_id IS NOT NULL
);
DELETE FROM certification;
DELETE FROM draft;
DELETE FROM lawyer_authorization;
DELETE FROM conflict_match;
DELETE FROM attachment WHERE submission_id IS NOT NULL;
DELETE FROM submission;
--rollback SELECT 'The PRI-66 purge of test submissions cannot be undone';

--changeset core-api:0012-drop-answers-schema-version
ALTER TABLE submission DROP COLUMN answers_schema_version;
--rollback ALTER TABLE submission ADD COLUMN answers_schema_version text NOT NULL DEFAULT '2';
--rollback ALTER TABLE submission ALTER COLUMN answers_schema_version DROP DEFAULT;

--changeset core-api:0012-submission-questions
-- The questions the client was shown, in order: [{ key, label, section?, kind, choices?, fields? }]. No default: the
-- purge above left no rows.
ALTER TABLE submission ADD COLUMN questions jsonb NOT NULL;
--rollback ALTER TABLE submission DROP COLUMN questions;
