package com.banking.simulator;

import com.banking.config.DatabaseConfig;
import com.banking.model.Transaction;
import com.banking.service.ConcurrentTransactionProcessor;
import com.banking.service.ConcurrentTransactionProcessor.BatchResult;
import com.banking.service.TransactionService;
import com.banking.util.TransactionIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Performance test: generates 50,000+ transactions and runs them with
 * 1, 5, 10, and 20 worker threads. Captures TPS, success/fail counts,
 * and analysis of diminishing returns.
 *
 * Run from main() or via Maven:
 *   mvn compile exec:java -Dexec.mainClass=com.banking.simulator.PerformanceTest
 */
public class PerformanceTest {

    private static final Logger log = LoggerFactory.getLogger(PerformanceTest.class);

    // These account IDs must exist in the database before running.
    private static final String[] ACCOUNT_IDS = {
            "ACC1001", "ACC1002", "ACC2001", "ACC2002", "ACC3001",
            "ACC4001", "ACC5001", "ACC6001", "ACC7001", "ACC8001",
            "ACC9001", "ACC10001", "ACC11001", "ACC12001", "ACC13001",
            "ACC14001", "ACC15001"
    };

    private static final int    TOTAL_TRANSACTIONS = 50_000;
    private static final int[]  THREAD_COUNTS      = {1, 5, 10, 20};

    private final DataSource dataSource;
    private final Random random = new Random(42); // fixed seed for reproducibility

    public PerformanceTest(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public static void main(String[] args) {
        DataSource ds = DatabaseConfig.getDataSource();
        try {
            PerformanceTest test = new PerformanceTest(ds);
            if (args.length == 0) test.runAll();
            else test.run(Integer.parseInt(args[0]));
        } finally {
            DatabaseConfig.close();
        }
    }

    public void runAll() {
        run(THREAD_COUNTS);
    }

    private void run(int... threadCounts) {
        log.info("=".repeat(70));
        log.info("BANKING TRANSACTION PERFORMANCE TEST");
        log.info("Total transactions per run: {}", TOTAL_TRANSACTIONS);
        log.info("=".repeat(70));

        // Generate a fixed transaction list (same workload across all thread counts)
        List<Transaction> transactions = generateTransactions(TOTAL_TRANSACTIONS);
        log.info("Generated {} transactions", transactions.size());

        List<String> report = new ArrayList<>();
        report.add(String.format("%-10s %-12s %-12s %-10s %-15s %-15s",
                "Threads", "Duration(ms)", "Successful", "Failed", "TPS", "Duplicates"));
        report.add("-".repeat(80));

        Map<Integer, BatchResult> results = new LinkedHashMap<>();

        for (int threads : threadCounts) {
            log.info("\n--- Running with {} thread(s) ---", threads);

            // Re-use same transaction IDs per thread count BUT with UNIQUE IDs per run
            List<Transaction> runTransactions = retagTransactions(transactions, threads);

            TransactionService service = new TransactionService(dataSource);
            try (ConcurrentTransactionProcessor processor =
                         new ConcurrentTransactionProcessor(service, threads)) {

                BatchResult result = processor.processBatch(runTransactions);
                results.put(threads, result);

                report.add(String.format("%-10d %-12d %-12d %-10d %-15.1f %-15s",
                        threads, result.durationMs(), result.successful(),
                        result.failed(), result.tps(), result.duplicates()));

                log.info("Threads={} Result: {}", threads, result);
            }
        }

        // Print summary
        log.info("\n" + "=".repeat(80));
        log.info("PERFORMANCE SUMMARY");
        log.info("=".repeat(80));
        report.forEach(log::info);

        // Analysis
        log.info("\nDIMINISHING RETURNS ANALYSIS:");
        analyzeResults(results);
    }

    private List<Transaction> generateTransactions(int count) {
        List<Transaction> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(randomTransaction(i));
        }
        return list;
    }

    /**
     * Re-creates transactions with unique IDs for each thread-count run
     * so they don't collide as duplicates between runs.
     */
    private List<Transaction> retagTransactions(List<Transaction> base, int threads) {
        List<Transaction> retagged = new ArrayList<>(base.size());
        String prefix = "T" + threads + "_";
        for (Transaction t : base) {
            Transaction copy = new Transaction(
                    prefix + t.getTransactionId(),
                    t.getSourceAccountId(),
                    t.getDestAccountId(),
                    t.getTransactionType(),
                    t.getAmount(),
                    t.getChannel()
            );
            retagged.add(copy);
        }
        return retagged;
    }

    private Transaction randomTransaction(int index) {
        String txnId = TransactionIdGenerator.nextUuidId();
        int typeRoll = random.nextInt(10);

        if (typeRoll < 3) {
            // 30% deposits
            String dest = randomAccount();
            BigDecimal amount = randomAmount(100, 10000);
            return Transaction.deposit(txnId, dest, amount);

        } else if (typeRoll < 6) {
            // 30% withdrawals
            String src = randomAccount();
            BigDecimal amount = randomAmount(100, 5000);
            return Transaction.withdrawal(txnId, src, amount);

        } else {
            // 40% transfers
            String src  = randomAccount();
            String dest = randomAccount();
            while (dest.equals(src)) {
                dest = randomAccount();
            }
            BigDecimal amount = randomAmount(100, 8000);
            return Transaction.transfer(txnId, src, dest, amount);
        }
    }

    private String randomAccount() {
        return ACCOUNT_IDS[random.nextInt(ACCOUNT_IDS.length)];
    }

    private BigDecimal randomAmount(int min, int max) {
        return BigDecimal.valueOf(min + random.nextInt(max - min))
                .setScale(2, RoundingMode.HALF_UP);
    }

    private void analyzeResults(Map<Integer, BatchResult> results) {
        BatchResult base = results.get(1);
        if (base == null) return;

        log.info("Speedup relative to 1 thread:");
        results.forEach((threads, result) -> {
            double speedup = base.tps() > 0 ? result.tps() / base.tps() : 0;
            String label = speedup < threads ? "(diminishing)" : "(linear)";
            log.info("  {} threads: TPS={} Speedup={}x {}",
                    threads,
                    String.format("%.1f", result.tps()),
                    String.format("%.2f", speedup),
                    label);
        });

        log.info("""

                ANALYSIS:
                Increasing thread count improves throughput until:
                1. DB lock contention - concurrent accounts compete for the same row lock (SELECT FOR UPDATE).
                2. Connection pool saturation - HikariCP pool exhausted; threads queue for connections.
                3. I/O saturation - disk / WAL writes become the bottleneck.
                4. Coordination overhead - context switching and lock management cost grows with threads.
                5. Amdahl's Law - sequential portions (DB commit, logging) limit parallelism.
                """);
    }
}
