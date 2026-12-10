# Multi-Threaded Banking Transaction Processing System

> **B.Tech Final-Year Assignment** | Java 17 • PostgreSQL • Concurrency • SLF4J/Logback • JUnit 5

---

## 📋 Table of Contents
1. [Business Context](#business-context)
2. [Architecture Overview](#architecture-overview)
3. [Quick Start (Docker)](#quick-start-docker)
4. [Quick Start (Local)](#quick-start-local)
5. [Project Structure](#project-structure)
6. [Running Tests](#running-tests)
7. [Performance Test](#performance-test)
8. [Assumptions](#assumptions)

---

## Business Context

A bank receives transactions from ATM, Internet Banking, Mobile Banking, and Branch channels.
This system processes them concurrently while guaranteeing:

| Invariant | Mechanism |
|---|---|
| No balance corruption | Pessimistic locking (`SELECT FOR UPDATE`) |
| No negative balances | DB `CHECK (balance >= 0)` + application-level guard |
| No duplicate processing | `UNIQUE` PK on `transaction_id` + application-level check |
| Complete audit trail | `TRANSACTION_AUDIT` and `FAILED_TRANSACTION` tables |

---

## Architecture Overview

```text
React dashboard -> Nginx (:3000) -> JDK HttpServer (:8080) -> TransactionService
PerformanceTest -> ConcurrentTransactionProcessor --------> TransactionService
TransactionService -> JDBC repositories -> HikariCP -> PostgreSQL
Read-only API requests -> report/account repositories -> HikariCP -> PostgreSQL
```

### Data Model (ER)

```mermaid
erDiagram
    CUSTOMER ||--o{ ACCOUNT : owns
    ACCOUNT o|--o{ BANKING_TRANSACTION : source
    ACCOUNT o|--o{ BANKING_TRANSACTION : destination
    BANKING_TRANSACTION ||--o{ TRANSACTION_AUDIT : records
    BANKING_TRANSACTION o|..o| FAILED_TRANSACTION : "shares transaction ID"
```

A failed request may have no valid ledger row, for example when the account does not exist.

---

## Quick Start (Docker)

**Prerequisites:** Docker Desktop installed and running.

```bash
# 1. From a new clone, enter the repository root
cd Banking-Transaction-Processing-System

# 2. Start PostgreSQL (:5432), Java REST API (:8080), and React UI (:3000)
docker compose up --build -d

# 3. Open the React Dashboard in your browser:
#    http://localhost:3000

# 4. Run the one-shot CLI demo or 50K performance test:
docker exec -it banking-app java -jar app.jar --demo
docker exec -it banking-app java -cp app.jar com.banking.simulator.PerformanceTest
```

Logs are written to `./logs/` on the host machine.

### REST API Endpoints (JDK 17 `HttpServer` + Jackson)

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/health` | Health check |
| `GET` | `/api/accounts` | List all accounts with balances |
| `GET` | `/api/transactions?limit=50` | Recent transactions & audit metadata |
| `POST` | `/api/transactions/deposit` | Execute deposit |
| `POST` | `/api/transactions/withdraw` | Execute withdrawal |
| `POST` | `/api/transactions/transfer` | Execute atomic transfer |
| `POST` | `/api/simulations/concurrency` | Live ₹10,000 race test (₹7K vs ₹5K) |
| `POST` | `/api/simulations/idempotency` | Live duplicate transaction ID test |
| `GET` | `/api/reports/top-accounts` | Report 1: Top 10 accounts by volume |
| `GET` | `/api/reports/failed-reasons` | Report 2: Failed transactions by category |
| `GET` | `/api/reports/daily-summary` | Report 3: Daily amount by type |
| `GET` | `/api/reports/high-volume?min=1` | Report 4: Accounts with &gt; N transactions |
| `GET` | `/api/reports/customer-history?customerId=CUST001` | Report 5: Customer history |

---

## Quick Start (Local)

**Prerequisites:** Java 17+, Maven 3.8+, PostgreSQL 14+

### 1. Create the database

```sql
CREATE USER banking_user WITH PASSWORD 'banking_pass';
CREATE DATABASE banking_db OWNER banking_user;
GRANT ALL PRIVILEGES ON DATABASE banking_db TO banking_user;
```

### 2. Apply schema and seed data

```bash
psql -U banking_user -d banking_db -f sql/01_schema.sql
psql -U banking_user -d banking_db -f sql/02_seed_data.sql
```

### 3. Configure connection (if different from defaults)

Edit `src/main/resources/application.properties`:
```properties
db.url=jdbc:postgresql://localhost:5432/banking_db
db.username=banking_user
db.password=banking_pass
```

### 4. Build

```bash
mvn clean package -DskipTests
```

### 5. Run the backend REST API (and optional `--demo` mode)

```bash
# Starts JDK HttpServer REST API on :8080
java -jar target/banking-transaction-system-1.0.0.jar

# Or run the one-shot CLI demo:
java -jar target/banking-transaction-system-1.0.0.jar --demo
```

### 6. Run the React frontend (local dev)

```bash
cd frontend
npm install
npm run dev
# Opens on http://localhost:5173 (proxies /api -> http://localhost:8080)
```

### 7. Run the performance test

```bash
mvn compile exec:java -Dexec.mainClass=com.banking.simulator.PerformanceTest
```

---

## Project Structure

```
banking-system/
├── frontend/                              # React + Vite dashboard
│   ├── src/
│   │   ├── api/bankingApi.js              # Fetch client for Java REST API
│   │   ├── App.jsx                        # Transactions, Ledger, Lab, Reports UI
│   │   └── index.css
│   ├── Dockerfile                         # Multi-stage Node -> Nginx container
│   ├── nginx.conf                         # Serves UI & proxies /api -> banking-app:8080
│   └── package.json
├── src/
│   ├── main/java/com/banking/
│   │   ├── BankingApplication.java          # Main entry point (REST server & --demo)
│   │   ├── api/
│   │   │   └── RestApiServer.java           # JDK 17 HttpServer + Jackson REST API
│   │   ├── config/
│   │   │   └── DatabaseConfig.java          # HikariCP singleton
│   │   ├── exception/
│   │   │   ├── BankingException.java        # Base exception
│   │   │   ├── InsufficientBalanceException.java
│   │   │   ├── AccountNotFoundException.java
│   │   │   ├── DuplicateTransactionException.java
│   │   │   └── InvalidTransactionException.java
│   │   ├── model/
│   │   │   ├── Customer.java
│   │   │   ├── Account.java
│   │   │   ├── Transaction.java
│   │   │   ├── TransactionAudit.java
│   │   │   └── FailedTransaction.java
│   │   ├── repository/
│   │   │   ├── AccountRepository.java       # SELECT FOR UPDATE, atomic updates
│   │   │   ├── TransactionRepository.java   # Idempotency check + insert
│   │   │   ├── AuditRepository.java         # Audit + failure records
│   │   │   └── ReportRepository.java        # JDBC queries for UI & 5 SQL reports
│   │   ├── service/
│   │   │   ├── TransactionService.java      # Core processing logic
│   │   │   ├── TransactionResult.java       # Result value object
│   │   │   └── ConcurrentTransactionProcessor.java  # Thread pool
│   │   ├── simulator/
│   │   │   └── PerformanceTest.java         # 50K+ txn benchmark
│   │   └── util/
│   │       ├── LogContext.java              # SLF4J MDC helper
│   │       └── TransactionIdGenerator.java
│   ├── main/resources/
│   │   ├── application.properties
│   │   └── logback.xml
│   └── test/java/com/banking/
│       ├── BaseIntegrationTest.java         # H2 in-memory test base
│       └── service/
│           ├── TransactionServiceTest.java  # Unit/integration tests
│           └── ConcurrencyTest.java         # Concurrency tests
├── sql/
│   ├── 01_schema.sql                        # DDL with constraints & indexes
│   ├── 02_seed_data.sql                     # 15 customers, 20 accounts
│   └── 03_reports.sql                       # 5 required reports + EXPLAIN
├── docs/
│   └── design-note.md                       # Architecture & design decisions
├── docker-compose.yml
├── Dockerfile
└── pom.xml
```

---

## Running Tests

```bash
# All tests (uses H2 in-memory DB, no external DB needed)
mvn test

# Specific test class
mvn test -Dtest=TransactionServiceTest
mvn test -Dtest=ConcurrencyTest

# With verbose output
mvn test -Dtest=ConcurrencyTest -pl . --no-transfer-progress
```

### Test Coverage

| Test Class | What it Tests |
|---|---|
| `TransactionServiceTest` | Deposit, withdrawal, transfer happy paths, edge cases, validation |
| `ConcurrencyTest` | **Mandatory**: ₹10,000 account with ₹7,000+₹5,000 concurrent withdrawals; high contention; total balance conservation |

---

## Performance Test

```bash
mvn compile exec:java -Dexec.mainClass=com.banking.simulator.PerformanceTest
```

The test runs **50,000 transactions** (30% deposit, 30% withdrawal, 40% transfer) with 1, 5, 10, and 20 threads using an **identical workload** for fair comparison.

Measured throughput, run conditions, and PostgreSQL query plans are in [the performance results](docs/performance-results.md). Pass one worker count to `PerformanceTest` to run that configuration against a freshly seeded benchmark database.

---

## Assumptions

1. All monetary amounts are in **INR** by default; multi-currency is a future enhancement.
2. The REST API generates a transaction ID when the caller omits it. Clients that retry a request should supply the same ID on every attempt.
3. **Pessimistic locking** is chosen over optimistic locking because the assignment targets high-volume, high-contention scenarios where optimistic lock retries would create excessive load.
4. The H2 in-memory database is used for unit tests; the production target is PostgreSQL.
5. Logback is configured to write `logs/banking-system.log` relative to the working directory; create the `logs/` directory before running.
