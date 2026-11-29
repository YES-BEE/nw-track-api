# Trolley replacement before first acceptance

Style Configurator can replace the trolley on an owned DISPATCHED lot through:

```http
POST /api/v1/lots/{lotId}/trolley-link
PUT /api/v1/lots/{lotId}/trolley
Content-Type: application/json

{"trolleyId":"<replacement trolley UUID>"}
```

The POST retains its NFC/trolley response; PUT returns updated lot details.
The existing role, module, channel and ownership restrictions apply.

The current route visit must be DISPATCHED without a receipt time, and no visit
may already have been accepted. Exactly one active trolley assignment must exist.
The replacement must be active and free. Repeating the current trolley is a no-op.

Replacement releases the old assignment, preserves history, links the replacement,
and writes a TROLLEY_REASSIGNED audit entry with oldTrolleyId and newTrolleyId.
The old trolley becomes AVAILABLE if active, otherwise INACTIVE. Failure rolls
back the entire replacement, retaining the old assignment.

The visit, dispatch timestamp, route and incoming notification are retained.
Replacement does not dispatch again. Existing LOT_UPDATED delivery refreshes cards.
Standalone unlinking while dispatched and replacement after acceptance remain
blocked. Style Configurator linking outside this handoff path requires READY.

Receipt and replacement lock the lot first. If receipt wins, replacement is
rejected; if replacement wins, receipt releases the replacement assignment.

## Start after retrieval

Process Start rejects a lot still in storage with HTTP 409,
STORAGE_RETRIEVAL_REQUIRED. Retrieve it using the existing storage workflow first.
A successful Start sets IN_PROCESS through the existing transition logic, places
the lot at PROCESS_AREA using its station ID, and releases any active trolley.
Location history is written only when physical location changes. Failed NFC or
workflow validation rolls back machine usage, placement and trolley release.
Online and offline process Start use this same service.

BDD scenarios cover replacement rollback, same-trolley retry, endpoint response
shapes, ownership, acceptance boundaries, concurrent receipt, and retrieval/Start.
