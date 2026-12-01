from argparse import Namespace
from contextlib import redirect_stdout
from io import StringIO
import json
from threading import Event
from time import monotonic
import unittest
from unittest.mock import patch
from urllib.parse import urlsplit

from simulate_traffic import Call, Traffic, check_response, simulate, webhook


def response_error(call, status, body):
    return check_response(call, status, json.dumps(body))[2]


class SimulatorChecksTest(unittest.TestCase):
    def test_late_event_cannot_report_the_old_status_as_current(self):
        payload = {"shipmentId": "ship-1", "eventId": "late-1", "status": "HANDED_TO_CARRIER"}
        call = webhook(payload, "STALE", current_status="OUT_FOR_DELIVERY")
        reply = {"shipmentId": "ship-1", "eventId": "late-1", "outcome": "STALE",
                 "currentStatus": "OUT_FOR_DELIVERY"}

        self.assertIsNone(response_error(call, 201, reply))
        error = response_error(call, 201, dict(reply, currentStatus="HANDED_TO_CARRIER"))
        self.assertIn("expected currentStatus 'OUT_FOR_DELIVERY'", error)

    def test_changed_retry_must_name_the_original_shipment(self):
        payload = {"shipmentId": "ship-wrong", "eventId": "evt-1", "status": "IN_TRANSIT"}
        call = webhook(payload, "DUPLICATE_MISMATCH", shipment_id="ship-original")
        reply = {"shipmentId": "ship-original", "eventId": "evt-1", "outcome": "DUPLICATE",
                 "payloadMismatch": True, "currentStatus": "IN_TRANSIT"}

        self.assertIsNone(response_error(call, 200, reply))
        self.assertIn("expected shipmentId 'ship-original'",
                      response_error(call, 200, dict(reply, shipmentId="ship-wrong")))

    def test_both_lookups_check_shipment_identity_and_body_shape(self):
        state_call = Call("state", "/shipments/ship-1", ("200",), shipment_id="ship-1")
        history_call = Call("history", "/shipments/ship-1/events", ("200",), shipment_id="ship-1")
        state = {"shipmentId": "ship-1", "rulingEventId": "evt-1", "statusOccurredAt": "2026-03-10T12:00:00Z",
                 "currentStatus": "IN_TRANSIT", "eventsStored": 1}
        event = {"shipmentId": "ship-1", "eventId": "evt-1", "partner": "dhl", "status": "IN_TRANSIT",
                 "occurredAt": "2026-03-10T12:00:00Z", "receivedAt": "2026-03-10T12:00:05Z"}

        self.assertIsNone(response_error(state_call, 200, state))
        self.assertIsNone(response_error(history_call, 200, [event]))
        for call, wrong_body in ((state_call, dict(state, shipmentId="ship-2")), (state_call, {}),
                                 (history_call, [dict(event, shipmentId="ship-2")]), (history_call, {})):
            with self.subTest(kind=call.kind, body=wrong_body):
                self.assertIn(f"invalid {call.kind} response", response_error(call, 200, wrong_body))

    def test_deadline_does_not_hide_a_duplicate_on_the_first_single_worker_attempt(self):
        class RetryTraffic(Traffic):
            def __init__(self, seed, step_seconds):
                super().__init__(seed, step_seconds)
                self.cases = ["retry"]

        deadline_passed = Event()
        attempts = []

        def send(call):
            if call.kind != "ingest":
                return 404, "404", None
            payload = call.payload
            status = payload["status"]
            body = {"shipmentId": payload["shipmentId"], "eventId": payload["eventId"], "currentStatus": status}
            if status != "IN_TRANSIT":
                return check_response(call, 201, json.dumps(dict(body, outcome="APPLIED")))
            attempts.append(call.expected)
            deadline_passed.set()
            return check_response(call, 200, json.dumps(dict(body, outcome="DUPLICATE", payloadMismatch=False)))

        args = Namespace(url="http://localhost:18080", timeout=1, seed=1, step_seconds=0.01,
                         duration=30, report_every=10, shipments_per_minute=12, reads_per_second=1,
                         workers=1, verbose=True)
        output = StringIO()
        with patch("simulate_traffic.Traffic", RetryTraffic), patch("simulate_traffic.SentinelClient") as client, \
                patch("simulate_traffic.monotonic", lambda: monotonic() + (60 if deadline_passed.is_set() else 0)), \
                redirect_stdout(output):
            client.return_value.send.side_effect = send
            simulate(args, urlsplit(args.url))

        self.assertEqual(attempts, [("APPLIED",), ("DUPLICATE",)])
        self.assertIn("expected APPLIED, got DUPLICATE", output.getvalue())
        final = output.getvalue().splitlines()
        summary = next(line for line in final if line.startswith("Final "))
        self.assertIn("errors=2", summary)
        self.assertNotIn("DUPLICATE=", summary)


if __name__ == "__main__":
    unittest.main()
