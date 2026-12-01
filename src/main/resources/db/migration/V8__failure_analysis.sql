CREATE TABLE failure_analysis (
    id                     BIGSERIAL PRIMARY KEY,
    pipeline_run_id        BIGINT NOT NULL REFERENCES pipeline_run (id),
    deploy_event_id        BIGINT REFERENCES orchestrator_event (id),
    head_sha               VARCHAR(40) NOT NULL,
    stage                  TEXT NOT NULL CHECK (stage IN ('ci', 'deploy')),
    evidence               JSONB NOT NULL,
    status                 TEXT NOT NULL DEFAULT 'pending'
                           CHECK (status IN ('pending', 'running', 'ok', 'needs_human', 'failed')),
    claim_token            UUID,
    lease_until            TIMESTAMPTZ,
    attempts               INT NOT NULL DEFAULT 0,
    error_type             TEXT,
    cause_code             TEXT,
    reason                 TEXT,
    summary                TEXT,
    evidence_lines         JSONB,
    is_flaky               BOOLEAN,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at           TIMESTAMPTZ,
    CHECK ((stage = 'deploy') = (deploy_event_id IS NOT NULL))
);

CREATE UNIQUE INDEX uq_failure_analysis_ci
    ON failure_analysis (pipeline_run_id) WHERE stage = 'ci';
CREATE UNIQUE INDEX uq_failure_analysis_deploy
    ON failure_analysis (deploy_event_id) WHERE stage = 'deploy';
CREATE INDEX idx_failure_analysis_pending
    ON failure_analysis (id) WHERE status IN ('pending', 'running');
