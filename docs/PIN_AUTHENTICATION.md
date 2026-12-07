> **Credential policy V22:** Choose PIN or PASSWORD before bootstrapping each factory. Public policy discovery and fixed-mode credential rules are documented in [Credential policy](CREDENTIAL_POLICY.md). Existing PIN clients continue working unchanged.

# Four-digit PIN authentication (V21)

All roles sign in with username plus exactly four ASCII digits. PINs are JSON
strings; `"0482"` is valid, while `482`, `12345`, whitespace and non-ASCII digits
are rejected. Values are hashed with the existing Argon2 encoder. Different users
may share a PIN; no global PIN uniqueness constraint is applied.

## Existing API names

| Action | Request |
| --- | --- |
| Login | POST `/api/v1/auth/login`: `{username,password,clientType}` |
| Create user | POST `/api/v1/users`: existing profile fields plus `initialPassword` |
| Update profile | PUT `/api/v1/users/{id}`; does not change the PIN |
| Administrator reset | PUT `/api/v1/users/{id}/password`: `{temporaryPassword}` |
| Self-service change | POST `/api/v1/auth/change-password`: `{currentPassword,newPassword}` |

Keep the password-named fields for portal/app compatibility. Existing user
management and role/channel permissions apply. Administrators cannot reset a PIN
to that account's current PIN; self-service changes enforce the same rule.

## Initial and reset PINs

Bootstrap, newly created and reset accounts have `must_change_password=true`.
They may only read `/auth/me`, change their PIN or log out until that flag clears.
They cannot issue refresh tokens or use operational endpoints. Temporary PINs
have no expiry. Account cleanup/deletion based on credential age has been removed.
The legacy `initial_password_expires_at` response field is retained, normally null.
Access-token and refresh-token expiry still apply independently. No new failed-
attempt account lockout is introduced; existing proxy request limits remain.

## Token replacement: coordinated client release required

Changing or resetting a PIN increments the account's `credential_version` and
revokes all its refresh tokens. Every access token includes `credentialVersion`;
the decoder compares it with the current account on every authenticated request.
Old/missing versions are rejected with 401, including tokens from before V21.
User identity/disabled status is checked alongside the version.

Successful self-service changes now return:

```json
{
  "changed": true,
  "authentication": {
    "accessToken": "replacement-jwt",
    "tokenType": "Bearer",
    "expiresIn": 900,
    "username": "operator",
    "roles": ["PROCESS_MANAGER"],
    "processAssignments": [],
    "modules": []
  }
}
```

`authentication` has the same contract as login; TTL/permissions vary by account
and configuration. Portal and app must replace their old access token with this
response and clear the old refresh token before finishing setup. Then POST
`/auth/refresh-tokens` using the replacement access token and reload `/auth/me`.
On a finishing failure, retry setup only; never automatically replay the PIN
change. If the mutation response is lost, sign in with the new PIN. Old clients
that ignore `authentication` cannot finish setup using their invalidated token.

## Fresh deployment and bootstrap

Windows/Linux scripts in both the API and deployment repositories generate a
random four-digit initial administrator PIN, retaining the environment key
`BOOTSTRAP_ADMIN_PASSWORD`. Do not change the database password or JWT secret
to four digits. Bootstrap configuration validates the PIN before startup.

Bootstrap creates the NW account only when no NW account exists. Setting a new
environment value does not reset an existing account or overwrite its stored PIN.
For a fresh database: launch, retrieve the generated PIN securely, sign in as the
bootstrap administrator, change the PIN, then create users. Each user changes
their initial PIN at first login. There is no bulk-reset endpoint or database reset.
For previously generated runtime configuration, provision a valid bootstrap PIN
explicitly before launch; setup scripts preserve existing configuration files.

V21 adds the credential version and clears legacy initial deadlines without
deleting users, changing existing hashes, or altering deployed migration scripts.
Production auth bodies/PINs should never be logged; request record descriptions
redact credentials. Postman users must copy the replacement access token manually.
