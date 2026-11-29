# Cancellation, handoffs and reliable notification delivery

## Cancellation

POST `/api/v1/lots/{id}/cancel` retains its existing authorization and required reason.
The lot, unfinished executions, station visits and route entries become CANCELLED.
Completed/skipped execution history is preserved. `process_executions.cancelled_at`
records the interruption separately from successful completion. Process/lot duration
reports stop at cancellation and do not count cancelled executions as completed work.

The transaction closes machine usage, trolley assignments and storage occupancy.
Active machines become AVAILABLE; DOWN, MAINTENANCE and INACTIVE states are preserved.
Physical NFC tags remain assigned to their machines/trolleys. A released tagged trolley
can be linked to another lot without tag registration. Repeated cancellation is a no-op.
Cancellation records software state; it does not send a physical machine stop command.

Migration V17 also repairs unfinished execution/machine reservations for existing
cancelled lots. It does not alter completed executions or unassign physical tags.

### Cancellation notifications

Cancellation queues one durable `LOT_CANCELLED` outbox event in the same transaction
as resource release and audit. A rollback produces no cancellation notice. Repeated
cancellation produces no second event. Consolidated migration V17 enforces one event per lot;
it does not broadcast notices for lots cancelled before this feature was installed.

The audience is captured when cancellation occurs:

- Enabled, activated users with an active role, client access and READ permission who
  own the lot/style, previously received a work alert, are assigned to its executed
  or planned executions, or participated in its recorded operations/audit.
- Eligible operators assigned to a visit's corrected station, including off-shift
  operators, receive private durable cleanup notices even without earlier activity.
  This does not broaden process details or ordinary work-alert recipients.
- NW, IT Admin, Production Manager and Top Manager; Supervisors with an active
  dashboard or reports module.
- Station topics for visited/planned stations and stations recorded in previous
  alerts, including former destinations after a correction.

Private recipients' involvement and permissions are checked again during preparation,
delivery and REST reads. Off-shift participants remain eligible for this terminal
cleanup notice. Cancellation history itself cannot establish eligibility or preserve
revoked manager authority. Unrelated users and disabled accounts are excluded.
The authenticated recipient can read their own history on PC or PAD with READ access.

The minimal notice contains the lot identity, CANCELLED status/version, cancellation
time, reason, actor ID and `removeFromActiveWork=true`. It contains no execution or
route details and no audience lists. Each affected station receives the same notice
with its own `destinationStationId`. Clients should remove that lot from active and
incoming views, retain the notice in history, and deduplicate by `eventId`. The API
provides this signal; the client must handle it to update its displayed cards.

Pending work alerts are discarded by cancellation. Cancellation delivery is a
separate terminal event and remains eligible despite the CANCELLED lot status.
It uses the same durable history, retry, failure inspection and audited requeue
mechanism described below. Persisted records are deduplicated; network delivery
remains at least once. History details are redacted if recipient authority is revoked.
Search, totals and pagination use an authorized SQL projection before returning rows;
hidden cancellation reasons and actor IDs cannot be inferred through search matches.

## Immediate next work only

For A1 → A2 at station A, B1 → B2 at station B, then C1 at station C:

| Resolution | New work alert |
| --- | --- |
| A1 completed/skipped | A2 assigned operators |
| A2 completed/skipped | B1 assigned operators; station B |
| B1 completed/skipped | B2 assigned operators |
| B2 completed/skipped | C1 assigned operators; station C |
| Final execution completed | No subsequent work alert |

`WORK_READY` is persisted atomically when an execution is resolved. A station handoff
has `readyForHandoff=true`, `incoming=false`; it does not dispatch, receive or start
the lot. Dispatch generates `INCOMING_LOT` with `incoming=true`. Both carry the target
`visitId`, `executionId`, `processId`, `executionVersion`, `eventId` and `eventType`.

Only currently assigned, on-shift, enabled users with active roles/processes/stations
receive private alerts. Station topics contain the immediate target execution for
that station. They do not receive another station's executions or future route details.
`processExecutions` contains only the target execution. Route-wide next-process fields
are no longer included in notification payloads; dashboard/route APIs remain separate.

REST notification history retains its original execution and visit. It never becomes
a later station's current work. The lot status remains current for exact-status filters.
Legacy notifications without a reliable execution identity are returned without
execution details. Off-shift users may still read their authorized notification history.

History is current only while its original event phase and station/visit/execution
binding remain eligible. After receipt, an old incoming notice has `historical=true`,
`incoming=false` and `readyForHandoff=false`. The same applies to a ready-for-handoff
notice once dispatch advances the lot. A live projection cannot restore obsolete flags.
History reads use one repeatable database snapshot for consistent counts and payloads.

Unstarted route revisions may replace visits and executions. Migration V17 creates
delivery references with `ON DELETE SET NULL`, preserving the original JSON snapshot and
delivery audit timestamps. Pending alerts for replaced executions are discarded on
attempt. Authorized REST readers can read the original execution snapshot even after
the execution row is gone; current assignment/global-role checks still apply.

`STYLE_ROUTE_CHANGED` preserves `styleRevisionId` and the revision `reason`, separately
from `currentProcessReason`. Only these event-specific fields are copied from the source;
route-wide next-process fields are never merged. Revision details are persisted by
the application when it prepares the event and retained in its history snapshot.

Recipients and work eligibility are checked again before sending. Cancelled lots,
advanced handoffs, resolved/replaced executions and removed assignments discard delayed
alerts. A ready-for-handoff alert is obsolete once the lot has been dispatched onward.

Wrong-station overrides lock the lot and visit in the same transaction as pending-alert
invalidation and audit. The corrected station receives a fresh update (and an incoming
notice when the current lot is dispatched). Repeating the same correction is a no-op.
Delivery checks the original station, visit, execution and process binding, and verifies
that the station topic matches the payload destination immediately before transmission.
An old station delivery is discarded rather than redirected on its original channel.

## Durable delivery and recovery

The scheduler prepares each outbox event in an independent transaction. Notification
rows and `notification_deliveries` commit before WebSocket transmission begins.
Unique event/recipient and event/channel keys prevent duplicate persisted records.
Each transport attempt runs independently; one failure cannot roll back another event.

Failed attempts use capped exponential backoff. Defaults: five attempts, initial delay
five seconds, maximum delay five minutes. Configure `NOTIFICATION_MAX_ATTEMPTS`,
`NOTIFICATION_INITIAL_RETRY_DELAY` and `NOTIFICATION_MAX_RETRY_DELAY`. Exhausted items
retain `failed_at`, `attempt_count` and `last_error`, and no longer block due work.

NW and IT Admin can inspect and retry failures:

```
GET  /api/v1/notification-delivery/OUTBOX/failures?page=0&size=20
GET  /api/v1/notification-delivery/DELIVERY/failures?page=0&size=20
POST /api/v1/notification-delivery/OUTBOX/{id}/retry
POST /api/v1/notification-delivery/DELIVERY/{id}/retry
{"reason":"Configuration repaired"}
```

Retry resets the attempt schedule and is audited. Only failed items can be requeued;
work/recipient eligibility still applies. Endpoints do not expose payloads in failure
listings. Transport delivery means accepted by the server's broker, not acknowledged
by a phone. REST history is durable even when a client is disconnected. Push attempts
are at least once: clients should deduplicate using `eventId`; exactly-once network
delivery is not claimed.

## BDD validation

Executable Given/When/Then JUnit scenarios cover cancellation/resource reuse, preserved
tags/history, immediate process and station handoffs, pre-dispatch readiness, exclusion
of previous/later stations, stale/cancelled alerts, poison-event starvation, capped
retries, audited recovery and durable notification deduplication after transport failure.
Cancellation fanout scenarios cover owners/managers/participants, upcoming station
cleanup, minimal payloads, repeated requests, access revocation and cancellation retries.
Run `mvnw.cmd verify`; PostgreSQL integration tests use isolated Testcontainers databases.
