-- H2 compatible schema for unit tests
-- (H2 doesn't support all PostgreSQL syntax)

CREATE TABLE IF NOT EXISTS customer (
    customer_id  VARCHAR(20) PRIMARY KEY,
    full_name    VARCHAR(100) NOT NULL,
    email        VARCHAR(150) UNIQUE NOT NULL,
    phone        VARCHAR(20),
    address      VARCHAR(255),
    created_at   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    is_active    BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE IF NOT EXISTS account (
    account_id   VARCHAR(20) PRIMARY KEY,
    customer_id  VARCHAR(20) NOT NULL,
    account_type VARCHAR(20) NOT NULL DEFAULT 'SAVINGS',
    balance      DECIMAL(18, 2) NOT NULL DEFAULT 0.00,
    status       VARCHAR(10) NOT NULL DEFAULT 'ACTIVE',
    currency     VARCHAR(3) NOT NULL DEFAULT 'INR',
    created_at   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    version      BIGINT NOT NULL DEFAULT 0,
    CHECK (balance >= 0),
    FOREIGN KEY (customer_id) REFERENCES customer(customer_id)
);

CREATE TABLE IF NOT EXISTS banking_transaction (
    transaction_id    VARCHAR(50) PRIMARY KEY,
    source_account_id VARCHAR(20),
    dest_account_id   VARCHAR(20),
    transaction_type  VARCHAR(20) NOT NULL,
    amount            DECIMAL(18, 2) NOT NULL,
    status            VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    channel           VARCHAR(20) NOT NULL DEFAULT 'SYSTEM',
    reference_note    VARCHAR(255),
    created_at        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    processed_at      TIMESTAMP,
    error_message     VARCHAR(500),
    CHECK (amount > 0),
    FOREIGN KEY (source_account_id) REFERENCES account(account_id),
    FOREIGN KEY (dest_account_id)   REFERENCES account(account_id)
);

CREATE TABLE IF NOT EXISTS transaction_audit (
    audit_id        BIGINT AUTO_INCREMENT PRIMARY KEY,
    transaction_id  VARCHAR(50) NOT NULL,
    thread_name     VARCHAR(100) NOT NULL,
    operation       VARCHAR(50) NOT NULL,
    result          VARCHAR(20) NOT NULL,
    duration_ms     BIGINT,
    balance_before  DECIMAL(18, 2),
    balance_after   DECIMAL(18, 2),
    audit_timestamp TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    notes           VARCHAR(500),
    FOREIGN KEY (transaction_id) REFERENCES banking_transaction(transaction_id)
);

CREATE TABLE IF NOT EXISTS failed_transaction (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    transaction_id  VARCHAR(50) NOT NULL UNIQUE,
    error_category  VARCHAR(50) NOT NULL,
    error_reason    VARCHAR(500) NOT NULL,
    stack_trace     CLOB,
    retry_count     INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (transaction_id) REFERENCES banking_transaction(transaction_id)
);
