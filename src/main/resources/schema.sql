CREATE TABLE IF NOT EXISTS shipment_events (
    event_id VARCHAR PRIMARY KEY,
    partner VARCHAR NOT NULL,
    shipment_id VARCHAR NOT NULL,
    status VARCHAR NOT NULL,
    occurred_at_text VARCHAR NOT NULL,
    received_at_text VARCHAR NOT NULL,
    location VARCHAR,
    occurred_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    received_at TIMESTAMP(9) WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS shipment_events_ruling
    ON shipment_events (shipment_id, occurred_at DESC, received_at DESC, event_id DESC);

DROP INDEX IF EXISTS shipment_events_order;
