# Custom role PAD workflows

This extends the original Portal-only custom-role scope with two explicitly supported PAD workflows. A custom role keeps its own code/name; it does not become a built-in role.

| Workflow | Portal modules | PC access | Assignment model |
| --- | --- | --- | --- |
| Process Execution (`PROCESS_EXECUTION`) | None | Off | Existing process-based user multi-select; only assigned active processes |
| Preparation and Dispatch (`PREPARATION_DISPATCH`) | Exactly `newstyle`, `lots`, `process`, `tags`, `storage`, `trolleys` | On | Automatic active Station 0 access; no manual assignments |

Track exposes the workflow choice after PAD access is enabled. It rejects missing workflows and incompatible module selections. Backend applies the same validation to direct API calls. Extra modules are rejected for both workflow profiles. PAD access can be disabled for an ordinary custom Portal role.

POST and PUT `/api/v1/access-roles` accept optional `padWorkflow` alongside existing modules/pcAccess/padAccess. Role lists and options return `pad_workflow`; login, refresh and `/auth/me` return `padWorkflow`. Existing built-in workflows remain unchanged. Role options supply workflow metadata to user creation/editing so the correct process-assignment controls appear.

Custom PAD action permissions are fixed per workflow. Process Execution uses READ, OPERATE, QC, TRANSPORT and REPORTS, matching the Process Manager operational workflow; assignment checks still apply. Preparation and Dispatch uses READ and CONFIGURE, with the existing preparation endpoint restrictions, ownership checks, tag-management support and automatic dispatch when linking a trolley. It cannot execute production processes. Portal module selections do not grant arbitrary PAD permissions.

Workflow changes are captured in role history and invalidate only that role's sessions, including refresh sessions. The next action returns ACCESS_CHANGED with the existing sign-in message. Track history shows workflow changes inline. PAD uses the returned workflow to select its existing workspaces and discards outdated workspaces when metadata changes.

Assignments are preserved. Switching a role with existing manual assignments to Preparation and Dispatch is refused with instructions to clear those assignments first. No workflow change silently deletes assignments. Process Execution cannot load work through a legacy Station 0 grant.

V26 adds roles.pad_workflow and backfills the two supported built-in roles. Applied V25 is unchanged. Existing custom roles remain PAD-disabled until explicitly configured. Deploy the backend with V26 first, then Track and PAD. The implementation does not reset or deploy to the application database.

The separate custom-role description field remains reverted. The Include deleted roles checkbox remains removed. Existing role-history expansion and bold module names are preserved.

## Station 0 bootstrap

API startup creates the required preparation Station 0 when it is missing, including after a fresh database bootstrap. Existing Station 0 IDs and configuration are preserved; an inactive Station 0 is not silently reactivated. No recipe process or manual user assignment is created. If a production station already uses code S0, it remains unchanged and the system station gets a separate internal code.

READY-lot loading reports `STATION_ZERO_UNAVAILABLE` with a setup explanation when Station 0 is missing or inactive, rather than a generic resource-not-found response. The built-in Style Configurator and custom Preparation and Dispatch roles keep automatic loading access.

## Current Process Execution work

For Process Manager and custom Process Execution PAD sessions, the notifications feed also projects current active visits assigned to the user when no incoming-lot notification was recorded for that lot. This covers accounts or assignments created after dispatch. The projection uses current process/station activity and assignments, respects status/search/paging, and does not write or replay notification deliveries during GET requests. Existing incoming notifications retain their IDs and are not duplicated.
