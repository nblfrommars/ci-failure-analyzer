ALTER TABLE orchestrator_run ADD COLUMN production_binding JSONB;

ALTER TABLE telegram_approval
    ADD COLUMN production_binding JSONB,
    ADD COLUMN production_status VARCHAR(16)
        CHECK (production_status IN ('sending', 'submitted', 'deployed', 'failed', 'uncertain')),
    ADD COLUMN production_command_id UUID,
    ADD COLUMN production_updated_at TIMESTAMPTZ;

CREATE UNIQUE INDEX idx_telegram_approval_one_active_production
    ON telegram_approval ((true))
    WHERE production_status IN ('sending', 'submitted', 'uncertain');
