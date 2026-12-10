--liquibase formatted sql

-- PRI-24: a conflict list import is previewed, then committed with the preview's token. A preview stores no rows:
-- only who previewed which file (by hash) against which version of the list, until when. Commit re-sends the file;
-- it must hash the same and the list must be unchanged, so the commit applies exactly what the preview showed.

--changeset core-api:0009-conflict-import-preview
CREATE TABLE conflict_import_preview (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firm_id      uuid        NOT NULL REFERENCES firm (id),
    uploaded_by  uuid        NOT NULL REFERENCES app_user (id),
    -- SHA-256 of the previewed file.
    file_sha256  bytea       NOT NULL CHECK (length(file_sha256) = 32),
    -- firm.conflict_list_updated_at when the preview was made (null: the list was never changed).
    list_version timestamptz,
    expires_at   timestamptz NOT NULL,
    -- Set by the commit: a preview is committed at most once.
    import_id    uuid UNIQUE REFERENCES conflict_import (id),
    created_at   timestamptz NOT NULL DEFAULT now()
);
--rollback DROP TABLE conflict_import_preview;
