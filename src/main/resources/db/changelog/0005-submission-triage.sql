--liquibase formatted sql

-- PRI-18: submission triage and the status state machine.
-- A declined submission records why, as a code (never free text, so no client data reaches the audit log).
-- The draft_completed audit action records the authorized/drafted -> drafted transition when a draft finishes.

--changeset core-api:0005-decline-reason
CREATE TYPE decline_reason AS ENUM (
    'conflict_of_interest',
    'outside_practice_area',
    'limitation_period_expired',
    'insufficient_merit',
    'duplicate_submission',
    'other'
);
ALTER TABLE submission
    ADD COLUMN decline_reason decline_reason,
    ADD CONSTRAINT submission_declined_has_reason CHECK ((status = 'declined') = (decline_reason IS NOT NULL));
--rollback ALTER TABLE submission DROP CONSTRAINT submission_declined_has_reason, DROP COLUMN decline_reason;
--rollback DROP TYPE decline_reason;

--changeset core-api:0005-audit-log-known-actions
-- Replaces 0002's constraint: adds draft_completed. Mirrors AuditAction in code.
ALTER TABLE audit_log DROP CONSTRAINT audit_log_known_action;
ALTER TABLE audit_log ADD CONSTRAINT audit_log_known_action CHECK (action IN (
    'submission_assigned',
    'submission_accepted',
    'submission_declined',
    'conflict_resolved',
    'submission_authorized',
    'submission_reopened_for_conflicts',
    'draft_requested',
    'draft_completed',
    'draft_certified',
    'draft_downloaded',
    'conflict_record_created',
    'conflict_record_updated',
    'conflict_record_deleted',
    'conflict_import_committed',
    'attachment_infected'
));
--rollback ALTER TABLE audit_log DROP CONSTRAINT audit_log_known_action;
--rollback ALTER TABLE audit_log ADD CONSTRAINT audit_log_known_action CHECK (action IN ('submission_assigned', 'submission_accepted', 'submission_declined', 'conflict_resolved', 'submission_authorized', 'submission_reopened_for_conflicts', 'draft_requested', 'draft_certified', 'draft_downloaded', 'conflict_record_created', 'conflict_record_updated', 'conflict_record_deleted', 'conflict_import_committed', 'attachment_infected'));
