CREATE TABLE repository_push (
    project_id BIGINT NOT NULL REFERENCES project(id),
    branch VARCHAR(255) NOT NULL,
    head_sha VARCHAR(40) NOT NULL,
    before_sha VARCHAR(40) NOT NULL,
    ambiguous BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (project_id, branch, head_sha)
);

CREATE TABLE orchestrator_gate_check (
    pipeline_run_id BIGINT NOT NULL REFERENCES pipeline_run(id),
    reason TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (pipeline_run_id, reason)
);
