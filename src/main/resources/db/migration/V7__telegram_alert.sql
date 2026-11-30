CREATE TABLE telegram_alert (
    event_id BIGINT PRIMARY KEY REFERENCES orchestrator_event (id),
    next_notification_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    notified_at TIMESTAMPTZ,
    telegram_message_id BIGINT
);

CREATE INDEX idx_telegram_alert_pending
    ON telegram_alert (next_notification_at, event_id)
    WHERE notified_at IS NULL;
