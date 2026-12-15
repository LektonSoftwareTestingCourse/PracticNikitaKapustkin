package com.processing.e2e.practice7;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.response.Response;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class E2eSupport {
    static final String GATEWAY = System.getProperty("e2e.gateway", "http://localhost:8080");
    static final String MERCHANT_ACQUIRER = System.getProperty("e2e.merchantAcquirer", "http://localhost:8084");
    private static final AtomicInteger STAN = new AtomicInteger(ThreadLocalRandom.current().nextInt(1_000_000));
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final Map<String, Object> evidence = new LinkedHashMap<>();
    private final List<Object> calls = new ArrayList<>();
    private String pan;

    E2eSupport(String scenario) {
        evidence.put("scenario", scenario);
        evidence.put("startedAt", Instant.now().toString());
        evidence.put("orderSeed", Long.getLong("e2e.seed", 7L));
        evidence.put("calls", calls);
    }

    String createCard(long balance, long dailyLimit) {
        Response response = post("/api/cards", Map.of(
                "bin", "400000", "cardholderName", "NIKITA KAPUSTKIN", "currencyCode", "643",
                "initialBalance", balance, "dailyLimit", dailyLimit, "monthlyLimit", 500_000));
        assertEquals(response.statusCode(), 201, response.asString());
        pan = response.jsonPath().getString("pan");
        evidence.put("pan", pan);
        checkpoint("initial");
        return pan;
    }

    Map<String, Object> purchase(long amount) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mti", "0100");
        request.put("stan", String.format("%06d", STAN.getAndIncrement() % 1_000_000));
        request.put("pan", pan);
        request.put("processingCode", "000000");
        request.put("amount", amount);
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", Instant.now().toString());
        request.put("terminalId", uniqueId(8));
        request.put("terminalType", "POS");
        request.put("merchantId", uniqueId(15));
        request.put("mcc", "5411");
        request.put("acquirerId", "ACQ001");
        return request;
    }

    Response post(String path, Object body) {
        Response response = given().baseUri(GATEWAY).contentType("application/json")
                .body(body).post(path);
        calls.add(Map.of("method", "POST", "path", path, "request", body,
                "httpStatus", response.statusCode(), "response", response.jsonPath().getMap("")));
        return response;
    }

    List<Map<String, Object>> rows(String sql, Object... parameters) {
        String url = System.getProperty("e2e.jdbcUrl", "jdbc:postgresql://localhost:5432/smp_db");
        String user = System.getenv().getOrDefault("E2E_DB_USER", "smp_user");
        String password = System.getenv().getOrDefault("E2E_DB_PASSWORD", "smp_password");
        try (var connection = DriverManager.getConnection(url, user, password);
                var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var result = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                        Object value = result.getObject(i);
                        row.put(result.getMetaData().getColumnLabel(i),
                                value == null || value instanceof Number ? value : value.toString());
                    }
                    rows.add(row);
                }
                return rows;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read E2E state", e);
        }
    }

    List<Map<String, Object>> table(String table) {
        if (!List.of("cards", "limit_usage", "reservations", "reservation_rollbacks", "transactions").contains(table)) {
            throw new IllegalArgumentException("Unsupported table: " + table);
        }
        return rows("SELECT * FROM " + table + " WHERE pan = ?", pan);
    }

    List<Map<String, Object>> notifications(String eventType) {
        return rows("SELECT event_type, routing_key, payload, received_at FROM card_notifications "
                + "WHERE payload->>'pan' = ? AND event_type = ?", pan, eventType);
    }

    List<Map<String, Object>> outbox(String eventType) {
        return rows("SELECT event_type, payload, status FROM outbox_event "
                + "WHERE payload::jsonb->>'pan' = ? AND event_type = ?", pan, eventType);
    }

    void checkpoint(String name) {
        if (pan == null) {
            return;
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("observedAt", Instant.now().toString());
        for (String table : List.of("cards", "limit_usage", "reservations", "reservation_rollbacks", "transactions")) {
            state.put(table, table(table));
        }
        state.put("notifications", rows("SELECT * FROM card_notifications WHERE payload->>'pan' = ?", pan));
        state.put("outbox", rows("SELECT * FROM outbox_event WHERE payload::jsonb->>'pan' = ?", pan));
        evidence.put(name, state);
    }

    void record(String name, Object value) {
        evidence.put(name, value);
    }

    void save(String name, boolean passed, Throwable failure) throws IOException {
        evidence.put("passed", passed);
        evidence.put("failure", failure == null ? null : failure.toString());
        String run = System.getProperty("e2e.run", "local").replaceAll("[^A-Za-z0-9_-]", "_");
        Path directory = Path.of("target", "practice-7", run);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(name + ".json"),
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence) + System.lineSeparator());
    }

    static String docker(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile("practice7-docker-", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("Docker command timed out: " + command);
            }
            String result = Files.readString(output).trim();
            assertEquals(process.exitValue(), 0, result);
            return result;
        } finally {
            Files.deleteIfExists(output);
        }
    }

    static void waitForHealth(String url) {
        await().alias("Ready: " + url).atMost(Duration.ofSeconds(90)).ignoreExceptions()
                .pollInterval(Duration.ofMillis(500))
                .until(() -> given().get(url).statusCode() == 200);
    }

    private static String uniqueId(int length) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, length).toUpperCase(java.util.Locale.ROOT);
    }
}
