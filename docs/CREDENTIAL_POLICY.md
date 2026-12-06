# Configurable credential policy (V22)

This API-only change retains PIN as the default. The existing portal and app
continue using their current login, initial/reset PIN and replacement-token flows.
They do not need to call the new endpoint while PIN remains selected. Password
mode must wait until clients can accept text credentials and handle upgrades.

## Configuration

```dotenv
AUTH_CREDENTIAL_MODE=PIN
AUTH_PASSWORD_MIN_LENGTH=12
AUTH_PASSWORD_MAX_LENGTH=128
```

`AUTH_CREDENTIAL_MODE` supports PIN and PASSWORD for all roles in a deployment.
PIN always means four ASCII digits, preserving leading zeros. PASSWORD defaults
to 12–128 Unicode code points, with no character composition requirement. The
minimum and maximum are configurable from 1 to 1024; minimum must not exceed
maximum. Invalid configuration prevents startup. Use the defaults unless you
have explicitly chosen different password requirements.

Credentials must be nonblank JSON strings. Leading/trailing whitespace and Unicode
are preserved exactly: no trimming, normalization, conversion to numbers or
truncation. All-whitespace strings are rejected. A hard limit of 1024 code points
applies to existing credential input. PIN enrollment rejects non-ASCII digits.

The API repository's Compose file forwards these variables. Its Windows/Linux
launchers generate a PIN by default or a random password fitting the selected
bounds when these environment variables are set before first initialization.
They preserve existing runtime files. Keep `BOOTSTRAP_ADMIN_PASSWORD` as the
bootstrap credential key; database passwords and JWT secrets remain separate.
Bootstrap validates the active enrollment rules only when creating a new NW
account. An existing NW account is never reset by changing the environment key.

## Anonymous discovery before login

```http
GET /api/v1/auth/credential-policy
```

Send this request without an Authorization header. Only this exact GET route is
public; existing application access checks remain in force. The response is
`Cache-Control: no-store` and contains configuration only, not users, account
status/counts, tokens, hashes or bootstrap credentials. Existing LAN/VPN and CORS
restrictions still apply.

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
    "minLength": 1,
    "maxLength": 1024,
    "digitsOnly": false
  }
}
```

Top-level length/digit rules apply to **new** credentials: user creation,
administrator reset, the new value on self-service change, and new bootstrap
accounts. `existingCredential` rules apply to login and the current value on a
change form. A wrong existing secret returns 401; a malformed JSON type, blank or
oversized credential returns 400. New-credential policy violations return the
existing `VALIDATION_FAILED` Problem Detail with the same field names as before.

Do not apply enrollment rules to login or the current-credential field. During a
PIN-to-password transition the current value may still be four digits; during a
password-to-PIN transition it may still be a long password. A future client must
allow text input for these existing-credential fields, even when the new mode is
PIN. In JavaScript count code points with `Array.from(value).length`; in Dart use
`value.runes.length`, not UTF-16 string length, for password length validation.

`policyVersion` is an opaque deterministic identifier, not an integer or a secret.
Mode, relevant bounds or rule revisions change it. Fetch before login/credential
forms and on restart rather than silently assuming a policy on a network failure.
The API always validates submitted credentials independently of client checks.

## Existing contracts and accounts

All existing paths and string field names are retained:

| Operation | API / credential fields |
| --- | --- |
| Login | POST `/auth/login`: `password` |
| Create user | POST `/users`: `initialPassword` |
| Administrator reset | PUT `/users/{id}/password`: `temporaryPassword` |
| Self-service change | POST `/auth/change-password`: `currentPassword`, `newPassword` |
| Profile update | PUT `/users/{id}`; does not change the credential |

Paths above are relative to `/api/v1`. Argon2 hashing, account permissions, repeat-
credential rejection, mandatory initial/reset changes and token replacement remain
in place. There is no credential expiry, deletion scheduler or new account lockout.

V22 adds `users.credential_policy_version`. Existing rows default to the prior PIN
policy, preserving hashes, identities, assignments and operational history. Every
new/reset/changed credential records the active version. No hash conversion or
database reset occurs. Normal profile updates never mark a credential as upgraded.

## Switching modes or password bounds

1. Deploy policy-aware clients before enabling PASSWORD or transitioning users
   with old text passwords back to PIN. Current PIN-only clients remain unchanged.
2. Change the environment configuration and restart all API instances consistently.
   This is a deployment setting, not an account-specific mode or live admin toggle.
3. Existing users authenticate with their exact stored credential. `/auth/me` and
   user details report `credential_upgrade_required=true` for a mismatched version
   and derive `must_change_password=true` for compatibility with existing gates.
4. Those accounts can only read their profile, change the credential or log out.
   Application access and refresh-token issuance/renewal remain blocked until the
   change succeeds; live subscriptions enforce the same gate. Administrators can also reset credentials through the existing
   authorized endpoint; reset values use the active enrollment policy.
5. A successful change records the active policy, increments the credential version,
   revokes refresh tokens and returns `{changed:true,authentication:{...}}`. Adopt
   the replacement access token, obtain a new refresh token and reload the profile.

New JWTs include `credentialPolicyVersion`; tokens stamped with a different active
policy are rejected. V21 tokens without this claim remain accepted only under the
default PIN policy, subject to the existing account/credential-version checks.
Legacy refresh tokens cannot bypass the upgrade gate. Changing password bounds
conservatively requires a credential change because hash data cannot reveal the
existing secret's length. A lost mutation response still requires signing in with
the new credential; never automatically replay credential changes.

The `nw-track-deployment` package forwards these three settings and generates a
matching bootstrap credential on Windows and Linux. It preserves existing runtime
files and defaults to PIN when settings are absent. Before enabling PASSWORD,
deploy an API image containing this policy support and V22, plus policy-aware
portal and app releases. Deploy policy settings consistently across instances.

## Verification

BDD covers anonymous discovery, no secrets in metadata, default PIN and V21-token
compatibility, password creation/reset, exact whitespace, Unicode lengths, invalid
configuration, both transition directions, mandatory upgrades, stale access tokens,
legacy refresh restrictions, and the existing production workflows. The Postman
collection includes an explicit no-auth discovery request.
