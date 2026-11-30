CREATE TABLE telegram_approval (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id BIGINT NOT NULL UNIQUE REFERENCES orchestrator_run (id),
    image TEXT NOT NULL,
    chat_id BIGINT NOT NULL,
    reviewer_id BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    next_notification_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    notified_at TIMESTAMPTZ,
    decision VARCHAR(16) CHECK (decision IN ('APPROVED', 'REJECTED', 'EXPIRED')),
    decided_at TIMESTAMPTZ
);
