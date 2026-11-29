# Exact lot status filters

The optional `status` query parameter is supported by GET `/api/v1/lots`,
GET `/api/v1/styles/{styleId}/lots`, and GET `/api/v1/notifications`.

Examples:

```http
GET /api/v1/lots?status=READY&page=0&size=20
GET /api/v1/styles/{styleId}/lots?status=DISPATCHED,AT_STATION,IN_PROCESS
GET /api/v1/notifications?status=DISPATCHED&status=IN_STORAGE
```

Accepted values: `READY`, `DISPATCHED`, `AT_STATION`, `IN_PROCESS`,
`IN_STORAGE`, `AT_QC`, `READY_FOR_DISPATCH`, `COMPLETED`, and `CANCELLED`.
A supported filter does not imply that the normal workflow generates that status.
`DRAFT` is not a supported filter.

Values are case-sensitive. Surrounding whitespace is trimmed and duplicates are
removed. Repeated parameters and comma-separated values can be combined. Blank
parameters, empty comma-separated elements, lowercase and unknown values reject the
entire request with HTTP 400 and code `INVALID_ARGUMENT`.

Statuses combine with OR; status, authorization and literal `search` combine with
AND. Bound SQL filtering occurs before both counts and pagination. Omitting
`status` retains the existing response shape and unfiltered behavior.

Notification filters use the associated lot's **current** status, not event type or
the saved payload. Non-lot/orphan notifications do not match a requested status.

Use READY for initial unlinked lots, DISPATCHED for handoff, and
READY_FOR_DISPATCH for work ready to move. These filters do not grant action
eligibility; ownership, assignment, NFC, shift and workflow checks still apply.

BDD coverage: `LotStatusFilterTest` and the
`givenLotsWithDifferentStatusesWhenFilteringThenCountsSearchAndPaginationUseExactCurrentStatus`
PostgreSQL scenario.
