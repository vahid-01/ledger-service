# ledger-service

[![tests](https://github.com/vahid-01/ledger-service/actions/workflows/tests.yml/badge.svg)](https://github.com/vahid-01/ledger-service/actions/workflows/tests.yml)

A small double-entry ledger for moving money between accounts. Kotlin, Spring Boot, PostgreSQL, Kafka.

It does one thing and tries to do it correctly: a transfer either happens completely or not at all,
a retried request never moves money twice, and every transfer produces exactly one event.

## What it guarantees

| Guarantee | How |
|---|---|
| Money is never created or destroyed | Every transfer writes one debit entry and one credit entry of the same amount, in one transaction |
| No overdraft, even under concurrent requests | Both accounts are row-locked before the balance check. A `CHECK` constraint in the database is the last line of defence |
| A retry does not move money twice | `Idempotency-Key` header, backed by a unique index. Same key and same body returns the first result. Same key and a different body is `409` |
| No deadlocks between opposite transfers | Accounts are always locked in the same order (by id) |
| An event exists if and only if the money moved | Transactional outbox: the event row is written in the same transaction as the transfer |
| Events reach Kafka at least once | A relay publishes outbox rows and marks them only after the broker acknowledged. Consumers dedupe on `eventId` |

Amounts are 64-bit integers in the currency's minor unit (cents). There is no floating point.

## API

```
POST /accounts                  {"name": "alice", "currency": "AUD"}
GET  /accounts/{id}
GET  /accounts/{id}/entries?afterId=0&limit=100
POST /transfers                 header: Idempotency-Key: <any unique string>
                                {"debitAccountId": "...", "creditAccountId": "...", "amount": 2500, "currency": "AUD"}
GET  /transfers/{id}
```

| Status | Meaning |
|---|---|
| `201` | The money moved now |
| `200` | This key was already processed. The body is the first transfer. Nothing moved |
| `400` | Invalid request (missing key, amount not positive, same account on both sides) |
| `404` | Account or transfer not found |
| `409` | The key was used before with a different request |
| `422` | Insufficient funds, or the currencies do not match |

Money enters the ledger from an account opened with `"allowNegative": true`. It stands for the outside
world (a funding or settlement account). All other accounts can never go below zero.

## How a transfer is posted

One database transaction:

1. Lock both account rows, ordered by id (`SELECT ... ORDER BY id FOR NO KEY UPDATE`).
2. Insert the transfer row with `ON CONFLICT (idempotency_key) DO NOTHING`. If nothing was inserted,
   the key was used before: return the stored transfer, or `409` if the request hash differs.
3. Check currency and balance. If the check fails, the transaction rolls back, nothing is stored,
   and the key stays free for a later retry.
4. Update both balances, insert the two entries (each one stores the balance after it), insert the outbox event.

### A bug the concurrency test found

My first version inserted the transfer row first and locked the accounts second. It looked fine and passed
every single-threaded test. The concurrency tests failed with PostgreSQL deadlock errors.

The reason: the transfer row has foreign keys to both accounts, so the insert takes a shared key lock on
both account rows. Two transactions for the same account could both hold that shared lock and then both
ask for the row lock. Each one waited for the other.

The fix is the order above: take the row locks first, in a fixed order, and insert after that.

### Why row locks and not optimistic locking

With a version column, two transfers that touch the same account conflict and one must retry. On a busy
account (a merchant, a settlement account) most requests would retry several times. A row lock makes them
wait in a queue instead, and the balance check always sees the current value.

## The outbox relay

The relay runs every 200 ms. One pass is one transaction:

1. Claim a batch with `FOR UPDATE SKIP LOCKED`.
2. Send the batch to Kafka and wait for every acknowledgement (`acks=all`, idempotent producer).
3. Mark the rows as published.

If sending fails, the transaction rolls back and the rows go out on a later pass. If the process dies
after the broker acknowledged but before the commit, the batch is sent again. So delivery is at-least-once.
Each record carries an `event-id` header (the transfer id) for deduplication.

`SKIP LOCKED` lets several instances run the relay at the same time without sending a row twice.
The price: with more than one instance, events are not published in strict order.

## Tests

```
./gradlew test
```

25 tests. They run against a real PostgreSQL server (started by the test run, no Docker needed), not
against mocks or an in-memory database, because the behaviour under test is PostgreSQL locking.

- **Concurrency:** 16 threads post random transfers between 8 accounts, with amounts large enough that
  many are refused. Afterwards the test checks: the sum of all balances is unchanged, no account is
  overdrawn, debits equal credits, every transfer has exactly two entries, every balance equals the sum of
  its entries, every entry's stored balance follows from the entries before it, and every transfer has one event.
- **Double spending:** 20 concurrent debits of 100 against a balance of 1,000. Exactly 10 succeed.
- **Idempotency:** 16 concurrent requests with one key move the money once.
- **Outbox:** a failed publish leaves the rows unpublished; four relays at once publish 300 events exactly once each.
- **Kafka:** one integration test publishes through a real broker (Testcontainers). It needs Docker and is
  skipped without it. The CI workflow fails if it did not run.

I checked that the tests can fail. Each of these eight changes to the code made the suite fail: no row
lock, no balance check, ignoring the request hash, not applying the credit, not writing the outbox row,
no lock in the relay, swallowing a publish error, and the original insert-before-lock order.

## Throughput

```
./gradlew bench
```

`LedgerService.post` called directly, against PostgreSQL on the same laptop (Intel i7-14650HX, Windows,
default PostgreSQL settings, `fsync` on). No HTTP and no network, so this is the cost of the service and
the database only.

| Accounts | Threads | Transfers/s | p50 | p99 |
|---|---|---|---|---|
| 1,000 | 1 | 1,005 | 0.94 ms | 1.67 ms |
| 1,000 | 8 | 5,665 | 1.35 ms | 2.73 ms |
| 1,000 | 16 | 5,680 | 1.70 ms | 31.15 ms |
| 2 | 16 | 1,051 | 15.18 ms | 21.89 ms |

The last row is the worst case: every transfer needs the same two rows, so they run one at a time.
Throughput stops growing after 8 threads; I have not investigated where the limit is (commit flushes are the likely cause).

## Run it

```
docker compose up -d          # PostgreSQL and Kafka
./gradlew bootRun
```

Or without Kafka: `LEDGER_RELAY_ENABLED=false ./gradlew bootRun`. Events then stay in the outbox table.

Settings (environment variables): `LEDGER_DB_URL`, `LEDGER_DB_USER`, `LEDGER_DB_PASSWORD`, `LEDGER_KAFKA`,
`LEDGER_RELAY_ENABLED`. The schema is created by Flyway on start.

## What it does not do

- No authentication or authorisation.
- No multi-leg transfers (one debit and one credit only), no currency conversion, no holds or reversals.
- Rejected requests are not stored, so there is no record of a failed attempt.
- Published outbox rows are never deleted.
- The relay preserves order only with a single instance.
- I ran the service against PostgreSQL through the test suite. I have not run it in production or under a multi-day load.

Built with an AI-assisted workflow (Claude Code). I set the design and the acceptance criteria and reviewed the results.

## License

MIT
