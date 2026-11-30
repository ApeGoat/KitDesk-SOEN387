-- The email outbox. A booking or cancel writes its email here in the same transaction as the
-- change itself, so there is never a booking without its email queued, or an email for a booking
-- that rolled back. A background worker (OutboxWorker) sends PENDING rows later through Resend.
--
-- The subject and text are written once, when the row is queued, and never change: every retry
-- sends exactly the same email. That matters because Resend refuses an idempotency key that comes
-- back with a different payload.
CREATE TABLE notifications (
    id              BIGSERIAL PRIMARY KEY,
    -- Also the idempotency key sent to Resend, so a retry after a lost reply can't send twice.
    public_id VARCHAR(40) NOT NULL UNIQUE DEFAULT ('ntf_' || substr(replace(gen_random_uuid()::text, '-', ''), 1, 16)),
    reservation_id  BIGINT       NOT NULL REFERENCES reservations (id),
    type            VARCHAR(30)  NOT NULL
                    CHECK (type IN ('CONFIRMATION', 'CANCELLATION', 'PICKUP_REMINDER',
                                    'RETURN_REMINDER', 'OVERDUE_REMINDER')),
    recipient       VARCHAR(255) NOT NULL,
    subject         VARCHAR(255) NOT NULL,
    body            TEXT         NOT NULL,
    status          VARCHAR(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    attempt_count   INTEGER      NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    -- When the worker may try a PENDING row next (pushed back after each failed attempt).
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_attempt_at TIMESTAMPTZ,
    last_error      TEXT,
    -- Resend's id for the email once it was accepted.
    provider_id     VARCHAR(100),
    sent_at         TIMESTAMPTZ,
    -- The correlation id of the request that queued the email, so the worker's log lines for
    -- sending it can be found with the same id as the booking request.
    correlation_id  VARCHAR(36),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- What the worker scans: due PENDING rows, oldest first.
CREATE INDEX idx_notifications_due ON notifications (next_attempt_at) WHERE status = 'PENDING';
-- The staff list, filtered by status.
CREATE INDEX idx_notifications_status ON notifications (status, created_at);
CREATE INDEX idx_notifications_reservation ON notifications (reservation_id);
