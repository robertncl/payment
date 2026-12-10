-- Per-payer serialization point for the velocity rule. assess() upserts the payer's row as the
-- FIRST statement of its transaction, which takes an exclusive row lock held until commit, so
-- concurrent assessments for one payer run their count-then-insert one at a time. Without it,
-- N parallel creates all count the same pre-burst approvals and all pass the velocity cap.
-- Taking the lock before any plain SELECT also matters under InnoDB REPEATABLE READ: the read
-- view is only created at the first consistent read, so the count sees the previous holder's
-- committed decision. One row per payer ever assessed; never deleted.
CREATE TABLE risk_payer_locks (
    payer_id         VARCHAR(64) NOT NULL,
    last_assessed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (payer_id)
);
