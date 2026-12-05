> **Storage V19:** Storage Areas and Station ownership are retired. Use standalone, single-occupancy Storage Units with exactly one NFC tag. See [the current storage contract](STANDALONE_STORAGE_UNITS.md). Storage sections below describe the older model.

# Notification payload additions for NW PAD

GET `/api/v1/notifications`, `/user/queue/events` and authorized station topics
retain existing events (`INCOMING_LOT`, `LOT_UPDATED`, route events).
No `WORK_READY` is introduced; station-wide recipient selection is unchanged.
Users assigned to subsequent processes at the same station remain incoming-event
recipients when on shift, as in the original workflow.

`processExecutions` contains the current visit's executions, including completed
and skipped executions, ordered by `sequence_no` and `id`. Each item contains
`id`, `process_id`, `code`, `name`, `quality`, `nfc_mode`, `sequence_no`, `status`,
`started_at`, `completed_at`, `reason`, `version`. Missing lists are `[]`.

Stored user notifications, REST reads and live user events scope execution arrays
to the recipient's assignments at active processes/stations. Off-shift assignments
remain readable. NW, IT Admin, Production Manager and Top Manager retain full
visibility. Station-topic arrays are station-wide. Action permissions are unchanged.

Route-wide `currentProcess*`, `nextProcess*`, `currentStep*` and `nextStep*` summaries
remain available. Added fields are `currentProcessNfcMode`, `currentProcessQuality`,
`currentProcessReason` and their `nextProcess` equivalents. Shared incoming-lot SQL
projections expose corresponding snake_case fields. NFC mode is PROCESS or DEVICES;
summaries are nullable when no matching unfinished process exists.

`currentMachineId` and `currentMachineName` describe active usage for the current
process in `PROCESS_AREA`. They survive pause/resume, follow replacement and become
null when usage ends or the lot moves away. Before Start, use NFC resolve's
`machine_name` for the scanned device.

`storageUnitName`, `storageUnitCode`, `storageAreaName`, `storageAreaCode` are read
live, including for old saved notifications and inactive units still referenced by
lots. All four become explicit nulls outside storage. Apply nulls to clear cached
labels. Execution items use snake_case; summary fields use camelCase.
