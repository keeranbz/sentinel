# How Sentinel handles shipment updates

Sentinel gives support teams and tracking tools two views of a shipment. They can see its current status or look back at the events a courier sent.

## What happens when an update arrives

| What the courier sends | What Sentinel does |
| --- | --- |
| An update that becomes the latest event | Saves it and shows its status as the current status. The API calls this `APPLIED`. |
| A late update that happened earlier | Saves it in history. The current status stays the same. The API calls this `STALE`. |
| An update with an event ID Sentinel has already seen | Keeps the original event. It returns the original shipment’s current status and says whether any details changed. The API calls this `DUPLICATE`. |
| An update with missing or invalid details | Rejects it before saving and explains what was wrong. The API calls this `INVALID`. |

Sentinel first compares when each event happened. If two events happened at the same time, the one received later wins. If both times match, Sentinel compares the event IDs as text to pick a consistent winner. That means a late “In transit” update can appear in history without replacing “Delivered.” A later “Returned” update can still change the current status.

History and current status come from the same saved events. History shows the original timestamp text. A retry that changes that text counts as changed, even if the new text represents the same moment. Reordering the fields in a request has no effect.

## Decisions the assignment left open

- **Shipment IDs.** Both lookups include the shipment ID in the API address. Here are the addresses for `carrier-123`.

  - Current status — `/shipments/carrier-123`
  - Event history — `/shipments/carrier-123/events`

  I chose a format that keeps the ID in one part of the API address. A slash in an ID like `carrier/123` would split it into two parts and make the shipment impossible to look up. Use 1 to 128 characters from `A–Z`, `a–z`, `0–9`, `.`, `_`, `~`, or `-`. The IDs `.` and `..` are reserved. Check partner ID formats before connecting a real courier.
- **Unknown shipments.** Both lookups return `404` when a shipment is missing. The assignment specified that response for current status, and both lookups now behave consistently.
- **Invalid retries.** Sentinel checks that a request is valid before looking for a duplicate. Required details must be present, and times must use UTC. A location may be left out. If supplied, it must be text. Sentinel rejects unknown fields.
- **Updates arriving together.** Updates to the same shipment take turns so that each response describes the event that was latest when it was saved. Updates for different shipments can still happen at the same time. An event ID is unique across couriers and shipments, so the first successful save keeps it.

## Limits and next steps

- The local version is designed to run as one copy of Sentinel. If we need multiple copies, they will need a shared database that can coordinate writes across all of them.
- Status lookups count the saved events for the shipment, and history lookups return the whole list. If histories get large, measure lookup times and consider returning history in pages.
- The simulator writes sample shipments into the database it uses. A separate test database keeps long demos away from other shipment data. See the [simulator setup](README.md#keep-sample-shipments-separate).
- The initial build and automated checks used AI assistance and took less than the suggested 3 to 5 hours. That timing covers the build and checks.
