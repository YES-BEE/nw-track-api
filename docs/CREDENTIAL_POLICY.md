# Factory credential configuration

Choose one credential mode before bootstrapping a fresh factory installation.
The mode applies to every role and to login, user creation, administrator reset,
and both values on the self-service change form. PIN is the default.

```dotenv
AUTH_CREDENTIAL_MODE=PIN
AUTH_PASSWORD_MIN_LENGTH=12
AUTH_PASSWORD_MAX_LENGTH=128
```

Use `PIN` for exactly four ASCII digits, including leading zeros. Use `PASSWORD`
for text credentials with the configured bounds (12–128 Unicode code points by
default). Password bounds may be configured from 1 to 1024, with minimum no
greater than maximum. Invalid configuration prevents startup.

PIN factories use PINs throughout. PASSWORD factories use passwords throughout.
There is no PIN-to-password or password-to-PIN account conversion, policy-upgrade
workflow, per-account policy tracking, or upgrade-triggered login restriction.
Keep the selected configuration for that installation; changing the setting later
does not convert stored credential hashes.

## Factory bootstrap

Compose forwards the three settings to the API. Configure them before first
initialization; Windows/Linux launchers generate a matching bootstrap credential.
The environment key remains `BOOTSTRAP_ADMIN_PASSWORD` in either mode. Database
passwords and JWT secrets are separate settings.

Bootstrap creates the NW account when none exists and validates its credential
against the selected mode. Restarting an installed factory does not reset or
overwrite its existing administrator. New/reset accounts must change their initial
credential once; that change stays within the selected mode. Credentials do not
expire and accounts are not deleted because of credential age.

## Public policy discovery

GET `/api/v1/auth/credential-policy` requires no Authorization header. It returns
configuration only, with `Cache-Control: no-store`; LAN/VPN and CORS rules still apply.

Default response:

```json
{
  "mode": "PIN",
  "minLength": 4,
  "maxLength": 4,
  "digitsOnly": true,
  "policyVersion": "PIN:4:4:ASCII:v1",
  "lengthUnit": "UNICODE_CODE_POINTS",
  "blankAllowed": false,
  "preserveWhitespace": true,
  "existingCredential": {
    "minLength": 4,
    "maxLength": 4,
    "digitsOnly": true
  }
}
```

`existingCredential` mirrors the top-level rules for login and current-credential
fields. `policyVersion` is configuration metadata for clients, not a user upgrade
version or JWT claim. No `credential_upgrade_required` field is returned.

Send credentials as JSON strings. Preserve whitespace, Unicode and leading zeros
exactly; do not trim, normalize, convert to numbers or truncate. All-whitespace
credentials are rejected. Count Unicode code points with `Array.from(value).length`
in JavaScript and `value.runes.length` in Dart. Malformed types and values outside
the selected mode return 400; a correctly formatted but incorrect secret returns 401.

## Existing API contracts

| Action | API and credential fields |
| --- | --- |
| Login | POST `/api/v1/auth/login`: `password` |
| Create user | POST `/api/v1/users`: `initialPassword` |
| Administrator reset | PUT `/api/v1/users/{id}/password`: `temporaryPassword` |
| Self-service change | POST `/api/v1/auth/change-password`: `currentPassword`, `newPassword` |

Profile edits do not change credentials. Existing role/channel permissions, Argon2
hashing and rejection of a repeated credential remain in place.

`must_change_password` indicates only a mandatory initial/reset credential change.
Until it clears, an account may read its profile, change the credential or log out;
application access, refresh-token issuance and live subscriptions are blocked.

Changing/resetting a credential increments `credential_version` and revokes refresh
tokens. Access tokens carry `credentialVersion`, which invalidates previous bearer
tokens immediately. Successful self-service changes return
`{changed:true,authentication:{...}}`. Save the replacement authentication, clear
the previous refresh token, obtain a new refresh token and reload `/auth/me`.
Retry failed session setup without replaying the credential mutation. If its
response is lost, sign in with the new credential.

## Database compatibility and verification

V22 is retained unchanged because it is already applied to the local database.
Its legacy `users.credential_policy_version` column is unused: application code
does not read, write or compare it. No new migration or database reset is needed.
Retaining the historical file avoids a Flyway missing-migration/checksum failure.

Tests cover fresh PIN and PASSWORD installations, bootstrap validation, matching
login/current/new credential rules, mandatory initial/reset changes, whitespace and
Unicode handling, replacement tokens, stale-session rejection and normal workflows.
