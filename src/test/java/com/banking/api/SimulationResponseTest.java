package com.banking.api;

import com.banking.BaseIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SimulationResponseTest extends BaseIntegrationTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void reportsBusinessRejectionsAndDatabaseFailuresInBothSimulations() throws Exception {
        createTestAccount("ACC_CONC", "SIMC", "Race demo", BigDecimal.ZERO, "ACTIVE");
        createTestAccount("SIM_DEP", "SIMD", "Deposit demo", BigDecimal.ZERO, "ACTIVE");
        RestApiServer api = new RestApiServer(0, getDataSource());
        api.start();
        try {
            JsonNode race = post(api, "concurrency", "{}");
            assertEquals(1, race.get("successCount").intValue());
            JsonNode rejected = race.get("results").get(0);
            if ("SUCCESS".equals(rejected.get("status").asText())) rejected = race.get("results").get(1);
            assertOutcome(rejected, "REJECTED", "INSUFFICIENT_BALANCE");

            JsonNode invalid = post(api, "idempotency", """
                    {"accountId":"SIM_DEP","transactionId":"SIM-INVALID","amount":0}
                    """);
            assertOutcome(invalid.get("firstAttempt"), "REJECTED", "INVALID_TRANSACTION");
            assertOutcome(invalid.get("secondAttempt"), "DUPLICATE", "DUPLICATE_TRANSACTION");

            // Simulate a database write failure after the balance update, during the success audit.
            try (var conn = getDataSource().getConnection(); var stmt = conn.createStatement()) {
                stmt.execute("ALTER TABLE transaction_audit ADD CONSTRAINT sim_audit_error "
                        + "CHECK (transaction_id NOT LIKE 'SIM-CONC-%' AND transaction_id <> 'SIM-DB-ERROR') NOCHECK");
                try {
                    for (JsonNode attempt : post(api, "concurrency", "{}").get("results")) {
                        assertOutcome(attempt, "FAILED", "SYSTEM_ERROR");
                    }
                    JsonNode deposit = post(api, "idempotency", """
                            {"accountId":"SIM_DEP","transactionId":"SIM-DB-ERROR","amount":1}
                            """);
                    assertOutcome(deposit.get("firstAttempt"), "FAILED", "SYSTEM_ERROR");
                    assertEquals(0, deposit.get("successfulPostings").intValue());
                } finally {
                    stmt.execute("ALTER TABLE transaction_audit DROP CONSTRAINT sim_audit_error");
                }
            }
        } finally {
            api.stop();
        }
    }

    private JsonNode post(RestApiServer api, String route, String body) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + api.boundPort() + "/api/simulations/" + route);
        var request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private void assertOutcome(JsonNode attempt, String status, String category) {
        assertEquals(status, attempt.path("status").asText());
        assertEquals(category, attempt.path("errorCategory").asText());
    }
}
