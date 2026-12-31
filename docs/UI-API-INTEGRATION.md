# UI/API integration changes

All endpoints below use the existing `/api/v1` base path and authenticated API access.

## Draft style quantity

`GET /styles` and `GET /styles/{styleId}` return `total_quantity: 0` when a draft has no lots. The field is the sum of the quantities of lots already created for that style; it is not the planned `lot_quantity`.

## Lot number prefix

Generated lot numbers now keep spaces in a style number as underscores. For example, style `AB 12` generates lot numbers beginning `LOT-AB_12-001`. Other punctuation continues to be omitted from the prefix.

## Process step description

Process create/update already accepts the optional `description` field (maximum 2,000 characters), alongside `name` and `targetDurationSeconds`, on `POST /processes` and `PUT /processes/{processId}`. Process responses include `description` and `target_duration_seconds`.

```json
{
  "name": "Assembly",
  "description": "Detailed step instructions or comments",
  "targetDurationSeconds": 900
}
```

## Style file attachments

- Upload one attachment per request: `POST /styles/{styleId}/files`
- Send `multipart/form-data` with a file part named `file`.
- Multiple attachments are supported by making multiple upload requests.
- Maximum size is 5 MiB per file.
- Accepted formats: PDF, DOC, DOCX, JPG/JPEG, PNG, GIF, WEBP, and BMP.
- Unsupported formats return `400`; a file over the size limit is rejected with `413`.
- `GET /styles/{styleId}/files` lists attachment metadata.
- `GET /styles/{styleId}/files/{fileId}` downloads the file as an attachment.
- Upload/list/download use the caller's existing access to that style.

Upload metadata includes `id`, `style_id`, `original_filename`, `content_type`, `file_size`, `uploaded_by`, and `uploaded_at`. The API stores files on the server in a persistent Docker volume; file bytes are not stored in PostgreSQL.

## Waiting status and lot elapsed time

The station handoff flow is now:

1. A dispatched lot remains `DISPATCHED` while awaiting station acceptance.
2. Receiving and placing it in a process area changes its lot status to `WAITING`.
3. Starting its process changes the lot status to `IN_PROCESS`.

For storage placement, the status remains `IN_STORAGE`. `WAITING` is available as a lot status filter (`GET /lots?status=WAITING` and `GET /styles/{styleId}/lots?status=WAITING`). Dashboard lot rows also expose it, and `GET /dashboard` includes `metrics.waitingLots` and the `WAITING` status in its `lots` counts.

Lot detail/list rows, including dashboard lot rows, contain:

- `total_duration_seconds`: elapsed time from lot creation to completion/cancellation, or to the current time while open.
- `waiting_duration_seconds`: cumulative time in `WAITING`; includes the current active wait.
- `waiting_started_at`: timestamp for the current waiting period, or `null` when the lot is not waiting.

Durations are integer seconds. Total duration includes waiting time; waiting time is reported separately, not subtracted.

## Station history across shifts

`GET /stations/{stationId}/history?page=0&size=20` returns paged station visits across all shifts, including completed visits. Each item includes lot/style details, visit status/timestamps, lot elapsed/wait durations, and process executions with operator names and state-event history. There is no shift or date restriction; access remains scoped to the caller's assigned station.
