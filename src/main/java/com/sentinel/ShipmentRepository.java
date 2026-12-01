package com.sentinel;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

@Repository
class ShipmentRepository {
    private static final RowMapper<ShipmentEvent> EVENT = (row, index) -> new ShipmentEvent(
            row.getString("event_id"), row.getString("partner"), row.getString("shipment_id"),
            ShipmentEvent.Status.valueOf(row.getString("status")), row.getString("occurred_at_text"),
            row.getString("received_at_text"), row.getString("location"));
    private static final String NEWEST_FIRST = """
            WHERE shipment_id = ?
            ORDER BY shipment_id, occurred_at DESC, received_at DESC, event_id DESC
            """;
    private static final String WINNER_ONLY = NEWEST_FIRST + "FETCH FIRST ROW ONLY";

    private final JdbcClient jdbc;

    ShipmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(ShipmentEvent event) {
        jdbc.sql("""
                INSERT INTO shipment_events
                    (event_id, partner, shipment_id, status, occurred_at_text, received_at_text,
                     location, occurred_at, received_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)
                .param(event.eventId()).param(event.partner()).param(event.shipmentId()).param(event.status().name())
                .param(event.occurredAt()).param(event.receivedAt()).param(event.location())
                .param(OffsetDateTime.parse(event.occurredAt())).param(OffsetDateTime.parse(event.receivedAt()))
                .update();
    }

    Optional<ShipmentEvent> findEvent(String eventId) {
        return jdbc.sql("SELECT * FROM shipment_events WHERE event_id = ?")
                .param(eventId).query(EVENT).optional();
    }

    Optional<RulingEvent> findRulingEvent(String shipmentId) {
        return jdbc.sql("SELECT event_id, status FROM shipment_events\n" + WINNER_ONLY)
                .param(shipmentId)
                .query((row, index) -> new RulingEvent(row.getString("event_id"),
                        ShipmentEvent.Status.valueOf(row.getString("status"))))
                .optional();
    }

    Optional<ShipmentState> findState(String shipmentId) {
        return jdbc.sql("""
                SELECT status, occurred_at_text, event_id, COUNT(*) OVER () AS events_stored
                FROM shipment_events
                """ + WINNER_ONLY)
                .param(shipmentId)
                .query((row, index) -> new ShipmentState(shipmentId,
                        ShipmentEvent.Status.valueOf(row.getString("status")), row.getString("occurred_at_text"),
                        row.getString("event_id"), row.getLong("events_stored")))
                .optional();
    }

    List<ShipmentEvent> findHistory(String shipmentId) {
        return jdbc.sql("SELECT * FROM shipment_events\n" + NEWEST_FIRST)
                .param(shipmentId).query(EVENT).list().reversed();
    }

    record RulingEvent(String eventId, ShipmentEvent.Status status) {
    }

    record ShipmentState(String shipmentId, ShipmentEvent.Status currentStatus, String statusOccurredAt,
                         String rulingEventId, long eventsStored) {
    }
}
