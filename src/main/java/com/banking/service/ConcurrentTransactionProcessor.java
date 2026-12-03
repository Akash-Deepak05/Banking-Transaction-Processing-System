package com.banking.service;

import com.banking.exception.BankingException;
import com.banking.exception.DuplicateTransactionException;
import com.banking.model.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded thread pool processor for concurrent transaction execution.
 *
 * Uses ExecutorService with a fixed thread pool and a bounded queue.
 * Each transaction is submitted as a Callable<TransactionResult>.
 *
 * Thread safety:
 *  - TransactionService is stateless (all state is in the DB).
 *  - Multiple threads can safely call it concurrently.
 *  - Account-level locking is handled by pessimistic SELECT FOR UPDATE.
 */
public class ConcurrentTransactionProcessor implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ConcurrentTransactionProcessor.class);

    private final ExecutorService executor;
    private final TransactionService transactionService;

    private final AtomicInteger submitted  = new AtomicInteger(0);
    private final AtomicInteger successful = new AtomicInteger(0);
    private final AtomicInteger failed     = new AtomicInteger(0);
    private final AtomicInteger duplicates = new AtomicInteger(0);

    public ConcurrentTransactionProcessor(TransactionService transactionService, int threadCount) {
        this.transactionService = transactionService;
        this.executor = new ThreadPoolExecutor(
                threadCount,                          // corePoolSize
                threadCount,                          // maximumPoolSize (bounded)
                60L, TimeUnit.SECONDS,                // keepAliveTime
                new LinkedBlockingQueue<>(100_000),   // bounded work queue
                new ThreadFactory() {
                    private final AtomicInteger threadNum = new AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "txn-worker-" + threadNum.getAndIncrement());
                        t.setDaemon(false);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy()  // back-pressure: caller runs if queue full
        );
        log.info("ConcurrentTransactionProcessor started with {} threads", threadCount);
    }

    /**
     * Submits a single transaction asynchronously.
     * Returns a Future that completes with the TransactionResult.
     */
    public Future<TransactionResult> submit(Transaction txn) {
        submitted.incrementAndGet();
        return executor.submit(() -> {
            try {
                TransactionResult result = transactionService.process(txn);
                successful.incrementAndGet();
                return result;
            } catch (DuplicateTransactionException e) {
                duplicates.incrementAndGet();
                log.debug("Duplicate: {}", e.getTransactionId());
                throw e;
            } catch (BankingException e) {
                failed.incrementAndGet();
                log.debug("Transaction failed: {} reason={}", txn.getTransactionId(), e.getMessage());
                throw e;
            } catch (Exception e) {
                failed.incrementAndGet();
                log.error("Unexpected error for txn {}: {}", txn.getTransactionId(), e.getMessage(), e);
                throw e;
            }
        });
    }

    /**
     * Submits a batch of transactions and waits for all to complete.
     * Returns a BatchResult with totals.
     */
    public BatchResult processBatch(List<Transaction> transactions) {
        long batchStart = System.currentTimeMillis();
        log.info("Starting batch of {} transactions", transactions.size());

        List<Future<TransactionResult>> futures = transactions.stream()
                .map(this::submit)
                .toList();

        int batchSuccess = 0, batchFailed = 0, batchDuplicates = 0;
        for (Future<TransactionResult> f : futures) {
            try {
                f.get(30, TimeUnit.SECONDS);
                batchSuccess++;
            } catch (ExecutionException e) {
                if (e.getCause() instanceof DuplicateTransactionException) {
                    batchDuplicates++;
                } else {
                    batchFailed++;
                }
            } catch (TimeoutException e) {
                batchFailed++;
                log.warn("Transaction timed out waiting for result");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        long duration = System.currentTimeMillis() - batchStart;
        double tps = duration > 0 ? (batchSuccess * 1000.0 / duration) : 0;

        log.info("Batch complete: total={} success={} failed={} duplicates={} duration={}ms TPS={}",
                transactions.size(), batchSuccess, batchFailed, batchDuplicates, duration, String.format("%.1f", tps));

        return new BatchResult(transactions.size(), batchSuccess, batchFailed, batchDuplicates, duration);
    }

    public int getSubmitted()  { return submitted.get(); }
    public int getSuccessful() { return successful.get(); }
    public int getFailed()     { return failed.get(); }
    public int getDuplicates() { return duplicates.get(); }

    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(60, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                log.warn("Executor did not terminate cleanly; forced shutdown");
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("ConcurrentTransactionProcessor shut down. Total: submitted={} success={} failed={} duplicates={}",
                submitted, successful, failed, duplicates);
    }

    @Override
    public void close() {
        shutdown();
    }

    // ---- Inner result class ----
    public record BatchResult(
            int total,
            int successful,
            int failed,
            int duplicates,
            long durationMs
    ) {
        public double tps() {
            return durationMs > 0 ? (successful * 1000.0 / durationMs) : 0;
        }

        @Override
        public String toString() {
            return String.format(
                    "BatchResult{total=%d, success=%d, failed=%d, dupes=%d, duration=%dms, TPS=%.1f}",
                    total, successful, failed, duplicates, durationMs, tps());
        }
    }
}
