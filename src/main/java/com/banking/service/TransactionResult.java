package com.banking.service;

import com.banking.model.Transaction;

import java.math.BigDecimal;

/**
 * Encapsulates the outcome of a processed transaction.
 */
public class TransactionResult {

    private final String transactionId;
    private final Transaction.Status status;
    private final BigDecimal balanceBefore;
    private final BigDecimal balanceAfter;
    private String message;

    public TransactionResult(String transactionId, Transaction.Status status,
                              BigDecimal balanceBefore, BigDecimal balanceAfter) {
        this.transactionId = transactionId;
        this.status = status;
        this.balanceBefore = balanceBefore;
        this.balanceAfter = balanceAfter;
    }

    public static TransactionResult success(String transactionId, BigDecimal before, BigDecimal after) {
        return new TransactionResult(transactionId, Transaction.Status.SUCCESS, before, after);
    }

    public static TransactionResult failed(String transactionId, String message) {
        TransactionResult r = new TransactionResult(transactionId, Transaction.Status.FAILED, null, null);
        r.message = message;
        return r;
    }

    public String getTransactionId()      { return transactionId; }
    public Transaction.Status getStatus() { return status; }
    public BigDecimal getBalanceBefore()  { return balanceBefore; }
    public BigDecimal getBalanceAfter()   { return balanceAfter; }
    public String getMessage()            { return message; }

    public boolean isSuccess() {
        return Transaction.Status.SUCCESS.equals(status);
    }

    @Override
    public String toString() {
        return "TransactionResult{txnId=" + transactionId + ", status=" + status
                + ", before=" + balanceBefore + ", after=" + balanceAfter + "}";
    }
}
