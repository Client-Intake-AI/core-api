--liquibase formatted sql

-- PRI-29: draft generation. The job carries only the draft ID, so what the lawyer chose when requesting the draft
-- (place of trial, Rule 76 simplified procedure) is stored on the draft for the worker to read. The provider that
-- served the model call is stored with the model (OpenRouter reports it; other servers may not).

--changeset core-api:0006-draft-request
ALTER TABLE draft
    ADD COLUMN place_of_trial text,
    ADD COLUMN simplified     boolean NOT NULL,
    ADD COLUMN provider       text;
--rollback ALTER TABLE draft DROP COLUMN provider, DROP COLUMN simplified, DROP COLUMN place_of_trial;
