# API contract

**Every endpoint in this document is PROPOSED.** The server does not exist. Clients must not call these paths and expect a Project LINK service to answer.

This is a shared sketch for Android, Windows, web, and backend work. Shapes may change before any of them is accepted in [AI_DECISION_LOG.md](AI_DECISION_LOG.md).

Related: [pairing](PAIRING.md), [security](SECURITY_ARCHITECTURE.md), [architecture](MASTER_ARCHITECTURE.md).

## Conventions

| Topic | Proposal |
| --- | --- |
| Style | HTTPS JSON for request/response resources. WebSocket only for signaling and presence. |
| Base path | `/api/v1` |
| Resource names | Plural nouns, lowercase, hyphenated if needed: `/api/v1/devices` |
| JSON fields | `snake_case` |
| Identifiers | Opaque strings, prefixed for readability: `dev_`, `pair_`, `ses_`, `xfer_`, `req_` |
| Times | ISO-8601 UTC |
| Auth header | `Authorization: Bearer <access_token>` on every endpoint except health and the auth calls that issue the first token |
| Idempotency | Unsafe retries for transfer create and pairing create should send `Idempotency-Key`. Server behavior is **NEEDS VERIFICATION** when implemented |

Versioning: a breaking change increments `/api/v1` to `/api/v2`. Additive fields are allowed inside v1 if clients ignore unknown fields. Removing a field is a breaking change.

Authentication requirements:

- Public: `GET /api/v1/health` only.
- User token: dashboard and account-level device list.
- Device token or device proof: a paired device calling signaling, transfer status, and heartbeat. How a device token is issued from the device key is **unresolved**. Do not embed a shared secret in the app.

Authorization expectations:

- A user token sees only that user's devices.
- A device token acts only as that device.
- Pairing confirmations require the pairing secret plus the confirming device's identity, not a long-lived admin token printed in a QR code.
- Revocation requires the user token or another still-trusted device on the same account. The exact second case is **NEEDS VERIFICATION** so a stolen device cannot revoke the owner's other devices without a user token. Proposed: revocation of another device requires the user token.

## Error format

PROPOSED. One shape for HTTP errors:

```json
{
  "error": {
    "code": "PAIRING_EXPIRED",
    "message": "This pairing attempt has expired.",
    "request_id": "req_01HZZEXAMPLE"
  }
}
```

`message` is safe to show in a UI. It must not include secrets, stack traces, or SQL.

| HTTP status | Use |
| --- | --- |
| 400 | Malformed JSON or a field that fails validation |
| 401 | Missing or rejected authentication |
| 403 | Authenticated, not allowed |
| 404 | Not found, or hidden because it is not the caller's resource |
| 409 | Conflict, such as a pairing attempt already used |
| 429 | Rate limited |
| 503 | Dependency unavailable |

Initial `code` values, all PROPOSED: `UNAUTHENTICATED`, `FORBIDDEN`, `VALIDATION_FAILED`, `PAIRING_EXPIRED`, `PAIRING_REJECTED`, `DEVICE_REVOKED`, `DEVICE_NOT_FOUND`, `SESSION_NOT_FOUND`, `TRANSFER_NOT_FOUND`, `RATE_LIMITED`, `UNAVAILABLE`.

## Health

PROPOSED. No auth.

`GET /api/v1/health`

```json
{ "status": "ok" }
```

This must not check private user data.

## Authentication

PROPOSED group. No password hashing algorithm is chosen here.

`POST /api/v1/auth/register`

```json
{ "email": "user@example.com", "password": "<user supplied>" }
```

```json
{ "user_id": "usr_01HZZEXAMPLE" }
```

`POST /api/v1/auth/login`

```json
{ "email": "user@example.com", "password": "<user supplied>" }
```

```json
{
  "access_token": "<issued token>",
  "refresh_token": "<issued token>",
  "expires_in": 900
}
```

`POST /api/v1/auth/refresh`

```json
{ "refresh_token": "<issued token>" }
```

Response shape matches login. The previous refresh token becomes invalid.

`POST /api/v1/auth/logout`

Auth required. Revokes the presented refresh token family.

```json
{ "status": "signed_out" }
```

Example tokens in this file are placeholders. Do not use them as real credentials. Do not commit real tokens.

## Device registration

PROPOSED.

`POST /api/v1/devices`

Auth: user token, or a local enrollment flow whose exact auth is **unresolved**.

```json
{
  "display_name": "Pixel living room",
  "platform": "android",
  "public_key": "<public key encoding, unresolved>"
}
```

```json
{
  "device_id": "dev_01HZZEXAMPLE",
  "display_name": "Pixel living room",
  "platform": "android",
  "created_at": "2026-12-27T00:00:00Z"
}
```

`platform` enum proposal: `android`, `windows`, `web`. `web` is a dashboard session, not a file-transfer peer.

## Pairing

PROPOSED. Wire format of the QR payload is owned by [PAIRING.md](PAIRING.md) and is unresolved.

`POST /api/v1/pairing-attempts`

Auth: device or user token of the initiator.

```json
{ "initiator_device_id": "dev_01HZZEXAMPLE" }
```

```json
{
  "pairing_attempt_id": "pair_01HZZEXAMPLE",
  "expires_at": "2026-12-27T00:05:00Z",
  "one_time_secret": "<returned once, never logged>"
}
```

The secret is shown in the QR or short code. The API returns it once.

`POST /api/v1/pairing-attempts/{pairing_attempt_id}/confirm`

```json
{
  "responder_device_id": "dev_01HZZOTHER",
  "one_time_secret": "<from the QR or code>"
}
```

```json
{
  "status": "pending_initiator_confirm",
  "check_value": "<short comparison value, algorithm unresolved>"
}
```

`POST /api/v1/pairing-attempts/{pairing_attempt_id}/complete`

Both sides call this after the user accepts the check value. The body that proves acceptance is **unresolved** because the protocol is unresolved. A placeholder that only repeats the secret is not sufficient for a final API.

```json
{ "status": "paired" }
```

Failure example:

```json
{
  "error": {
    "code": "PAIRING_EXPIRED",
    "message": "This pairing attempt has expired.",
    "request_id": "req_01HZZEXAMPLE"
  }
}
```

## Device list and status

PROPOSED.

`GET /api/v1/devices`

```json
{
  "devices": [
    {
      "device_id": "dev_01HZZEXAMPLE",
      "display_name": "Pixel living room",
      "platform": "android",
      "revoked_at": null,
      "last_seen_at": null
    }
  ]
}
```

`last_seen_at` is null until a real heartbeat exists. Clients must not draw this as "online."

`GET /api/v1/devices/{device_id}`

Returns one device the caller may see.

`POST /api/v1/devices/{device_id}/heartbeat`

Auth: that device.

```json
{ "connection_hint": "local_available" }
```

`connection_hint` proposal: `local_available`, `internet_only`, `unavailable`. Hints are advisory. They are not authorization.

## Sessions

PROPOSED. A session is a live link, not a login session. Login tokens stay under `/auth`.

`POST /api/v1/link-sessions`

```json
{
  "local_device_id": "dev_01HZZEXAMPLE",
  "remote_device_id": "dev_01HZZOTHER",
  "purpose": "file_transfer"
}
```

`purpose` proposal: `file_transfer`, and later `screen`, `media`, `input`, `clipboard`. MVP servers should reject purposes they do not implement, with `FORBIDDEN` or a dedicated `PURPOSE_NOT_AVAILABLE`.

```json
{
  "link_session_id": "ses_01HZZEXAMPLE",
  "state": "signaling",
  "expires_at": "2026-12-27T01:00:00Z"
}
```

`POST /api/v1/link-sessions/{link_session_id}/terminate`

```json
{ "state": "terminated" }
```

## Signaling

PROPOSED.

WebSocket: `/api/v1/signaling`

The client sends the bearer token during the opening handshake. The exact header or first-message pattern is **NEEDS VERIFICATION** for Android and .NET clients. A query-string token is not the proposal, because server logs often store URLs.

After the socket is authenticated, messages are JSON:

```json
{
  "type": "webrtc_offer",
  "link_session_id": "ses_01HZZEXAMPLE",
  "payload": {}
}
```

`payload` is an opaque WebRTC or other transport blob. The server forwards it to the other device in that session. The server does not interpret media. Types proposed: `webrtc_offer`, `webrtc_answer`, `webrtc_ice_candidate`, `session_state`.

If WebRTC is rejected later, these type names change. They are not a commitment to WebRTC.

HTTP fallback for environments that cannot hold a socket is not designed. **NEEDS VERIFICATION**.

## Transfer metadata and status

PROPOSED. Bytes are not in these bodies.

`POST /api/v1/transfers`

```json
{
  "link_session_id": "ses_01HZZEXAMPLE",
  "direction": "upload_to_peer",
  "file_name": "trip.jpg",
  "byte_size": 1048576,
  "content_sha256": "<hex, optional until the sender has hashed the file>"
}
```

File names can be sensitive. Whether the server should store them is an open privacy question. Proposed minimum is to store `byte_size` and a transfer id, and to keep the display name only on the devices. The example includes `file_name` so the alternative is visible. **Do not implement server-side file-name storage until that privacy choice is accepted.**

```json
{
  "transfer_id": "xfer_01HZZEXAMPLE",
  "state": "pending_acceptance"
}
```

`GET /api/v1/transfers/{transfer_id}`

```json
{
  "transfer_id": "xfer_01HZZEXAMPLE",
  "state": "in_progress",
  "bytes_transferred": 524288,
  "byte_size": 1048576
}
```

`POST /api/v1/transfers/{transfer_id}/events`

Used by a device to report progress. Not a byte upload.

```json
{ "state": "completed", "bytes_transferred": 1048576 }
```

`state` proposal: `pending_acceptance`, `in_progress`, `interrupted`, `completed`, `failed`, `cancelled`.

There is no `PUT /api/v1/transfers/{id}/content` in this contract.

## Permissions and revocation

PROPOSED.

`GET /api/v1/devices/{device_id}/permissions`

```json
{
  "permissions": [
    { "name": "file_transfer", "state": "allowed" },
    { "name": "screen_capture", "state": "disabled" }
  ]
}
```

`PUT /api/v1/devices/{device_id}/permissions`

User token required.

```json
{ "name": "file_transfer", "state": "allowed" }
```

`POST /api/v1/devices/{device_id}/revoke`

User token required.

```json
{ "device_id": "dev_01HZZEXAMPLE", "revoked_at": "2026-12-27T02:00:00Z" }
```

Further calls that start a session for that device return `403` with `DEVICE_REVOKED`.

## What clients must not assume

- These routes do not exist on any host yet.
- Example ids and timestamps are illustrations.
- `200` from a future health check does not mean pairing or WebRTC works.
- The dashboard, Android app, and Windows companion will share this contract only after it is accepted and versioned. Until then, each team should treat drift as a review item, not as a private extension.
