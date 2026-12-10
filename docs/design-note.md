# Design Note — Banking Transaction Processing System

## 1. Transaction Boundaries

Every monetary operation (deposit, withdrawal, transfer) executes inside **one JDBC transaction** with the following boundary:

```
BEGIN  (conn.setAutoCommit(false))
  ├── Idempotency check (SELECT on banking_transaction)
  ├── SELECT FOR UPDATE on account rows
  ├── Apply balance change(s) (UPDATE account)
  ├── INSERT banking_transaction (status=PENDING)
  ├── INSERT transaction_audit
  └── UPDATE banking_transaction (status=SUCCESS)
COMMIT
```

On any exception after `BEGIN`:
1. `conn.rollback()` — reverses all monetary changes in the same transaction.
2. The same connection starts a new transaction to insert the failure reason and, when the request satisfies the ledger constraints, its terminal ledger row. Both writes commit together. Requests with a usable ID but invalid ledger fields are recorded in `failed_transaction`. Existing PostgreSQL installations using the original schema need `ALTER TABLE failed_transaction DROP CONSTRAINT IF EXISTS fk_failed_transaction` to store these standalone rejections.

This design guarantees: **a visible SUCCESS is returned only after the database COMMIT**.

---

## 2. Locking Strategy — Pessimistic Locking (SELECT FOR UPDATE)

### Why pessimistic over optimistic?

| Aspect | Pessimistic (chosen) | Optimistic |
|---|---|---|
| Contention model | High — many threads, few hot accounts | Low — works best when conflict rate < 5% |
| Implementation | `SELECT FOR UPDATE` | Version column + retry loop |
| Lost updates | Impossible — lock held until commit | Possible if retry limit exceeded |
| Retry complexity | None needed | Bounded retries required |
| Deadlock risk | Mitigated by deterministic lock order | No deadlocks, but livelock possible |

### How it prevents bad outcomes

| Bad Outcome | Prevention |
|---|---|
| **Lost update** | Thread A holds the row lock; Thread B blocks until A commits/rolls back. B then reads the latest balance. |
| **Dirty read** | `READ_COMMITTED` isolation level — threads never see uncommitted data. |
| **Negative balance** | (a) Application checks `balance >= amount` after locking; (b) `debitBalanceAtomic` SQL `WHERE balance >= amount`; (c) DB `CHECK (balance >= 0)` as final guard. Triple protection. |
| **Deadlock in transfers** | Accounts always locked in ascending `account_id` order. No circular wait can form. |

### Mandatory Scenario Proof

```
Opening balance: ₹10,000
Thread A: SELECT FOR UPDATE (gets lock), reads ₹10,000, checks ₹10,000 >= ₹7,000 ✓, debit ₹7,000 → balance ₹3,000, COMMIT
Thread B: SELECT FOR UPDATE (blocked waiting for A's lock)
          → lock released after A's COMMIT
          → reads ₹3,000, checks ₹3,000 >= ₹5,000 ✗
          → InsufficientBalanceException → ROLLBACK
Result: exactly one withdrawal succeeds; balance = ₹3,000 ≥ ₹0 ✓
```

---

## 3. Idempotency

Two-layer enforcement:

1. **Application layer**: Before inserting a new transaction, `TransactionRepository.findStatusById()` checks whether the `transaction_id` already exists. If it does, `DuplicateTransactionException` is thrown immediately (no balance change attempted).

2. **Database layer**: `transaction_id` is the `PRIMARY KEY` of `banking_transaction`. Even if two threads slip through the application check simultaneously, only one `INSERT` can succeed; the other gets a `23505` unique-violation `SQLException`, which is mapped to `DuplicateTransactionException`.

The combined effect: **a repeated transactionId can never cause two balance updates**.

---

## 4. Index Choices

| Index | Column(s) | Justification |
|---|---|---|
| `idx_txn_source_account` | `source_account_id` | Filters withdrawals and transfers per account (Report 1, Report 5) |
| `idx_txn_dest_account` | `dest_account_id` | Filters deposits and transfers per account |
| `idx_txn_created_at` | `created_at` | Daily aggregation (Report 3), time-range filtering |
| `idx_txn_status` | `status` | Filtering SUCCESS/FAILED/REJECTED transactions |
| `idx_txn_source_created` | `(source_account_id, created_at DESC)` | Composite for account history ordered by time (Report 5) |
| `idx_txn_pending` | `created_at WHERE status='PENDING'` | Partial index — monitors stuck transactions cheaply |
| `idx_failed_error_category` | `error_category` | Report 2 (group by failure reason) |
| `idx_audit_transaction_id` | `transaction_id` | FK join from `transaction_audit` to `banking_transaction` |

**Trade-offs**: Each index speeds reads but adds write overhead. For a write-heavy workload like this, indexes are kept minimal and justified by query plans (see `sql/03_reports.sql` EXPLAIN sections).

---

## 5. Exception Hierarchy

```
BankingException (RuntimeException)
├── InsufficientBalanceException   → REJECTED status
├── AccountNotFoundException       → REJECTED status
├── DuplicateTransactionException  → DUPLICATE status (not a failure)
└── InvalidTransactionException    → REJECTED status
```

Each exception carries `errorCategory` (string matching `failed_transaction.error_category` values) for consistent status/reason mapping.

---

## 6. Logging Structure

Every log line produced within a transaction carries MDC (Mapped Diagnostic Context) keys:

| Key | Value |
|---|---|
| `transactionId` | e.g. `TXN100234` |
| `accountId` | Primary account involved |
| `operation` | `DEPOSIT`, `WITHDRAWAL`, `TRANSFER` |
| `result` | `SUCCESS`, `REJECTED`, `FAILED`, `DUPLICATE` |
| `duration` | Processing time in ms |
| `errorCategory` | Only on failures |

The seed data and sample logs use synthetic account IDs. The service logs those IDs in full, including in the account MDC field. DEBUG messages include balances before and after an operation. An insufficient-balance rejection can also include the available balance in its WARN message.

---

## 7. Performance Bottleneck Analysis

The [benchmark measurements and query plans](performance-results.md) include throughput, sampled PostgreSQL wait events, and their interpretation.

---

## 8. REST API & React Frontend Integration (Without Spring Boot)

To support a React UI while keeping the backend lightweight and dependency-minimal:

1. **Embedded JDK 17 `HttpServer` + Jackson (`RestApiServer.java`)**:
   - Uses `com.sun.net.httpserver.HttpServer` (built into JDK 17) backed by a 16-thread `ExecutorService`.
   - Uses `jackson-databind` (already in `pom.xml`) for JSON request/response serialization.
   - Maps business exceptions cleanly to HTTP status codes (`400` validation, `404` account not found, `409` insufficient balance or duplicate ID, `500` DB error).
   - Preserves explicit JDBC transaction boundaries and pessimistic locking in `TransactionService` without introducing Spring/ORM abstractions.

2. **React + Vite Dashboard (`frontend/`)**:
   - Communicates with the Java backend via `/api/*` REST endpoints (Vite proxy in local dev; Nginx reverse proxy inside Docker Compose on port `3000`).
   - Exposes live transactions, account balances, interactive concurrency & idempotency labs, and the 5 required SQL analytical reports.
