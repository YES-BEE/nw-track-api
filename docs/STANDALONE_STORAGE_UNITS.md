# Standalone Storage Units (V19)

This contract supersedes the Storage Area and Station mapping described in older integration guides. Storage Units are independent assets: no Area or Station input is accepted as ownership. Each active unit has exactly one registered, active NFC tag and holds at most one lot.

## Configuration

Use `/api/v1/storage-units`. `/api/v1/storage-locations` remains an alias for existing consumers. Storage Area endpoints are retired.

```json
{
  "code": "SU-001",
  "name": "Rack 1",
  "tagId": "<registered-tag-uuid>"
}
```

POST creates a unit. GET lists units with server pagination/search. GET/PUT/DELETE `/{id}` read, update, or deactivate a unit. PATCH `/{id}/status` accepts `{ "active": true }`. DELETE preserves the unit, tag, and history. An occupied unit cannot be deactivated or have its tag replaced. PUT may retain the current tag by omitting the NFC selection; POST requires one. `nfcUid` is an alternative to `tagId` and must identify a registered ACTIVE tag.

Responses contain `id`, `code`, `name`, `active`, `version`, `tag_id`, `nfc_uid`, `tag_name`, and `occupied`. Codes are globally unique ignoring case. Occupancy is derived from active storage records, never supplied by a client. Listing units reveals availability, not restricted lot details.

## Placement and retrieval

1. The operator receives a dispatched lot through POST `/api/v1/station-visits/{visitId}/receive-and-place` with `destinationType=STORAGE` and `storageLocationId` identifying the unit.
2. The operator must be authorized to operate the lot's current production visit. Any empty active unit may be selected, regardless of Station.
3. One transaction records occupancy, sets the lot to `IN_STORAGE` with physical location `STORAGE` and the unit ID, records the location event, and releases its trolley.
4. A second placement into that unit returns HTTP 409, code `STORAGE_UNIT_OCCUPIED`. Concurrent placements cannot both succeed.
5. POST `/api/v1/storage-units/{id}/retrieve` accepts `lotId` and `trolleyId`. It checks lot operation authorization and the available trolley, closes occupancy, and moves the lot onto that trolley. The unit becomes empty.

Processing a stored lot is rejected with `STORAGE_RETRIEVAL_REQUIRED`. A failed placement or retrieval rolls back all lot, unit, and trolley changes.

Current location must display **Storage Unit SU-001**, never the production Station. Lot responses include nullable `storage_unit_code`; dashboard `location_label` identifies the unit. Notifications include `storageUnitName` and `storageUnitCode`. Area fields are retired. Storage scans identify the unit and availability, return no Station ownership, and return an empty `processAssignments` list. Scan occupancies through `/{id}/occupancies`; its lot details remain scoped to the caller's lot access.

## History and database migration

`storage_occupancies.station_id` records the production Station at entry. It is transaction history, not unit ownership. Reports label it **Production Station at Entry**.

V19 preserves unit IDs, occupancies, and unit tag assignments. It closes retired Area tag assignments and releases those tags. Units without usable tags are deactivated until configured. Conflicting global codes, multiple active tags, or multiple active lots per unit abort the migration rather than silently discarding records.

For a disposable development database, stop the API, reset only the explicitly selected development database using the established deployment procedure, and start the API so Flyway applies all migrations. Never edit applied migrations or use Flyway repair to hide a checksum mismatch. The implementation does not reset any database automatically.

## Verification

Run `mvn test` with Java 25, Maven 3.9+, and Docker. PostgreSQL Testcontainers tests cover mandatory tags, concurrent placement, rollback, unit lifecycle, shared reuse, history, and NFC resolution. Confirm integration tests execute instead of being skipped when Docker is unavailable.

In `nw-portal`, run `npm test`, `npm run build`, and lint/format checks. Deploy the updated API and portal together.
