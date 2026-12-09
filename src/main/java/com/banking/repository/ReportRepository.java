package com.banking.repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only query repository serving account views, recent transaction ledgers,
 * and the 5 required analytical SQL reports over JDBC.
 */
public class ReportRepository {

    private final DataSource dataSource;

    public ReportRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public long countSuccessfulPostings(String transactionId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM transaction_audit WHERE transaction_id = ? AND result = 'SUCCESS'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, transactionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public List<Map<String, Object>> listAccounts() throws SQLException {
        String sql = "SELECT a.account_id, a.customer_id, c.full_name AS customer_name, " +
                     "a.account_type, a.balance, a.status, a.currency, a.updated_at " +
                     "FROM account a JOIN customer c ON a.customer_id = c.customer_id " +
                     "ORDER BY a.account_id";
        return queryList(sql);
    }

    public List<Map<String, Object>> listCustomers() throws SQLException {
        String sql = "SELECT customer_id, full_name, email, phone, is_active " +
                     "FROM customer ORDER BY customer_id";
        return queryList(sql);
    }

    public List<Map<String, Object>> listRecentTransactions(int limit) throws SQLException {
        String sql = "SELECT bt.transaction_id, bt.source_account_id, bt.dest_account_id, " +
                     "bt.transaction_type, bt.amount, bt.status, bt.channel, bt.reference_note, " +
                     "bt.error_message, bt.created_at, bt.processed_at, " +
                     "ta.duration_ms, ta.thread_name, ta.balance_before, ta.balance_after " +
                     "FROM banking_transaction bt " +
                     "LEFT JOIN transaction_audit ta ON ta.transaction_id = bt.transaction_id " +
                     "ORDER BY bt.created_at DESC LIMIT ?";
        return queryList(sql, Math.max(1, Math.min(limit, 200)));
    }

    /**
     * Resets the dedicated concurrency test account ACC_CONC back to 10,000.00
     * so the interactive concurrency race demonstration can be re-run cleanly.
     */
    public void resetAccountBalance(String accountId, BigDecimal balance) throws SQLException {
        String sql = "UPDATE account SET balance = ?, updated_at = NOW() WHERE account_id = ?";
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setBigDecimal(1, balance);
                ps.setString(2, accountId);
                ps.executeUpdate();
            }
        }
    }

    /** Report 1: Top N accounts by transaction volume. */
    public List<Map<String, Object>> getTopAccounts(int limit) throws SQLException {
        String sql = "SELECT a.account_id, c.full_name AS customer_name, a.account_type, " +
                     "COUNT(*) AS transaction_count, SUM(t.amount) AS total_amount " +
                     "FROM account a " +
                     "JOIN customer c ON a.customer_id = c.customer_id " +
                     "JOIN ( " +
                     "  SELECT source_account_id AS account_id, amount FROM banking_transaction WHERE source_account_id IS NOT NULL " +
                     "  UNION ALL " +
                     "  SELECT dest_account_id AS account_id, amount FROM banking_transaction WHERE dest_account_id IS NOT NULL " +
                     ") t ON a.account_id = t.account_id " +
                     "GROUP BY a.account_id, c.full_name, a.account_type " +
                     "ORDER BY transaction_count DESC LIMIT ?";
        return queryList(sql, Math.max(1, Math.min(limit, 50)));
    }

    /** Report 2: Failed transactions grouped by error category. */
    public List<Map<String, Object>> getFailedTransactionsByReason() throws SQLException {
        String sql = "SELECT ft.error_category, COUNT(*) AS failure_count, " +
                     "ROUND(100.0 * COUNT(*) / NULLIF(SUM(COUNT(*)) OVER (), 0), 2) AS percentage, " +
                     "MIN(ft.created_at) AS first_occurrence, MAX(ft.created_at) AS last_occurrence, " +
                     "ROUND(AVG(bt.amount), 2) AS avg_failed_amount " +
                     "FROM failed_transaction ft " +
                     "LEFT JOIN banking_transaction bt ON ft.transaction_id = bt.transaction_id " +
                     "GROUP BY ft.error_category " +
                     "ORDER BY failure_count DESC";
        return queryList(sql);
    }

    /** Report 3: Daily transaction amount by transaction type. */
    public List<Map<String, Object>> getDailyVolumeByType() throws SQLException {
        String sql = "SELECT DATE(created_at) AS transaction_date, transaction_type, " +
                     "COUNT(*) AS transaction_count, SUM(amount) AS total_amount, " +
                     "ROUND(AVG(amount), 2) AS avg_amount, MIN(amount) AS min_amount, MAX(amount) AS max_amount " +
                     "FROM banking_transaction WHERE status = 'SUCCESS' " +
                     "GROUP BY DATE(created_at), transaction_type " +
                     "ORDER BY transaction_date DESC, transaction_type";
        return queryList(sql);
    }

    /** Report 4: Accounts with more than N transactions. */
    public List<Map<String, Object>> getHighVolumeAccounts(int minTransactions) throws SQLException {
        String sql = "WITH account_txn_counts AS ( " +
                     "  SELECT account_id, COUNT(*) AS txn_count FROM ( " +
                     "    SELECT source_account_id AS account_id FROM banking_transaction WHERE source_account_id IS NOT NULL " +
                     "    UNION ALL " +
                     "    SELECT dest_account_id AS account_id FROM banking_transaction WHERE dest_account_id IS NOT NULL " +
                     "  ) all_sides GROUP BY account_id " +
                     ") " +
                     "SELECT a.account_id, c.full_name AS customer_name, a.account_type, " +
                     "a.balance AS current_balance, a.status, atc.txn_count AS total_transactions " +
                     "FROM account_txn_counts atc " +
                     "JOIN account a ON atc.account_id = a.account_id " +
                     "JOIN customer c ON a.customer_id = c.customer_id " +
                     "WHERE atc.txn_count > ? " +
                     "ORDER BY atc.txn_count DESC";
        return queryList(sql, minTransactions);
    }

    /** Report 5: Complete transaction history for a customer. */
    public List<Map<String, Object>> getCustomerHistory(String customerId) throws SQLException {
        String sql = "SELECT bt.transaction_id, bt.transaction_type, bt.amount, bt.status, bt.channel, " +
                     "CASE WHEN bt.source_account_id = a.account_id THEN 'DEBIT' " +
                     "     WHEN bt.dest_account_id = a.account_id THEN 'CREDIT' ELSE 'UNKNOWN' END AS movement_type, " +
                     "bt.source_account_id, bt.dest_account_id, bt.reference_note, " +
                     "bt.created_at, bt.processed_at, bt.error_message, " +
                     "COALESCE(bt.source_account_id, bt.dest_account_id) AS audited_account_id, " +
                     "ta.duration_ms, ta.balance_before, ta.balance_after, ta.thread_name " +
                     "FROM customer c " +
                     "JOIN account a ON a.customer_id = c.customer_id " +
                     "JOIN ( " +
                     "  SELECT *, source_account_id AS involved_account FROM banking_transaction WHERE source_account_id IS NOT NULL " +
                     "  UNION ALL " +
                     "  SELECT *, dest_account_id AS involved_account FROM banking_transaction WHERE dest_account_id IS NOT NULL " +
                     ") bt ON bt.involved_account = a.account_id " +
                     "LEFT JOIN transaction_audit ta ON ta.transaction_id = bt.transaction_id " +
                     "WHERE c.customer_id = ? " +
                     "ORDER BY bt.created_at DESC";
        return queryList(sql, customerId);
    }

    private List<Map<String, Object>> queryList(String sql, Object... params) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int cols = meta.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int c = 1; c <= cols; c++) {
                            Object val = rs.getObject(c);
                            if (val instanceof Timestamp ts) {
                                val = ts.toLocalDateTime().toString();
                            } else if (val instanceof Date d) {
                                val = d.toLocalDate().toString();
                            }
                            row.put(meta.getColumnLabel(c), val);
                        }
                        rows.add(row);
                    }
                }
            }
        }
        return rows;
    }
}
