package com.banking.service;

import com.banking.exception.*;
import com.banking.model.*;
import com.banking.repository.AccountRepository;
import com.banking.repository.AuditRepository;
import com.banking.repository.TransactionRepository;
import com.banking.util.LogContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;

import java.util.Optional;

/**
 * Core transaction service - implements the safe processing sequence:
 *   1. Validate inputs
 *   2. Check idempotency (application-level + DB unique constraint)
 *   3. Begin DB transaction
 *   4. Lock accounts (pessimistic: SELECT FOR UPDATE in deterministic order)
 *   5. Apply operation (deposit / withdrawal / transfer)
 *   6. Write audit record
 *   7. Commit
 *   8. On failure: rollback, persist failure record, rethrow
 *
 * Locking Strategy (Pessimistic):
 *   SELECT FOR UPDATE is used on account rows before reading balance.
 *   This prevents lost updates and dirty reads. For transfers, accounts are
 *   locked in ascending account_id order to avoid circular deadlocks.
 *
 * Balance invariant:
 *   The DB CHECK constraint `balance >= 0` is the last-resort guard.
 *   The service also checks balance before attempting the debit, so errors
 *   are caught early and recorded with meaningful reasons rather than relying
 *   solely on the constraint violation.
 */
public class TransactionService {

    private static final Logger log = LoggerFactory.getLogger(TransactionService.class);

    private final DataSource dataSource;
    private final AccountRepository accountRepo;
    private final TransactionRepository txnRepo;
    private final AuditRepository auditRepo;

    public TransactionService(DataSource dataSource) {
        this.dataSource = dataSource;
        this.accountRepo = new AccountRepository(dataSource);
        this.txnRepo     = new TransactionRepository(dataSource);
        this.auditRepo   = new AuditRepository(dataSource);
    }

    // Constructor for testing (inject mocked repos)
    public TransactionService(DataSource dataSource,
                               AccountRepository accountRepo,
                               TransactionRepository txnRepo,
                               AuditRepository auditRepo) {
        this.dataSource  = dataSource;
        this.accountRepo = accountRepo;
        this.txnRepo     = txnRepo;
        this.auditRepo   = auditRepo;
    }

    // ============================================================
    // PUBLIC API
    // ============================================================

    public TransactionResult deposit(Transaction txn) {
        return execute(txn, Transaction.Type.DEPOSIT);
    }

    public TransactionResult withdraw(Transaction txn) {
        return execute(txn, Transaction.Type.WITHDRAWAL);
    }

    public TransactionResult transfer(Transaction txn) {
        return execute(txn, Transaction.Type.TRANSFER);
    }

    public TransactionResult process(Transaction txn) {
        if (txn == null || txn.getTransactionType() == null)
            throw new InvalidTransactionException("transaction type is required", txn == null ? "UNKNOWN" : txn.getTransactionId());
        switch (txn.getTransactionType()) {
            case DEPOSIT:    return deposit(txn);
            case WITHDRAWAL: return withdraw(txn);
            case TRANSFER:   return transfer(txn);
            default: throw new InvalidTransactionException(
                    "Unknown type: " + txn.getTransactionType(), txn.getTransactionId());
        }
    }

    // ============================================================
    // CORE PROCESSING
    // ============================================================

    private TransactionResult execute(Transaction txn, Transaction.Type expectedType) {
        if (txn == null || txn.getTransactionId() == null || txn.getTransactionId().isBlank()
                || txn.getTransactionId().length() > 50)
            throw new InvalidTransactionException("transactionId must contain 1 to 50 characters", "UNKNOWN");
        final String txnId = txn.getTransactionId();
        long startTime = System.currentTimeMillis();

        try (LogContext ctx = LogContext.of(txnId,
                txn.getSourceAccountId() != null ? txn.getSourceAccountId() : txn.getDestAccountId(),
                expectedType.name())) {

            log.info("Processing transaction: type={} amount={} source={} dest={}",
                    txn.getTransactionType(), txn.getAmount(),
                    txn.getSourceAccountId(), txn.getDestAccountId());

            boolean validLedgerFields = false;
            Connection conn = null;
            try {
                conn = dataSource.getConnection();
                // HikariCP is configured with autoCommit=false and READ_COMMITTED at pool level.
                // Do NOT call setAutoCommit/setTransactionIsolation here — PostgreSQL forbids
                // changing isolation level once a transaction has already begun.

                // ---- STEP 1: Idempotency check (application level) ----
                Optional<Transaction.Status> existingStatus = txnRepo.findStatusById(conn, txnId);
                if (existingStatus.isPresent()) {
                    conn.rollback();
                    long duration = System.currentTimeMillis() - startTime;
                    LogContext.setResult("DUPLICATE");
                    LogContext.setDuration(duration);
                    LogContext.setErrorCategory("DUPLICATE_TRANSACTION");
                    log.warn("Duplicate transaction rejected: txnId={} existingStatus={} duration={}ms",
                            txnId, existingStatus.get(), duration);
                    throw new DuplicateTransactionException(txnId);
                }

                if (txn.getTransactionType() != expectedType)
                    throw new InvalidTransactionException("Unexpected transaction type", txnId);
                validate(txn, expectedType != Transaction.Type.DEPOSIT, expectedType != Transaction.Type.WITHDRAWAL);
                validLedgerFields = true;
                // Lock accounts in a deterministic order before the ledger's foreign-key checks.
                // A conflicting transaction ID rolls back these uncommitted balance changes.
                TransactionResult result = applyOperation(conn, txn, startTime);

                // ---- STEP 2: Insert transaction record (PENDING) ----
                // The PRIMARY KEY constraint is the second idempotency guard for concurrent races.
                txn.setStatus(Transaction.Status.PENDING);
                try {
                    txnRepo.insert(conn, txn);
                } catch (SQLException e) {
                    if (isDuplicateKeyError(e)) {
                        conn.rollback();
                        long duration = System.currentTimeMillis() - startTime;
                        LogContext.setResult("DUPLICATE");
                        LogContext.setDuration(duration);
                        LogContext.setErrorCategory("DUPLICATE_TRANSACTION");
                        log.warn("DB-level duplicate key caught for txnId={} duration={}ms", txnId, duration);
                        throw new DuplicateTransactionException(txnId);
                    }
                    throw e;
                }

                // ---- STEP 4: Write audit record (same transaction) ----
                TransactionAudit audit = buildAudit(txn, result, startTime);
                auditRepo.insertAudit(conn, audit);

                // ---- STEP 5: Update transaction status to SUCCESS ----
                txnRepo.updateStatus(conn, txnId, Transaction.Status.SUCCESS, null);

                // ---- STEP 6: COMMIT ----
                conn.commit();

                long duration = System.currentTimeMillis() - startTime;
                LogContext.setResult("SUCCESS");
                LogContext.setDuration(duration);
                log.info("Transaction committed successfully: txnId={} duration={}ms", txnId, duration);
                return result;

            } catch (DuplicateTransactionException e) {
                safeRollback(conn);
                throw e; // re-throw without recording as failure

            } catch (InsufficientBalanceException | InvalidTransactionException | AccountNotFoundException e) {
                // Business rule rejection - rollback monetary changes, record failure
                safeRollback(conn);
                persistFailure(conn, txn, Transaction.Status.REJECTED, e, validLedgerFields && !(e instanceof AccountNotFoundException));
                long duration = System.currentTimeMillis() - startTime;
                LogContext.setResult("REJECTED");
                LogContext.setDuration(duration);
                LogContext.setErrorCategory(e.getErrorCategory());
                log.warn("Transaction rejected: txnId={} reason={} duration={}ms",
                        txnId, e.getMessage(), duration);
                throw e;

            } catch (SQLException e) {
                safeRollback(conn);
                persistFailure(conn, txn, Transaction.Status.FAILED, e, validLedgerFields);
                long duration = System.currentTimeMillis() - startTime;
                LogContext.setResult("FAILED");
                LogContext.setDuration(duration);
                LogContext.setErrorCategory("SYSTEM_ERROR");
                log.error("SQL error processing transaction txnId={}: {}", txnId, e.getMessage(), e);
                throw new BankingException("Database error", "SYSTEM_ERROR", txnId, e);

            } finally {
                if (conn != null) {
                    try { conn.close(); } catch (SQLException ignore) {}
                }
            }
        }
    }

    private TransactionResult applyOperation(Connection conn, Transaction txn, long startTime)
            throws SQLException {
        return switch (txn.getTransactionType()) {
            case DEPOSIT    -> applyDeposit(conn, txn);
            case WITHDRAWAL -> applyWithdrawal(conn, txn);
            case TRANSFER   -> applyTransfer(conn, txn);
        };
    }

    // ---- DEPOSIT ----
    private TransactionResult applyDeposit(Connection conn, Transaction txn) throws SQLException {
        String accountId = txn.getDestAccountId();

        Account account = lockAccountForUpdate(conn, accountId, txn.getTransactionId());

        validateAccountActive(account, txn.getTransactionId());

        BigDecimal balanceBefore = account.getBalance();
        int rows = accountRepo.creditBalance(conn, accountId, txn.getAmount());
        if (rows == 0) {
            throw new InvalidTransactionException(
                    "Credit update affected 0 rows for account: " + accountId, txn.getTransactionId());
        }
        BigDecimal balanceAfter = balanceBefore.add(txn.getAmount());

        log.debug("DEPOSIT applied: account={} balanceBefore={} balanceAfter={}",
                accountId, balanceBefore, balanceAfter);

        return new TransactionResult(txn.getTransactionId(), Transaction.Status.SUCCESS,
                balanceBefore, balanceAfter);
    }

    // ---- WITHDRAWAL ----
    private TransactionResult applyWithdrawal(Connection conn, Transaction txn) throws SQLException {
        String accountId = txn.getSourceAccountId();

        // Pessimistic lock: SELECT FOR UPDATE prevents concurrent modification
        Account account = lockAccountForUpdate(conn, accountId, txn.getTransactionId());

        validateAccountActive(account, txn.getTransactionId());

        BigDecimal balanceBefore = account.getBalance();
        if (account.getBalance().compareTo(txn.getAmount()) < 0) {
            throw new InsufficientBalanceException(
                    accountId, account.getBalance(), txn.getAmount(), txn.getTransactionId());
        }

        // Atomic debit with balance guard in WHERE clause (double safety)
        int rows = accountRepo.debitBalanceAtomic(conn, accountId, txn.getAmount());
        if (rows == 0) {
            // Should not happen after the balance check above, but handle race condition
            throw new InsufficientBalanceException(
                    accountId, account.getBalance(), txn.getAmount(), txn.getTransactionId());
        }
        BigDecimal balanceAfter = balanceBefore.subtract(txn.getAmount());

        log.debug("WITHDRAWAL applied: account={} balanceBefore={} balanceAfter={}",
                accountId, balanceBefore, balanceAfter);

        return new TransactionResult(txn.getTransactionId(), Transaction.Status.SUCCESS,
                balanceBefore, balanceAfter);
    }

    // ---- TRANSFER ----
    private TransactionResult applyTransfer(Connection conn, Transaction txn) throws SQLException {
        String sourceId = txn.getSourceAccountId();
        String destId   = txn.getDestAccountId();

        /*
         * Deterministic Lock Ordering (Deadlock Prevention):
         * Suppose Thread A transfers ACC1001 -> ACC2001 and Thread B transfers ACC2001 -> ACC1001.
         * Without ordering, Thread A could lock ACC1001 while Thread B locks ACC2001, causing a
         * circular wait (deadlock) when each requests the other's row lock.
         * By always acquiring SELECT FOR UPDATE in ascending lexicographical account_id order,
         * both threads request ACC1001 first and ACC2001 second, eliminating circular wait.
         */
        boolean sourceFirst = sourceId.compareTo(destId) <= 0;
        String firstLock  = sourceFirst ? sourceId : destId;
        String secondLock = sourceFirst ? destId   : sourceId;

        log.debug("TRANSFER locking order: first={} second={}", firstLock, secondLock);

        Account first  = lockAccountForUpdate(conn, firstLock, txn.getTransactionId());
        Account second = lockAccountForUpdate(conn, secondLock, txn.getTransactionId());

        Account sourceAccount = sourceFirst ? first  : second;
        Account destAccount   = sourceFirst ? second : first;

        validateAccountActive(sourceAccount, txn.getTransactionId());
        validateAccountActive(destAccount,   txn.getTransactionId());

        BigDecimal srcBalanceBefore = sourceAccount.getBalance();
        if (srcBalanceBefore.compareTo(txn.getAmount()) < 0) {
            throw new InsufficientBalanceException(
                    sourceId, srcBalanceBefore, txn.getAmount(), txn.getTransactionId());
        }

        // Debit source
        int debitRows = accountRepo.debitBalanceAtomic(conn, sourceId, txn.getAmount());
        if (debitRows == 0) {
            throw new InsufficientBalanceException(
                    sourceId, srcBalanceBefore, txn.getAmount(), txn.getTransactionId());
        }

        // Credit destination
        int creditRows = accountRepo.creditBalance(conn, destId, txn.getAmount());
        if (creditRows == 0) {
            throw new InvalidTransactionException(
                    "Credit update failed for dest account: " + destId, txn.getTransactionId());
        }

        BigDecimal srcBalanceAfter = srcBalanceBefore.subtract(txn.getAmount());

        log.debug("TRANSFER applied: source={} srcBefore={} srcAfter={} dest={} amount={}",
                sourceId, srcBalanceBefore, srcBalanceAfter, destId, txn.getAmount());

        return new TransactionResult(txn.getTransactionId(), Transaction.Status.SUCCESS,
                srcBalanceBefore, srcBalanceAfter);
    }

    // ============================================================
    // HELPERS
    // ============================================================

    private void validate(Transaction txn, boolean requireSource, boolean requireDest) {
        String txnId = txn.getTransactionId();
        if (txn.getAmount() == null || txn.getAmount().compareTo(BigDecimal.ZERO) <= 0)
            throw new InvalidTransactionException("amount must be positive", txnId);
        BigDecimal amount = txn.getAmount().stripTrailingZeros();
        if (amount.scale() > 2 || amount.precision() - (long) amount.scale() > 16)
            throw new InvalidTransactionException("amount must fit NUMERIC(18,2)", txnId);
        if (txn.getReferenceNote() != null && txn.getReferenceNote().length() > 255)
            throw new InvalidTransactionException("referenceNote is too long", txnId);
        if ((!requireSource && txn.getSourceAccountId() != null) || (!requireDest && txn.getDestAccountId() != null))
            throw new InvalidTransactionException("Unexpected account for transaction type", txnId);
        if (requireSource && (txn.getSourceAccountId() == null || txn.getSourceAccountId().isBlank()))
            throw new InvalidTransactionException("sourceAccountId is required for " + txn.getTransactionType(), txnId);
        if (requireDest && (txn.getDestAccountId() == null || txn.getDestAccountId().isBlank()))
            throw new InvalidTransactionException("destAccountId is required for " + txn.getTransactionType(), txnId);
        if (txn.getTransactionType() == Transaction.Type.TRANSFER
                && txn.getSourceAccountId() != null
                && txn.getSourceAccountId().equals(txn.getDestAccountId()))
            throw new InvalidTransactionException("source and destination accounts must differ", txnId);
    }

    private Account lockAccountForUpdate(Connection conn, String accountId, String txnId) throws SQLException {
        return accountRepo.findByIdForUpdate(conn, accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId, txnId));
    }

    private void validateAccountActive(Account account, String txnId) {
        if (!account.isActive()) {
            throw InvalidTransactionException.accountInactive(account.getAccountId(), txnId);
        }
    }

    private boolean isDuplicateKeyError(SQLException e) {
        // PostgreSQL: 23505, MySQL: 1062
        return "23505".equals(e.getSQLState())
                || e.getErrorCode() == 1062;
    }

    private void safeRollback(Connection conn) {
        if (conn != null) {
            try {
                conn.rollback();
                log.debug("Transaction rolled back");
            } catch (SQLException e) {
                log.error("Rollback failed: {}", e.getMessage(), e);
            }
        }
    }

    private void persistFailure(Connection conn, Transaction txn, Transaction.Status status, Exception error, boolean writeLedger) {
        if (conn == null) return;
        String reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        reason = reason.substring(0, Math.min(reason.length(), 500));
        String category = error instanceof BankingException be ? be.getErrorCategory() : "SYSTEM_ERROR";
        try {
            // Invalid input may have no valid ledger row (missing account or invalid amount).
            if (writeLedger) {
                txn.setStatus(status);
                txnRepo.insert(conn, txn);
                txnRepo.updateStatus(conn, txn.getTransactionId(), status, reason);
            }
            FailedTransaction failure = new FailedTransaction(txn.getTransactionId(),
                    FailedTransaction.ErrorCategory.valueOf(category), reason);
            auditRepo.insertFailure(conn, failure);
            conn.commit();
        } catch (SQLException ex) {
            safeRollback(conn);
            if (isDuplicateKeyError(ex)) throw new DuplicateTransactionException(txn.getTransactionId());
            log.error("Failed to record outcome for txnId={}", txn.getTransactionId(), ex);
        }
    }

    private TransactionAudit buildAudit(Transaction txn, TransactionResult result, long startTime) {
        TransactionAudit audit = new TransactionAudit();
        audit.setTransactionId(txn.getTransactionId());
        audit.setThreadName(Thread.currentThread().getName());
        audit.setOperation(txn.getTransactionType().name());
        audit.setResult(result.getStatus().name());
        audit.setDurationMs(System.currentTimeMillis() - startTime);
        audit.setBalanceBefore(result.getBalanceBefore());
        audit.setBalanceAfter(result.getBalanceAfter());
        return audit;
    }
}
