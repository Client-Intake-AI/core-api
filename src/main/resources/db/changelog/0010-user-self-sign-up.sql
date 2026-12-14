--liquibase formatted sql

-- PRI-62: self sign-up. A user who registers (POST /auth/register) is `pending`, with no role, and has no access until a
-- lawyer approves them (`active`) or rejects them (`rejected`, PRI-63). Existing users, and users made by provisionUser,
-- are `active`. Role, and an LSO number for lawyers, are required only once a user is active.

--changeset core-api:0010-user-status
CREATE TYPE user_status AS ENUM ('pending', 'active', 'rejected');
ALTER TABLE app_user
    ADD COLUMN status      user_status NOT NULL DEFAULT 'active',
    ADD COLUMN approved_at timestamptz,
    ADD COLUMN approved_by uuid REFERENCES app_user (id),
    ALTER COLUMN role DROP NOT NULL,
    DROP CONSTRAINT app_user_lawyer_has_lso_number,
    ADD CONSTRAINT app_user_active_has_role CHECK (status <> 'active' OR role IS NOT NULL),
    ADD CONSTRAINT app_user_active_lawyer_has_lso_number
        CHECK (status <> 'active' OR role <> 'lawyer' OR lso_number IS NOT NULL);
--rollback ALTER TABLE app_user DROP CONSTRAINT app_user_active_lawyer_has_lso_number, DROP CONSTRAINT app_user_active_has_role, ADD CONSTRAINT app_user_lawyer_has_lso_number CHECK (role <> 'lawyer' OR lso_number IS NOT NULL), ALTER COLUMN role SET NOT NULL, DROP COLUMN approved_by, DROP COLUMN approved_at, DROP COLUMN status;
--rollback DROP TYPE user_status;

--changeset core-api:0010-audit-log-known-actions
-- Replaces 0005's constraint: adds user_registered. Mirrors AuditAction in code.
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
    'user_registered'
));
--rollback ALTER TABLE audit_log DROP CONSTRAINT audit_log_known_action;
--rollback ALTER TABLE audit_log ADD CONSTRAINT audit_log_known_action CHECK (action IN ('submission_assigned', 'submission_accepted', 'submission_declined', 'conflict_resolved', 'submission_authorized', 'submission_reopened_for_conflicts', 'draft_requested', 'draft_completed', 'draft_certified', 'draft_downloaded', 'conflict_record_created', 'conflict_record_updated', 'conflict_record_deleted', 'conflict_import_committed', 'attachment_infected'));
