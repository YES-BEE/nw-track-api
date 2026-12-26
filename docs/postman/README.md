> **Credential policy V22:** Choose PIN or PASSWORD before bootstrapping each factory. Public policy discovery and fixed-mode credential rules are documented in [Credential policy](../CREDENTIAL_POLICY.md). Existing PIN clients continue working unchanged.

> **PIN V21:** All roles use four-digit PINs. Initial/reset PINs do not expire. PIN changes return a replacement access token. See [the current PIN contract](../PIN_AUTHENTICATION.md).

# NW Track frontend handoff

## Station display additions

Use the **Station display overview and queues** folder for the new overview,
three independently paginated queues and delayed-lot drill-down. Set `stationId`;
enable the optional `styleId` parameter for a single style. Existing factory display
requests remain available. See [Station display rules and response fields](../STATION_DISPLAY.md).

## NW PAD additions from the November 27 backend specification

- [Notification payloads](../NOTIFICATION_PAYLOAD.md): scoped execution lists,
  current/next process metadata, active machine and live storage labels. Existing
  events and station-wide recipient selection are retained.
- [Exact status filters](../LOT_STATUS_FILTERS.md): use `status` on lot and
  notification collections, before pagination, instead of generic text search.
- [Trolley replacement and Start](../TROLLEY_REASSIGNMENT.md): replace an owned SC
  trolley before first acceptance without dispatching again; retrieve stored work
  before Start and refresh location/trolley availability afterward.
- GET `/api/v1/styles` includes `total_quantity`, the sum of current lot quantities
  (zero when none are specified), distinct from configured `lot_quantity`.
- Roles with the `storage` module may GET `/api/v1/stations` on PC or PAD without
  process assignments. Use `active` to select stations for new associations.
  Station details, edits and operations retain existing authorization.

These features use existing tables. The [migration checksum fix](../MIGRATION_COMPATIBILITY.md)
and deployed V12/V13/V17/V18 scripts remain unchanged. These additions do not
introduce WORK_READY, cancellation delivery, or notification retry/recovery APIs.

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
7. **User use cases:** create users with one built-in or custom role and any number of process assignments. Send `processAssignments: [{processId, activeOnShift}]`; stations are derived from the processes and must not be submitted separately. Granted processes are active; remove a process to revoke scope rather than sending `activeOnShift=false`. This does not grant every process at its station. Update the complete process list using PUT assignments. PUT the user item updates profile/role/assignments; DELETE disables the user.
8. **Style creation and lots:** create a style, set its ordered process ID array, preview the derived route, then release it to create its saved lot allocation. Use the separate create-lots request only for an additional batch. The example uses `processId` followed by `qualityProcessId`. To include the device process, insert `deviceProcessId` in the desired order. Repeated process occurrences and return visits to the same station are supported and stay separate in the route and journey.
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

## Roles and integration rules

V6 supports seven built-in roles plus custom roles. Built-in codes: NW, ADMIN_IT, TOP_MANAGER, PRODUCTION_MANAGER, SUPERVISOR, PROCESS_MANAGER, STYLE_CONFIGURATOR. The old STATION_0 role is renamed in place. Login/refresh/auth-me return modules for independent PC screen grants. Do not derive the sidebar from old coarse permissions. Custom roles retain assigned-process/station scope; Style Configurator creates and views only its own styles. See [the full role/module contract](../ROLE_MODULES_V21.md).

Folder **19 v21 Roles modules and form lookups** adds role creation/deletion, role options, the module catalog/creation/custom content and UI lookup calls. Copy generated role code to roleCode and module key to moduleKey manually. Use PUT access-roles with a complete modules array; omitted PAD/action permissions and channel flags are preserved. Built-in deletion and assigned custom-role deletion are blocked. NW/IT Admin retain PC user/role administration. New module registration creates a Work in Progress placeholder, not business functionality. GET ui/lookups supplies dropdown dependencies without granting their management screens. The collection contains 200 requests across 31 folders.

New style POST can include processIds atomically with styleNumber/description. Style Configurator must submit that full create request; it can update its own draft through PUT /styles/{id} and release it using the release POST; manager route revisions remain outside the preparation workflow. Lot Management permits adding, editing quantity and mapping lots only for its own styles. Missing client/weight/delivery business fields remain documented in [the v21 UI mapping](../UI_V21_API_INTEGRATION.md). The older production sequence below/above is for style-management and operational users, not the create-only persona. PAD operational permissions and channel restrictions remain separate from desktop modules.

IDs are UUIDs from responses. Command fields use camelCase; many database-backed response fields use snake_case (`station_id`, `nfc_mode`, `must_change_password`). Use the running `/v3/api-docs` for precise response contracts. Requests do not capture IDs automatically. Copy the correct response IDs into the environment when creating resources or moving to another process. Set `sourceLocationId` and `destinationLocationId` from transport-location responses.

`401`: reauthenticate or refresh once. `403`: permission/channel/assignment denied. `400`: invalid inputs. `409`: workflow/state conflict. Deletion preserves history by disabling or unassigning; assigned tags must be unassigned before disabling. Do not retry state-changing requests blindly. Offline process starts include scan fields; final QC stays online so quantities and completion commit together. Biometrics and automatic pad logout are deferred.

WebSocket is STOMP at `ws://<IP>/ws`, with `/topic/stations/<stationId>` and `/user/queue/events` subscriptions. Native clients can supply the bearer handshake header. Browser integrations should use scoped REST polling because the standard browser WebSocket API cannot set that header.

## Current mock-only payloads

See [process assignment and configuration examples](../PROCESS_ASSIGNMENT_V5.md). Process code, device type and storage name are no longer required. Existing generated codes/types and quality flags are retained on update when omitted. Tag assignment uses a separate assigned flag; do not interpret ACTIVE as already attached to an asset. Current granted processes determine operation scope. PAD also projects current assigned work for managers added after dispatch.

## Updated API contract

List requests now return `items`, `page`, `size` and `totalElements`; use query
parameters `search`, `page` and `size`. POST/PUT users accept `status` (`ACTIVE` or `INACTIVE`). New accounts
must change their initial PIN before application access; it has no expiry. See the
[API change guide](../API_COLLECTIONS_AND_ACCOUNT_EXPIRY.md) for details and examples.

For planned lots, generated numbers, batch creation and trolley mapping, see [Lot Management](../LOT_MANAGEMENT.md). Folder 20 contains trolley assignment/unassignment. Create a style with quantityUnit and allocation; release creates the saved plan. Legacy lotCount and optional quantity remain supported. Additional lot creation returns createdCount and items; copy a lot UUID from items into lotId.

Folder 20 includes PUT /api/v1/lots/{lotId} with quantity and reason for lot editing. Transit, completed and cancelled lots cannot be edited. Style Configurator may also POST /styles/{id}/release for its own styles.

Folder 21 adds shared factory display lot lists and dashboard/display View requests. Summary endpoints now include metrics, snapshotAt, refreshIntervalSeconds and station share_percent. Use [the dashboard/display contract](../DASHBOARD_DISPLAY.md) to wire the agreed screen. Lot suffixes now run independently per style with at least three digits; see [Lot Management](../LOT_MANAGEMENT.md).

Folder **22 Dashboard and report filter options** contains searchable dropdown requests for lots, styles, stations and processes. Each module has its own endpoints and access grant. Use routeScope CURRENT or ANY and pass selected UUID filters to the production table APIs. See [Dashboard/display API guide](../DASHBOARD_DISPLAY.md). New lot numbers use the sanitized style number and the existing per-style sequence; existing numbers remain unchanged.


## Local allocation, journey and PAD updates

The **Lot allocation and journey** folder contains all four calculation modes,
whole-piece distribution, an unbalanced manual preview, a pieces-style plan,
manual additional lots, complete recorded journey and read-only resource lookup.
The exported collection now contains 200 requests in 31 folders and remains script-free.

- Style creation/update accepts `quantityUnit` and `allocation`. Commands still use
  `styleNumber` for the UI's **Style Name** field. Units are fixed once set.
- Allocation fields are `quantityUnit`, `totalQuantity`, `targetLotSize`, `mode`,
  and manual `quantities`. Modes are FULL_REMAINDER, EQUAL, REDISTRIBUTE and MANUAL.
  KG permits two decimals; PIECES requires whole numbers. Positive quantities,
  at most 1,000 lots, and an exact total are required when saving. Preview alone
  can return `valid=false` and a nonzero `unallocatedQuantity` without writing data.
- Saving a style plan does not create lots; **release creates the saved plan**.
  POST /styles/{id}/lots creates an additional production group. Avoid running
  alternative examples as one sequence and unintentionally creating extra batches.
- Lots expose original/current quantities, unit, group ID and group reference.
  The added QC example demonstrates decimal kg counts; match the selected lot's
  actual quantity before submitting quality completion.
- GET /lots/{id}/journey includes route, removed steps, expandable visit events,
  timing categories/intervals, group comparison and permitted QC data.
  `qualityAvailable` controls QC visibility. Intended destination is separate from
  confirmed physical location. Missing acceptance, arrival or final unloading facts
  stay explicit; the API does not reconstruct unrecorded times.
- GET /lot-lookup?query=... is read-only and returns an `items` envelope. Set
  `lotLookupQuery` to a lot number, trolley/storage code or physical NFC UID.
  Use `trolleyNfcUid` for the separate UID lookup and operational trolley-scan examples.
- Station summaries expose `quantityTotals` grouped by unit. Legacy scalar totals
  are null for mixed units. Do not add kg and pieces together.

The **PAD preparation and current work** folder makes role/channel choices explicit.
Use a PC Style Configurator token for registered trolley-tag assignment (Tags and
Trolleys modules required), then its PAD token to resolve a trolley and Link & Dispatch
an owned READY lot. Set `replacementTrolleyId` for replacement before first acceptance.
Preparation linking dispatches atomically; it does not use the separate operational
POST /lots/{id}/dispatch request.

Station 0 is created by backend startup independently of accounts and recipe processes.
Existing setup is retained, and no manual Style Configurator station assignment is
needed. Missing/inactive setup returns `STATION_ZERO_UNAVAILABLE`. The optional
station administration examples now create/update normal production stations rather
than trying to create a second preparation Station 0.

For incoming work, log in again with `clientType=PAD` as the manager assigned to the
lot's **current process**, then replace `accessToken` manually. GET /notifications uses
`page`, `size`, optional `search` and exact `status` (not `limit`). New accounts or
assignments after dispatch still see current active work through a read-only projection.
It does not replay deliveries or duplicate an existing incoming notification. Later or
unrelated station assignments do not receive the current work item.

The environment also declares `trolleyImportId` and `importRevision` used by the existing
Excel import requests. Copy the actual reviewed job ID and revision before confirmation.
Set `storageTagId` for the storage-tag request and `reportId` from a saved report response.
Set `storageTagId` for the storage-tag request and `reportId` from a saved report response.
Credentials and token placeholders remain manual; no live secrets were added.


### Portal lot cancellation and resume (V29)

Cancellation suspends unfinished steps and keeps occupied trolley, storage and machine allocations. No unloading task is created. Use the **Lot cancellation and resume** requests:

1. Cancel the lot with a reason. Completed lots cannot be cancelled.
2. Read `GET /lots/{id}/administration`. It returns permissions, allocated resources, remaining route and current lot/style versions.
3. If garments are physically removed, confirm only those resource IDs through `POST /lots/{id}/confirm-removal`, with the current lot version and a reason. No scan is required. The lot stays cancelled.
4. Production Manager (or existing NW/ADMIN_IT administrative override) verifies location, quantity and remaining route and calls `POST /lots/{id}/resume-production` with the current versions, confirmed quantity, `confirmed: true` and reason. Location is read-only in the Portal and is resolved again on the server; it is stored automatically with the held-resource snapshot in the resume audit. Do not replay a stale preview.

Style Configurator can cancel only own styles/lots and confirm removal at Station 0. Process Manager can confirm removal only for the current assigned process and only with existing Portal/Lots access. PAD access alone grants none of these actions. Custom roles do not implicitly gain lifecycle administration.

The same lot ID/number, completed work, original/current quantities and QC history are retained. Interrupted work resumes paused; device work requires a new Start/scan if its machine was removed. A changed remaining recipe is previewed and reconciled in occurrence order. Conflicting changes to completed work block resume. A retained trolley is the recorded location during transit; its destination is not treated as an arrival. If removal clears the recorded location, or the location allocation is missing, resume is blocked with `PHYSICAL_LOCATION_UNKNOWN`. A verified physical location must be recorded before it can resume; this endpoint cannot relocate garments. There is currently no location-correction control in the cancellation dialog. A changed in-transit route still requires physical removal first. Older cancellations made before snapshots existed cannot safely resume automatically.


### Per-style process target durations (V30)

Create, edit and revise a style using ordered `processes` entries: `{ "processId": "<uuid>", "targetDurationSeconds": 1200 }`. Duration is optional (`null` means no target), uses positive whole seconds up to 2147483647, and belongs to that occurrence. The Portal accepts minutes and converts to seconds. Repeated processes and different styles can use different targets.

`GET /styles/{id}/derived-route` returns each occurrence's `targetDurationSeconds`. Style release, added lots, recipe revisions and reviewed production resume snapshot the appropriate target into `process_executions.planned_duration_seconds`. Active/completed execution targets are retained when only targets change; unstarted work in the selected revision scope receives the revised targets. Dashboard delay and delay exports use the execution snapshot.

Legacy `processIds` remains accepted for compatibility, but do not send it together with `processes`. ID-only edits preserve saved occurrence targets. The process master duration field remains a legacy API field; the Portal no longer captures it. Migration V30 copies existing process defaults into existing style steps and leaves existing execution targets untouched.


Cancelled lots can be viewed read-only in PAD. Process Manager lists support `status=CANCELLED` and return the current `cancellationReason`, including current assigned work with no original notification delivery. Visibility requires an on-shift assignment at the current dispatched/received visit; unvisited future stations and Station 0 preparation are excluded. Preparation users can list their own style's cancelled lots with `GET /styles/{id}/lots?status=CANCELLED`. Viewing does not release resources or grant PAD cancellation/resume/removal actions.

### PAD paused process filter

`GET /notifications?processStatus=PAUSED` filters the current visit to paused processes assigned to the requesting manager. Combine with lot `status`, `search`, `page` and `size`; the filter runs before totals and pagination. Cancelled lots and paused work at other or future visits are excluded. Reactivated lots can be `AT_STATION` with a `PAUSED` process, so PAD queries AT_STATION, IN_PROCESS, IN_STORAGE and AT_QC. Omitting processStatus preserves existing behavior. No database migration is required.
