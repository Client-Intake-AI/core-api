--liquibase formatted sql

-- PRI-54: which attachment area of the intake form (question set v2) a file was uploaded in, so the firm knows what
-- it is. Required on new uploads; NOT VALID because attachments uploaded before this change have none.

--changeset core-api:0008-attachment-category
CREATE TYPE attachment_category AS ENUM ('police_report', 'medical', 'income', 'photos');
ALTER TABLE attachment
    ADD COLUMN category attachment_category,
    ADD CONSTRAINT attachment_category_required CHECK (category IS NOT NULL) NOT VALID;
--rollback ALTER TABLE attachment DROP CONSTRAINT attachment_category_required, DROP COLUMN category;
--rollback DROP TYPE attachment_category;
