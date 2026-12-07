--liquibase formatted sql

-- P0 data model (LLD §7, PRI-8). Every firm-owned row carries firm_id directly or through its submission.
-- No foreign key cascades deletes: authorizations, certifications, and audit events are never deleted.
-- `user` and `authorization` are reserved words in Postgres, so those tables are app_user and lawyer_authorization.

--changeset core-api:0001-enum-types
CREATE TYPE user_role AS ENUM ('lawyer', 'staff');
CREATE TYPE matter_type AS ENUM ('pi_motor_vehicle', 'pi_slip_and_fall');
CREATE TYPE submission_status AS ENUM ('new', 'triage', 'conflict_review', 'authorized', 'drafted', 'certified', 'declined');
CREATE TYPE conflict_status AS ENUM ('pending', 'clear', 'review_needed', 'resolved', 'failed');
CREATE TYPE scan_status AS ENUM ('pending', 'clean', 'infected', 'failed');
CREATE TYPE conflict_entity_type AS ENUM ('individual', 'organization');
CREATE TYPE conflict_relationship AS ENUM ('current_client', 'former_client', 'adverse_party', 'related_party');
CREATE TYPE conflict_matter_status AS ENUM ('open', 'closed');
CREATE TYPE conflict_risk AS ENUM ('exact', 'possible');
CREATE TYPE conflict_resolution AS ENUM ('no-conflict', 'consent', 'decline');
CREATE TYPE conflict_matched_on AS ENUM ('name', 'alias');
CREATE TYPE draft_status AS ENUM ('queued', 'running', 'completed', 'failed');
--rollback DROP TYPE draft_status, conflict_matched_on, conflict_resolution, conflict_risk, conflict_matter_status, conflict_relationship, conflict_entity_type, scan_status, conflict_status, submission_status, matter_type, user_role;

--changeset core-api:0001-firm
CREATE TABLE firm (
    id                       uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name                     text        NOT NULL,
    -- Last change to the conflict list; a submission checked before this shows "re-check needed".
    conflict_list_updated_at timestamptz,
    created_at               timestamptz NOT NULL DEFAULT now()
);
--rollback DROP TABLE firm;

--changeset core-api:0001-app-user
CREATE TABLE app_user (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id    uuid        NOT NULL REFERENCES firm (id),
    name       text        NOT NULL,
    email      text        NOT NULL,
    role       user_role   NOT NULL,
    lso_number text,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT app_user_lawyer_has_lso_number CHECK (role <> 'lawyer' OR lso_number IS NOT NULL)
);
CREATE UNIQUE INDEX app_user_email_key ON app_user (lower(email));
CREATE INDEX app_user_firm_idx ON app_user (firm_id);
--rollback DROP TABLE app_user;

--changeset core-api:0001-submission
CREATE TABLE submission (
    id                         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id                    uuid              NOT NULL REFERENCES firm (id),
    matter_type                matter_type       NOT NULL,
    client_name                text              NOT NULL,
    client_email               text              NOT NULL,
    client_phone               text,
    answers                    jsonb             NOT NULL,
    answers_schema_version     text              NOT NULL,
    disclaimer_acknowledged_at timestamptz       NOT NULL,
    -- Changed only through the submission state machine (PRI-18).
    status                     submission_status NOT NULL DEFAULT 'new',
    conflict_status            conflict_status   NOT NULL DEFAULT 'pending',
    conflict_checked_at        timestamptz,
    assigned_to                uuid REFERENCES app_user (id),
    created_at                 timestamptz       NOT NULL DEFAULT now()
);
-- Submission queue: newest first within a firm, optionally filtered by status and conflict status.
CREATE INDEX submission_queue_idx ON submission (firm_id, status, conflict_status, created_at DESC);
CREATE INDEX submission_firm_created_idx ON submission (firm_id, created_at DESC, id DESC);
--rollback DROP TABLE submission;

--changeset core-api:0001-attachment
CREATE TABLE attachment (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Set at upload: the attachment exists before the intake that links it to a submission.
    firm_id       uuid        NOT NULL REFERENCES firm (id),
    submission_id uuid REFERENCES submission (id),
    storage_key   text        NOT NULL UNIQUE,
    filename      text        NOT NULL,
    mime          text        NOT NULL,
    size          bigint      NOT NULL CHECK (size > 0),
    scan_status   scan_status NOT NULL DEFAULT 'pending',
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX attachment_submission_idx ON attachment (submission_id);
--rollback DROP TABLE attachment;

--changeset core-api:0001-conflict-import
CREATE TABLE conflict_import (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id      uuid        NOT NULL REFERENCES firm (id),
    uploaded_by  uuid        NOT NULL REFERENCES app_user (id),
    filename     text        NOT NULL,
    rows_added   integer     NOT NULL DEFAULT 0 CHECK (rows_added >= 0),
    rows_updated integer     NOT NULL DEFAULT 0 CHECK (rows_updated >= 0),
    rows_failed  integer     NOT NULL DEFAULT 0 CHECK (rows_failed >= 0),
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX conflict_import_firm_idx ON conflict_import (firm_id, created_at DESC);
--rollback DROP TABLE conflict_import;

--changeset core-api:0001-conflict-record
CREATE TABLE conflict_record (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id            uuid                  NOT NULL REFERENCES firm (id),
    name               text                  NOT NULL,
    -- Written by the matching engine's normalizer (PRI-9); used for matching and import upserts.
    normalized_name    text                  NOT NULL,
    entity_type        conflict_entity_type,
    relationship       conflict_relationship NOT NULL,
    file_number        text,
    matter_status      conflict_matter_status,
    date_opened        date,
    date_closed        date,
    responsible_lawyer text,
    aliases            text[]                NOT NULL DEFAULT '{}',
    notes              text,
    created_by         uuid                  NOT NULL REFERENCES app_user (id),
    updated_by         uuid REFERENCES app_user (id),
    import_id          uuid REFERENCES conflict_import (id),
    created_at         timestamptz           NOT NULL DEFAULT now(),
    updated_at         timestamptz           NOT NULL DEFAULT now(),
    -- Soft delete: excluded from checks, kept so past decisions stay explainable.
    deleted_at         timestamptz
);
-- The Excel import upserts on this key. NULLS NOT DISTINCT: a missing file number is still part of the key.
CREATE UNIQUE INDEX conflict_record_active_key
    ON conflict_record (firm_id, normalized_name, relationship, file_number) NULLS NOT DISTINCT
    WHERE deleted_at IS NULL;
--rollback DROP TABLE conflict_record;

--changeset core-api:0001-conflict-match
CREATE TABLE conflict_match (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    submission_id uuid                NOT NULL REFERENCES submission (id),
    record_id     uuid                NOT NULL REFERENCES conflict_record (id),
    entered_name  text                NOT NULL,
    matched_on    conflict_matched_on NOT NULL,
    risk          conflict_risk       NOT NULL,
    -- Null until a lawyer resolves the match.
    resolution    conflict_resolution,
    resolved_by   uuid REFERENCES app_user (id),
    resolved_at   timestamptz,
    -- Set when a re-run no longer finds this match.
    superseded_at timestamptz,
    created_at    timestamptz         NOT NULL DEFAULT now(),
    CONSTRAINT conflict_match_resolution_complete CHECK (
        (resolution IS NULL) = (resolved_by IS NULL) AND (resolution IS NULL) = (resolved_at IS NULL)
    )
);
CREATE INDEX conflict_match_submission_idx ON conflict_match (submission_id);
CREATE INDEX conflict_match_record_idx ON conflict_match (record_id);
--rollback DROP TABLE conflict_match;

--changeset core-api:0001-lawyer-authorization
CREATE TABLE lawyer_authorization (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    submission_id uuid        NOT NULL REFERENCES submission (id),
    lawyer_id     uuid        NOT NULL REFERENCES app_user (id),
    lso_number    text        NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX lawyer_authorization_submission_idx ON lawyer_authorization (submission_id);
--rollback DROP TABLE lawyer_authorization;

--changeset core-api:0001-draft
CREATE TABLE draft (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    submission_id    uuid         NOT NULL REFERENCES submission (id),
    version          integer      NOT NULL CHECK (version > 0),
    status           draft_status NOT NULL DEFAULT 'queued',
    analysis         jsonb,
    body             text,
    model            text,
    prompt_version   text,
    template_version text,
    error_code       text,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT draft_submission_version_key UNIQUE (submission_id, version),
    -- A completed draft always records what produced it.
    CONSTRAINT draft_completed_has_output CHECK (
        status <> 'completed' OR (
            analysis IS NOT NULL AND body IS NOT NULL AND model IS NOT NULL
            AND prompt_version IS NOT NULL AND template_version IS NOT NULL
        )
    )
);
--rollback DROP TABLE draft;

--changeset core-api:0001-certification
CREATE TABLE certification (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    draft_id       uuid        NOT NULL UNIQUE REFERENCES draft (id),
    lawyer_id      uuid        NOT NULL REFERENCES app_user (id),
    lso_number     text        NOT NULL,
    -- The two attestations (LLD §8.4); a certification only exists when both are given.
    facts_verified boolean     NOT NULL,
    law_confirmed  boolean     NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT certification_attested CHECK (facts_verified AND law_confirmed)
);
--rollback DROP TABLE certification;

--changeset core-api:0001-audit-log
-- Append-only. Metadata holds IDs and non-sensitive values only (no client data).
CREATE TABLE audit_log (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id    uuid        NOT NULL REFERENCES firm (id),
    -- Null for system actions (worker jobs, public intake).
    actor_id   uuid REFERENCES app_user (id),
    action     text        NOT NULL,
    entity     text        NOT NULL,
    entity_id  uuid        NOT NULL,
    metadata   jsonb       NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX audit_log_entity_idx ON audit_log (entity, entity_id, created_at);
--rollback DROP TABLE audit_log;
