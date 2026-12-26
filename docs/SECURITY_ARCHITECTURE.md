# Security architecture

Status: **proposed**. This is a threat model and a set of requirements for later implementation. It is not a completed security review, and it is not a claim that Project LINK will be safe against every attacker.

Use established, reviewed protocols and libraries. Do not invent a cipher, a pairing handshake, or a signature scheme.

Related: [pairing](PAIRING.md), [API](API.md), [architecture](MASTER_ARCHITECTURE.md), [decisions](AI_DECISION_LOG.md).

Standards to design against, later and in proportion to the feature:

- [OWASP MASVS](https://mas.owasp.org/MASVS/) for the mobile app. The project page lists control groups for storage, crypto, auth, network, platform, code, resilience, and privacy. The companion testing guide (MASTG) is named there; this task did not re-validate a separate MASTG URL.
- [OWASP ASVS](https://owasp.org/www-project-application-security-verification-standard/) for the API and web dashboard. The project page identifies 5.0.0, published 30 May 2025, as the stable release consulted for this document. Specific requirement IDs should be chosen when implementation starts, using the versioned form the ASVS page describes.

## Assets

| Asset | Why it matters | Where it should live |
| --- | --- | --- |
| Device private keys | Impersonation if copied | Device keystore, non-exportable where the platform supports it |
| Account credentials and session tokens | Account takeover | Verifier on the server; tokens only in platform secure storage on clients. Never in git |
| Pairing secrets | Unauthorized trust | Memory, short lifetime. Not a long-term database password |
| Trusted-device list | Who may connect | Device and server metadata |
| File contents | User data | Sender and receiver devices only, on the normal path |
| Screen, audio, clipboard, notifications | User data | Peer session only |
| Transfer and session metadata | Reveals that something was sent, and roughly how large | Backend allowed |
| Logs | Easy place to leak the assets above | Metadata and error codes only |

## Threat model

Attackers to consider:

- A person on the same café Wi-Fi who can see broadcasts and attempt to join a pairing.
- A person who steals a paired, unlocked phone.
- A person who steals a paired phone that is locked, and may or may not have a way to use the keystore.
- A malicious app on the same Android device requesting overlapping permissions.
- A compromised or curious backend operator.
- A relay operator, or anyone who can see relay traffic.
- Someone who replays an old pairing QR code or an old signaling message.
- Someone who phishes the user into confirming a pairing prompt they did not start.
- A revoked device that still has old tokens until the next online check.

Out of model for the first design, unless the founder expands it: a nation-state with physical chip attack capability, and a fully compromised operating system. Keystore hardware limits what an app can do against those, and Android documents that a compromised OS may still *use* a hardware-backed key on that device even when it cannot extract it. Source: [Android Keystore](https://developer.android.com/privacy-and-security/keystore).

## Trust boundaries

Same boundaries as [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), restated as rules:

- The local network is not an authenticator.
- The backend is not in the content path.
- The browser is not the Windows companion.
- A paired device is trusted only for the permissions currently granted.
- Google Play services, if Nearby Connections is used, is a platform component with its own analytics switch. That does not make Play services the content store for LINK files.

## Attacker scenarios

| Scenario | Expected outcome |
| --- | --- |
| Stranger requests pairing | No trust is stored unless the legitimate user confirms on the device being linked. An expired or replayed attempt fails. |
| Stranger sends a file to an unpaired phone | Rejected. |
| Paired device is revoked | New sessions fail. Active sessions end or fail renewal. Offline revoked devices get the result on next contact. |
| User is tricked by a lookalike device name | The confirmation step must show a value the two legitimate users can compare, not only a name. The exact value is an open pairing decision. |
| Backend database is read | Attacker obtains account ids, device public keys, and metadata. Attacker does not obtain file bytes, screen frames, or private keys from the database. |
| TLS is terminated at the backend and someone also breaks the inner encryption | Content would be exposed. The design therefore requires an inner protection for content, not TLS to the API alone, before remote file or screen features are called done. The protocol is not selected yet. |
| Logs are collected into a vendor tool | Logs still must not contain contents, tokens, or keys. |
| Accessibility service is enabled for remote tap injection | Not an accepted design. See the platform caution in [PRODUCT_REQUIREMENTS.md](PRODUCT_REQUIREMENTS.md). |

## Authentication and authorization

Proposed, not built:

- **User authentication** for the dashboard and for any cloud account: a standard password verifier or an external identity provider. Algorithm and library **NEEDS VERIFICATION**. No custom password hash.
- **Device authentication:** each device proves possession of its private key. The proof mechanism (challenge-response signature, mutual TLS, or a WebRTC identity property) is **NEEDS VERIFICATION**. Do not ship a shared static API key inside the app.
- **Authorization:** every API handler checks the caller, then checks that this caller may act on this device. Pairing does not imply "may capture the screen."
- **Signaling sockets** authenticate when the connection opens. Nest's own gateway documentation says a connection hook is not a sufficient gate by itself. Source: [NestJS gateways](https://docs.nestjs.com/websockets/gateways).

## Device identity and keys

Proposed:

- Generate the device key on the device.
- On Android, prefer the Android Keystore provider so the app does not handle raw exportable key material. Hardware backing and StrongBox vary by device. Android's Keystore page says StrongBox is not necessary for most apps and is slower. Whether LINK needs StrongBox is **NEEDS VERIFICATION** and is probably unnecessary for the MVP threat model.
- Register the public key only.
- Rotation and loss: a wiped phone is a new device identity. The user re-pairs. There is no server copy of the private key to "recover," by design.
- Windows storage is **NEEDS VERIFICATION**.

## Pairing security

Requirements are in [PAIRING.md](PAIRING.md). Security properties the eventual protocol must provide:

- A pairing code or QR payload is short-lived and single-purpose.
- Both devices that are physically with the user confirm, when both have a UI.
- The finished trust record binds the peer's public identity, not only an IP address or Bluetooth MAC.
- Replay of a captured QR or message after expiry fails.
- A nearby attacker who sees the radio advertisement still cannot finish pairing without the confirmation secret.

No specific handshake is chosen in this document.

## Encryption in transit

Layers, proposed:

1. **Client to backend:** TLS, using the platform trust store. No pinned toy certificate bundled as a secret in git. Pinning, if any, is a later hardening choice.
2. **Local Android link via Nearby Connections:** Google documents the connection as encrypted. LINK still treats "what identity is bound to that encryption" as **NEEDS VERIFICATION** against the Nearby authentication model before relying on it as the only pairing proof.
3. **Wi-Fi Direct:** Android documents WPA2 for the group. WPA2 protects the radio link. It is not a substitute for knowing which device the user meant to pair.
4. **Remote content:** WebRTC's media path and data-channel path are the candidates for peer encryption (DTLS / DTLS-SRTP as used by WebRTC). This task did not re-read the IETF RFCs. Treat the exact cipher suites as **NEEDS VERIFICATION** against the library that is eventually chosen. MDN's [WebRTC API](https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API) is the overview that was read.
5. **Relay:** a TURN relay is acceptable only if it cannot decrypt content. If a future design terminates TLS on the server and stores plaintext, that design does not meet the product requirement.

"End-to-end" in LINK means the file or media plaintext is not available to the backend or the relay. It does not mean the user's other paired device is untrusted. The other paired device is an endpoint the user authorized.

## Session expiry and revocation

- Access tokens are short-lived. Refresh tokens rotate and can be revoked. Lifetimes are **NEEDS VERIFICATION**.
- Pairing attempts expire in minutes, not days.
- Transfer sessions expire if no progress is observed. The timer is **NEEDS VERIFICATION**.
- Revocation is an authorization change, stored on the server, and cached on other devices.
- A powered-off device cannot delete its own remote session until it is on. The other side must stop sending when revocation or heartbeat failure says the peer is gone.

## Least privilege and data minimization

- Request Android permissions at the moment of the feature, with a reason, not all of them at first launch.
- Wi-Fi Direct's documented permissions include nearby-Wi-Fi and location-related gates. Do not request fine location for a feature that can set `neverForLocation` if the official pattern allows it. Source: [Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct).
- Screen capture and notification access are separate, session-scoped where the OS allows.
- The database stores metadata. Add a column that could hold content only after an explicit decision log entry that explains why minimization no longer holds.
- Analytics, if added later, are opt-in and contain no file names that may themselves be sensitive. File names are **NEEDS VERIFICATION** as a privacy question; the safe default is not to log them.

## Secure file transfer

- Authenticate the peer before sending bytes.
- Tell the receiver the expected size before writing an unbounded amount to disk.
- Hash the result with a standard hash (candidate: SHA-256). Confirm the exact choice later.
- Refuse path traversal on Windows and Android. The receiver chooses the destination directory.
- Do not follow a peer-supplied absolute path.
- Interrupted transfers resume only from a checked offset. A naive resume that appends without a hash is a corruption bug, not a feature.

## Abuse prevention and rate limiting

Proposed controls for the API, when it exists:

- Rate-limit login, pairing creation, and signaling messages per account and per IP.
- Cap pairing attempts so a stolen QR window cannot be brute-forced. Short codes need a small attempt budget.
- Cap concurrent sessions per user.
- Cap metadata request size. File bytes do not go through the API in the normal design, so the API body limit stays small.
- Lock or slow down repeated failed authentication.

Exact numbers are **NEEDS VERIFICATION** and should not be copied from a blog into the first implementation without a review.

## Logging

Allowed: timestamp, request id, account id, device id, error code, transfer id, byte count, connection mode, result.

Not allowed: passwords, tokens, refresh tokens, private keys, pairing secret values, file bytes, file paths that identify a user's private documents, clipboard text, notification text, screen frames, or raw signaling SDP if it is later found to carry sensitive network detail beyond what operators need. SDP sensitivity is **NEEDS VERIFICATION**; default is to log that an offer was exchanged, not the full offer.

## Secure updates and dependencies

- Ship Android updates through Play (or the founder's chosen store) with normal app signing. Play App Signing details are **NEEDS VERIFICATION** when a release exists.
- Ship the Windows companion with a signed installer. Certificate choice is **NEEDS VERIFICATION**.
- Pin dependency versions with a lockfile when code starts. No dependencies are added in this task.
- Review security advisories for the chosen frameworks before a beta.
- Do not disable TLS verification, certificate checks, or keystore protections to make a demo work.

## Security testing and incident response

Before a beta, not during this task:

- Threat-model review against MASVS and ASVS items that match the features actually built.
- Tests for expired pairing, revoked device, path traversal, and unauthorized session use.
- A dependency and secret scan on the repository.
- A short incident note: how to revoke a device, rotate server credentials, and ship an app update. Owner: founder, with the security reviewer. No on-call rotation exists.

If a secret is ever committed, the response is to revoke that secret in the system that issued it. Deleting the file in a later commit does not undo the leak.

## What this document does not promise

- It does not promise that the product will be impossible to hack.
- It does not select a pairing cryptosystem.
- It does not certify MASVS or ASVS compliance. Those standards are the checklist for later work.
- It does not authorize implementation of surveillance features, silent capture, or credential theft. Project LINK is for the signed-in user's own devices.
