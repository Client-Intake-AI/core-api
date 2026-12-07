--liquibase formatted sql

-- PRI-14: the background job queue (LLD §6.1, §6.5). Jobs are enqueued in the caller's transaction, so a job exists
-- only if the write that triggered it commits. A job names its target by entity_id only (a submission, attachment,
-- or draft): handlers read everything else from the database, so no client data is ever copied into the queue.

--changeset core-api:0004-job-status
CREATE TYPE job_status AS ENUM ('pending', 'running', 'succeeded', 'failed');
--rollback DROP TYPE job_status;

--changeset core-api:0004-job
CREATE TABLE job (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Matches a JobHandler's type. Code-defined, never user input.
    type         text        NOT NULL CHECK (type ~ '^[a-z][a-z0-9_]*$'),
    entity_id    uuid        NOT NULL,
    status       job_status  NOT NULL DEFAULT 'pending',
    attempts     integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts integer     NOT NULL CHECK (max_attempts > 0),
    -- When a pending job may next run (now, or later after a failed attempt).
    run_at       timestamptz NOT NULL DEFAULT now(),
    -- The worker running the job and its lease. A running job whose lease expired belongs to a crashed worker.
    locked_by    text,
    locked_until timestamptz,
    -- Machine code of the last failure (e.g. UNEXPECTED_ERROR). Never a message: messages can carry client data.
    error_code   text CHECK (error_code ~ '^[A-Z][A-Z0-9_]*$'),
    created_at   timestamptz NOT NULL DEFAULT now(),
    finished_at  timestamptz,
    CONSTRAINT job_running_is_locked CHECK ((status = 'running') = (locked_by IS NOT NULL AND locked_until IS NOT NULL))
);
-- At most one active (pending or running) job per type and entity: a duplicate enqueue is a no-op.
CREATE UNIQUE INDEX job_active_key ON job (type, entity_id) WHERE status IN ('pending', 'running');
CREATE INDEX job_pending_idx ON job (run_at) WHERE status = 'pending';
CREATE INDEX job_running_idx ON job (locked_until) WHERE status = 'running';
--rollback DROP TABLE job;
