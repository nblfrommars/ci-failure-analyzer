CREATE TABLE fix_proposal (
    audit_id        BIGINT PRIMARY KEY REFERENCES orchestrator_run (id),
    source_event_id BIGINT NOT NULL REFERENCES orchestrator_event (id),
    status          TEXT NOT NULL DEFAULT 'pending'
                    CHECK (status IN ('pending', 'running', 'published', 'needs_human')),
    claim_token     UUID,
    available_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts        INTEGER NOT NULL DEFAULT 0,
    commit_sha      VARCHAR(40),
    pr_number       BIGINT,
    pr_url          TEXT,
    result          TEXT,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_fix_proposal_claim ON fix_proposal (available_at, audit_id)
    WHERE status IN ('pending', 'running');
