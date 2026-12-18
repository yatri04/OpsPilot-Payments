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
