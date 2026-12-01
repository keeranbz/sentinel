import argparse
from collections import Counter, deque
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
from dataclasses import dataclass, field, replace
from datetime import datetime, timedelta, timezone
from heapq import heappop, heappush
from http.client import HTTPConnection, HTTPSConnection, HTTPException
from itertools import count
import json
import math
import random
from threading import local
from time import monotonic, sleep
from typing import Optional
from urllib.parse import urlsplit
from uuid import uuid4


PARTNERS = ("dhl", "fedex", "aramex", "ups")
LOCATIONS = ("Cape Town", "Johannesburg", "Durban", "Pretoria", "Gqeberha")
NORMAL_ROUTE = ("LABEL_CREATED", "HANDED_TO_CARRIER", "IN_TRANSIT", "OUT_FOR_DELIVERY", "DELIVERED")
SHIPMENT_STATUSES = NORMAL_ROUTE + ("DELIVERY_EXCEPTION", "RETURNED")
INGEST_OUTCOMES = {200: ("DUPLICATE",), 201: ("APPLIED", "STALE"), 400: ("INVALID",)}


@dataclass(frozen=True)
class Call:
    kind: str
    path: str
    expected: tuple
    payload: object = None
    shipment_id: Optional[str] = None
    current_status: Optional[str] = None

    @property
    def method(self):
        return "POST" if self.kind == "ingest" else "GET"


@dataclass
class EventBatch:
    shipment: str
    calls: tuple
    results: list = field(default_factory=list)

    def attempts(self, workers):
        if len(self.calls) == 2 and workers == 1:
            first, second = self.calls
            return ((replace(first, expected=("APPLIED",)), replace(second, expected=("DUPLICATE",))),)
        return tuple((call,) for call in self.calls)


def webhook(payload, *expected, shipment_id=None, current_status=None):
    if "INVALID" not in expected:
        shipment_id = shipment_id or payload["shipmentId"]
        current_status = current_status or payload["status"]
    return Call("ingest", "/shipment-events", expected, payload, shipment_id, current_status)


def has_text(body, *fields):
    return all(isinstance(body.get(field), str) and body[field].strip() for field in fields)


def valid_lookup(call, body):
    if call.kind == "state":
        return (isinstance(body, dict) and body.get("shipmentId") == call.shipment_id
                and body.get("currentStatus") in SHIPMENT_STATUSES
                and has_text(body, "rulingEventId", "statusOccurredAt")
                and type(body.get("eventsStored")) is int and body["eventsStored"] > 0)
    return isinstance(body, list) and bool(body) and all(
        isinstance(event, dict) and event.get("shipmentId") == call.shipment_id
        and event.get("status") in SHIPMENT_STATUSES and has_text(event, "eventId", "partner", "occurredAt", "receivedAt")
        and ("location" not in event or isinstance(event["location"], str)) for event in body
    )


def check_response(call, status, content):
    try:
        body = json.loads(content) if call.kind == "ingest" or status == 200 else None
    except ValueError:
        body = None

    outcome = str(status)
    if call.kind == "ingest":
        outcome = body.get("outcome") if isinstance(body, dict) else None
        if outcome not in INGEST_OUTCOMES.get(status, ()):
            return status, f"HTTP {status}", f"unexpected ingest response ({outcome or 'no outcome'})"
        if outcome == "DUPLICATE":
            mismatch = body.get("payloadMismatch")
            if not isinstance(mismatch, bool):
                return status, outcome, "duplicate response lacks a boolean payloadMismatch"
            if mismatch:
                outcome = "DUPLICATE_MISMATCH"
    if outcome not in call.expected:
        return status, outcome, f"expected {' or '.join(call.expected)}, got {outcome} (HTTP {status})"

    if call.kind == "ingest":
        if outcome == "INVALID":
            if not has_text(body, "reason"):
                return status, outcome, "invalid response lacks a reason"
            request = call.payload if isinstance(call.payload, dict) else {}
            expected_fields = {field: request.get(field) for field in ("eventId", "shipmentId")}
        else:
            expected_fields = {"eventId": call.payload["eventId"], "shipmentId": call.shipment_id,
                               "currentStatus": call.current_status}
        for field, expected in expected_fields.items():
            if body.get(field) != expected:
                return status, outcome, f"expected {field} {expected!r}, got {body.get(field)!r}"
    elif status == 200 and not valid_lookup(call, body):
        return status, outcome, f"invalid {call.kind} response for shipment {call.shipment_id}"
    return status, outcome, None


class SentinelClient:
    def __init__(self, url, timeout):
        self.url = url
        self.timeout = timeout
        self.worker = local()

    def send(self, call):
        if not hasattr(self.worker, "connection"):
            connection_type = HTTPSConnection if self.url.scheme == "https" else HTTPConnection
            self.worker.connection = connection_type(self.url.hostname, self.url.port, timeout=self.timeout)
        connection = self.worker.connection
        headers = {"Content-Type": "application/json"} if call.method == "POST" else {}
        body = json.dumps(call.payload) if isinstance(call.payload, dict) else call.payload
        try:
            connection.request(call.method, self.url.path.rstrip("/") + call.path, body=body, headers=headers)
            response = connection.getresponse()
            content = response.read()
        except (OSError, HTTPException) as error:
            connection.close()
            return None, "transport_error", str(error)

        return check_response(call, response.status, content)


class Traffic:
    def __init__(self, seed, step_seconds):
        self.rng = random.Random(seed)
        self.step = step_seconds
        self.prefix = f"sim-{uuid4().hex[:10]}"
        self.shipment_count = 0
        self.recent_shipments = deque(maxlen=500)
        self.scheduled = []
        self.remaining = {}
        self.queued_events = 0
        self.sequence = count()
        self.cases = []

    def advance(self, shipment, succeeded=True):
        remaining = self.remaining[shipment]
        if remaining and succeeded:
            heappush(self.scheduled, remaining.popleft())
        else:
            self.queued_events -= sum(len(batch.calls) for _, _, batch in remaining)
            del self.remaining[shipment]

    def remember(self, shipment):
        if shipment not in self.recent_shipments:
            self.recent_shipments.append(shipment)

    def new_shipment(self, now):
        self.shipment_count += 1
        shipment = f"{self.prefix}-{self.shipment_count}"
        batches = []

        def schedule(delay, *calls):
            batches.append((now + delay, next(self.sequence), EventBatch(shipment, calls)))
            self.queued_events += len(calls)

        if not self.cases:
            self.cases = ["normal"] * 7 + ["retry", "late", "conflict", "mismatch", "invalid", "exception", "return"]
            self.rng.shuffle(self.cases)
        case = self.cases.pop()
        route = NORMAL_ROUTE
        if case == "exception":
            route = NORMAL_ROUTE[:-1] + ("DELIVERY_EXCEPTION", "OUT_FOR_DELIVERY", "DELIVERED")
        elif case == "return":
            route = NORMAL_ROUTE + ("RETURNED",)

        wall_time = datetime.now(timezone.utc)
        partner = self.rng.choice(PARTNERS)
        origin, destination = self.rng.sample(LOCATIONS, 2)
        for index, status in enumerate(route):
            occurred = index * self.step
            arrival = occurred + self.rng.uniform(0.03, 0.28) * self.step
            late = case == "late" and status == "HANDED_TO_CARRIER"
            if late:
                arrival += 2.4 * self.step
            received_at = wall_time + timedelta(seconds=arrival)
            payload = {
                "eventId": f"{shipment}-{index:02}", "shipmentId": shipment, "partner": partner, "status": status,
                "occurredAt": utc(wall_time + timedelta(seconds=occurred)), "receivedAt": utc(received_at),
                "location": origin if index < 3 else destination,
            }
            if case == "retry" and status == "IN_TRANSIT":
                attempt = webhook(payload, "APPLIED", "DUPLICATE")
                schedule(arrival, attempt, attempt)
                schedule(arrival + 0.35 * self.step, webhook(payload, "DUPLICATE"))
            else:
                expected_status = "OUT_FOR_DELIVERY" if late else status
                schedule(arrival, webhook(payload, "STALE" if late else "APPLIED", current_status=expected_status))

            if status != "IN_TRANSIT":
                continue
            if case == "mismatch":
                changed = dict(payload, shipmentId=shipment + "-wrong")
                schedule(arrival + 0.4 * self.step, webhook(changed, "DUPLICATE_MISMATCH", shipment_id=shipment))
            elif case == "conflict":
                tied = dict(payload, eventId=payload["eventId"] + "-z", status="DELIVERY_EXCEPTION")
                schedule(arrival + 0.15 * self.step, webhook(tied, "APPLIED"))
                later_received = utc(received_at + timedelta(seconds=0.3 * self.step))
                later = dict(payload, eventId=payload["eventId"] + "-a", receivedAt=later_received)
                schedule(arrival + 0.3 * self.step, webhook(later, "APPLIED"))
            elif case == "invalid":
                schedule(arrival + 0.15 * self.step, webhook(dict(payload, status="UNKNOWN"), "INVALID"))
                schedule(arrival + 0.3 * self.step, webhook("{", "INVALID"))
        self.remaining[shipment] = deque(sorted(batches))
        self.advance(shipment)

    def read(self):
        missing = not self.recent_shipments or self.rng.random() < 0.05
        shipment = f"{self.prefix}-missing" if missing else self.rng.choice(self.recent_shipments)
        path = f"/shipments/{shipment}"
        expected = ("404" if missing else "200",)
        if self.rng.random() < 0.25:
            return Call("history", path + "/events", expected, shipment_id=shipment)
        return Call("state", path, expected, shipment_id=shipment)


def utc(timestamp):
    return timestamp.isoformat(timespec="microseconds").replace("+00:00", "Z")


def simulate(args, url):
    client = SentinelClient(url, args.timeout)
    traffic = Traffic(args.seed, args.step_seconds)
    counts = {kind: Counter() for kind in ("ingest", "state", "history")}
    in_flight = {}
    error_count = 0
    last_error = None
    started = monotonic()
    stop_at = started + args.duration if args.duration is not None else math.inf
    next_shipment = next_read = started
    next_report = started + args.report_every

    def record(call, status, outcome, error):
        nonlocal error_count, last_error
        if error:
            error_count += 1
            last_error = f"{call.method} {call.path}: {error}"
        else:
            counts[call.kind][outcome] += 1
            if outcome in ("APPLIED", "STALE"):
                traffic.remember(call.payload["shipmentId"])
        if args.verbose:
            details = ""
            if isinstance(call.payload, dict):
                details = f" {call.payload['partner']} {call.payload['eventId']} {call.payload['status']}"
            elif call.kind == "ingest":
                details = " malformed JSON"
            response = str(status) if status is not None else "error"
            if error:
                response += f" {error}"
            elif call.kind == "ingest":
                response += f" {outcome}"
            print(f"{call.method} {call.path}{details} -> {response}", flush=True)

    def send_calls(calls):
        return [(call, *client.send(call)) for call in calls]

    def collect(future):
        batch = in_flight.pop(future)
        results = future.result()
        if batch is None:
            record(*results[0])
            return

        batch.results.extend(results)
        if len(batch.results) < len(batch.calls):
            return

        outcomes = [outcome for _, _, outcome, _ in batch.results]
        succeeded = not any(error for _, _, _, error in batch.results)
        pair_error = None
        if len(batch.calls) == 2:
            if not succeeded:
                pair_error = "the other retry attempt failed its check"
            elif set(outcomes) != {"APPLIED", "DUPLICATE"}:
                pair_error = f"retry pair expected one APPLIED and one DUPLICATE, got {' and '.join(outcomes)}"
        for item, status, outcome, error in batch.results:
            record(item, status, outcome, error or pair_error)
        traffic.advance(batch.shipment, succeeded and pair_error is None)

    def report(final=False):
        totals = " | ".join(f"{kind}: " + (", ".join(f"{key}={n}" for key, n in sorted(values.items())) or "-")
                            for kind, values in counts.items())
        print(f"{'Final' if final else 'Running'} {monotonic() - started:.1f}s | shipments={traffic.shipment_count}"
              f" | {totals} | errors={error_count} | queued events={traffic.queued_events}", flush=True)
        if last_error:
            print(f"Last error: {last_error}", flush=True)

    print(f"Simulating {args.url} ({traffic.prefix}) at {args.shipments_per_minute:g} new shipments/min"
          f" and {args.reads_per_second:g} reads/s with {args.workers} workers. Ctrl+C to stop.", flush=True)
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        try:
            while monotonic() < stop_at:
                for future in list(in_flight):
                    if future.done():
                        collect(future)

                now = monotonic()
                if now >= next_report:
                    report()
                    next_report = now + args.report_every
                if now >= stop_at:
                    break

                wake_at = min(next_report, stop_at)
                free_workers = args.workers - len(in_flight)
                if free_workers:
                    next_event = traffic.scheduled[0][0] if traffic.scheduled else math.inf
                    if next_event <= now:
                        _, _, batch = traffic.scheduled[0]
                        attempts = batch.attempts(args.workers)
                        if len(attempts) <= free_workers:
                            heappop(traffic.scheduled)
                            for calls in attempts:
                                in_flight[pool.submit(send_calls, calls)] = batch
                                traffic.queued_events -= len(calls)
                            continue
                    elif next_shipment <= now:
                        traffic.new_shipment(now)
                        next_shipment = now + 60 / args.shipments_per_minute
                        continue
                    elif next_read <= now:
                        call = traffic.read()
                        next_read = now + 1 / args.reads_per_second
                        in_flight[pool.submit(send_calls, (call,))] = None
                        continue
                    else:
                        wake_at = min(wake_at, next_event, next_shipment, next_read)

                delay = max(0, wake_at - monotonic())
                if in_flight:
                    wait(in_flight, timeout=delay, return_when=FIRST_COMPLETED)
                else:
                    sleep(delay)
        except KeyboardInterrupt:
            print("Stopping traffic and waiting for in-flight requests.", flush=True)

        for future in as_completed(in_flight):
            collect(future)
    report(final=True)


def positive_seconds(value):
    number = float(value)
    if not math.isfinite(number) or number <= 0:
        raise argparse.ArgumentTypeError("must be a positive number")
    return number


def main():
    parser = argparse.ArgumentParser(description="Simulate courier webhooks and Sentinel status and history reads.")
    parser.add_argument("--url", default="http://localhost:18080", help="Sentinel base URL")
    parser.add_argument("--shipments-per-minute", type=positive_seconds, default=12, help="new shipment target rate")
    parser.add_argument("--reads-per-second", type=positive_seconds, default=2, help="status and history read target rate")
    parser.add_argument("--step-seconds", type=positive_seconds, default=4, help="seconds between courier status changes")
    parser.add_argument("--duration", type=positive_seconds, help="seconds to run (default: until stopped)")
    parser.add_argument("--report-every", type=positive_seconds, default=10, help="seconds between summaries")
    parser.add_argument("--timeout", type=positive_seconds, default=5, help="HTTP request timeout in seconds")
    parser.add_argument("--workers", type=int, default=4, help="maximum in-flight HTTP requests")
    parser.add_argument("--seed", type=int, help="seed for random traffic choices")
    parser.add_argument("--verbose", action="store_true", help="print each completed HTTP call")
    args = parser.parse_args()
    try:
        url = urlsplit(args.url)
        if (url.scheme not in ("http", "https") or not url.hostname or url.port == 0
                or url.username or url.password or url.query or url.fragment):
            raise ValueError
    except ValueError:
        parser.error("--url must be an HTTP or HTTPS base URL")
    if args.workers < 1:
        parser.error("--workers must be at least 1")
    simulate(args, url)


if __name__ == "__main__":
    main()
