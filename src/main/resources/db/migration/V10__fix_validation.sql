ALTER TABLE fix_proposal
    ADD COLUMN fix_round INT NOT NULL DEFAULT 1 CHECK (fix_round BETWEEN 1 AND 3);

CREATE TABLE fix_validation (
    id                 BIGSERIAL PRIMARY KEY,
    audit_id           BIGINT NOT NULL REFERENCES fix_proposal(audit_id),
    candidate_sha      VARCHAR(40) NOT NULL,
    fix_round          INT NOT NULL CHECK (fix_round BETWEEN 1 AND 3),
    playwright_run_id  BIGINT REFERENCES pipeline_run(id),
    image_run_id       BIGINT REFERENCES pipeline_run(id),
    status             TEXT NOT NULL DEFAULT 'pending'
                       CHECK (status IN ('pending', 'running', 'review', 'retry', 'needs_human', 'superseded')),
    claim_token        UUID,
    available_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    baseline_image     TEXT,
    next_sha           VARCHAR(40),
    publish_attempts   INT NOT NULL DEFAULT 0,
    result             JSONB,
    UNIQUE (audit_id, candidate_sha)
);

CREATE INDEX idx_fix_validation_claim ON fix_validation (available_at, id)
    WHERE status IN ('pending', 'running');
