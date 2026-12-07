package com.banking;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.stream.Collectors;

/**
 * Base class for integration tests using an H2 in-memory database.
 * Provides a shared DataSource and schema setup utilities.
 */
public abstract class BaseIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(BaseIntegrationTest.class);

    protected static HikariDataSource testDataSource;

    static {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setDriverClassName("org.h2.Driver");
        config.setMaximumPoolSize(10);
        config.setAutoCommit(false);
        config.setPoolName("TestPool");
        testDataSource = new HikariDataSource(config);

        // Create schema
        try (Connection conn = testDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            String schema = loadResource("test-schema.sql");
            // Execute each statement separately
            for (String sql : schema.split(";")) {
                String trimmed = sql.trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
            conn.commit();
            log.info("Test schema initialized");
        } catch (Exception e) {
            throw new RuntimeException("Failed to initialize test schema", e);
        }
    }

    private static String loadResource(String name) {
        try (InputStream is = BaseIntegrationTest.class.getClassLoader().getResourceAsStream(name)) {
            if (is == null) throw new RuntimeException("Resource not found: " + name);
            return new BufferedReader(new InputStreamReader(is)).lines()
                    .collect(Collectors.joining("\n"));
        } catch (Exception e) {
            throw new RuntimeException("Failed to load resource: " + name, e);
        }
    }

    protected DataSource getDataSource() {
        return testDataSource;
    }

    /**
     * Inserts a customer and account for testing.
     */
    protected void createTestAccount(String accountId, String customerId,
                                      String customerName, BigDecimal balance,
                                      String status) throws Exception {
        try (Connection conn = testDataSource.getConnection()) {
            // Upsert customer
            try (PreparedStatement ps = conn.prepareStatement(
                    "MERGE INTO customer (customer_id, full_name, email) " +
                    "KEY (customer_id) VALUES (?, ?, ?)")) {
                ps.setString(1, customerId);
                ps.setString(2, customerName);
                ps.setString(3, customerId.toLowerCase() + "@test.com");
                ps.executeUpdate();
            }
            // Upsert account
            try (PreparedStatement ps = conn.prepareStatement(
                    "MERGE INTO account (account_id, customer_id, account_type, balance, status, currency, version) " +
                    "KEY (account_id) VALUES (?, ?, 'SAVINGS', ?, ?, 'INR', 0)")) {
                ps.setString(1, accountId);
                ps.setString(2, customerId);
                ps.setBigDecimal(3, balance);
                ps.setString(4, status);
                ps.executeUpdate();
            }
            conn.commit();
        }
    }

    /**
     * Resets account balance for idempotency and repeat tests.
     */
    protected void resetBalance(String accountId, BigDecimal balance) throws Exception {
        try (Connection conn = testDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE account SET balance = ?, version = 0 WHERE account_id = ?")) {
            ps.setBigDecimal(1, balance);
            ps.setString(2, accountId);
            ps.executeUpdate();
            conn.commit();
        }
    }

    protected BigDecimal getBalance(String accountId) throws Exception {
        try (Connection conn = testDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT balance FROM account WHERE account_id = ?")) {
            conn.setAutoCommit(true);
            ps.setString(1, accountId);
            var rs = ps.executeQuery();
            if (rs.next()) return rs.getBigDecimal("balance");
            throw new RuntimeException("Account not found: " + accountId);
        }
    }

    protected void deleteTransaction(String txnId) throws Exception {
        try (Connection conn = testDataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM transaction_audit WHERE transaction_id = ?")) {
                ps.setString(1, txnId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM failed_transaction WHERE transaction_id = ?")) {
                ps.setString(1, txnId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM banking_transaction WHERE transaction_id = ?")) {
                ps.setString(1, txnId);
                ps.executeUpdate();
            }
            conn.commit();
        }
    }
}
