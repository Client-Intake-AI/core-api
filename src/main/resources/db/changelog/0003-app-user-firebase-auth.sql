--liquibase formatted sql

-- PRI-13: firm users sign in with Firebase Authentication. firebase_uid links a Firebase account to its app_user
-- row; disabled_at rejects a user's requests at once, without waiting for their ID token to expire.
-- firebase_uid is NOT NULL: users are created only by the provisioning CLI, which always sets it.

--changeset core-api:0003-app-user-firebase-auth
ALTER TABLE app_user
    ADD COLUMN firebase_uid text NOT NULL,
    ADD COLUMN disabled_at  timestamptz,
    ADD CONSTRAINT app_user_firebase_uid_key UNIQUE (firebase_uid);
--rollback ALTER TABLE app_user DROP CONSTRAINT app_user_firebase_uid_key, DROP COLUMN disabled_at, DROP COLUMN firebase_uid;
