# UAT-001 implementation notes

Scope: UAT-001.01 through UAT-001.04. Portal and backend only; Pad screens are a later change.

## Account administration

NW accounts and NW role options are restricted to NW users. User search/status/role filtering happens before paging. Management actions are on the user detail page. Activate/Deactivate retain IDs and history. Self-deactivation and removal of the last active NW account are refused. Deactivation invalidates access and refresh sessions permanently, including after reactivation.

## Contracts

- GET /users: page, size, search, optional status=ACTIVE|INACTIVE and role. Search matches username/display name.
- GET /users/{id}/history: paged events with event_type, created_at, actor_id/actor_name, before and after objects. History begins at deployment; earlier events are not invented.
- PUT /users/{id}/status: {"status":"ACTIVE"} or {"status":"INACTIVE"}. DELETE /users/{id} remains a protected soft-deactivation compatibility route.
- User create/update/assignments accept stationAssignments: [{stationId, allProcesses, processIds}]. All-process grants have an empty processIds list and expand dynamically. Specific processes must belong to that station.
- Existing processAssignments request/response fields remain available. Portal sends explicit processAssignments from the process multi-select; saving replaces any prior broader station grants. /auth/me also returns stationAssignments and expanded processAssignments with activeOnShift=true.
- A 401 ProblemDetail with code ACCOUNT_DEACTIVATED tells clients to show 'Your account has been deactivated' and sign out without attempting refresh. Revoked sessions remain invalid after reactivation.

## Migration and rollout

Apply V24 through normal Flyway startup before using the updated Portal. Existing process assignments become specific-process station grants; all-process access is explicitly chosen by an administrator. Style Configurators have automatic active Station 0 loading access by role and have no station-assignment field. Process Managers require an explicit Station 0 assignment for loading. This is the user-approved amendment to UAT-001.04. Supervisors keep monitoring assignments; existing role/action permission checks remain enforced. Style Configurator assignment payloads must be empty; the role grants loading access without a stored station grant.

Deploy the backend before the Portal. The unchanged Pad can consume expanded processAssignments after refreshing its profile/signing in, but Pad's explicit station navigation and explanatory sign-out UI are not implemented in this pass.

## Verification

Backend: Uat001UserManagementIntegrationTest uses disposable PostgreSQL and direct HTTP requests. Covers NW restrictions, filtering, account history without credential values, deactivation/reactivation sessions, self/last-NW safeguards, station scopes and future processes.

Portal: access UI/API and authentication interceptor tests cover inactive-user visibility, detail actions/history, process selection and deactivation session handling. Build and lint should pass before release.

## Restored process configuration

The separate Station Management screen/module and its unapplied station-management migration have been removed. Create/Edit Process accepts stationNumber as a text field and resolves or creates that station using the existing scoped access checks. User create/edit uses process-based multi-selects with disabled empty states. Style Configurators remain assignment-free. V24 and its station-grant compatibility contracts remain for the earlier UAT account/session/history work; the portal does not request all-process station grants.

Migration numbering: V23 is reserved for repeated style-process occurrences. User/account history and station-grant compatibility use V24__user_management_and_station_grants.sql. The SQL contents are unchanged; this resolves the duplicate-version startup failure for fresh installations.
