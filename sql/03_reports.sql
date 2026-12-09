-- ============================================================
-- Banking Transaction System - Reporting SQL Queries
-- ============================================================

-- ============================================================
-- REPORT 1: Top 10 Accounts by Transaction Volume
-- ============================================================
-- Explanation: Counts all transactions where an account is
-- involved as source OR destination, ordered by volume desc.
-- Uses UNION to combine both sides then aggregates.
-- ============================================================
SELECT
    a.account_id,
    c.full_name           AS customer_name,
    a.account_type,
    COUNT(*)              AS transaction_count,
    SUM(t.amount)         AS total_amount,
    MIN(t.created_at)     AS first_transaction,
    MAX(t.created_at)     AS last_transaction
FROM account a
JOIN customer c ON a.customer_id = c.customer_id
JOIN (
    SELECT source_account_id AS account_id, amount, created_at
    FROM banking_transaction
    WHERE source_account_id IS NOT NULL
    UNION ALL
    SELECT dest_account_id AS account_id, amount, created_at
    FROM banking_transaction
    WHERE dest_account_id IS NOT NULL
) t ON a.account_id = t.account_id
GROUP BY a.account_id, c.full_name, a.account_type
ORDER BY transaction_count DESC
LIMIT 10;


-- ============================================================
-- REPORT 2: Failed Transactions Grouped by Reason
-- ============================================================
SELECT
    ft.error_category,
    COUNT(*)              AS failure_count,
    ROUND(100.0 * COUNT(*) / SUM(COUNT(*)) OVER (), 2) AS percentage,
    MIN(ft.created_at)    AS first_occurrence,
    MAX(ft.created_at)    AS last_occurrence,
    AVG(bt.amount)        AS avg_failed_amount
FROM failed_transaction ft
LEFT JOIN banking_transaction bt ON ft.transaction_id = bt.transaction_id
GROUP BY ft.error_category
ORDER BY failure_count DESC;


-- ============================================================
-- REPORT 3: Daily Transaction Amount by Transaction Type
-- ============================================================
SELECT
    DATE(created_at)      AS transaction_date,
    transaction_type,
    COUNT(*)              AS transaction_count,
    SUM(amount)           AS total_amount,
    AVG(amount)           AS avg_amount,
    MIN(amount)           AS min_amount,
    MAX(amount)           AS max_amount
FROM banking_transaction
WHERE status = 'SUCCESS'
GROUP BY DATE(created_at), transaction_type
ORDER BY transaction_date DESC, transaction_type;


-- ============================================================
-- REPORT 4: Accounts with More Than N Transactions
-- (Replace :min_transactions with your threshold, e.g. 100)
-- ============================================================
WITH account_txn_counts AS (
    SELECT account_id, COUNT(*) AS txn_count
    FROM (
        SELECT source_account_id AS account_id
        FROM banking_transaction
        WHERE source_account_id IS NOT NULL
        UNION ALL
        SELECT dest_account_id AS account_id
        FROM banking_transaction
        WHERE dest_account_id IS NOT NULL
    ) all_sides
    GROUP BY account_id
)
SELECT
    a.account_id,
    c.full_name           AS customer_name,
    a.account_type,
    a.balance             AS current_balance,
    a.status,
    atc.txn_count         AS total_transactions
FROM account_txn_counts atc
JOIN account a    ON atc.account_id = a.account_id
JOIN customer c   ON a.customer_id  = c.customer_id
WHERE atc.txn_count > 100          -- <-- change threshold here
ORDER BY atc.txn_count DESC;


-- ============================================================
-- REPORT 5: Complete Transaction History for a Customer
-- (Replace :customer_id with actual customer ID)
-- ============================================================
SELECT
    bt.transaction_id,
    bt.transaction_type,
    bt.amount,
    bt.status,
    bt.channel,
    CASE
        WHEN bt.source_account_id = a.account_id THEN 'DEBIT'
        WHEN bt.dest_account_id   = a.account_id THEN 'CREDIT'
        ELSE 'UNKNOWN'
    END                   AS movement_type,
    bt.source_account_id,
    bt.dest_account_id,
    bt.reference_note,
    bt.created_at,
    bt.processed_at,
    bt.error_message,
    ta.duration_ms,
    COALESCE(bt.source_account_id, bt.dest_account_id) AS audited_account_id,
    ta.balance_before,
    ta.balance_after,
    ta.thread_name
FROM customer c
JOIN account a   ON a.customer_id = c.customer_id
JOIN (
    SELECT *, source_account_id AS involved_account FROM banking_transaction WHERE source_account_id IS NOT NULL
    UNION ALL
    SELECT *, dest_account_id   AS involved_account FROM banking_transaction WHERE dest_account_id   IS NOT NULL
) bt ON bt.involved_account = a.account_id
LEFT JOIN transaction_audit ta ON ta.transaction_id = bt.transaction_id
WHERE c.customer_id = 'CUST001'    -- <-- change customer here
ORDER BY bt.created_at DESC;


-- ============================================================
-- BONUS: Account Balance Summary
-- ============================================================
SELECT
    a.account_id,
    c.full_name,
    a.account_type,
    a.balance            AS current_balance,
    a.status,
    (SELECT COUNT(*) FROM banking_transaction bt
     WHERE bt.source_account_id = a.account_id OR bt.dest_account_id = a.account_id
    )                    AS total_transactions,
    (SELECT COALESCE(SUM(amount),0) FROM banking_transaction
     WHERE dest_account_id = a.account_id AND status='SUCCESS'
    )                    AS total_credits,
    (SELECT COALESCE(SUM(amount),0) FROM banking_transaction
     WHERE source_account_id = a.account_id AND status='SUCCESS'
    )                    AS total_debits
FROM account a
JOIN customer c ON a.customer_id = c.customer_id
ORDER BY a.account_id;


-- ============================================================
-- QUERY ANALYSIS (EXPLAIN ANALYZE)
-- Run these after loading 50,000+ transactions
-- ============================================================

-- Analysis 1: Top accounts query (source side)
EXPLAIN ANALYZE
SELECT source_account_id, COUNT(*) AS cnt
FROM banking_transaction
WHERE source_account_id IS NOT NULL
GROUP BY source_account_id
ORDER BY cnt DESC
LIMIT 10;

-- Analysis 2: Failed transactions by error category
EXPLAIN ANALYZE
SELECT error_category, COUNT(*)
FROM failed_transaction
GROUP BY error_category
ORDER BY 2 DESC;

-- Analysis 3: Daily totals (last 30 days)
EXPLAIN ANALYZE
SELECT DATE(created_at), transaction_type, SUM(amount)
FROM banking_transaction
WHERE status = 'SUCCESS'
  AND created_at >= CURRENT_DATE - INTERVAL '30 days'
GROUP BY DATE(created_at), transaction_type;
