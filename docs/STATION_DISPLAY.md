# Station display API

These read-only endpoints support the Station screen's header, incoming/current/
ready columns and attention banner. They do not replace the existing factory
display APIs or `GET /api/v1/displays/stations/{id}`.

## Access and scope

Use an authenticated account with existing Dashboard access on PC (or REPORTS
permission on PAD). Existing analytics Station, lot and style visibility applies
to every card, total and alert. There is no anonymous display credential or new
permission. Unknown Stations/styles return 404; denied Stations return 403.

Omit `styleId` to include all visible styles, or pass a Style Management UUID.
`scope.styleNumber` and `scope.productReference` both use the Style Management
style number. There is no new product master, inferred product description, kg
conversion, or assumed PCS unit. Quantities use the existing lot quantity field.
Metrics are all-time for the current effective lot routes, not daily/shift targets.

## Overview

```http
GET /api/v1/displays/stations/{stationId}/overview?styleId={styleId}
Authorization: Bearer <accessToken>
```

Response sections:

| Section | Fields / purpose |
| --- | --- |
| `station` | `id`, `code`, `name` |
| `scope` | `styleId`, `styleNumber`, `productReference`, `label`; null style fields and label `All styles` without a filter |
| `summary` | Quantity totals and lot counts described below |
| `alerts` | Full `delayedLotCount`, at most 10 `delayedLots`, `truncated` |
| `queues.incoming` | First page of INCOMING, size 4 |
| `queues.current` | First page of CURRENT, size 4 |
| `queues.readyToDispatch` | First page of READY_TO_DISPATCH, size 4 |
| `snapshotAt` | Database transaction timestamp, with offset |
| `refreshIntervalSeconds` | 5; recommended polling interval |

The summary, alerts and all three initial pages are read in one repeatable-read
transaction. Paging/search parameters do not affect the overview. Each subsequent
queue request has its own consistent snapshot; a live queue can change between
polls. Twelve-second visual page rotation is a client behavior, independent of
the five-second refresh suggestion. No new push subscription is introduced.

### Quantity rules

Each non-cancelled lot contributes once per Station if it has effective process
work there. Combine effective executions across route revisions; ignore processes
marked `Superseded by Manager route revision: ...`. A completely superseded Station
with no retained work contributes nothing. Prior completed work remains eligible.

| Summary field | Rule |
| --- | --- |
| `targetQuantity` | Sum of known eligible lot quantities |
| `completedQuantity` | Quantity of lots with all effective Station processes COMPLETED and none SKIPPED |
| `skippedQuantity` | Quantity of resolved lots with any genuine SKIPPED Station process; count the whole lot once, never per process |
| `pendingQuantity` | Quantity with any unfinished effective Station process; target minus completed minus skipped |
| `unknownQuantityLotCount` | Eligible lots whose quantity is null; they remain in queues/counts but contribute no numeric quantity |
| `inProcessLotCount` | CURRENT lots whose selected process is IN_PROGRESS and whose physical location is not STORAGE |
| `delayedLotCount` | Delayed CURRENT lots, using the timing rules below |

Completed credit remains after the lot leaves the Station or completes its entire
route. Pending includes upstream lots, incoming lots, waiting/stored lots and
unfinished work at this Station. A mixed completed/skipped lot is reported in
skipped quantity only after all Station work is resolved; until then it is pending.
With unknown quantities, totals cover known quantities only; display the unknown
count so users do not interpret them as complete production totals.

## Independent queue pagination

```http
GET /api/v1/displays/stations/{stationId}/lots?queue=INCOMING&page=0&size=4
GET /api/v1/displays/stations/{stationId}/lots?queue=CURRENT&page=0&size=4
GET /api/v1/displays/stations/{stationId}/lots?queue=READY_TO_DISPATCH&page=0&size=4
GET /api/v1/displays/stations/{stationId}/lots?queue=CURRENT&delayed=true&page=0&size=4&styleId={styleId}
```

`queue` is required and case sensitive. `page` starts at 0 (default 0); `size`
defaults to 20, range 1–100. Optional `search` is a literal, case-insensitive
substring of lot/style numbers, max 200 characters. Malformed filters return 400.
`totalElements` covers the full matching queue, never just the visible page.
Empty/out-of-range pages return an empty items array and the full matching count.

```json
{
  "items": [],
  "page": 0,
  "size": 4,
  "totalElements": 0
}
```

| Queue | Eligibility |
| --- | --- |
| INCOMING | Current route visit at this Station is DISPATCHED, awaiting receipt |
| CURRENT | Current visit is received/active with unfinished effective Station work |
| READY_TO_DISPATCH | Current received/active/ready visit has all effective Station work resolved |

Completed/cancelled lots and old route visits never appear in a queue. A lot can
appear in at most one queue at a Station. Resolved skipped work can be ready for
dispatch while its `stationOutcome` is SKIPPED. `delayed=true` only matches delayed
CURRENT work; other queues return zero matches. Default order uses dispatch/
receipt/creation time, then UUID. Delayed drill-down prioritizes largest delay,
then the same stable tie-breakers.

### Card fields

Each item includes `lotId`, `visitId`, `lotNumber`, `styleId`, `styleNumber`,
nullable `quantity`, `lotStatus`, `queue`, `workStatus`, `stationOutcome`,
`location`, `process`, `activeMachines`, `previousStation`, `nextStation`,
`timing` and nullable `etaAt`.

- `workStatus` is IN_TRANSIT, WAITING, IN_PROGRESS, PAUSED, BLOCKED, STORED or
  READY_TO_DISPATCH. Stored physical location takes precedence.
- `stationOutcome` is PENDING, COMPLETED or SKIPPED for the whole Station's work.
- `location` contains `type`, `id`, `code`, `name`. STORAGE shows the actual
  standalone Storage Unit code, never a Station pretending to be the location.
  Unit ownership/mapping is not introduced.
- Unfinished stored lots stay CURRENT. Resolved stored lots stay READY_TO_DISPATCH.
- `process` contains `executionId`, `processId`, `code`, `name`, `status`. Select
  running, paused, blocked, then earliest pending work; resolved visits show the
  last process. `activeMachines` lists `{id,name}` for currently open usage at the
  process area; completed/replaced usage and machines for stored lots are excluded.
- Previous/next Station references are per lot's effective route, not global screen
  assumptions. Missing neighbors are null. `etaAt` is null because the transport
  provider currently supplies no reliable arrival estimate.

## Timing and attention banner

`timing` contains:

| Field | Meaning |
| --- | --- |
| `plannedDurationSeconds` | Selected process's target captured when its execution was created; null if no target existed |
| `activeElapsedSeconds` | Sum of IN_PROGRESS intervals through the snapshot/completion time; excludes PAUSED, BLOCKED and PENDING intervals; null before first start |
| `delaySeconds` | Max(active elapsed − planned, 0), or null when timing/target is unavailable |
| `elapsedPlannedPercent` | Active elapsed / planned × 100, two decimals; may exceed 100; not measured work completion |
| `waitingSeconds` | Time since dispatch for incoming, receipt/previous process completion for unstarted waiting, current pause/block event, storage placement, or Station work resolution for ready; null if unavailable/not waiting |

An alert is a CURRENT lot whose selected unfinished process is running/paused/
blocked and has positive delay. Waiting without a started target is not fabricated
as a processing delay. Paused/blocked elapsed time freezes until work resumes.
The overview alert list is sorted by delay descending, then lot number and UUID.
It contains `{lotId,lotNumber,delaySeconds}`; render minutes client-side. The full
count includes all matching delayed lots even when only 10 details are returned.

## Migration and verification

V20 adds process execution target snapshots and timeline/Station lookup indexes.
Existing executions are backfilled from their current process configuration; old
configuration changes cannot be reconstructed. New execution targets remain stable
when a process is reconfigured. No database reset is required.

BDD integration coverage uses real PostgreSQL for queues, quantity accounting,
unknown quantities, cancellations, mixed skips, onward dispatch, route revisions,
paused timing, storage locations, pagination, alert caps, authorization and target
snapshots. Existing display clients and contracts remain supported.
