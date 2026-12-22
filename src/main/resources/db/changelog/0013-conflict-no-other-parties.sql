--liquibase formatted sql

-- PRI-69: core-api requires no intake answers, so a conflict check may have only the client's own name to compare.

--changeset core-api:0013-conflict-no-other-parties
-- True when the last completed conflict check had no other party's name (opposing parties, others involved, the other
-- driver's insurer) to compare: its `clear` proves little. Set with `conflict_status` by the check job. False before
-- any check completes.
ALTER TABLE submission ADD COLUMN conflict_no_other_parties boolean NOT NULL DEFAULT false;
--rollback ALTER TABLE submission DROP COLUMN conflict_no_other_parties;
