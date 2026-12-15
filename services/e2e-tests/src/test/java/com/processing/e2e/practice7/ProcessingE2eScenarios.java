package com.processing.e2e.practice7;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;

import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.ITestResult;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.BeforeSuite;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

@Listeners(ScenarioOrder.class)
@Test(singleThreaded = true)
public class ProcessingE2eScenarios {
    private E2eSupport data;
    private SoftAssert checks;

    @BeforeSuite
    public void ready() {
        RestAssured.config = RestAssured.config().httpClient(HttpClientConfig.httpClientConfig()
                .setParam("http.connection.timeout", 5_000).setParam("http.socket.timeout", 20_000));
        E2eSupport.waitForHealth(E2eSupport.GATEWAY + "/health");
        E2eSupport.waitForHealth(E2eSupport.MERCHANT_ACQUIRER + "/health");
    }

    @BeforeMethod
    public void setUp(Method method) {
        data = new E2eSupport(method.getAnnotation(Test.class).description());
        checks = new SoftAssert();
    }

    @AfterMethod(alwaysRun = true)
    public void saveEvidence(ITestResult result) throws IOException {
        try {
            data.checkpoint("final");
        } finally {
            data.save(result.getMethod().getMethodName(), result.isSuccess(), result.getThrowable());
        }
    }

    @Test(description = "SC-001: APPROVED purchase reserves the exact amount and reaches both consumers")
    public void approvedPurchase() {
        data.createCard(10_000, 50_000);
        Map<String, Object> request = data.purchase(1_500);
        Response response = data.post("/api/transactions", request);

        checkResponse(response, request, "00", null);
        checkMoney(8_500, 1_500, 1, "RESERVED");
        data.checkpoint("afterPurchase");
        checkTrace(request, response, "APPROVED", null, 1);
        checkNotification("CardServiceReserveEvent", response.jsonPath().getString("rrn"), 1_500);
        checks.assertAll();
    }

    @Test(description = "SC-002: Insufficient funds returns 51 without a reservation or limit consumption")
    public void insufficientFunds() {
        data.createCard(1_000, 50_000);
        Map<String, Object> request = data.purchase(1_500);
        Response response = data.post("/api/transactions", request);

        checkResponse(response, request, "51", "INSUFFICIENT_FUNDS");
        checkMoney(1_000, 0, 0, null);
        data.checkpoint("afterDecline");
        checkTrace(request, response, "DECLINED", "INSUFFICIENT_FUNDS", 1);
        checkNoReservationEvents();
        checks.assertAll();
    }

    @Test(description = "SC-003: Exceeding the daily limit returns 61 and preserves existing counters")
    public void exceededLimit() {
        data.createCard(10_000, 1_000);
        Map<String, Object> firstRequest = data.purchase(200);
        Response first = data.post("/api/transactions", firstRequest);
        checkResponse(first, firstRequest, "00", null);
        checkMoney(9_800, 200, 1, "RESERVED");
        checkTrace(firstRequest, first, "APPROVED", null, 1);
        checkNotification("CardServiceReserveEvent", first.jsonPath().getString("rrn"), 200);
        data.checkpoint("beforeDecline");

        Map<String, Object> request = data.purchase(900);
        Response response = data.post("/api/transactions", request);

        checkResponse(response, request, "61", "EXCEEDS_AMOUNT_LIMIT");
        checkMoney(9_800, 200, 1, "RESERVED");
        data.checkpoint("afterDecline");
        checkTrace(request, response, "DECLINED", "EXCEEDS_AMOUNT_LIMIT", 2);
        checks.assertEquals(data.outbox("CardServiceReserveEvent").size(), 1, "No second reserve event");
        checks.assertEquals(data.notifications("CardServiceReserveEvent").size(), 1, "No second notification");
        checks.assertAll();
    }

    @Test(description = "SC-004: Rollback restores the balance once for the original RRN")
    public void rollbackIsIdempotent() {
        String pan = data.createCard(10_000, 50_000);
        Map<String, Object> request = data.purchase(1_500);
        Response response = data.post("/api/transactions", request);
        checkResponse(response, request, "00", null);
        checkMoney(8_500, 1_500, 1, "RESERVED");
        String rrn = response.jsonPath().getString("rrn");
        assertNotNull(rrn, "Purchase must provide an RRN for rollback");
        checkTrace(request, response, "APPROVED", null, 1);
        checkNotification("CardServiceReserveEvent", rrn, 1_500);
        data.checkpoint("beforeRollback");

        Map<String, Object> rollback = Map.of("rrn", rrn, "pan", pan, "amount", 1_500);
        Response first = data.post("/api/cards/" + pan + "/rollback", rollback);
        checks.assertEquals(first.statusCode(), 200, "First rollback HTTP status");
        checkMoney(10_000, 1_500, 1, "ROLLED_BACK");
        checkNotification("CardServiceRollbackEvent", rrn, 1_500);
        data.checkpoint("afterFirstRollback");

        Response repeated = data.post("/api/cards/" + pan + "/rollback", rollback);
        checks.assertEquals(repeated.statusCode(), 409, "Repeated rollback HTTP status");
        checkMoney(10_000, 1_500, 1, "ROLLED_BACK");
        List<Map<String, Object>> rollbacks = data.table("reservation_rollbacks");
        checks.assertEquals(rollbacks.size(), 1, "Exactly one rollback row");
        if (!rollbacks.isEmpty()) {
            checks.assertEquals(rollbacks.getFirst().get("rrn"), rrn, "Rollback RRN");
            checkAmount(rollbacks.getFirst().get("rollback_amount"), 1_500, "Rollback amount");
        }
        checkTrace(request, response, "APPROVED", null, 1);
        checks.assertEquals(data.outbox("CardServiceRollbackEvent").size(), 1, "Exactly one rollback event");
        checks.assertEquals(data.notifications("CardServiceRollbackEvent").size(), 1, "Exactly one rollback notification");
        checks.assertAll();
    }

    @Test(description = "SC-005: Purchase completes with correct money and traces while Merchant Acquirer is stopped")
    public void unavailableMerchantAcquirer() throws IOException, InterruptedException {
        data.createCard(10_000, 50_000);
        String container = System.getProperty("e2e.merchantContainer", "smp-merchant-acquirer");
        try {
            E2eSupport.docker("stop", "-t", "5", container);
            String running = E2eSupport.docker("inspect", "--format", "{{.State.Running}}", container);
            data.record("merchantAcquirerRunningDuringPurchase", running);
            assertEquals(running, "false", "Dependency must actually be stopped");
            Map<String, Object> request = data.purchase(1_500);
            Response response = data.post("/api/transactions", request);

            checkResponse(response, request, "00", null);
            checkMoney(8_500, 1_500, 1, "RESERVED");
            data.checkpoint("afterPurchase");
            checkTrace(request, response, "APPROVED", null, 1);
            checkNotification("CardServiceReserveEvent", response.jsonPath().getString("rrn"), 1_500);
        } finally {
            E2eSupport.docker("start", container);
            E2eSupport.waitForHealth(E2eSupport.MERCHANT_ACQUIRER + "/health");
        }
        checks.assertAll();
    }

    private void checkResponse(Response response, Map<String, Object> request, String code, String reason) {
        checks.assertEquals(response.statusCode(), 200, "Gateway HTTP status");
        JsonPath body = response.jsonPath();
        checks.assertEquals(body.getString("status"), "00".equals(code) ? "APPROVED" : "DECLINED", "Response status");
        checks.assertEquals(body.getString("responseCode"), code, "Response code");
        checks.assertEquals(body.getString("stan"), request.get("stan"), "Response STAN");
        checks.assertEquals(body.getString("declineReason"), reason, "Response decline reason");
        if ("00".equals(code)) {
            String rrn = body.getString("rrn");
            String authCode = body.getString("authCode");
            checks.assertTrue(rrn != null && rrn.matches("[0-9]{12}"), "RRN must contain 12 digits");
            checks.assertTrue(authCode != null && authCode.matches("[A-Z0-9]{6}"), "Auth code must contain 6 characters");
        } else {
            checks.assertNull(body.getString("rrn"), "No RRN on decline");
            checks.assertNull(body.getString("authCode"), "No auth code on decline");
        }
    }

    private void checkMoney(long balance, long used, int reservationCount, String reservationStatus) {
        List<Map<String, Object>> cards = data.table("cards");
        checks.assertEquals(cards.size(), 1, "Card row count");
        checkAmount(cards.getFirst().get("available_balance"), balance, "Available balance");
        List<Map<String, Object>> limits = data.table("limit_usage");
        checks.assertEquals(limits.size(), used == 0 ? 0 : 1, "Limit row count");
        for (Map<String, Object> limit : limits) {
            checkAmount(limit.get("daily_amount"), used, "Daily usage");
            checkAmount(limit.get("monthly_amount"), used, "Monthly usage");
        }
        List<Map<String, Object>> reservations = data.table("reservations");
        checks.assertEquals(reservations.size(), reservationCount, "Reservation count");
        for (Map<String, Object> reservation : reservations) {
            checks.assertEquals(reservation.get("status"), reservationStatus, "Reservation status");
            checkAmount(reservation.get("reservation_amount"), used, "Reserved amount");
        }
    }

    private void checkTrace(Map<String, Object> request, Response response, String status, String reason, int total) {
        eventually("Transaction Logger: " + request.get("stan"), Duration.ofSeconds(5), () -> {
            Response search = given().baseUri(E2eSupport.GATEWAY).queryParam("pan", request.get("pan"))
                    .get("/api/transactions/search");
            data.record("transactionSearch", Map.of("httpStatus", search.statusCode(), "body", search.jsonPath().getMap("")));
            assertEquals(search.statusCode(), 200, "Transaction search HTTP status");
            List<Map<String, Object>> transactions = search.jsonPath().getList("transactions");
            assertEquals(transactions.size(), total, "Transaction count through Gateway");
            Map<String, Object> found = transactions.stream()
                    .filter(row -> request.get("stan").equals(row.get("stan"))).findFirst().orElseThrow();
            assertEquals(found.get("pan"), request.get("pan"), "Logged PAN");
            assertEquals(found.get("terminalId"), request.get("terminalId"), "Logged terminal");
            assertEquals(found.get("merchantId"), request.get("merchantId"), "Logged merchant");
            assertEquals(new BigDecimal(found.get("amount").toString()).stripTrailingZeros(),
                    new BigDecimal(request.get("amount").toString()).stripTrailingZeros(), "Logged amount");
            assertEquals(found.get("status"), status, "Logged status");
            assertEquals(found.get("declineReason"), reason, "Logged decline reason");
            assertEquals(found.get("rrn"), response.jsonPath().getString("rrn"), "Logged RRN");
            assertEquals(found.get("authCode"), response.jsonPath().getString("authCode"), "Logged auth code");
            assertEquals(data.table("transactions").size(), total, "Transaction count in DB");
        });
    }

    private void checkNotification(String eventType, String rrn, long amount) {
        eventually("Notification: " + eventType + " " + rrn, Duration.ofSeconds(10), () -> {
            List<Map<String, Object>> notifications = data.notifications(eventType);
            assertEquals(notifications.size(), 1, "Notification count for this card");
            JsonPath payload = JsonPath.from(notifications.getFirst().get("payload").toString());
            assertEquals(payload.getString("rrn"), rrn, "Notification RRN");
            assertEquals(payload.getLong("amount"), amount, "Notification amount");
            List<Map<String, Object>> events = data.outbox(eventType);
            assertEquals(events.size(), 1, "Outbox event count");
            assertEquals(events.getFirst().get("status"), "PROCESSED", "Outbox delivery status");
        });
    }

    private void checkNoReservationEvents() {
        checks.assertTrue(data.outbox("CardServiceReserveEvent").isEmpty(), "No reserve event on decline");
        checks.assertTrue(data.notifications("CardServiceReserveEvent").isEmpty(), "No reserve notification on decline");
    }

    private void checkAmount(Object actual, long expected, String message) {
        checks.assertEquals(new BigDecimal(actual.toString()).stripTrailingZeros(),
                BigDecimal.valueOf(expected).stripTrailingZeros(), message);
    }

    private void eventually(String name, Duration timeout, Runnable assertion) {
        try {
            await().alias(name).atMost(timeout).pollInterval(Duration.ofMillis(200))
                    .untilAsserted(assertion::run);
        } catch (ConditionTimeoutException e) {
            checks.fail(name, e);
        }
    }
}
