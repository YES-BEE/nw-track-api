# Trolley replacement before first acceptance

Style Configurator can replace a trolley on an owned DISPATCHED lot through the
existing mapping endpoints, subject to their existing channel/permission checks:

```text
POST /api/v1/lots/{lotId}/trolley-link
PUT /api/v1/lots/{lotId}/trolley
```

Both accept `{"trolleyId":"<replacement UUID>"}`. POST retains its NFC/trolley
response; PUT returns lot details. Use PUT for desktop mapping. Existing ownership
checks apply.

The current visit must be dispatched and unreceived, no visit may have been
accepted, and exactly one active assignment must exist. The replacement must be
active and free. Choosing the same trolley is a no-op. Invalid replacement leaves
the old assignment intact. Successful replacement releases the old trolley,
preserves history and records a `TROLLEY_REASSIGNED` audit entry.

The visit, route and dispatch timestamp stay unchanged; no second incoming event
or dispatch is created. Refresh lot/incoming views and trolley availability.
Standalone unlinking during dispatch and replacement after acceptance are blocked.
Concurrent receipt and replacement lock the lot first; handle 409 by refreshing.
SC initial linking remains limited to READY lots and auto-dispatches as before.

## Start after storage retrieval

Starting stored work returns 409 `STORAGE_RETRIEVAL_REQUIRED`. Retrieve first using
POST `/api/v1/storage-locations/{unitId}/retrieve` with `lotId` and a free `trolleyId`,
then perform the existing process/device scan and Start command.

Successful Start sets `IN_PROCESS`, moves the lot to `PROCESS_AREA` at its station,
releases any active trolley (AVAILABLE or INACTIVE), and records a location event
when location changes. Invalid scans/transitions roll the transaction back.
