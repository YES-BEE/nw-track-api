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
