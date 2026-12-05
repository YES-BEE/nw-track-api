# Migration compatibility for the November release

The deployed reports/demo migration lineage must retain these files and checksums:

| Version | Original script | Applied checksum |
|---|---|---|
| 12 | `V12__reports_and_analysis.sql` | `-227705213` |
| 13 | `V13__demo_role_access.sql` | `-1287869902` |

An earlier branch merge moved those scripts to V15/V16 and reused V12/V13 for
Style Configurator PAD/tag grants. The reused files resolve to `240268509` and
`2028265281`, respectively. Flyway correctly rejects that image against an existing
reports/demo database before applying pending migrations.

## Corrected release layout

- V1-V11 and V14 retain their existing contents and versions.
- Original reports V12 and demo-access V13 are restored unchanged from Git history.
- The duplicate V15/V16 files are removed, so reports tables are not created twice.
- V17 cancellation/durable-delivery migration remains unchanged from `b07dfe6`.
- V18 applies the PAD/trolley/tag grants as one forward-only, idempotent change.

The application changes from `b07dfe6` have been reverted. V17 is retained as
immutable deployed history so existing databases still validate; keeping its SQL
does not restore the reverted Java cancellation, handoff or notification APIs.

Missing version numbers 15 and 16 are intentional. No SQL should be run to invent
history entries for them. The frontend API contract is unchanged by this fix.

## Deployment verification

Before changing the image, retain the normal database backup and capture this
read-only result from the deployed database:

```sql
select installed_rank,version,description,script,checksum,success
from flyway_schema_history
where version in ('12','13','14','15','16','17','18')
order by installed_rank;
```

For the reported V12/V13 checksums above, deploy the corrected image using the normal
deployment process. Flyway validation stays enabled. It validates applied migrations
and applies pending V14/V17/V18 as appropriate. An existing V17 is not rerun. Verify
API startup/health, the original V12/V13 checksums, successful pending migrations and
a clean second startup. No manual SQL or Flyway repair is needed for this lineage.

The container workflow publishes `dev` and `sha-<full commit SHA>` for a dev-branch
push. The `latest` tag is published only from main. Wait for the corrected image's
workflow to pass and select its commit-specific tag, or promote the fix to main
through the normal release process before pulling `latest` again. A dev push alone
does not replace the main-branch `latest` image.

Some databases instead applied the PAD/tag V12/V13 files followed by reports/demo
V15/V16. The application detects the exact historical V12 script and checksum and
validates this lineage using the historical files in `db/legacy-station-history`.
Common migrations V17 and V18 then apply normally. Flyway history is not rewritten;
an unknown or modified migration still fails validation. Fresh databases and databases
with the reports/demo V12/V13 lineage continue to use `db/migration` unchanged.

## Regression evidence

`givenDeployedReportsAndDemoMigrationHistoryWhenUpgradingThenChecksumsAndDataArePreserved`
uses frozen historical V12/V13 fixtures, independently of the current migration
inventory. It upgrades databases stopped at original V12, V13, V14 and unchanged V17, checks that
applied checksums and edited report data survive, validates final access grants and
checks that a repeated migration performs no work. The normal application integration
suite separately exercises a fresh database and the restored application workflows.
