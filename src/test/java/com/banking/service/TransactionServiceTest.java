package com.banking.service;

import com.banking.BaseIntegrationTest;
import com.banking.exception.*;
import com.banking.model.Transaction;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit/integration tests for TransactionService covering:
 * - Deposit, withdrawal, transfer happy paths
 * - Insufficient balance rejection
 * - Inactive account rejection
 * - Invalid transaction validation
 * - Account not found rejection
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TransactionServiceTest extends BaseIntegrationTest {

    private TransactionService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new TransactionService(getDataSource());
        // Create test accounts
        createTestAccount("TS_ACC001", "TS_CUST001", "Test User 1", new BigDecimal("10000.00"), "ACTIVE");
        createTestAccount("TS_ACC002", "TS_CUST002", "Test User 2", new BigDecimal("5000.00"),  "ACTIVE");
        createTestAccount("TS_ACC_INF", "TS_CUST003", "Inactive User", new BigDecimal("1000.00"), "INACTIVE");
    }

    // ============================================================
    // DEPOSIT TESTS
    // ============================================================

    @Test
    @Order(1)
    @DisplayName("Deposit: Valid deposit increases balance correctly")
    void deposit_validAmount_increasesBalance() throws Exception {
        BigDecimal initialBalance = getBalance("TS_ACC001");
        BigDecimal depositAmount = new BigDecimal("2500.00");

        Transaction txn = Transaction.deposit("DEP-TS-001", "TS_ACC001", depositAmount);
        TransactionResult result = service.deposit(txn);

        assertTrue(result.isSuccess());
        assertEquals(initialBalance.add(depositAmount), getBalance("TS_ACC001"));
    }

    @Test
    @Order(2)
    @DisplayName("Deposit: Zero amount throws InvalidTransactionException")
    void deposit_zeroAmount_throwsException() {
        Transaction txn = Transaction.deposit("DEP-TS-ZERO", "TS_ACC001", BigDecimal.ZERO);
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
    }

    @Test
    void fractionalCent_isRejectedWithoutChangingBalance() throws Exception {
        Transaction txn = Transaction.deposit("DEP-TS-SCALE", "TS_ACC001", new BigDecimal("0.005"));
        BigDecimal before = getBalance("TS_ACC001");
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
        assertEquals(before, getBalance("TS_ACC001"));
    }

    @Test
    @Order(3)
    @DisplayName("Deposit: Negative amount throws InvalidTransactionException")
    void deposit_negativeAmount_throwsException() {
        Transaction txn = Transaction.deposit("DEP-TS-NEG", "TS_ACC001", new BigDecimal("-100"));
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
    }

    @Test
    @Order(4)
    @DisplayName("Deposit: Non-existent account throws AccountNotFoundException")
    void deposit_nonExistentAccount_throwsException() {
        Transaction txn = Transaction.deposit("DEP-TS-NA", "NONEXIST", new BigDecimal("100.00"));
        assertThrows(AccountNotFoundException.class, () -> service.deposit(txn));
        assertThrows(DuplicateTransactionException.class, () -> service.deposit(txn));
    }

    @Test
    @Order(5)
    @DisplayName("Deposit: Inactive account throws InvalidTransactionException")
    void deposit_inactiveAccount_throwsException() {
        Transaction txn = Transaction.deposit("DEP-TS-INACT", "TS_ACC_INF", new BigDecimal("100.00"));
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
    }

    // ============================================================
    // WITHDRAWAL TESTS
    // ============================================================

    @Test
    @Order(10)
    @DisplayName("Withdrawal: Valid withdrawal decreases balance correctly")
    void withdrawal_validAmount_decreasesBalance() throws Exception {
        BigDecimal initialBalance = getBalance("TS_ACC001");
        BigDecimal withdrawAmount = new BigDecimal("3000.00");

        Transaction txn = Transaction.withdrawal("WTH-TS-001", "TS_ACC001", withdrawAmount);
        TransactionResult result = service.withdraw(txn);

        assertTrue(result.isSuccess());
        assertEquals(initialBalance.subtract(withdrawAmount), getBalance("TS_ACC001"));
        assertTrue(getBalance("TS_ACC001").compareTo(BigDecimal.ZERO) >= 0,
                "Balance must not go negative");
    }

    @Test
    @Order(11)
    @DisplayName("Withdrawal: Insufficient balance throws InsufficientBalanceException")
    void withdrawal_insufficientBalance_throwsException() throws Exception {
        // Reset to known low balance
        resetBalance("TS_ACC002", new BigDecimal("100.00"));

        Transaction txn = Transaction.withdrawal("WTH-TS-INS", "TS_ACC002", new BigDecimal("5000.00"));
        assertThrows(InsufficientBalanceException.class, () -> service.withdraw(txn));

        // Balance must remain unchanged
        assertEquals(new BigDecimal("100.00"), getBalance("TS_ACC002"));
    }

    @Test
    @Order(12)
    @DisplayName("Withdrawal: Balance must not go negative")
    void withdrawal_exactBalance_succeeds() throws Exception {
        resetBalance("TS_ACC002", new BigDecimal("500.00"));

        Transaction txn = Transaction.withdrawal("WTH-TS-EXACT", "TS_ACC002", new BigDecimal("500.00"));
        TransactionResult result = service.withdraw(txn);

        assertTrue(result.isSuccess());
        assertEquals(BigDecimal.ZERO.setScale(2), getBalance("TS_ACC002").setScale(2));
    }

    // ============================================================
    // TRANSFER TESTS
    // ============================================================

    @Test
    @Order(20)
    @DisplayName("Transfer: Valid transfer debits source and credits destination atomically")
    void transfer_valid_debitSourceCreditDest() throws Exception {
        resetBalance("TS_ACC001", new BigDecimal("10000.00"));
        resetBalance("TS_ACC002", new BigDecimal("5000.00"));

        BigDecimal transferAmount = new BigDecimal("3000.00");
        Transaction txn = Transaction.transfer("TRF-TS-001", "TS_ACC001", "TS_ACC002", transferAmount);
        TransactionResult result = service.transfer(txn);

        assertTrue(result.isSuccess());
        assertEquals(new BigDecimal("7000.00"), getBalance("TS_ACC001"));
        assertEquals(new BigDecimal("8000.00"), getBalance("TS_ACC002"));
    }

    @Test
    @Order(21)
    @DisplayName("Transfer: Same source and destination throws InvalidTransactionException")
    void transfer_sameAccount_throwsException() {
        Transaction txn = Transaction.transfer("TRF-TS-SAME", "TS_ACC001", "TS_ACC001",
                new BigDecimal("1000.00"));
        assertThrows(InvalidTransactionException.class, () -> service.transfer(txn));
    }

    @Test
    @Order(22)
    @DisplayName("Transfer: Insufficient balance rolls back both accounts")
    void transfer_insufficientBalance_rollsBack() throws Exception {
        resetBalance("TS_ACC001", new BigDecimal("1000.00"));
        resetBalance("TS_ACC002", new BigDecimal("5000.00"));

        Transaction txn = Transaction.transfer("TRF-TS-INS", "TS_ACC001", "TS_ACC002",
                new BigDecimal("9999.00"));
        assertThrows(InsufficientBalanceException.class, () -> service.transfer(txn));

        // Both balances unchanged
        assertEquals(new BigDecimal("1000.00"), getBalance("TS_ACC001"));
        assertEquals(new BigDecimal("5000.00"), getBalance("TS_ACC002"));
    }

    // ============================================================
    // IDEMPOTENCY TESTS
    // ============================================================

    @Test
    @Order(30)
    @DisplayName("Idempotency: Duplicate transactionId rejected, balance not debited twice")
    void idempotency_duplicateId_balanceNotChangedTwice() throws Exception {
        resetBalance("TS_ACC001", new BigDecimal("10000.00"));
        String txnId = "IDEM-TS-001";
        deleteTransaction(txnId); // clean slate

        Transaction t1 = Transaction.deposit(txnId, "TS_ACC001", new BigDecimal("1000.00"));
        Transaction t2 = Transaction.deposit(txnId, "TS_ACC001", new BigDecimal("1000.00"));

        // First should succeed
        assertDoesNotThrow(() -> service.deposit(t1));

        // Second must throw DuplicateTransactionException
        assertThrows(DuplicateTransactionException.class, () -> service.deposit(t2));

        // Balance should reflect exactly ONE deposit
        BigDecimal expectedBalance = new BigDecimal("11000.00");
        assertEquals(expectedBalance, getBalance("TS_ACC001"),
                "Balance should reflect exactly one deposit, not two");
    }

    // ============================================================
    // VALIDATION TESTS
    // ============================================================

    @Test
    @Order(40)
    @DisplayName("Validation: Null transactionId throws exception")
    void validation_nullTransactionId_throws() {
        Transaction txn = Transaction.deposit(null, "TS_ACC001", new BigDecimal("100.00"));
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
    }

    @Test
    @Order(41)
    @DisplayName("Validation: Missing destAccountId for deposit throws exception")
    void validation_missingDestForDeposit_throws() {
        Transaction txn = Transaction.deposit("VAL-TS-001", null, new BigDecimal("100.00"));
        assertThrows(InvalidTransactionException.class, () -> service.deposit(txn));
    }
}
