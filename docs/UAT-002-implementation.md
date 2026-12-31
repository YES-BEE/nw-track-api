# UAT-002 implementation

Custom PAD workflow support now extends the initial Portal-only scope. See [Custom role PAD workflows](CUSTOM_ROLE_PAD_WORKFLOWS.md) for the current behavior.

Scope: UAT-002.01 through UAT-002.05 in NW_Track_UAT_Requirements_v2.pdf.

## Backend (nw-track-api)

- Retains server-side NW role visibility/edit protection in lists, options and direct routes. Factory administrators retain factory role administration.
- Adds module descriptions to the existing module catalogue.
- Retains built-in deletion, role-in-use (including inactive users), and mandatory NW/IT Admin PC + Users + Roles guards.
- Saves before/after role snapshots with actor and timestamp in audit_log for create, effective update and delete. Snapshots preserve module names. Exact no-op updates do not create history or invalidate sessions.
- GET /api/v1/access-roles/{code}/history provides paginated read-only history for active or deleted roles. GET /api/v1/access-roles?includeInactive=true makes deleted roles discoverable; default lists and assignment options remain active-only. NW history is NW-only.
- Role module, permission or PC/PAD changes increment roles.access_version and revoke refresh tokens for that role's holders. Each bearer request checks the issued roleVersion. Refresh validates its stored role_access_version, including already-revoked sessions, so clients retain the access-change reason.
- Returns HTTP 401, code ACCESS_CHANGED, message: "Your access has changed, please sign in again". Other roles remain signed in. Fresh login loads current permissions. Existing account-deactivation and per-user credential revocation remain in place.
- V25__role_history_and_access_changes.sql adds versions and descriptions. Existing tokens without roleVersion represent version 0. Existing custom roles with PAD enabled become Portal-only, with system history and their sessions revoked. Existing audit entries without snapshots stay readable without invented before/after values.

## NW Track (nw-portal)

- Displays module descriptions in role view tooltips and create/edit forms, with loading failure/retry handling.
- New/custom roles have PAD access disabled with an explanation that custom roles are Portal-only. Built-in roles retain their supported PAD behavior.
- Explains that only unused custom roles can be deleted and users must first be reassigned. Built-in delete controls are disabled; server guards remain authoritative.
- Adds role history and a Field / Before / After changes modal, including historical module names, actor, timestamp and deleted-role discovery. History has no editing controls.
- ACCESS_CHANGED immediately clears the session and shows the exact reason at sign-in, including when received from refresh. No retry with stale access.

## NW PAD (nw-app)

- Treats ACCESS_CHANGED as a forced sign-out reason for resource requests, refresh and profile reload.
- Clears saved authentication, retains the exact sign-in message, closes active protected screens/NFC scans and cancels active scans. Does not attempt another refresh or logout request with a revoked session.
- Retains existing built-in-role production workflows. No new custom-role PAD workflows or role administration screens are introduced.

## Rollout and validation

Deploy backend with V25, then the updated Track and PAD clients. This implementation does not reset the application database. Integration checks use disposable PostgreSQL databases. Prior station/process and UAT-001 decisions are preserved.

Check NW visibility as IT Admin, descriptions in all role screens, inactive-user deletion refusal, deleted-role history, and role-specific sign-out on both clients. Verify fresh login reflects permissions and unaffected roles retain access. Historical entries predating snapshots show no field detail.
