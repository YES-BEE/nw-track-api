# UAT-003.04: Excel trolley onboarding

The portal uploads `.xlsx` files only, up to **500,000,000 bytes (500 MB)**.
Single-trolley creation and existing lot/tag workflows remain available. Bulk
input is exclusively Excel; there is no prefix/range generator or CSV importer.

## Workbook and user workflow

Download the template from Configuration > Trolleys > Import Trolleys. Fill its
**Data** sheet using the exact columns **Trolley Code**, **Tag Name**, and
**Physical Tag UID**. Enter identifiers as text so leading zeros survive. Numeric
identifiers and formulas are validation errors; the importer never guesses a
missing leading zero. Both tag fields may be empty for an untagged trolley.
If a physical UID is supplied, a blank tag name defaults to the trolley code.
The trolley and its tag can share a name. Each upload is checked independently.
An earlier unconfirmed upload does not reserve codes, names or UIDs.

The portal uses CREATE and refuses existing trolley codes, including inactive
records. The API retains MATCH for existing clients.

Upload progress is followed by background validation. No trolley or tag is saved
until confirmation. A valid file shows a row count. If validation finds problems,
the portal shows only affected rows with their Excel row numbers and corrections.
The header is row 1.

The validation report retains all Data rows and adds Status/Issues/Original
Excel Row columns plus an Errors sheet. Correct the Data sheet and upload it
again; the known report columns are ignored and every value is revalidated.
Corrections are made in Excel. All blocking errors must be resolved.

Confirm the current preview, then wait for the committed result. The portal
remembers the reference in the current browser tab. Repeated confirmation
of the same committed reference returns the saved result. Uploading the file
as a NEW create import checks duplicates normally and does not overwrite data.

Summary cards show the whole fleet, not the current page/search. Operational
availability follows active/unreleased lot links; tag readiness is independent.
Pending UID means no current usable tag assignment. Total equals available +
occupied + inactive, and separately equals tagged + pending UID.

## API

Prefix: `/api/v1/trolleys`. Existing endpoints are unchanged.

| Method/path | Request/result |
| --- | --- |
| GET `/imports/template` | Excel template download |
| POST `/imports?mode=CREATE` or `MATCH` | Multipart `file`; HTTP 202 with import reference |
| GET `/imports/{id}` | State, revision, counters, message and committed result |
| GET `/imports/{id}/rows?page=0&size=25&filter=errors` | Paged rows, all issues; optional `errorCode` |
| GET `/imports/{id}/report` | Annotated `.xlsx`; wait until processing finishes |
| POST `/imports/{id}/confirm` | JSON `{"revision":1}`; 202 while queued/running, 200 if already committed |
| GET `/summary` | Unpaged total/available/occupied/inactive/tagged/pendingUid |

Public states: PROCESSING, READY, NEEDS_CORRECTION, COMMITTING, COMMITTED, FAILED,
EXPIRED. Each import belongs to its uploader. Trolley access is required on every
route; tag writes/matching additionally require existing tag/global-asset access.
Authorization and database state are rechecked before committing.

Rows are staged in PostgreSQL in batches and queries remain paginated. A single
background worker performs validation/confirmation. Confirmation uses one database
transaction for trolleys, tags, histories, audit and saved result; duplicate races
or write failures roll it all back. Preview expiry is 24 hours. Original files
are deleted after parsing; staged rows expire after 24 hours; committed result
metadata remains available. A restart requeues validation; interrupted confirmation
returns to review, since PostgreSQL rolls back its unfinished transaction.

## Large files and deployment

Apply the new forward migration V27. Do not edit applied migrations. The supported
deployment has one API instance. Multiple API replicas need coordinated worker
leases/recovery before enabling this feature across replicas.

The API spools multipart files to disk and uses SAX plus a disk-backed shared
string index. Neither upload nor validation loads the workbook into a byte array
or an in-memory spreadsheet model. Reports use a streaming workbook. There are
independent expanded-XML/metadata/sheet limits; a file under 500 MB still must be
a valid supported trolley workbook. Queue/disk-space checks reject work when the
installation lacks temporary capacity.

Deploy the matching API image and gateway configuration together. A named
`nwtrack-imports` Docker volume supplies `/var/lib/nwtrack-imports`; the image
creates writable `uploads` and `tmp` directories for UID 10001. `JAVA_TOOL_OPTIONS`
points Java/POI temporary files at this volume, outside the 128 MB `/tmp` tmpfs.
Provision several GB of free Docker disk space for large imports and reports.
The import-specific gateway route permits 501,000,000 request bytes for multipart
overhead, streams uploads, and allows long responses. The file itself is limited
to 500,000,000 bytes by both portal and API; unrelated routes retain their limits.

## Behavior evidence

Given/When/Then scenarios are recorded in
`src/test/resources/features/uat-003-trolley-import.feature` and exercised by
JUnit integration/workbook tests and portal Vitest interaction tests. No separate
Cucumber runtime is needed. The API integration suite includes a real ~499.9 MB
valid workbook transfer with streamed HTTP and a 384 MB JVM heap, simultaneous
confirmations, explicit database failure/rollback, duplicate upload, correction
report, expiry and unauthorized access. The large workbook contains a valid
small Data sheet plus an uncompressed binary part; it proves file spooling at the
limit, not throughput for a workbook with a million populated trolley rows.
