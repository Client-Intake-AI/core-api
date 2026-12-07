--liquibase formatted sql

-- PRI-12: audit_log is append-only, enforced by the database rather than only by code.
-- The trigger fires for every role, including the app's own database user. (A role with ALTER on the table could
-- still disable it; production should migrate with an owner role and serve traffic with a non-owner one.)

--changeset core-api:0002-audit-log-reject-changes splitStatements:false
CREATE FUNCTION audit_log_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_log is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;
--rollback DROP FUNCTION audit_log_reject_change();

--changeset core-api:0002-audit-log-append-only-triggers
CREATE TRIGGER audit_log_no_update_or_delete
    BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION audit_log_reject_change();
CREATE TRIGGER audit_log_no_truncate
    BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION audit_log_reject_change();
--rollback DROP TRIGGER audit_log_no_truncate ON audit_log;
--rollback DROP TRIGGER audit_log_no_update_or_delete ON audit_log;

--changeset core-api:0002-audit-log-known-actions
-- Mirrors AuditAction in code. Adding an action means a new changeset that replaces this constraint.
ALTER TABLE audit_log ADD CONSTRAINT audit_log_known_action CHECK (action IN (
    'submission_assigned',
    'submission_accepted',
    'submission_declined',
    'conflict_resolved',
    'submission_authorized',
    'submission_reopened_for_conflicts',
    'draft_requested',
    'draft_certified',
    'draft_downloaded',
    'conflict_record_created',
    'conflict_record_updated',
    'conflict_record_deleted',
    'conflict_import_committed',
    'attachment_infected'
));
--rollback ALTER TABLE audit_log DROP CONSTRAINT audit_log_known_action;
