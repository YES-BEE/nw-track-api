# Live notification payload

GET /api/v1/notifications, the user queue /user/queue/events, and authorized
station topics /topic/stations/{stationId} use the immediate eligible execution.
`LOT_CANCELLED` is a terminal cleanup notice with the minimal payload below.
REST history keeps its original station/visit/execution identity; its lot status
remains current. See [cancellation, handoff and delivery rules](CANCELLATION_AND_NOTIFICATION_DELIVERY.md).

## Lot cancellation

`LOT_CANCELLED` reaches authorized involved users, owners/managers and affected
station topics. It does not use the immediate execution projection. Example:

```json
{
  "eventId": "cancellation-event-uuid",
  "eventType": "LOT_CANCELLED",
  "lotId": "lot-uuid",
  "lotNumber": "LOT-001",
  "lotStatus": "CANCELLED",
  "version": 4,
  "cancelledAt": "2026-11-29T10:40:00Z",
  "reason": "Customer cancelled production",
  "actorId": "user-uuid",
  "removeFromActiveWork": true,
  "incoming": false,
  "readyForHandoff": false
}
```

Station delivery also includes its own `destinationStationId`. No `processExecutions`,
current/next process details or audience lists are included. Clients remove the lot
from active/incoming views and deduplicate using `eventId`. REST history supports
`status=CANCELLED`; a recipient who loses authority gets only event/lot identity,
`removeFromActiveWork=true` and `detailsUnavailable=true`, without the reason/actor.
Search and pagination operate on that redacted projection, so hidden fields cannot
match a search or affect its result count. Corrected-station operators receive private
history for offline catch-up, subject to current assignment and permission checks.
See the linked cancellation rules for exact recipient and retry behavior.

## Executions

Live processExecutions contains only the immediate target execution at the destination
station. It does not contain later subprocesses or another station's work. History
may show the original execution after it completes. Missing/revoked lists are empty.

`historical` reflects the original event's phase as well as its destination binding.
Received lots no longer expose an active `incoming` flag; dispatched handoffs no longer
expose an active `readyForHandoff` flag. Replaced executions retain authorized snapshot
history without being refreshed from the new route. `STYLE_ROUTE_CHANGED` includes
`styleRevisionId` and `reason`; these are distinct from the process's own reason.

```json
{
  "id": "execution-uuid",
  "process_id": "process-uuid",
  "code": "P-001",
  "name": "Washing",
  "quality": false,
  "nfc_mode": "DEVICES",
  "sequence_no": 1,
  "status": "PENDING",
  "started_at": null,
  "completed_at": null,
  "reason": null,
  "version": 0
}
```

REST responses, saved incoming notifications and user events restrict execution
lists to the recipient's assigned active processes/stations. Off-shift assignments
remain readable; action checks still require the existing operational eligibility.
Administrative roles retain authorized history access. Delivery requires an active,
on-shift assignment to the immediate target process. Station topics contain that
station's target execution. Notifications omit route-wide next-process/next-step
summaries; use authorized dashboard and route APIs for route-wide views.

## Process summaries and active machine

Notification currentProcessNfcMode, currentProcessQuality and currentProcessReason
describe the immediate target. The route-wide shared projection still supplies
current/next metadata to authorized dashboard/route queries. NFC mode is PROCESS
or DEVICES. Incoming-lot SQL responses use equivalent snake_case names.

currentMachineId and currentMachineName identify the active machine usage for the
current process while currentLocationType is PROCESS_AREA. Values survive pause
and resume, follow replacement, and become null after usage ends or movement
away. Machine replacement increments the lot version to queue LOT_UPDATED even
if process status is unchanged. Before Start, use machine_name from NFC resolve
to identify the scanned device.

## Storage labels

storageUnitName, storageUnitCode, storageAreaName and storageAreaCode are queried
live from the current storage location and its area. An inactive referenced unit
still supplies its labels. All four keys are explicitly null outside STORAGE,
overwriting stale saved values. Clients can display them without per-card lookups.

## Compatibility and filters

Summary fields use camelCase; processExecutions entries use snake_case. Existing
pagination remains. Consumers must handle nullable values and empty arrays, and
must not depend on route-wide next-process fields in notifications. Non-lot
notifications retain their original fields and add eventId/eventType for deduplication.

See [exact status filtering](LOT_STATUS_FILTERS.md) and
[trolley replacement and Start placement](TROLLEY_REASSIGNMENT.md).
