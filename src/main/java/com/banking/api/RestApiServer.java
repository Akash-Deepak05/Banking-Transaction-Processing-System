package com.banking.api;

import com.banking.exception.*;
import com.banking.model.Transaction;
import com.banking.repository.AccountRepository;
import com.banking.repository.ReportRepository;
import com.banking.service.TransactionResult;
import com.banking.service.TransactionService;
import com.banking.util.TransactionIdGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Lightweight REST API server built on JDK 17's embedded HttpServer + Jackson.
 * Exposes transaction operations, live concurrency/idempotency demonstrations,
 * account/ledger lookups, and the 5 SQL reports for the React frontend.
 */
public class RestApiServer {

    private static final Logger log = LoggerFactory.getLogger(RestApiServer.class);

    private final int port;
    private final TransactionService transactionService;
    private final ReportRepository reportRepo;
    private final AccountRepository accountRepo;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private HttpServer server;
    private ExecutorService httpExecutor;

    @FunctionalInterface
    private interface RouteHandler {
        Object handle(HttpExchange exchange, Map<String, String> query) throws Exception;
    }

    public RestApiServer(int port, DataSource dataSource) {
        this.port = port;
        this.transactionService = new TransactionService(dataSource);
        this.reportRepo = new ReportRepository(dataSource);
        this.accountRepo = new AccountRepository(dataSource);
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 64);
        httpExecutor = Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "http-api-worker");
            t.setDaemon(false);
            return t;
        });
        server.setExecutor(httpExecutor);

        registerRoute("/api/health", "GET", (ex, q) -> Map.of("status", "UP", "service", "banking-transaction-system"));
        registerRoute("/api/accounts", "GET", (ex, q) -> reportRepo.listAccounts());
        registerRoute("/api/customers", "GET", (ex, q) -> reportRepo.listCustomers());
        registerRoute("/api/transactions", "GET", (ex, q) ->
                reportRepo.listRecentTransactions(parseIntParam(q, "limit", 50)));

        registerRoute("/api/transactions/deposit", "POST", (ex, q) -> handleDeposit(readJson(ex)));
        registerRoute("/api/transactions/withdraw", "POST", (ex, q) -> handleWithdraw(readJson(ex)));
        registerRoute("/api/transactions/transfer", "POST", (ex, q) -> handleTransfer(readJson(ex)));

        registerRoute("/api/simulations/concurrency", "POST", (ex, q) -> runConcurrencySimulation());
        registerRoute("/api/simulations/idempotency", "POST", (ex, q) -> runIdempotencySimulation(readJson(ex)));

        registerRoute("/api/reports/top-accounts", "GET", (ex, q) ->
                reportRepo.getTopAccounts(parseIntParam(q, "limit", 10)));
        registerRoute("/api/reports/failed-reasons", "GET", (ex, q) -> reportRepo.getFailedTransactionsByReason());
        registerRoute("/api/reports/daily-summary", "GET", (ex, q) -> reportRepo.getDailyVolumeByType());
        registerRoute("/api/reports/high-volume", "GET", (ex, q) ->
                reportRepo.getHighVolumeAccounts(parseIntParam(q, "min", 1)));
        registerRoute("/api/reports/customer-history", "GET", (ex, q) -> {
            String customerId = q.getOrDefault("customerId", "CUST001");
            return reportRepo.getCustomerHistory(customerId);
        });

        server.start();
        log.info("REST API server listening on http://0.0.0.0:{}", port);
    }

    public void stop() {
        if (server != null) {
            server.stop(2);
        }
        if (httpExecutor != null) {
            httpExecutor.shutdown();
        }
        log.info("REST API server stopped");
    }

    // ============================================================
    // TRANSACTION ENDPOINTS
    // ============================================================

    private Map<String, Object> handleDeposit(JsonNode body) {
        String txnId = resolveTxnId(body);
        String destAccountId = requiredText(body, "destAccountId");
        BigDecimal amount = parseAmount(body);
        Transaction txn = new Transaction(txnId, null, destAccountId,
                Transaction.Type.DEPOSIT, amount, resolveChannel(body));
        txn.setReferenceNote(optionalText(body, "referenceNote"));
        return toResultMap(transactionService.deposit(txn));
    }

    private Map<String, Object> handleWithdraw(JsonNode body) {
        String txnId = resolveTxnId(body);
        String sourceAccountId = requiredText(body, "sourceAccountId");
        BigDecimal amount = parseAmount(body);
        Transaction txn = new Transaction(txnId, sourceAccountId, null,
                Transaction.Type.WITHDRAWAL, amount, resolveChannel(body));
        txn.setReferenceNote(optionalText(body, "referenceNote"));
        return toResultMap(transactionService.withdraw(txn));
    }

    private Map<String, Object> handleTransfer(JsonNode body) {
        String txnId = resolveTxnId(body);
        String sourceAccountId = requiredText(body, "sourceAccountId");
        String destAccountId = requiredText(body, "destAccountId");
        BigDecimal amount = parseAmount(body);
        Transaction txn = new Transaction(txnId, sourceAccountId, destAccountId,
                Transaction.Type.TRANSFER, amount, resolveChannel(body));
        txn.setReferenceNote(optionalText(body, "referenceNote"));
        return toResultMap(transactionService.transfer(txn));
    }

    // ============================================================
    // LIVE SIMULATIONS FOR FRONTEND DEMO
    // ============================================================

    private synchronized Map<String, Object> runConcurrencySimulation() throws Exception {
        final String accountId = "ACC_CONC";
        final BigDecimal openingBalance = new BigDecimal("10000.00");
        reportRepo.resetAccountBalance(accountId, openingBalance);

        String suffix = TransactionIdGenerator.nextUuidId();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Map<String, Object> r1;
        Map<String, Object> r2;
        try {
            Future<Map<String, Object>> f1 = pool.submit(() ->
                    runRacingWithdrawal(ready, start, "SIM-CONC-7K-" + suffix, accountId, new BigDecimal("7000.00")));
            Future<Map<String, Object>> f2 = pool.submit(() ->
                    runRacingWithdrawal(ready, start, "SIM-CONC-5K-" + suffix, accountId, new BigDecimal("5000.00")));
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            r1 = f1.get(15, TimeUnit.SECONDS);
            r2 = f2.get(15, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }

        BigDecimal finalBalance = accountRepo.getBalance(accountId).orElse(BigDecimal.ZERO);
        int successCount = ("SUCCESS".equals(r1.get("status")) ? 1 : 0)
                + ("SUCCESS".equals(r2.get("status")) ? 1 : 0);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("accountId", accountId);
        resp.put("openingBalance", openingBalance);
        resp.put("finalBalance", finalBalance);
        resp.put("successCount", successCount);
        resp.put("invariantPreserved", successCount == 1
                && "INSUFFICIENT_BALANCE".equals(("SUCCESS".equals(r1.get("status")) ? r2 : r1).get("errorCategory"))
                && finalBalance.compareTo(openingBalance.subtract((BigDecimal)
                        ("SUCCESS".equals(r1.get("status")) ? r1 : r2).get("amount"))) == 0);
        resp.put("results", List.of(r1, r2));
        return resp;
    }

    private Map<String, Object> runRacingWithdrawal(CountDownLatch ready, CountDownLatch start,
                                                     String txnId, String accountId, BigDecimal amount) {
        ready.countDown();
        try {
            start.await(5, TimeUnit.SECONDS);
            Transaction txn = Transaction.withdrawal(txnId, accountId, amount);
            TransactionResult res = transactionService.withdraw(txn);
            Map<String, Object> m = toResultMap(res);
            m.put("amount", amount);
            m.put("thread", Thread.currentThread().getName());
            return m;
        } catch (BankingException e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("transactionId", txnId);
            m.put("amount", amount);
            m.put("status", "REJECTED");
            m.put("errorCategory", e.getErrorCategory());
            m.put("message", e.getMessage());
            m.put("thread", Thread.currentThread().getName());
            return m;
        } catch (Exception e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("transactionId", txnId);
            m.put("amount", amount);
            m.put("status", "FAILED");
            m.put("message", e.getMessage());
            return m;
        }
    }

    private Map<String, Object> runIdempotencySimulation(JsonNode body) throws Exception {
        String accountId = body.has("accountId") ? requiredText(body, "accountId") : "ACC1001";
        BigDecimal amount = body.has("amount") ? parseAmount(body) : new BigDecimal("500.00");
        String txnId = resolveTxnId(body);

        accountRepo.getBalance(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId, txnId));

        Map<String, Object> firstAttempt = attemptDeposit(txnId, accountId, amount);
        Map<String, Object> secondAttempt = attemptDeposit(txnId, accountId, amount);
        long successfulPostings = reportRepo.countSuccessfulPostings(txnId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("transactionId", txnId);
        resp.put("accountId", accountId);
        resp.put("amount", amount);
        resp.put("balanceBefore", firstAttempt.get("balanceBefore"));
        resp.put("balanceAfter", firstAttempt.get("balanceAfter"));
        resp.put("successfulPostings", successfulPostings);
        resp.put("firstAttempt", firstAttempt);
        resp.put("secondAttempt", secondAttempt);
        resp.put("idempotencyPreserved", "SUCCESS".equals(firstAttempt.get("status"))
                && "DUPLICATE".equals(secondAttempt.get("status"))
                && successfulPostings == 1);
        return resp;
    }

    private Map<String, Object> attemptDeposit(String txnId, String accountId, BigDecimal amount) {
        try {
            TransactionResult res = transactionService.deposit(Transaction.deposit(txnId, accountId, amount));
            return toResultMap(res);
        } catch (DuplicateTransactionException e) {
            return Map.of("transactionId", txnId, "status", "DUPLICATE",
                    "errorCategory", e.getErrorCategory(), "message", e.getMessage());
        } catch (BankingException e) {
            return Map.of("transactionId", txnId, "status", "REJECTED",
                    "errorCategory", e.getErrorCategory(), "message", e.getMessage());
        }
    }

    // ============================================================
    // HTTP INFRASTRUCTURE HELPERS
    // ============================================================

    private void registerRoute(String path, String expectedMethod, RouteHandler handler) {
        server.createContext(path, exchange -> {
            addCorsHeaders(exchange.getResponseHeaders());
            if (!path.equals(exchange.getRequestURI().getPath())) {
                sendJson(exchange, 404, Map.of("message", "Route not found"));
                return;
            }
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            if (!expectedMethod.equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", expectedMethod + ", OPTIONS");
                sendJson(exchange, 405, Map.of("message", "Method not allowed: " + exchange.getRequestMethod()));
                return;
            }
            try {
                Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
                Object result = handler.handle(exchange, query);
                sendJson(exchange, 200, result);
            } catch (AccountNotFoundException e) {
                sendJson(exchange, 404, errorBody(e));
            } catch (InsufficientBalanceException | DuplicateTransactionException e) {
                sendJson(exchange, 409, errorBody(e));
            } catch (InvalidTransactionException | IllegalArgumentException e) {
                String cat = e instanceof BankingException be ? be.getErrorCategory() : "INVALID_TRANSACTION";
                String txnId = e instanceof BankingException be ? be.getTransactionId() : null;
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("status", "REJECTED");
                err.put("errorCategory", cat);
                err.put("transactionId", txnId);
                err.put("message", e.getMessage());
                sendJson(exchange, 400, err);
            } catch (Exception e) {
                log.error("Unhandled API error on {}: {}", path, e.getMessage(), e);
                sendJson(exchange, 500, Map.of("status", "FAILED", "errorCategory", "SYSTEM_ERROR",
                        "message", "Internal server error"));
            }
        });
    }

    private void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        headers.set("Content-Type", "application/json; charset=UTF-8");
    }

    private void sendJson(HttpExchange exchange, int statusCode, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            byte[] bytes = is.readAllBytes();
            if (bytes.length == 0) {
                return mapper.createObjectNode();
            }
            try {
                JsonNode body = mapper.readTree(bytes);
                if (body == null || !body.isObject()) throw new IllegalArgumentException("Expected a JSON object");
                return body;
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalArgumentException("Malformed JSON");
            }
        }
    }

    private Map<String, Object> toResultMap(TransactionResult res) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transactionId", res.getTransactionId());
        m.put("status", res.getStatus().name());
        m.put("balanceBefore", res.getBalanceBefore());
        m.put("balanceAfter", res.getBalanceAfter());
        if (res.getMessage() != null) {
            m.put("message", res.getMessage());
        }
        return m;
    }

    private Map<String, Object> errorBody(BankingException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", e instanceof DuplicateTransactionException ? "DUPLICATE" : "REJECTED");
        m.put("errorCategory", e.getErrorCategory());
        m.put("transactionId", e.getTransactionId());
        m.put("message", e.getMessage());
        return m;
    }

    private String resolveTxnId(JsonNode body) {
        String id = optionalText(body, "transactionId");
        return id == null || id.isBlank() ? TransactionIdGenerator.nextUuidId() : id;
    }

    private String requiredText(JsonNode body, String field) {
        String value = optionalText(body, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private String optionalText(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        if (!body.get(field).isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return body.get(field).textValue().trim();
    }

    private BigDecimal parseAmount(JsonNode body) {
        if (body == null || !body.hasNonNull("amount")) {
            throw new IllegalArgumentException("amount is required");
        }
        try {
            return new BigDecimal(body.get("amount").asText().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid amount format");
        }
    }

    private Transaction.Channel resolveChannel(JsonNode body) {
        String ch = optionalText(body, "channel");
        if (ch == null || ch.isBlank()) {
            return Transaction.Channel.INTERNET_BANKING;
        }
        return Transaction.Channel.valueOf(ch.toUpperCase());
    }

    private Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                params.put(k, v);
            }
        }
        return params;
    }

    private int parseIntParam(Map<String, String> query, String key, int defaultVal) {
        String val = query.get(key);
        if (val == null || val.isBlank()) {
            return defaultVal;
        }
        try {
            int value = Integer.parseInt(val.trim());
            if (value < 0) throw new IllegalArgumentException(key + " must be non-negative");
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an integer");
        }
    }
}
