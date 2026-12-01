package com.sentinel;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.Set;
import java.util.regex.Pattern;

record ShipmentEvent(String eventId, String partner, String shipmentId, Status status,
                     String occurredAt, String receivedAt,
                     @JsonInclude(JsonInclude.Include.NON_NULL) String location) {
    private static final Set<String> FIELDS = Set.of(
            "eventId", "partner", "shipmentId", "status", "occurredAt", "receivedAt", "location");
    private static final Pattern SHIPMENT_ID = Pattern.compile("[A-Za-z0-9._~-]{1,128}");

    enum Status {
        LABEL_CREATED, HANDED_TO_CARRIER, IN_TRANSIT, OUT_FOR_DELIVERY,
        DELIVERED, DELIVERY_EXCEPTION, RETURNED
    }

    static ShipmentEvent parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("The request body must be a JSON object");
        }
        for (Iterator<String> names = body.fieldNames(); names.hasNext(); ) {
            String field = names.next();
            if (!FIELDS.contains(field)) {
                throw new IllegalArgumentException("Unknown field: " + field);
            }
        }

        String location = body.has("location") ? stringField(body, "location", true) : null;
        return new ShipmentEvent(
                stringField(body, "eventId", false), stringField(body, "partner", false),
                parseShipmentId(body), status(body),
                timestamp(body, "occurredAt"), timestamp(body, "receivedAt"), location);
    }

    private static String parseShipmentId(JsonNode body) {
        String value = stringField(body, "shipmentId", false);
        if (!SHIPMENT_ID.matcher(value).matches() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException(
                    "shipmentId must be 1–128 characters using only ASCII letters, digits, '.', '_', '~', or '-', "
                            + "and cannot be '.' or '..'");
        }
        return value;
    }

    private static String stringField(JsonNode body, String field, boolean allowBlank) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || (!allowBlank && value.textValue().isBlank())) {
            throw new IllegalArgumentException(field + (allowBlank ? " must be a string" : " must be a nonblank string"));
        }
        return value.textValue();
    }

    private static Status status(JsonNode body) {
        String value = stringField(body, "status", false);
        try {
            return Status.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("status must be one of the supported shipment statuses");
        }
    }

    private static String timestamp(JsonNode body, String field) {
        String value = stringField(body, field, false);
        String reason = field + " must be an ISO-8601 UTC timestamp";
        OffsetDateTime parsed;
        try {
            parsed = OffsetDateTime.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(reason);
        }
        if (!parsed.getOffset().equals(ZoneOffset.UTC)) {
            throw new IllegalArgumentException(reason);
        }
        return value;
    }
}
