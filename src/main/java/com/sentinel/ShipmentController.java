package com.sentinel;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
class ShipmentController {
    private static final Logger LOGGER = LoggerFactory.getLogger(ShipmentController.class);

    private final ShipmentService service;
    private final ShipmentRepository repository;

    ShipmentController(ShipmentService service, ShipmentRepository repository) {
        this.service = service;
        this.repository = repository;
    }

    @PostMapping("/shipment-events")
    ResponseEntity<?> ingest(@RequestBody(required = false) JsonNode body) {
        ShipmentEvent event;
        try {
            event = ShipmentEvent.parse(body);
        } catch (IllegalArgumentException exception) {
            return invalid(body, exception.getMessage());
        }

        var result = service.ingest(event);
        HttpStatus status = result.outcome() == ShipmentService.Outcome.DUPLICATE ? HttpStatus.OK : HttpStatus.CREATED;
        LOGGER.info("POST /shipment-events status={} outcome={} currentStatus={} payloadMismatch={}",
                status.value(), result.outcome(), result.currentStatus(), result.payloadMismatch());
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping("/shipments/{shipmentId}")
    ResponseEntity<ShipmentRepository.ShipmentState> state(@PathVariable String shipmentId) {
        var response = ResponseEntity.of(repository.findState(shipmentId));
        LOGGER.info("GET /shipments/{shipmentId} status={}", response.getStatusCode().value());
        return response;
    }

    @GetMapping("/shipments/{shipmentId}/events")
    ResponseEntity<List<ShipmentEvent>> history(@PathVariable String shipmentId) {
        List<ShipmentEvent> events = repository.findHistory(shipmentId);
        ResponseEntity<List<ShipmentEvent>> response =
                events.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(events);
        LOGGER.info("GET /shipments/{shipmentId}/events status={} eventsStored={}",
                response.getStatusCode().value(), events.size());
        return response;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<InvalidEvent> malformedJson() {
        return invalid(null, "The request body must contain valid JSON");
    }

    private static ResponseEntity<InvalidEvent> invalid(JsonNode body, String reason) {
        JsonNode eventId = body == null ? null : body.get("eventId");
        JsonNode shipmentId = body == null ? null : body.get("shipmentId");
        LOGGER.info("POST /shipment-events status=400 outcome=INVALID");
        return ResponseEntity.badRequest().body(new InvalidEvent(eventId, shipmentId, "INVALID", reason));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InvalidEvent(JsonNode eventId, JsonNode shipmentId, String outcome, String reason) {
    }
}
