package com.sentinel;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class ShipmentService {
    private final ShipmentRepository repository;
    private final ShipmentLocks locks;
    private final TransactionTemplate transaction;

    ShipmentService(ShipmentRepository repository, ShipmentLocks locks, TransactionTemplate transaction) {
        this.repository = repository;
        this.locks = locks;
        this.transaction = transaction;
    }

    IngestResult ingest(ShipmentEvent event) {
        return locks.withLock(event.shipmentId(), () -> store(event));
    }

    private IngestResult store(ShipmentEvent event) {
        try {
            return transaction.execute(status -> {
                repository.insert(event);
                var current = repository.findRulingEvent(event.shipmentId()).orElseThrow();
                Outcome outcome = current.eventId().equals(event.eventId()) ? Outcome.APPLIED : Outcome.STALE;
                return new IngestResult(event.eventId(), event.shipmentId(), outcome, current.status(), null);
            });
        } catch (DuplicateKeyException exception) {
            ShipmentEvent original = repository.findEvent(event.eventId()).orElseThrow(() -> exception);
            var current = repository.findRulingEvent(original.shipmentId()).orElseThrow();
            return new IngestResult(original.eventId(), original.shipmentId(), Outcome.DUPLICATE,
                    current.status(), !original.equals(event));
        }
    }

    enum Outcome {
        APPLIED, STALE, DUPLICATE
    }

    record IngestResult(String eventId, String shipmentId, Outcome outcome, ShipmentEvent.Status currentStatus,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean payloadMismatch) {
    }
}
