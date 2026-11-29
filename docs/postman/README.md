# NW Track frontend handoff

Updated **29 November 2026** against the current API implementation. This file is the
frontend team's starting integration contract. It covers desktop and PAD behavior,
the manual Postman collection, and the cancellation/handoff changes in the consolidated
V17 workflow release and V18 migration compatibility fix. Existing API paths are retained. Backend deployment and frontend event
handling are both required before the new behavior is visible to application users.

## Current release: implement these integrations

| Frontend area | Required change |
|---|---|
| Lot Management | Cancel with a reason; refresh the returned lot and resource lists. Support exact status filters. |
| Incoming/work cards | Distinguish work readiness from dispatched incoming lots. Bind cards to the original execution and station. |
| Notifications | Handle minimal `LOT_CANCELLED` notices, duplicate events, stale history and reconnect catch-up. |
| Trolley mapping | Allow Style Configurator replacement before first station acceptance; refresh instead of dispatching again. |
| Process Start | Retrieve from storage first; successful Start places the lot in its process area and releases its trolley. |
| Station corrections | Remove stale cards at the previous destination and reload the corrected station's incoming work. |
| Admin support | NW/IT Admin can inspect and requeue failed notification preparation or delivery. |

The rest of this section specifies the changed contract in full. The configuration
and manual request instructions later in this file remain applicable.

### Connection, identity and response conventions

- Configure one `baseUrl`, for example `http://<server-IP>`, without `/api/v1` or a
  trailing slash. The endpoint paths below already include `/api/v1`.
- Send `Authorization: Bearer <accessToken>` for protected REST calls and
  `Content-Type: application/json` for JSON commands. Use `clientType: "PC"` for the
  browser portal and `"PAD"` for the operator application when logging in.
- After login, GET `/api/v1/auth/me`. Use `modules` for desktop screen visibility,
  `permissions` for actions, `processAssignments` for scope/shift, and
  `must_change_password` for initial-password routing. Server checks remain authoritative.
- Collections return `{items, page, size, totalElements}`. `page` is zero-based,
  default `0`; `size` defaults to `20` and accepts `1..100`. `search` is an optional,
  case-insensitive literal substring of the endpoint's searchable projection,
  maximum 200 characters. Reset `page` to zero when filters/search change.
- Commands use camelCase. Lot REST rows use `id`, `status`, `lot_number`,
  `trolley_id`, etc. Incoming REST rows use `visit_id`, `lot_id`, `lot_status`,
  `destination_station_id`, etc. Notification payloads use camelCase; entries inside
  `processExecutions` use snake_case. Normalize these at the API adapter boundary.
- IDs are server UUIDs. `lotNumber`/`lot_number` is a display value, never a UUID.
  Do not generate lot IDs/numbers in the UI. Quantities, trolley IDs, machine IDs
  and location fields can be null; null quantity means unspecified, not zero.
- Normalize timestamps when reading notifications: saved JSON timestamps may be
  epoch milliseconds, while API date fields may be ISO-8601 strings. Use an instant
  internally and render in the configured factory timezone. Do not assume device time
  is authoritative for workflow completion or cancellation.

### Lot cancellation: request, result and UI behavior

```http
POST /api/v1/lots/{lotId}/cancel
Content-Type: application/json

{"reason":"Customer cancelled production"}
```

The reason is required, non-blank and at most 500 characters. The actor comes from
the authenticated user; do not send an actor ID. PC callers need Lot Management
access; ownership restrictions continue to apply. Style Configurator can cancel only
lots belonging to its own styles. Operational PAD permissions/channel restrictions
continue to apply; receiving a notice does not grant cancellation authority.

Success is HTTP 200 with the updated lot REST row, the same shape as GET
`/api/v1/lots/{lotId}`. Relevant response fields are `id`, `status: "CANCELLED"`,
`current_location_type: "CANCELLED"`, `current_location_id: null`, `trolley_id: null`,
`trolley_code: null` and incremented `version`. This response does not add the
notification-only `reason`, `actorId` or `cancelledAt` fields.

The transaction cancels unfinished executions/visits/routes, closes active machine
usage, releases trolley assignments and storage occupancy, and queues one cancellation
event. Successful completed/skipped execution history is retained. Interrupted work
does not acquire a successful `completed_at`. Machines are available for reuse unless
inactive, down or under maintenance. Physical NFC tags stay attached to their assets;
the reservations are released. This operation does not issue a physical machine stop.

After a successful response, remove the lot from active/incoming work immediately,
disable production/mapping actions on its detail screen, refresh the selected list's
counts and refresh machine/trolley/storage availability if displayed. Retain the lot
and its audit/history on cancelled/history screens. COMPLETED lots return HTTP 409
with `COMPLETED_LOT_IMMUTABLE`. Repeating cancellation is a successful no-op with no
second cancellation event. Other terminals/people learn about it through the event
or private REST notification history described next.

### Cancellation notice: minimal terminal payload

`LOT_CANCELLED` is a separate event type. Do not parse it as a work card or require
an execution/process/visit object. Example payload (UUIDs and dates are illustrative):

```json
{
  "eventId": "9dc5cfa2-0767-4d48-9dbd-a9c96f878d6c",
  "eventType": "LOT_CANCELLED",
  "lotId": "4fddf186-8a63-4c6c-a639-7cc516bbcc64",
  "lotNumber": "LOT-DEMO-001",
  "lotStatus": "CANCELLED",
  "version": 8,
  "cancelledAt": "2026-11-29T05:10:00Z",
  "reason": "Customer cancelled production",
  "actorId": "f65803c9-dbc6-4fd0-ade0-cb59098c1b8a",
  "removeFromActiveWork": true,
  "incoming": false,
  "readyForHandoff": false
}
```

Station-topic delivery adds that channel's `destinationStationId`. Private delivery
has no required destination station. No `processExecutions`, current/next process
details or recipient/station audience lists are included. Actor display name is not
part of this contract; `actorId` is the supplied identity.

Cancellation recipients are captured at cancellation: eligible enabled/activated
owners, prior alert recipients, assigned execution operators and recorded participants;
NW, IT Admin, Production Manager, Top Manager and Supervisors with an active dashboard
or reports module;
and operators assigned to a corrected visit's station. Off-shift operators can receive
terminal cleanup notices. Affected visited/planned/previously alerted station topics
also receive cleanup. Unrelated users and disabled accounts are excluded. Private
eligibility is checked again before preparation, sending and history reads.

Handle `removeFromActiveWork=true` by removing `lotId` from active/incoming/local work
queues and clearing its action state, even if the notification has no other details.
Store a terminal marker/version so an older in-flight work alert cannot put it back.
Do not replace a full lot entity with this minimal object. Keep cancellation history
separately. A user may receive this cleanup after losing full lot-detail access;
GET `/lots/{id}` can consequently return 403. Cleanup by `lotId` still applies.

If a recipient loses authority, history exposes only the safe cleanup form:

```json
{
  "eventId": "9dc5cfa2-0767-4d48-9dbd-a9c96f878d6c",
  "eventType": "LOT_CANCELLED",
  "lotId": "4fddf186-8a63-4c6c-a639-7cc516bbcc64",
  "removeFromActiveWork": true,
  "detailsUnavailable": true
}
```

In that case, hide the reason/actor/date presentation and clear any previously cached
sensitive notice details. Hidden reason/actor fields cannot match `search` or affect
search counts/pagination. Do not assume `lotStatus`, `version` or full details exist
in the redacted form. The cancellation notice itself does not retain revoked access.

### Work readiness, incoming work and history

| Event | Meaning | Frontend handling |
|---|---|---|
| `WORK_READY`, `readyForHandoff=false` | Next subprocess at the same station is pending. | Refresh that execution's work; do not create an incoming transport card. |
| `WORK_READY`, `readyForHandoff=true` | Next station's first subprocess is pending; current lot is ready to dispatch. | Show readiness only. The lot has not been dispatched/received/started. |
| `INCOMING_LOT`, `incoming=true` | The lot was dispatched to the destination visit. | Refresh the destination station's incoming list; allow authorized receipt. |
| `LOT_UPDATED` | A relevant lot update, such as process state or machine/trolley change. | Refresh affected authorized views; it is not itself a receive/start command. |
| `STYLE_ROUTE_CHANGED` | Route revision affecting the original event target. | Refresh route/work views. Display `styleRevisionId` and revision `reason` where authorized. |
| `LOT_CANCELLED` | Terminal cleanup. | Remove the lot from active work; retain minimal notification history. |

For station A processes A1/A2 followed by station B processes B1/B2: completing A1
alerts A2; completing A2 alerts B1/station B readiness; dispatching alerts B incoming;
completing B1 alerts B2. Later processes/stations and previous stations do not receive
each other's execution details. Final completion has no subsequent work alert.

Work event identity includes `eventId`, `eventType`, `lotId`, `destinationStationId`,
`visitId`, `executionId`, `processId` and `executionVersion`. It also carries the lot's
`version` and `lotStatus`. `processExecutions` contains only the immediate eligible
execution. Its entries include `id`, `process_id`, `code`, `name`, `nfc_mode`, `quality`,
`sequence_no`, `status`, `started_at`, `completed_at`, `cancelled_at`, `reason`, `version`.
Use `currentProcessNfcMode`, `currentProcessQuality`, `currentProcessReason` for its
summary. `STYLE_ROUTE_CHANGED.reason` is the revision reason, distinct from the
process reason. Do not depend on `nextProcess*`/`nextStep*` fields in notifications.
Route-wide data belongs to authorized dashboard/route APIs.

`currentMachineId`/`currentMachineName` identify active usage while the lot is in a
process area. They survive pause/resume, change on replacement and clear when usage
ends. `storageUnitName`, `storageUnitCode`, `storageAreaName`, `storageAreaCode` describe
the current storage location and become explicitly null outside storage. Apply null
updates to clear old labels; do not leave stale values on cards.

REST history retains the original station/visit/execution. `historical=true` means it
is no longer current actionable work. After receipt, an old incoming notice has
`incoming=false`; after dispatch, the previous readiness notice has
`readyForHandoff=false`. Resolved/replaced execution alerts are historical, and
execution details may be empty after access changes. Route revisions can replace
database visits/executions while retaining authorized saved notification snapshots.
Never turn an old notice into the new route's active card. Pending alerts bound to a
replaced/corrected target are discarded rather than redirected to the old station.

### Notification retrieval, transport and reconnect

```http
GET /api/v1/notifications?page=0&size=20
GET /api/v1/notifications?status=CANCELLED&search=LOT-DEMO&page=0&size=20
```

The response is `{items, page, size, totalElements}`. Each row contains `id`,
`event_type`, `payload`, `created_at`, `delivered_at`. The REST notification row `id`
differs from `payload.eventId`; use the latter for transport deduplication. Results
belong only to the authenticated recipient, on PC or PAD with READ access. There is
no API here to retrieve another user's inbox or mark a notice read. `delivered_at`
means transport acceptance by the server broker, not user read/phone acknowledgement.

Native clients supporting a Bearer HTTP upgrade header can connect STOMP to
`ws://<server-IP>/ws` (or `wss://` for HTTPS) and subscribe to `/user/queue/events`
and authorized `/topic/stations/{stationId}` channels. Authorization belongs in the
HTTP handshake. A STOMP CONNECT header alone does not replace it. Client SEND
commands are rejected. Do not assume SockJS, token-in-URL or cookie authentication.
Standard browser WebSocket cannot set the upgrade Authorization header; use scoped
REST polling for the browser portal with this backend. No browser WebSocket token
bridge is implemented. Configure approved browser origins on the API server.

For browser polling and native reconnect: refresh authorized lot/incoming lists and
fetch the first notification page, then further pages as needed to catch up. Poll
current work and cancellation/history separately when an active status filter is
selected: a DISPATCHED-only notification query cannot return a newly CANCELLED lot.
Do not rely on an in-memory station topic as durable offline history; corrected-station
operators now have private cancellation history for this purpose. No event cursor,
read receipt or exactly-once network delivery is promised by these endpoints.

Notification history and transport intents are durable before sending. Both direct
and station subscriptions may carry the same event. Make UI effects idempotent by
`eventId`; terminal cleanup must remain safe on repetition. Ignore old versions for
active-card state and re-fetch authoritative collections after workflow changes.
Do not use readiness/incoming flags alone to authorize commands. Refresh on reconnect,
role/assignment changes and 409 responses; clear account-scoped caches on logout.

### Exact status filters

Supported on GET `/api/v1/lots`, `/api/v1/styles/{styleId}/lots` and
`/api/v1/notifications`:

```http
GET /api/v1/lots?status=READY,DISPATCHED&page=0&size=20
GET /api/v1/styles/{styleId}/lots?status=IN_PROCESS&status=IN_STORAGE
GET /api/v1/notifications?status=CANCELLED&page=0&size=20
```

Accepted case-sensitive values are `READY`, `DISPATCHED`, `AT_STATION`, `IN_PROCESS`,
`IN_STORAGE`, `AT_QC`, `READY_FOR_DISPATCH`, `COMPLETED`, `CANCELLED`. `DRAFT` is a
style status, not a supported lot filter. A supported filter does not imply every
status is produced by the normal workflow. Multiple statuses combine with OR;
authorization, status and search combine with AND before counts/pagination.

Trim surrounding whitespace; duplicates are accepted and deduplicated. Blank values,
empty comma-separated elements, lowercase and unknown values return HTTP 400
`INVALID_ARGUMENT`. Omit an unused filter entirely; do not send `status=`. Notification
status filters use the associated lot's current status, not event type or saved
status. Non-lot/orphan notices do not match a requested status.

### Trolley replacement, receipt and Start

Prefer PUT from the desktop lot-mapping screen:

```http
PUT /api/v1/lots/{lotId}/trolley
Content-Type: application/json

{"trolleyId":"<replacement trolley UUID>"}
```

PUT returns the updated lot row. The existing POST `/api/v1/lots/{lotId}/trolley-link`
accepts the same body but returns NFC/trolley information; it is not the same response
shape. For a Style Configurator's initial link of an owned READY lot, linking also
dispatches the lot. The existing operational flow links and dispatches separately.

Style Configurator can replace the trolley of an owned DISPATCHED lot only before
the first station acceptance: the current visit is dispatched/unreceived, no visit
has been accepted, exactly one active assignment exists and the replacement is active
and free. Re-selecting the same trolley is a no-op. The previous trolley is released;
dispatch time/visit/history remain unchanged. Do not call dispatch again after this
replacement. Refresh the lot/incoming views and availability. Standalone unlinking
while dispatched and replacement after receipt are blocked. A concurrent receipt can
win the race; handle the resulting 409 by refreshing rather than forcing replacement.

Station receipt uses POST `/api/v1/station-visits/{visitId}/receive-and-place` with
either `{"destinationType":"PROCESS_AREA","processExecutionId":"<UUID>"}` or
`{"destinationType":"STORAGE","storageLocationId":"<unit UUID>"}`. Receipt releases
the trolley. Storage must belong to that receiving station; process execution must
belong to the visit. Get authorized execution IDs from
`/api/v1/station-visits/{visitId}/processes`, not from display positions or process IDs.

Start is POST `/api/v1/process-executions/{executionId}/start`. PROCESS mode sends
`{"processNfcUid":"<UID>"}`; DEVICES mode sends
`{"machineNfcUids":["<one device UID>"]}`. Start from storage returns 409
`STORAGE_RETRIEVAL_REQUIRED`. First POST
`/api/v1/storage-locations/{storageUnitId}/retrieve` with
`{"lotId":"<UUID>","trolleyId":"<free trolley UUID>"}`, then Start with the scan.
Successful Start sets IN_PROCESS, places the lot in PROCESS_AREA and releases its
active trolley atomically. It does not create a second receipt.

### Station correction

POST `/api/v1/station-visits/{visitId}/wrong-station-override` with
`{"actualStationId":"<correct station UUID>","reason":"Approved correction"}`.
Existing OVERRIDE/channel/assignment rules apply. Response fields are `id`, `lot_id`,
`station_id`, `status`, `version`. Repeating the same station is a no-op.

The old pending destination alerts are invalidated and the corrected station gets
fresh eligible updates (including incoming when the lot is currently dispatched).
Refresh old and new station lists; do not republish/redirect an old alert locally.
The correction does not grant operators access to processes outside their assignments.
If cancelled later, eligible corrected-station operators receive private durable
minimal cleanup notices even without a previous private alert or recorded action.

### Pause/resume timing for process screens

Pause changes execution status to PAUSED and writes a state event; it retains the
initial `started_at` and active machine reservation. Resume writes another state
event and returns to IN_PROGRESS without resetting `started_at`. The lot can still
have status IN_PROCESS while its execution is PAUSED; do not infer process pause from
lot status. Completion closes usage; cancellation closes unfinished usage separately.

Current elapsed/report duration includes paused time. For start 10:00, pause 10:10,
resume 10:30, complete 10:40, elapsed duration is **40 minutes**. The 20-minute pause
can be derived from state-event timestamps (10:30 minus 10:10); it is not subtracted
from the reported elapsed duration or exposed as a separate aggregate in the updated
notification contract. Label a UI timer as elapsed time and keep that elapsed value
advancing during pause; show PAUSED as a status. Do not present a stopped timer as the
backend's reported duration. Process reporting ends at completion/cancellation or the
report snapshot for unfinished work; cancelled work is excluded from successful counts.

### Notification failures and administrator recovery

Folder **23 Notification delivery recovery** contains the manual requests. Only NW
and IT Admin may use this API; hide its support controls from other roles.

| Command | Request/response |
|---|---|
| GET `/api/v1/notification-delivery/{queue}/failures?page=0&size=20` | Page of `id`, `event_type`, `attempt_count`, `last_error`, `failed_at`; no payloads/audience details. |
| POST `/api/v1/notification-delivery/{queue}/{id}/retry` | Body `{"reason":"Configuration repaired"}`; HTTP 200 `{"id":"<UUID>","status":"QUEUED"}`. |

`queue` is uppercase `OUTBOX` (preparation) or `DELIVERY` (WebSocket transport).
The two collection requests default to literal OUTBOX; replace that path segment
with DELIVERY for transport failures. Copy an item's `id` to `failedNotificationId`.
The retry reason is required, non-blank and at most 500 characters. Only failed items
can be requeued; otherwise 409 `NOTIFICATION_NOT_FAILED`. QUEUED does not mean received
by a device. Default retries are five attempts with exponential delays starting at
five seconds and capped at five minutes; installation settings can override them.
Exhausted items do not block other work. Eligibility is rechecked even on manual retry.

### Errors and frontend acceptance checks

Commands can return problem-detail JSON with `status`, `title`, `detail`, and `code`;
validation can add `fieldErrors`. Parse error JSON defensively: gateway/security
responses can differ. Refresh authentication once on 401. On 403, show the denied
scope/channel and refresh identity/assignments; on 400, correct input; on 409, refresh
workflow state before offering another action. Do not blindly replay commands.

Important conflict codes include `COMPLETED_LOT_IMMUTABLE`, `TROLLEY_MAPPING_NOT_ALLOWED`,
`TROLLEY_REASSIGNMENT_NOT_ALLOWED`, `TROLLEY_OCCUPIED`, `TROLLEY_INACTIVE`,
`NO_ACTIVE_TROLLEY`, `STORAGE_RETRIEVAL_REQUIRED`, `PROCESS_NOT_AT_STATION`,
`PROCESS_ORDER_VIOLATION`, `PROCESS_TRANSITION_INVALID`, `NOTIFICATION_NOT_FAILED`.

Before frontend sign-off, demonstrate all of these with scoped users:

1. Cancel running/paused/stored lots: active cards disappear, availability refreshes,
   physical tags remain attached, completed history remains, duplicate cancel is safe.
2. Cancel while another device is offline; reconnect/poll private history and remove
   the lot. Demonstrate this for an operator at a corrected destination station too.
3. Repeat a cancellation event through private and station delivery; show one history
   action and no resurrected card after an older work event.
4. Revoke a manager's scope: only redacted cleanup remains; reason/actor search returns
   no hidden match/count and the cached sensitive details are cleared.
5. Walk A1 -> A2 -> B1 -> B2: only the immediate target is shown; readiness does not
   become incoming until dispatch. Receipt/dispatch turns old phase alerts historical.
6. Replace an initial dispatched trolley, retry the same selection, then race receipt;
   there is no second dispatch and a state conflict refreshes correctly.
7. Retrieve a stored lot before Start; demonstrate failed Start has no partial machine
   reservation/placement/trolley change. Pause/resume keeps the elapsed timer semantics.
8. Combine status/search/pagination, including CANCELLED and invalid/empty statuses;
   counts match the filtered current lot statuses and the user's visible scope.
9. Revise an unstarted route repeatedly and correct a station: old execution history
   remains historical, revision reason is retained, and old channels get no new work.
10. With NW/IT Admin, inspect/retry each failure queue and confirm ordinary users are
    denied. A retry updates support state without claiming user acknowledgement.

### Database release prerequisite

Workflow changes remain consolidated in the unchanged
`src/main/resources/db/migration/V17__cancellation_and_reliable_notifications.sql`.
It creates cancellation status/timestamps, durable delivery/retry fields, deduplication
indexes and nullable history references with ON DELETE SET NULL. It repairs old
cancelled work reservations, but sends no retrospective cancellation notices.

For deployment compatibility, original V12 reports and V13 demo-access migrations
retain their deployed versions and checksums. The PAD/tag grants that previously
reused those versions now live in one new forward migration,
`V18__style_configurator_pad_and_tag_access.sql`. Duplicate reports/demo V15/V16 files
are removed. The current sequence is V1-V14, V17, V18; gaps at 15/16 are intentional.
Flyway validates existing history and applies pending migrations at API startup.
Frontend applications never run SQL. The API contract above is unchanged by this fix.

Deployment owners must check the database's existing migration lineage using the
[migration compatibility guide](../MIGRATION_COMPATIBILITY.md). The original reports/
demo lineage upgrades without checksum repair; databases that successfully applied
the reused versions need separate history review before deployment.

## Postman setup

Import `NW_Track.postman_collection.json` and `NW_Track_LAN.postman_environment.json` into Postman. Select the LAN environment. Set `baseUrl` to `http://<server-Wi-Fi-IP>` (no trailing slash), `username`, and `password`. Credentials and token values are deliberately blank in the exported environment. Use the same Wi-Fi; no certificates are needed in HTTP mode.

## Open requests as normal Postman tabs

1. In Postman, choose **Import > Files** and select `NW_Track.postman_collection.json`. Import it as a collection; do not paste the JSON into a request body or the Scripts editor.
2. Import `NW_Track_LAN.postman_environment.json` separately and select that environment. Set `baseUrl`, `username`, and `password`.
3. Open **Collections > NW Track - Manual API requests** in the sidebar. Expand any use-case folder and double-click a request to open its own normal request tab.
4. Use the tab's **Params**, **Authorization**, **Headers**, and **Body** controls, then click **Send**. Request bodies are already populated as raw JSON. Query parameters are separate editable rows.
5. The collection contains **no pre-request scripts, post-response scripts, or JavaScript tests**. Run requests individually using Send; a collection runner is not required.

## Login and variables (manual)

1. Open the authentication folder's login request. Choose `clientType=PC` or `PAD` in the environment and click Send.
2. Copy `accessToken` from the response into the environment's `accessToken` value. Protected requests inherit the collection's Bearer Token authorization using that variable.
3. Run `GET /api/v1/auth/me`. Honor `must_change_password` and change the password when needed; update the environment password afterwards.
4. Run refresh-tokens and copy the returned `refreshToken` into its environment variable. When refreshing access, copy the new `accessToken` manually. Logout revokes the refresh session; clear both token variables afterwards.
5. Copy resource IDs from responses into the corresponding environment variables, such as `stationId`, `processId`, `styleId`, `lotId`, `visitId`, and `executionId`.

These folders contain alternative flows and administration actions, not one collection-wide sequence. Choose the requests relevant to your use case.

## Configuration and production sequence

1. **NFC tag management:** register the process, device, quality and storage tags using the named examples. Registration requires friendly `name` and physical `uid` (normalized to uppercase); no asset is needed yet. New tags return ACTIVE status, independently of assignment. GET `/nfc-tags/statuses` lists lifecycle states; DELETE sets DELETED after unassignment, and PATCH status accepts ACTIVE or DELETED. Dropdowns should use `status=ACTIVE`, `assigned=false` tags, plus the record's currently selected tag while editing.
2. **Process configuration:** create a process using `stationNumber` such as `01`. This creates the station if necessary; copy `station_id` and `id` from the response into `stationId` and `processId`. Existing references are reused without requiring a separate station-creation call.
3. Choose the alternate device-mode example when appropriate. Copy its process `id` into `deviceProcessId` and its device `id` into `deviceId`. Each nested device requires a name and registered NFC UID (or registry tag UUID); description is optional, and type defaults to GENERAL. Set deviceCount to the array length. Its owner is the process being created. Save operations replace the active device list; include the existing device ID to retain it.
4. Create a final quality process using the named example. Copy the returned process `id` into `qualityProcessId`. This explicit `quality=true` flag replaces reliance on a station being named QC. The station reference itself remains a normal reusable reference.
5. **Storage configuration:** create a storage area using `stationNumber`. Use `storageNumber`, `description`, `stationNumber`, and one registered NFC UID (or registry tag UUID). An extra name is not required; it defaults to the storage number. Storage units remain separate optional configuration for lot placement; create units under an area and use their IDs for storage operations. Set `storageUnitId` from the unit response.
6. **Station configuration:** enrich automatically created stations by ID if needed. Keep `code` equal to the original reference; name/type and other station metadata can change. Station code is the reference used in routes and reports.
7. **User use cases:** create users with one built-in or custom role and any number of process assignments. Send `processAssignments: [{processId, activeOnShift}]`; stations are derived from the processes and must not be submitted separately. `activeOnShift=true` enables that process, not every process at its station. Update the complete process list using PUT assignments. PUT the user item updates profile/role/assignments; DELETE disables the user.
8. **Style creation and lots:** create a style, set its ordered process ID array, preview the derived route, release it, then create lots. The example uses `processId` followed by `qualityProcessId`. To include the device process, insert `deviceProcessId` in the desired order. A station cannot appear twice in non-contiguous route groups.
9. **Trolley configuration:** create a trolley, register its tag, then assign the tag through NFC assignments with `assetType=TROLLEY`, `assetId=trolleyId`. Link it to a lot and dispatch.
10. **Station receipt and placement:** copy the dispatch response's `visitId` into the environment. You can also copy `visit_id` from incoming work. GET the visit's processes and copy the selected pending execution's `id` into `executionId`. Select the correct pending execution from that response as work progresses. Receive into process or storage using the two examples.
11. **Production operations:** PROCESS mode starts with `processNfcUid` and no devices. DEVICES mode starts with exactly one UID in `machineNfcUids` and no process UID. Complete ordinary work with `{}`; rescanning is not required. Pause/resume/block/skip and correction are separate requests; set reasons as appropriate.
12. **Quality completion:** for a final quality execution, POST process-executions complete with `passedQuantity`, `rejectedQuantity`, `remarks`. Their sum must equal lot quantity; remarks are required for rejects. The final quality process must be in progress and all earlier work resolved. Completion records the inspection and closes the current lot atomically. Rework is created separately, outside this lot. The older lot-level QC endpoint is also included and completes the final process using `goodQuantity`/`reason`; its outcome must agree with its counts.

## Folder reference

| Folder | Contents |
|---|---|
| Authentication and token generation | Login, identity/permissions, password change, access and refresh tokens, sessions, logout |
| Access roles | Built-in/custom role reads and module/channel updates; folder 19 adds creation/deletion |
| User use cases | Create/list/get users, role, multiple process assignments, status and password reset |
| NFC tag management | Register, rename, list, deactivate, assign, unassign and assignment history |
| Station configuration | Optional station creation, details and status |
| Process configuration | Process/device modes, descriptions, quality flag, update and deactivation |
| Device configuration | Machine details, owner, tags, availability and deactivation |
| Storage configuration | Areas, units, descriptions, NFC and occupancies |
| Trolley configuration | Trolleys and availability |
| Style creation and lots | Ordered processes, route, release, lots, revisions and cancellation |
| Station receipt and placement | Receive into process/storage |
| Production operations | NFC resolution, dispatch, retrieval, transitions and overrides |
| Quality completion | Lot-level QC and final-process completion with counts and remarks |
| Dashboard and reporting | Scoped summaries, WIP, style progress, lot history and displays |
| Transport use cases | Locations, mission requests, cancellation/retry/recovery and provider events |
| Offline synchronization | Scoped bootstrap/changes and replayable process events |
| Notifications | Current user's notifications |
| Factory configuration | Factory details and public service health |
| v21 Roles modules and form lookups | Custom role/module creation, role deletion, role options, scoped dependencies and custom placeholders |
| Notification delivery recovery | NW/IT Admin failure listing and audited requeue for OUTBOX or DELIVERY |

## Roles and integration rules

V6 supports seven built-in roles plus custom roles. Built-in codes: NW, ADMIN_IT, TOP_MANAGER, PRODUCTION_MANAGER, SUPERVISOR, PROCESS_MANAGER, STYLE_CONFIGURATOR. The old STATION_0 role is renamed in place. Login/refresh/auth-me return modules for independent PC screen grants. Do not derive the sidebar from old coarse permissions. Custom roles retain assigned-process/station scope; Style Configurator creates and views only its own styles. See [the full role/module contract](../ROLE_MODULES_V21.md).

Folder **19 v21 Roles modules and form lookups** adds role creation/deletion, role options, the module catalog/creation/custom content and UI lookup calls. Copy generated role code to roleCode and module key to moduleKey manually. Use PUT access-roles with a complete modules array; omitted PAD/action permissions and channel flags are preserved. Built-in deletion and assigned custom-role deletion are blocked. NW/IT Admin retain PC user/role administration. New module registration creates a Work in Progress placeholder, not business functionality. GET ui/lookups supplies dropdown dependencies without granting their management screens. The collection contains 162 requests across 23 folders.

New style POST can include processIds atomically with styleNumber/description. Style Configurator must submit that full create request; it can release its own style using the release POST, but cannot perform a later route PUT or revision. Lot Management permits adding, editing quantity and mapping lots only for its own styles. Missing client/weight/delivery business fields remain documented in [the v21 UI mapping](../UI_V21_API_INTEGRATION.md). The older production sequence below/above is for style-management and operational users, not the create-only persona. PAD operational permissions and channel restrictions remain separate from desktop modules.

IDs are UUIDs from responses. Command fields use camelCase; many database-backed response fields use snake_case (`station_id`, `nfc_mode`, `must_change_password`). Use the running `/v3/api-docs` for precise response contracts. Requests do not capture IDs automatically. Copy the correct response IDs into the environment when creating resources or moving to another process. Set `sourceLocationId` and `destinationLocationId` from transport-location responses.

`401`: reauthenticate or refresh once. `403`: permission/channel/assignment denied. `400`: invalid inputs. `409`: workflow/state conflict. Deletion preserves history by disabling or unassigning; assigned tags must be unassigned before disabling. Do not retry state-changing requests blindly. Offline process starts include scan fields; final QC stays online so quantities and completion commit together. Biometrics and automatic pad logout are deferred.

WebSocket is STOMP at `ws://<IP>/ws`, with `/topic/stations/<stationId>` and `/user/queue/events` subscriptions. Native clients can supply the bearer handshake header. Browser integrations should use scoped REST polling because the standard browser WebSocket API cannot set that header.

## Current mock-only payloads

See [process assignment and configuration examples](../PROCESS_ASSIGNMENT_V5.md). Process code, device type and storage name are no longer required. Existing generated codes/types and quality flags are retained on update when omitted. Tag assignment uses a separate assigned flag; do not interpret ACTIVE as already attached to an asset. Per-process activeOnShift controls operation access and ordinary work-alert recipients; terminal cancellation cleanup also reaches eligible off-shift participants.

## Updated API contract

List requests now return `items`, `page`, `size` and `totalElements`; use query
parameters `search`, `page` and `size`. POST/PUT users accept `status` (`ACTIVE` or `INACTIVE`). New accounts
must change their initial password within seven days. See the
[API change guide](../API_COLLECTIONS_AND_ACCOUNT_EXPIRY.md) for details and examples.

For planned lots, generated numbers, batch creation and trolley mapping, see [Lot Management](../LOT_MANAGEMENT.md). Folder 20 contains trolley assignment/unassignment. Create style with lotCount and optional quantity; release creates the planned lots. Additional lot creation returns createdCount and items; copy a lot UUID from items into lotId.

Folder 20 includes PUT /api/v1/lots/{lotId} with quantity and reason for lot editing. Transit, completed and cancelled lots cannot be edited. Style Configurator may also POST /styles/{id}/release for its own styles.

Folder 21 adds shared factory display lot lists and dashboard/display View requests. Summary endpoints now include metrics, snapshotAt, refreshIntervalSeconds and station share_percent. Use [the dashboard/display contract](../DASHBOARD_DISPLAY.md) to wire the agreed screen. Lot suffixes now run independently per style with at least three digits; see [Lot Management](../LOT_MANAGEMENT.md).

Folder **22 Dashboard and report filter options** contains searchable dropdown requests for lots, styles, stations and processes. Each module has its own endpoints and access grant. Use routeScope CURRENT or ANY and pass selected UUID filters to the production table APIs. See [Dashboard/display API guide](../DASHBOARD_DISPLAY.md). New lot numbers use the sanitized style number and the existing per-style sequence; existing numbers remain unchanged.

## Exact status filters and live cards

The lot list, style-lot list and notification requests include an unchecked status
parameter example. Enable it for exact uppercase filtering; multiple values can be
comma-separated or repeated. Leave it unchecked for unfiltered behavior; an empty
enabled value returns 400. See [status filters](../LOT_STATUS_FILTERS.md).

See [notification payloads](../NOTIFICATION_PAYLOAD.md) for execution, machine and
storage fields, and [trolley replacement](../TROLLEY_REASSIGNMENT.md) for initial
handoff replacement and storage retrieval before process Start.
