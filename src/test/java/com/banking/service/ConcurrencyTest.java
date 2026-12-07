package com.banking.service;

import com.banking.BaseIntegrationTest;
import com.banking.exception.InsufficientBalanceException;
import com.banking.model.Transaction;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency-focused integration tests.
 *
 * Tests:
 * 1. MANDATORY: Account ₹10,000 - concurrent ₹7,000 + ₹5,000 withdrawals.
 *    Both must NOT succeed; balance must not go negative.
 *
 * 2. High-contention: 20 concurrent withdrawals of ₹1,000 from ₹10,000 account.
 *    Exactly 10 should succeed.
 *
 * 3. Concurrent deposits: 50 concurrent deposits must all succeed without race condition.
 *
 * 4. Concurrent transfers: Multiple concurrent transfers must leave total balance intact.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConcurrencyTest extends BaseIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyTest.class);
    private TransactionService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new TransactionService(getDataSource());
        createTestAccount("CC_ACC001", "CC_CUST001", "Concurrency User 1", new BigDecimal("10000.00"), "ACTIVE");
        createTestAccount("CC_ACC002", "CC_CUST002", "Concurrency User 2", new BigDecimal("10000.00"), "ACTIVE");
        createTestAccount("CC_ACC003", "CC_CUST003", "Concurrency User 3", BigDecimal.ZERO, "ACTIVE");
    }

    // ============================================================
    // MANDATORY TEST: ₹10,000 account, ₹7,000 + ₹5,000 concurrent
    // ============================================================

    @Test
    @Order(1)
    @DisplayName("MANDATORY: Concurrent ₹7000 + ₹5000 withdrawals from ₹10000 - only one must succeed")
    void mandatoryConcurrencyTest_twoWithdrawals_onlyOneSucceeds() throws Exception {
        resetBalance("CC_ACC001", new BigDecimal("10000.00"));

        // Run the test 10 times to reliably prove the invariant
        for (int run = 0; run < 10; run++) {
            resetBalance("CC_ACC001", new BigDecimal("10000.00"));
            String suffix = "-run" + run + "-" + System.nanoTime();
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Callable<Boolean> task7000 = () -> {
                readyLatch.countDown();
                startLatch.await();
                try {
                    Transaction txn = Transaction.withdrawal("CC-MAN-7000" + suffix, "CC_ACC001",
                            new BigDecimal("7000.00"));
                    service.withdraw(txn);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            };

            Callable<Boolean> task5000 = () -> {
                readyLatch.countDown();
                startLatch.await();
                try {
                    Transaction txn = Transaction.withdrawal("CC-MAN-5000" + suffix, "CC_ACC001",
                            new BigDecimal("5000.00"));
                    service.withdraw(txn);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            };

            ExecutorService executor = Executors.newFixedThreadPool(2);
            Future<Boolean> f1 = executor.submit(task7000);
            Future<Boolean> f2 = executor.submit(task5000);

            readyLatch.await(5, TimeUnit.SECONDS);
            startLatch.countDown();

            int runSuccesses = 0;
            if (f1.get(10, TimeUnit.SECONDS)) runSuccesses++;
            if (f2.get(10, TimeUnit.SECONDS)) runSuccesses++;
            executor.shutdown();
            executor.awaitTermination(5, TimeUnit.SECONDS);

            BigDecimal finalBalance = getBalance("CC_ACC001");

            // Core invariants:
            assertEquals(1, runSuccesses,
                    "Run " + run + ": Exactly 1 withdrawal must succeed, got " + runSuccesses);
            assertTrue(finalBalance.compareTo(BigDecimal.ZERO) >= 0,
                    "Run " + run + ": Balance must not be negative, was " + finalBalance);
        }

        log.info("✓ MANDATORY concurrency test passed: invariant proven over 10 runs");
    }

    // ============================================================
    // HIGH CONTENTION: 20 concurrent ₹1,000 withdrawals from ₹10,000
    // ============================================================

    @Test
    @Order(2)
    @DisplayName("High contention: 20 concurrent ₹1000 withdrawals from ₹10000 - exactly 10 succeed")
    void highContention_twentyWithdrawals_exactlyTenSucceed() throws Exception {
        resetBalance("CC_ACC001", new BigDecimal("10000.00"));
        int threadCount = 20;
        BigDecimal withdrawAmount = new BigDecimal("1000.00");

        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger failures  = new AtomicInteger(0);
        CountDownLatch ready   = new CountDownLatch(threadCount);
        CountDownLatch go      = new CountDownLatch(1);
        CountDownLatch done    = new CountDownLatch(threadCount);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        for (int i = 0; i < threadCount; i++) {
            final int idx = i;
            executor.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    Transaction txn = Transaction.withdrawal(
                            "CC-HC-" + idx + "-" + System.nanoTime(), "CC_ACC001", withdrawAmount);
                    service.withdraw(txn);
                    successes.incrementAndGet();
                } catch (InsufficientBalanceException e) {
                    failures.incrementAndGet();
                } catch (Exception e) {
                    failures.incrementAndGet();
                    log.debug("Unexpected exception in concurrency test: {}", e.getMessage());
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await(); // all threads ready
        go.countDown(); // fire simultaneously
        done.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        BigDecimal finalBalance = getBalance("CC_ACC001");
        log.info("High contention test: successes={} failures={} finalBalance={}",
                successes.get(), failures.get(), finalBalance);

        // Balance must be non-negative
        assertTrue(finalBalance.compareTo(BigDecimal.ZERO) >= 0,
                "Balance must not be negative: " + finalBalance);

        // 20 × ₹1,000 from ₹10,000 → exactly 10 should succeed
        assertEquals(10, successes.get(),
                "Expected exactly 10 successful withdrawals, got " + successes.get());

        // Final balance should be exactly 0
        assertEquals(BigDecimal.ZERO.setScale(2), finalBalance.setScale(2),
                "Final balance should be exactly 0 after 10 successful ₹1,000 withdrawals");
    }

    // ============================================================
    // CONCURRENT DEPOSITS
    // ============================================================

    @Test
    @Order(3)
    @DisplayName("Concurrent deposits: 50 concurrent deposits all succeed without race condition")
    void concurrentDeposits_allSucceed() throws Exception {
        resetBalance("CC_ACC003", BigDecimal.ZERO);
        int depositCount = 50;
        BigDecimal depositAmount = new BigDecimal("100.00");

        List<Future<Boolean>> futures = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(10);

        for (int i = 0; i < depositCount; i++) {
            final int idx = i;
            futures.add(executor.submit(() -> {
                try {
                    Transaction txn = Transaction.deposit(
                            "CC-DEP-" + idx + "-" + System.nanoTime(),
                            "CC_ACC003", depositAmount);
                    service.deposit(txn);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }));
        }

        int successes = 0;
        for (Future<Boolean> f : futures) {
            if (f.get(15, TimeUnit.SECONDS)) successes++;
        }
        executor.shutdown();

        BigDecimal expectedBalance = depositAmount.multiply(new BigDecimal(successes));
        BigDecimal actualBalance   = getBalance("CC_ACC003");

        assertEquals(successes, depositCount, "All deposits should succeed");
        assertEquals(expectedBalance.setScale(2), actualBalance.setScale(2),
                "Final balance should equal total deposited amount");
    }

    // ============================================================
    // CONCURRENT TRANSFERS: Total balance must be conserved
    // ============================================================

    @Test
    @Order(4)
    @DisplayName("Concurrent transfers: total balance is conserved across all accounts")
    void concurrentTransfers_totalBalanceConserved() throws Exception {
        resetBalance("CC_ACC001", new BigDecimal("5000.00"));
        resetBalance("CC_ACC002", new BigDecimal("5000.00"));
        BigDecimal totalBefore = getBalance("CC_ACC001").add(getBalance("CC_ACC002"));

        int transferCount = 20;
        ExecutorService executor = Executors.newFixedThreadPool(10);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < transferCount; i++) {
            final int idx = i;
            final String src = idx % 2 == 0 ? "CC_ACC001" : "CC_ACC002";
            final String dst = idx % 2 == 0 ? "CC_ACC002" : "CC_ACC001";
            futures.add(executor.submit(() -> {
                try {
                    Transaction txn = Transaction.transfer(
                            "CC-TRF-" + idx + "-" + System.nanoTime(),
                            src, dst, new BigDecimal("100.00"));
                    service.transfer(txn);
                } catch (Exception e) {
                    // Some may fail due to insufficient balance - that's OK
                }
            }));
        }

        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        executor.shutdown();

        BigDecimal totalAfter = getBalance("CC_ACC001").add(getBalance("CC_ACC002"));

        assertEquals(totalBefore.setScale(2), totalAfter.setScale(2),
                "Total balance must be conserved: before=" + totalBefore + " after=" + totalAfter);
    }
}
