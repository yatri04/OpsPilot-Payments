CREATE TABLE IF NOT EXISTS orders (
    id uuid PRIMARY KEY,
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, amount_paise)
);

CREATE TABLE IF NOT EXISTS payment_events (
    event_id varchar(100) PRIMARY KEY,
    order_id uuid NOT NULL,
    amount_paise bigint NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (order_id, amount_paise) REFERENCES orders(id, amount_paise),
    UNIQUE (order_id, event_id)
);

-- A full payment is a single credit. Its amount comes from the matching event.
CREATE TABLE IF NOT EXISTS credits (
    order_id uuid PRIMARY KEY,
    event_id varchar(100) NOT NULL,
    credited_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (order_id, event_id) REFERENCES payment_events(order_id, event_id)
);

ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS kind varchar(10)
    NOT NULL DEFAULT 'SUCCESS' CHECK (kind IN ('SUCCESS','FAILURE'));
CREATE INDEX IF NOT EXISTS events_by_order ON payment_events(order_id, received_at DESC);
CREATE INDEX IF NOT EXISTS newest_orders ON orders(created_at DESC, id);

CREATE TABLE IF NOT EXISTS refunds (
    order_id uuid PRIMARY KEY REFERENCES credits(order_id),
    refunded_at timestamptz NOT NULL DEFAULT now()
);

CREATE OR REPLACE VIEW order_history AS
SELECT o.id, o.created_at, o.amount_paise,
    CASE WHEN r.order_id IS NOT NULL THEN 'REFUNDED'
         WHEN c.order_id IS NOT NULL THEN 'PAID'
         WHEN EXISTS (SELECT 1 FROM payment_events e WHERE e.order_id=o.id AND kind='FAILURE')
         THEN 'FAILED' ELSE 'PENDING' END AS status,
    CASE WHEN c.order_id IS NULL THEN 0 ELSE o.amount_paise END AS paid,
    CASE WHEN r.order_id IS NULL THEN 0 ELSE o.amount_paise END AS refunded
FROM orders o LEFT JOIN credits c ON c.order_id=o.id
LEFT JOIN refunds r ON r.order_id=o.id;

CREATE TABLE IF NOT EXISTS reconciliation (
    order_id uuid PRIMARY KEY REFERENCES orders(id),
    gateway_id text UNIQUE,
    payment_id text UNIQUE,
    reported bigint,
    state text NOT NULL DEFAULT 'QUEUED',
    reason text NOT NULL DEFAULT '',
    attempts integer NOT NULL DEFAULT 0,
    due_at timestamptz DEFAULT now(),
    checked_at timestamptz
);
CREATE INDEX IF NOT EXISTS next_check ON reconciliation(due_at);

CREATE TABLE IF NOT EXISTS operations_log (
    seq bigserial PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders(id),
    action text NOT NULL,
    actor text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS order_audit ON operations_log(order_id,seq DESC);
