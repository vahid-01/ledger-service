-- All amounts are integers in the currency's minor unit (cents). No floating point anywhere.

CREATE TABLE account (
    id             uuid        PRIMARY KEY,
    name           text        NOT NULL,
    currency       char(3)     NOT NULL,
    balance        bigint      NOT NULL DEFAULT 0,
    -- true only for accounts that represent the outside world (funding, settlement):
    -- money enters the ledger by debiting one of them.
    allow_negative boolean     NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL DEFAULT now(),
    -- Last line of defence: even a bug in the service cannot overdraw a normal account.
    CONSTRAINT account_no_overdraft CHECK (allow_negative OR balance >= 0)
);

CREATE TABLE transfer (
    id                uuid        PRIMARY KEY,
    idempotency_key   text        NOT NULL,
    -- Hash of the request body. The same key with a different body is a client bug, not a retry.
    request_hash      char(64)    NOT NULL,
    debit_account_id  uuid        NOT NULL REFERENCES account (id),
    credit_account_id uuid        NOT NULL REFERENCES account (id),
    amount            bigint      NOT NULL CHECK (amount > 0),
    currency          char(3)     NOT NULL,
    reference         text,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT transfer_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT transfer_distinct_accounts CHECK (debit_account_id <> credit_account_id)
);

-- Two rows per transfer: one debit, one credit. Rows are never updated or deleted.
CREATE TABLE entry (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id   uuid        NOT NULL REFERENCES transfer (id),
    account_id    uuid        NOT NULL REFERENCES account (id),
    direction     char(1)     NOT NULL CHECK (direction IN ('D', 'C')),
    amount        bigint      NOT NULL CHECK (amount > 0),
    balance_after bigint      NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT entry_one_per_side UNIQUE (transfer_id, direction)
);

CREATE INDEX entry_account ON entry (account_id, id);

-- Transactional outbox: the event row is written in the same transaction as the transfer,
-- so an event exists if and only if the money moved. A relay publishes the rows to Kafka.
CREATE TABLE outbox (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     uuid        NOT NULL UNIQUE,
    event_type   text        NOT NULL,
    event_key    text        NOT NULL,
    payload      text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
