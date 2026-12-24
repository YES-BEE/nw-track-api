Feature: UAT-003.04 Excel trolley onboarding
  Factory staff review every issue before importing trolley codes and physical NFC UIDs.
  Only .xlsx uploads up to 500,000,000 bytes are accepted. No lot links are imported.

  Scenario: Create one hundred trolleys without requiring tags
    Given a Data worksheet containing text codes T001 through T100
    When the user uploads and reviews the workbook
    Then 100 rows are ready and no trolley has been created
    When the user confirms that reviewed import
    Then exactly 100 available, untagged trolleys are created

  Scenario: Refuse a duplicate upload
    Given trolley T001 already exists, including if inactive
    When a workbook containing T001 and T002 is validated
    Then T001 has an actionable duplicate error with its Excel row number
    And confirmation is blocked and T002 is not created

  Scenario: Show all errors and allow correction in Excel
    Given duplicate trolley codes and repeated physical UIDs in a workbook
    When validation completes
    Then every affected row and field has an explanation and correction guidance
    And the review shows only rows with errors
    When the user downloads the validation report
    Then it contains all Data rows and an Errors sheet
    And a corrected Data sheet can be uploaded without removing report columns

  Scenario: Keep valid-file review brief
    Given a workbook with no file errors or database conflicts
    When validation completes
    Then the portal shows the validated row count and a confirmation action
    And it does not load or display the uploaded data rows again

  Scenario: Preserve physical identifiers
    Given a text UID 00012345
    Then import and report preserve all leading zeros
    But numeric identifiers and formulas are reported for correction

  Scenario: Register and assign physical tags
    Given a new trolley and an unused physical UID in a valid workbook
    When the user confirms
    Then the tag is registered and assigned with history and audit records
    And its name defaults to the trolley code if blank
    And no production lot is linked

  Scenario: Match existing registered tags by name using Excel
    Given existing trolley T001 and an unassigned registered tag named T001
    When the user uploads T001 in Match registered tags mode
    Then the preview proposes that tag without inventing a UID
    And a tag already assigned elsewhere blocks the import
    And an already correct assignment is unchanged

  Scenario: Confirm safely after a timeout or double click
    Given a validated import
    When confirmation is repeated for the same import reference
    Then only one transaction creates records
    And the same saved result can be retrieved after reconnecting

  Scenario: Database changes invalidate a preview
    Given an import was ready
    And another operator creates one of its trolley codes
    When confirmation revalidates the import
    Then no trolley, tag, assignment or audit from that batch is committed
    And the changed row is shown for review

  Scenario: Check access at every step
    Given another user owns an import
    Then its status, rows, report and confirmation are inaccessible
    And trolley-only access does not grant physical tag registration rights

  Scenario: Accept only the agreed upload size and format
    Given an .xlsx upload of at most 500,000,000 bytes
    Then its size is accepted before workbook validation
    But a larger file, CSV, XLS, or a renamed invalid file is refused
    And parsing and report generation use bounded memory with progress reporting

  Scenario: Summarize the whole fleet
    Given more trolleys than fit on one page
    Then total equals available plus occupied plus inactive
    And total equals tagged plus pending UID
    And tag assignment never changes operational availability
