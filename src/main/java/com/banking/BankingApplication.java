package com.banking;

import com.banking.api.RestApiServer;
import com.banking.config.DatabaseConfig;
import com.banking.model.Transaction;
import com.banking.repository.ReportRepository;
import com.banking.service.ConcurrentTransactionProcessor;
import com.banking.service.TransactionResult;
import com.banking.service.TransactionService;
import com.banking.util.TransactionIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

/**
 * Main entry point for the Banking Transaction Processing System.
 * Starts the embedded JDK HttpServer REST API on port 8080 by default,
 * or runs the one-shot CLI demo when invoked with `--demo`.
 */
public class BankingApplication {

    private static final Logger log = LoggerFactory.getLogger(BankingApplication.class);

    public static void main(String[] args) throws Exception {
        log.info("=".repeat(60));
        log.info("  Banking Transaction Processing System - Starting");
        log.info("=".repeat(60));

        DataSource ds = DatabaseConfig.getDataSource();

        if (Arrays.asList(args).contains("--demo")) {
            TransactionService service = new TransactionService(ds);
            demonstrateBasicOperations(service);
            demonstrateConcurrencyTest(ds, service);
            demonstrateIdempotency(service);
            log.info("Application demo complete.");
            DatabaseConfig.close();
            return;
        }

        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        RestApiServer apiServer = new RestApiServer(port, ds);
        CountDownLatch keepAlive = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received...");
            apiServer.stop();
            DatabaseConfig.close();
            keepAlive.countDown();
        }, "shutdown-hook"));

        apiServer.start();
        keepAlive.await();
    }

    private static void demonstrateBasicOperations(TransactionService service) {
        log.info("\n--- Basic Operations Demo ---");

        // Deposit
        Transaction deposit = Transaction.deposit(
                TransactionIdGenerator.nextUuidId(), "ACC1001", new BigDecimal("5000.00"));
        TransactionResult r1 = service.deposit(deposit);
        log.info("Deposit result: {}", r1);

        // Withdrawal
        Transaction withdrawal = Transaction.withdrawal(
                TransactionIdGenerator.nextUuidId(), "ACC1001", new BigDecimal("1000.00"));
        TransactionResult r2 = service.withdraw(withdrawal);
        log.info("Withdrawal result: {}", r2);

        // Transfer
        Transaction transfer = Transaction.transfer(
                TransactionIdGenerator.nextUuidId(), "ACC1001", "ACC2001", new BigDecimal("2000.00"));
        TransactionResult r3 = service.transfer(transfer);
        log.info("Transfer result: {}", r3);
    }

    private static void demonstrateConcurrencyTest(DataSource ds, TransactionService service) throws Exception {
        log.info("\n--- Mandatory Concurrency Test: ₹10,000 account, concurrent ₹7,000 + ₹5,000 withdrawals ---");

        new ReportRepository(ds).resetAccountBalance("ACC_CONC", new BigDecimal("10000.00"));
        try (ConcurrentTransactionProcessor proc = new ConcurrentTransactionProcessor(service, 2)) {
            Transaction w1 = Transaction.withdrawal(
                    TransactionIdGenerator.nextUuidId(), "ACC_CONC", new BigDecimal("7000.00"));
            Transaction w2 = Transaction.withdrawal(
                    TransactionIdGenerator.nextUuidId(), "ACC_CONC", new BigDecimal("5000.00"));

            var f1 = proc.submit(w1);
            var f2 = proc.submit(w2);

            int successes = 0;
            try { f1.get(); successes++; } catch (Exception e) {
                log.info("W1 (₹7000) failed as expected: {}", e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            }
            try { f2.get(); successes++; } catch (Exception e) {
                log.info("W2 (₹5000) failed as expected: {}", e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            }

            log.info("Concurrency test: {} of 2 withdrawals succeeded (should be exactly 1)", successes);
            if (successes == 1) {
                log.info("✓ PASS: Balance invariant preserved");
            } else {
                log.error("✗ FAIL: Expected 1 success but got {}", successes);
            }
        }
    }

    private static void demonstrateIdempotency(TransactionService service) {
        log.info("\n--- Idempotency Demo ---");
        String sameId = TransactionIdGenerator.nextUuidId();
        Transaction t1 = Transaction.deposit(sameId, "ACC1001", new BigDecimal("1000.00"));
        Transaction t2 = Transaction.deposit(sameId, "ACC1001", new BigDecimal("1000.00")); // duplicate

        try {
            service.deposit(t1);
            log.info("First submission succeeded");
        } catch (Exception e) {
            log.error("Unexpected failure on first submission: {}", e.getMessage());
        }

        try {
            service.deposit(t2);
            log.error("FAIL: Duplicate should have been rejected!");
        } catch (com.banking.exception.DuplicateTransactionException e) {
            log.info("✓ PASS: Duplicate correctly rejected: {}", e.getMessage());
        }
    }
}
