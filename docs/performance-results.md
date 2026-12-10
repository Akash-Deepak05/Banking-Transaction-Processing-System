# Banking transaction performance results

## Measured throughput

On 7 December 2026 the simulator processed 50,000 requests per run, 200,000 in total. Each run used a new database initialized from `sql/01_schema.sql` and `sql/02_seed_data.sql`. Each fresh JVM generated the same operation, account, and amount sequence using seed 42 across 17 accounts. Request IDs were unique. The harness timed batch submission through completion. Its TPS metric counts successful transactions per second.

| Workers | Duration (ms) | Successful | Failed | Duplicates | Successful TPS |
|---:|---:|---:|---:|---:|---:|
| 1 | 83,872 | 49,996 | 4 | 0 | 596.1 |
| 5 | 24,585 | 49,996 | 4 | 0 | 2,033.6 |
| 10 | 19,573 | 49,996 | 4 | 0 | 2,554.3 |
| 20 | 18,178 | 49,997 | 3 | 0 | 2,750.4 |

The database contained exactly 50,000 ledger rows in each run. Successful audit counts matched the simulator's successful counts. Every failed request had an insufficient-balance record. All four databases had zero negative account balances after the run. Concurrent execution can change which withdrawals encounter insufficient funds.

The 20-worker run achieved 4.61 times the single-worker throughput. Going from 10 to 20 workers added 7.7%. During the 20-worker run, PostgreSQL activity samples observed backends waiting for transaction IDs and tuple locks. A single sample included 10 tuple-lock waiters and three transaction-ID waiters. The workload repeatedly accesses the same 17 accounts, and each transfer locks two rows until commit. The samples also captured WAL synchronization waits. These observations establish that waits occurred. They do not quantify the fraction of execution time spent waiting.

## Run conditions

Docker Desktop reported 16 CPUs and 8,189,571,072 bytes of memory. The application used Temurin 17.0.21.1, PostgreSQL 15.20, and the configured HikariCP maximum of 20 connections. Runs executed sequentially in worker-count order, one timed batch per configuration. A benchmark-only Logback configuration kept simulator INFO summaries and application ERROR messages, suppressing per-transaction console and file traffic. Timing excludes database setup and JVM startup. These are single observations under this logging configuration.

To reproduce, initialize one fresh database per worker count. Set `DB_URL` to its JDBC URL before launching the corresponding JVM. The invocation inside the application container was:

```sh
java -Dlogback.configurationFile=/tmp/review-bench.xml -cp /app/app.jar com.banking.simulator.PerformanceTest "$workers"
```

The benchmark logging configuration was:

```xml
<configuration><appender name="O" class="ch.qos.logback.core.ConsoleAppender"><encoder><pattern>%msg%n</pattern></encoder></appender><logger name="com.banking.simulator.PerformanceTest" level="INFO"/><root level="ERROR"><appender-ref ref="O"/></root></configuration>
```

## PostgreSQL execution plans

After the 20-worker run, `ANALYZE` refreshed statistics. The following are the three analysis statements at the end of `sql/03_reports.sql`, in file order, executed against the same 50,000-row ledger.

### Source accounts by transaction count

35,011 rows had a source account. PostgreSQL scanned the ledger, grouped those rows into 17 accounts, and sorted the groups to return ten. This query counts the source side only.

```text
Limit  (cost=1547.36..1547.38 rows=10 width=16) (actual time=9.593..9.596 rows=10 loops=1)
  ->  Sort  (cost=1547.36..1547.40 rows=17 width=16) (actual time=9.592..9.593 rows=10 loops=1)
        Sort Key: (count(*)) DESC
        Sort Method: quicksort  Memory: 25kB
        ->  HashAggregate  (cost=1546.84..1547.01 rows=17 width=16) (actual time=9.544..9.546 rows=17 loops=1)
              Group Key: source_account_id
              Batches: 1  Memory Usage: 24kB
              ->  Seq Scan on banking_transaction  (cost=0.00..1372.00 rows=34968 width=8) (actual time=0.010..5.566 rows=35011 loops=1)
                    Filter: (source_account_id IS NOT NULL)
                    Rows Removed by Filter: 14989
Planning Time: 0.589 ms
Execution Time: 9.669 ms
```

### Failures grouped by category

The failure table held three rows, all in one category. PostgreSQL scanned and aggregated them in one batch.

```text
Sort  (cost=1.07..1.07 rows=1 width=29) (actual time=0.015..0.016 rows=1 loops=1)
  Sort Key: (count(*)) DESC
  Sort Method: quicksort  Memory: 25kB
  ->  HashAggregate  (cost=1.05..1.06 rows=1 width=29) (actual time=0.009..0.009 rows=1 loops=1)
        Group Key: error_category
        Batches: 1  Memory Usage: 24kB
        ->  Seq Scan on failed_transaction  (cost=0.00..1.03 rows=3 width=21) (actual time=0.004..0.004 rows=3 loops=1)
Planning Time: 0.415 ms
Execution Time: 0.039 ms
```

### Daily successful amounts by type

The date and status predicates matched 49,997 of 50,000 rows. PostgreSQL scanned the ledger and aggregated the successful rows into three groups.

```text
HashAggregate  (cost=5715.52..7038.43 rows=49134 width=45) (actual time=19.382..19.460 rows=3 loops=1)
  Group Key: date(created_at), transaction_type
  Planned Partitions: 4  Batches: 1  Memory Usage: 793kB
  ->  Seq Scan on banking_transaction  (cost=0.00..1996.99 rows=49997 width=18) (actual time=0.009..11.141 rows=49997 loops=1)
        Filter: (((status)::text = 'SUCCESS'::text) AND (created_at >= (CURRENT_DATE - '30 days'::interval)))
        Rows Removed by Filter: 3
Planning Time: 0.356 ms
Execution Time: 19.798 ms
```
