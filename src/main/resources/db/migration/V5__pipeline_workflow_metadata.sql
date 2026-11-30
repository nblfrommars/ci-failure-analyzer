ALTER TABLE pipeline_run
    ADD COLUMN workflow_path TEXT,
    ADD COLUMN workflow_event VARCHAR(32);

CREATE INDEX idx_pipeline_run_push_workflow_sha
    ON pipeline_run (project_id, head_branch, lower(head_sha), workflow_path, github_run_id DESC, run_attempt DESC)
    WHERE workflow_event = 'push';
