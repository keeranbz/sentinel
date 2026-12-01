package com.sentinel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:shipment-api-test;DB_CLOSE_ON_EXIT=FALSE")
class ShipmentApiTest {
    private static final String EARLY = "2026-03-10T11:00:00Z";
    private static final String OCCURRED = "2026-03-10T12:00:00Z";
    private static final String RECEIVED = "2026-03-10T12:00:05Z";
    private static final String LATE = "2026-03-10T13:00:00Z";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private ShipmentLocks locks;

    @MockitoSpyBean
    private ShipmentRepository repository;

    @MockitoSpyBean
    private ShipmentService service;

    @Test
    void retrievesAnAcceptedShipmentIdThroughBothEndpoints() {
        String prefix = ".Carrier_~123-";
        String shipmentId = prefix + "x".repeat(128 - prefix.length());
        var stored = event("path-safe-event", shipmentId, "IN_TRANSIT", OCCURRED, RECEIVED);

        expectIngest(post(stored), 201, "path-safe-event", shipmentId, "APPLIED", "IN_TRANSIT", null);
        expectState(get("/shipments/" + shipmentId), shipmentId, "IN_TRANSIT", OCCURRED, "path-safe-event", 1);

        var history = get("/shipments/" + shipmentId + "/events");
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.body()).isEqualTo(JSON.createArrayNode().add(stored));
    }

    @ParameterizedTest
    @MethodSource("unaddressableShipmentIds")
    void rejectsShipmentIdsOutsideThePathSegmentFormat(String shipmentId) {
        var reply = post(event("invalid-path-event", shipmentId, "IN_TRANSIT", OCCURRED, RECEIVED));

        expectInvalid(reply);
        assertThat(reply.body().path("shipmentId").asText()).isEqualTo(shipmentId);
        assertThat(reply.body().path("reason").asText()).contains("shipmentId");
    }

    private static Stream<String> unaddressableShipmentIds() {
        return Stream.of("carrier/123", "carrier\\123", "carrier-123\0", ".", "..",
                "carrier%2F123", "carrier 123", "x".repeat(129));
    }

    @Test
    void storesLateArrivalsAndAllowsNewerStatusesAfterDelivery() {
        var delivered = event("order-delivered", "order", "DELIVERED", OCCURRED, RECEIVED)
                .put("location", "Amsterdam");
        var old = event("order-old", "order", "IN_TRANSIT", EARLY, LATE);
        var returned = event("order-returned", "order", "RETURNED", LATE, LATE);

        expectIngest(post(delivered), 201, "order-delivered", "order", "APPLIED", "DELIVERED", null);
        expectIngest(post(old), 201, "order-old", "order", "STALE", "DELIVERED", null);
        expectIngest(post(returned), 201, "order-returned", "order", "APPLIED", "RETURNED", null);
        expectState(get("/shipments/order"), "order", "RETURNED", LATE, "order-returned", 3);

        var history = get("/shipments/order/events");
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.body()).isEqualTo(JSON.createArrayNode().add(old).add(delivered).add(returned));
    }

    @Test
    void breaksTiesByReceivedInstantThenPlainStringEventId() {
        String laterReceived = "2026-03-10T12:00:05.000000009Z";
        var first = event("tie-z", "tie", "IN_TRANSIT", OCCURRED, "2026-03-10T12:00:05.000000001Z");
        var second = event("tie-9", "tie", "OUT_FOR_DELIVERY", OCCURRED, laterReceived);
        var third = event("tie-10", "tie", "DELIVERY_EXCEPTION", "2026-03-10T12:00:00.000Z", laterReceived);

        expectIngest(post(first), 201, "tie-z", "tie", "APPLIED", "IN_TRANSIT", null);
        expectIngest(post(second), 201, "tie-9", "tie", "APPLIED", "OUT_FOR_DELIVERY", null);
        expectIngest(post(third), 201, "tie-10", "tie", "STALE", "OUT_FOR_DELIVERY", null);
        expectState(get("/shipments/tie"), "tie", "OUT_FOR_DELIVERY", OCCURRED, "tie-9", 3);
        assertThat(get("/shipments/tie/events").body())
                .isEqualTo(JSON.createArrayNode().add(first).add(third).add(second));
    }

    @Test
    void comparesDuplicateFieldsAsSubmittedAndReturnsTheOriginalShipmentsCurrentState() {
        var original = event("stable-id", "original", "LABEL_CREATED", OCCURRED, RECEIVED);
        expectIngest(post(original), 201, "stable-id", "original", "APPLIED", "LABEL_CREATED", null);
        expectIngest(post(original), 200, "stable-id", "original", "DUPLICATE", "LABEL_CREATED", false);
        expectIngest(post(original.deepCopy().put("occurredAt", "2026-03-10T12:00:00.000Z")),
                200, "stable-id", "original", "DUPLICATE", "LABEL_CREATED", true);

        var next = event("next-id", "original", "IN_TRANSIT", LATE, LATE);
        expectIngest(post(next), 201, "next-id", "original", "APPLIED", "IN_TRANSIT", null);
        expectIngest(post(original.deepCopy().put("shipmentId", "different")),
                200, "stable-id", "original", "DUPLICATE", "IN_TRANSIT", true);
        assertThat(get("/shipments/different").status()).isEqualTo(404);
        assertThat(get("/shipments/different/events").status()).isEqualTo(404);
        assertThat(get("/shipments/original/events").body()).isEqualTo(JSON.createArrayNode().add(original).add(next));
    }

    @Test
    void rejectsInvalidRetriesBeforeCheckingForDuplicates() {
        var stored = event("validate-event", "validate", "LABEL_CREATED", OCCURRED, RECEIVED);
        assertThat(post(stored).status()).isEqualTo(201);

        var missingShipment = stored.deepCopy();
        missingShipment.remove("shipmentId");
        var missing = post(missingShipment);
        expectInvalid(missing);
        assertThat(missing.body().path("eventId").asText()).isEqualTo("validate-event");
        assertThat(missing.body().has("shipmentId")).isFalse();

        var invalid = List.of(
                stored.deepCopy().put("unexpected", true),
                stored.deepCopy().putNull("location"),
                stored.deepCopy().put("location", 42),
                stored.deepCopy().put("partner", "  "),
                stored.deepCopy().put("status", "SHIPMENT_MADE"),
                stored.deepCopy().put("occurredAt", "2026-02-30T12:00:00Z"),
                stored.deepCopy().put("receivedAt", "2026-03-10T12:00:05+02:00"),
                stored.deepCopy().put("receivedAt", "2026-03-10T12:00:05"));
        invalid.forEach(body -> {
            var reply = post(body);
            expectInvalid(reply);
            assertThat(reply.body().path("eventId").asText()).isEqualTo("validate-event");
            assertThat(reply.body().path("shipmentId").asText()).isEqualTo("validate");
        });
        expectState(get("/shipments/validate"), "validate", "LABEL_CREATED", OCCURRED, "validate-event", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{", "{} {}", "{\"eventId\":\"a\",\"eventId\":\"b\"}"})
    void returnsInvalidForUnusableJson(String body) {
        var reply = send(port, "/shipment-events", body);
        expectInvalid(reply);
        assertThat(reply.body().has("eventId")).isFalse();
        assertThat(reply.body().has("shipmentId")).isFalse();
    }

    @Test
    void simultaneousRetriesStoreOneEvent() {
        var body = event("retry-id", "retry", "IN_TRANSIT", OCCURRED, RECEIVED);
        var replies = race(body, body);

        expectIngest(replies.applied(), 201, "retry-id", "retry", "APPLIED", "IN_TRANSIT", null);
        expectIngest(replies.duplicate(), 200, "retry-id", "retry", "DUPLICATE", "IN_TRANSIT", false);
        expectState(get("/shipments/retry"), "retry", "IN_TRANSIT", OCCURRED, "retry-id", 1);
    }

    @Test
    void simultaneousWritesForDifferentShipmentsCannotReuseAnEventId() {
        var left = event("collision-id", "collision-left", "IN_TRANSIT", OCCURRED, RECEIVED);
        var right = event("collision-id", "collision-right", "DELIVERED", OCCURRED, RECEIVED);
        var replies = race(left, right);

        String winner = replies.applied().body().path("shipmentId").asText();
        assertThat(winner).isIn("collision-left", "collision-right");
        var winningEvent = winner.equals("collision-left") ? left : right;
        var losingEvent = winner.equals("collision-left") ? right : left;
        String winningStatus = winningEvent.path("status").asText();
        expectIngest(replies.applied(), 201, "collision-id", winner, "APPLIED", winningStatus, null);
        expectIngest(replies.duplicate(), 200, "collision-id", winner, "DUPLICATE", winningStatus, true);
        assertThat(get("/shipments/" + losingEvent.path("shipmentId").asText()).status()).isEqualTo(404);
        assertThat(get("/shipments/" + winner + "/events").body())
                .isEqualTo(JSON.createArrayNode().add(winningEvent));
    }

    @Test
    void writesToAnotherShipmentWhileTheFirstShipmentIsLocked() {
        var first = event("parallel-first", "parallel-A", "IN_TRANSIT", OCCURRED, RECEIVED);
        var second = event("parallel-second", "parallel-B", "IN_TRANSIT", OCCURRED, RECEIVED);

        var queued = locks.withLock("parallel-A", () -> {
            var firstWrite = CompletableFuture.supplyAsync(() -> post(first));
            var secondWrite = CompletableFuture.supplyAsync(() -> post(second));
            expectIngest(secondWrite.orTimeout(5, TimeUnit.SECONDS).join(), 201,
                    "parallel-second", "parallel-B", "APPLIED", "IN_TRANSIT", null);
            assertThatThrownBy(() -> firstWrite.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            return firstWrite;
        });

        expectIngest(queued.orTimeout(5, TimeUnit.SECONDS).join(), 201,
                "parallel-first", "parallel-A", "APPLIED", "IN_TRANSIT", null);
    }

    @Test
    void olderWriteWaitsForTheNewerWriteToCommit() {
        var newer = event("commit-newer", "commit-race", "DELIVERED", LATE, LATE);
        var older = event("commit-older", "commit-race", "IN_TRANSIT", EARLY, OCCURRED);
        var beforeCommit = new CountDownLatch(1);
        var releaseCommit = new CountDownLatch(1);
        var olderEntered = new CountDownLatch(1);

        doAnswer(invocation -> {
            invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    beforeCommit.countDown();
                    awaitLatch(releaseCommit, "test released the newer commit");
                }
            });
            return null;
        }).when(repository).insert(ShipmentEvent.parse(newer));
        doAnswer(invocation -> {
            olderEntered.countDown();
            return invocation.callRealMethod();
        }).when(service).ingest(ShipmentEvent.parse(older));

        var first = CompletableFuture.supplyAsync(() -> post(newer));
        CompletableFuture<Reply> second;
        try {
            awaitLatch(beforeCommit, "newer write reached its commit");
            second = CompletableFuture.supplyAsync(() -> post(older));
            awaitLatch(olderEntered, "older write entered the service");
            assertThatThrownBy(() -> second.get(250, TimeUnit.MILLISECONDS))
                    .as("older write must wait for the newer commit")
                    .isInstanceOf(TimeoutException.class);
        } finally {
            releaseCommit.countDown();
        }

        expectIngest(first.orTimeout(5, TimeUnit.SECONDS).join(), 201,
                "commit-newer", "commit-race", "APPLIED", "DELIVERED", null);
        expectIngest(second.orTimeout(5, TimeUnit.SECONDS).join(), 201,
                "commit-older", "commit-race", "STALE", "DELIVERED", null);
        expectState(get("/shipments/commit-race"), "commit-race", "DELIVERED", LATE, "commit-newer", 2);
    }

    private static void awaitLatch(CountDownLatch latch, String description) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).as(description).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    @Test
    void readsEventsAndRecognizesRetriesAfterReopeningTheDatabase(@TempDir Path directory) {
        String url = "jdbc:h2:file:" + directory.resolve("restart") + ";DB_CLOSE_ON_EXIT=FALSE";
        var stored = event("restart-id", "restart", "IN_TRANSIT", OCCURRED, RECEIVED);

        try (var first = startWithDatabase(url)) {
            expectIngest(send(first.getWebServer().getPort(), "/shipment-events", stored.toString()), 201,
                    "restart-id", "restart", "APPLIED", "IN_TRANSIT", null);
        }
        try (var restarted = startWithDatabase(url)) {
            int restartedPort = restarted.getWebServer().getPort();
            expectState(send(restartedPort, "/shipments/restart", null),
                    "restart", "IN_TRANSIT", OCCURRED, "restart-id", 1);
            assertThat(send(restartedPort, "/shipments/restart/events", null).body())
                    .isEqualTo(JSON.createArrayNode().add(stored));
            expectIngest(send(restartedPort, "/shipment-events", stored.toString()), 200,
                    "restart-id", "restart", "DUPLICATE", "IN_TRANSIT", false);
        }
    }

    private RaceResults race(ObjectNode first, ObjectNode second) {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var left = CompletableFuture.supplyAsync(() -> postTogether(first, ready, start));
        var right = CompletableFuture.supplyAsync(() -> postTogether(second, ready, start));
        try {
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        } finally {
            start.countDown();
        }
        var a = left.orTimeout(5, TimeUnit.SECONDS).join();
        var b = right.orTimeout(5, TimeUnit.SECONDS).join();
        assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(200, 201);
        return a.status() == 201 ? new RaceResults(a, b) : new RaceResults(b, a);
    }

    private Reply postTogether(ObjectNode body, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
        return post(body);
    }

    private static ServletWebServerApplicationContext startWithDatabase(String url) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(SentinelApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + url, "--spring.main.banner-mode=off");
    }

    private static ObjectNode event(String id, String shipment, String status, String occurred, String received) {
        return JSON.createObjectNode().put("eventId", id).put("partner", "dhl")
                .put("shipmentId", shipment).put("status", status)
                .put("occurredAt", occurred).put("receivedAt", received);
    }

    private Reply post(ObjectNode event) {
        return send(port, "/shipment-events", event.toString());
    }

    private Reply get(String path) {
        return send(port, path, null);
    }

    private static Reply send(int port, String path, String body) {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10));
        var request = body == null ? builder.GET().build() : builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), JSON.readTree(response.body()));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void expectIngest(Reply reply, int status, String eventId, String shipment, String outcome,
                                     String current, Boolean mismatch) {
        assertThat(reply.status()).as("response %s", reply.body()).isEqualTo(status);
        var expected = JSON.createObjectNode().put("eventId", eventId).put("shipmentId", shipment)
                .put("outcome", outcome).put("currentStatus", current);
        if (mismatch != null) {
            expected.put("payloadMismatch", mismatch);
        }
        assertThat(reply.body()).isEqualTo(expected);
    }

    private static void expectState(Reply reply, String shipment, String status, String occurred, String eventId,
                                    int count) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo(JSON.valueToTree(Map.of("shipmentId", shipment, "currentStatus", status,
                "statusOccurredAt", occurred, "rulingEventId", eventId, "eventsStored", count)));
    }

    private static void expectInvalid(Reply reply) {
        assertThat(reply.status()).as("response %s", reply.body()).isEqualTo(400);
        assertThat(reply.body().path("outcome").asText()).isEqualTo("INVALID");
        assertThat(reply.body().path("reason").asText()).isNotBlank();
        assertThat(reply.body().has("currentStatus")).isFalse();
    }

    private record Reply(int status, JsonNode body) {
    }

    private record RaceResults(Reply applied, Reply duplicate) {
    }
}
