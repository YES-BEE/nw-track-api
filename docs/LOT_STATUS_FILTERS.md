# Exact lot-status filters

Optional `status` parameters are supported on GET `/api/v1/lots`,
`/api/v1/styles/{styleId}/lots` and `/api/v1/notifications`.

```text
/api/v1/lots?status=READY&page=0&size=20
/api/v1/styles/{styleId}/lots?status=DISPATCHED,IN_PROCESS
/api/v1/notifications?status=DISPATCHED&status=IN_STORAGE
```

Accepted case-sensitive values: `READY`, `DISPATCHED`, `AT_STATION`, `IN_PROCESS`,
`IN_STORAGE`, `AT_QC`, `READY_FOR_DISPATCH`, `COMPLETED`, `CANCELLED`.
Supporting a filter does not mean the workflow produces every value.

Whitespace is trimmed and duplicates are removed. Multiple statuses combine with
OR; authorization, status and search combine with AND before counts and pagination.
Blank, unknown, lowercase or partly invalid lists return 400 `INVALID_ARGUMENT`.
Omit unused filters instead of sending `status=`. Reset page to zero when changing
filters. SQL values are bound parameters.

Notifications filter on the associated lot's current status, not event type or
saved payload status. Orphan and non-lot notifications do not match a status.
Omitting status retains the existing response shape and unfiltered behavior.
