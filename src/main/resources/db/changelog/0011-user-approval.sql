--liquibase formatted sql

-- PRI-63: lawyers approve or reject self sign-ups. No schema change: app_user.status, approved_at and approved_by came
-- with PRI-62 (0010).

--changeset core-api:0011-audit-log-known-actions
-- Replaces 0010's constraint: adds user_approved and user_rejected. Mirrors AuditAction in code.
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
    'attachment_infected',
    'user_registered',
    'user_approved',
    'user_rejected'
));
--rollback ALTER TABLE audit_log DROP CONSTRAINT audit_log_known_action;
--rollback ALTER TABLE audit_log ADD CONSTRAINT audit_log_known_action CHECK (action IN ('submission_assigned', 'submission_accepted', 'submission_declined', 'conflict_resolved', 'submission_authorized', 'submission_reopened_for_conflicts', 'draft_requested', 'draft_completed', 'draft_certified', 'draft_downloaded', 'conflict_record_created', 'conflict_record_updated', 'conflict_record_deleted', 'conflict_import_committed', 'attachment_infected', 'user_registered'));
