# Pairing

Status: **proposed lifecycle**. The cryptographic protocol is **not selected**. Nothing here is implemented.

Related: [security](SECURITY_ARCHITECTURE.md), [API](API.md), [connectivity](CONNECTIVITY_ENGINE.md), [decisions](AI_DECISION_LOG.md).

## Goal

Two devices that a person controls become trusted devices. After that, they may start sessions. Pairing is explicit, visible, and revocable. A device that only sees a radio advertisement is not paired.

## Lifecycle

```text
unpaired
   -> discovery
   -> pairing attempt created (short-lived)
   -> confirmation on the devices that have a UI
   -> identity check and trust stored
   -> paired (idle)
   -> session active
   -> session ended
   -> paired (idle)
   -> revoked or lost
   -> unpaired (re-pair required)
```

### 1. Discovery

Ways a device may appear, depending on range and hardware:

- Nearby advertisement (candidate: Nearby Connections on Android devices with Google Play services).
- Wi-Fi Direct discovery on Android. Windows behavior is **NEEDS VERIFICATION**.
- Already on the same LAN, discovered by a method not yet chosen. **NEEDS VERIFICATION**.
- Manual entry of a pairing code when discovery fails.
- For a remote first pairing, a signed-in account device list. Remote first pairing is easier to phish and should require a stronger confirmation than two phones in the same hands. **NEEDS VERIFICATION** whether remote first pairing is even allowed in the MVP. Proposed: MVP pairing is local and in person.

Discovery shows a name and a platform. The name is not a secret and not a credential.

### 2. Starting the attempt

Proposed initiation options:

- **QR code**, shown by one device and scanned by the other. Preferred candidate when one device has a camera and the other has a screen.
- **Short code**, read aloud or typed, when a camera is unavailable.
- **Nearby Connections authentication UI**, which already requires both sides to accept a connection. This may be enough for the local Android MVP if the identity binding is verified. **NEEDS VERIFICATION**.

The payload of a QR or code must be a reference to a short-lived pairing record, or a single-use secret, plus the initiator's public identity. It must not contain a long-term private key, a password, or an access token.

Suggested contents, all **PROPOSED** and not a wire format yet:

- pairing attempt id
- initiator public key or a hash of it
- expiry timestamp
- a one-time secret with enough entropy that guessing it inside the attempt budget is impractical
- protocol version

Exact encoding, length, and signature are **unresolved**.

### 3. Short-lived credentials

- The attempt expires. A working assumption for later review is a few minutes. The number is not a decision.
- The one-time secret is deleted when the attempt succeeds, fails, or expires.
- The server, if it stores the attempt, stores a hash of the secret rather than the secret itself. Local-only pairing with no server is a goal and needs a design that does not depend on that hash. **NEEDS VERIFICATION**.
- Re-showing an old QR after expiry does nothing useful for the attacker or the user. The user starts a new attempt.

### 4. Confirmation

- When both devices have a screen, both show a confirmation. The user accepts on each, or accepts on the scanner and compares a short check value on both screens.
- A check value must be computed from the pairing transcript so a network attacker cannot swap one public key and still show the same code. How that value is computed is **unresolved**. Candidates to research, not to adopt silently: a PAKE such as SPAKE2, or a signature over the transcript with a code compared out of band. No candidate is accepted.
- Nearby Connections documents that both the advertiser and the discoverer accept or reject the connection. That platform step can be the visible confirmation for Android-to-Android if the product also binds the resulting link to LINK device keys. Binding method: **unresolved**.
- A headless device is not a target. Windows and Android both have UI for this product.

### 5. Device identity registration

After confirmation:

- Each device stores the peer's device id, public key, user-visible name, and platform.
- If a backend is reachable, it stores the same public information so the dashboard can list and revoke devices.
- If the backend is not reachable, the devices still store the trust locally and sync the public record later. Conflict rules if the two sides disagree are **NEEDS VERIFICATION**.

Private keys do not move.

### 6. Key establishment and storage

**Unresolved protocol decision.** The implementation must not invent a handshake in application code as a one-off.

Research questions for the security reviewer:

- Is the long-term device key only an identity key, with a separate ephemeral session key for each connection?
- Which established protocol carries that: TLS with pinned public keys, the Noise framework, a PAKE during pairing plus TLS afterward, or the encryption already provided by Nearby Connections plus an application-level identity signature?
- Where does the Android private key live? Candidate: Android Keystore, already documented in [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md).
- Where does the Windows private key live? **NEEDS VERIFICATION**.

Until those are answered, pairing cannot be marked implemented even if a QR scanner exists.

### 7. Names and trusted-device lists

- Default name: model plus a short random suffix, so two "Pixel" phones are distinguishable. The suffix is not a secret.
- The user can rename a device. The new name syncs as metadata.
- The trusted list shows: name, platform, paired date, last seen, revoked or active.
- Last seen may be unknown when the device has never contacted the backend. Do not show "online" unless a fresh heartbeat exists.

### 8. Re-pairing, revocation, and lost devices

- **Re-pair** after uninstall or key loss creates a new device id. The old id stays revoked or inactive so an attacker cannot resurrect it.
- **Revoke** from any still-signed-in surface: the other phone, the Windows companion, or the web dashboard. Revocation updates the server list and the local lists that can be reached.
- **Lost device:** the user revokes it. LINK cannot remotely wipe a phone that is off, and this product does not try to. The user should also use the platform's own lost-device features (Find Hub / Find My Device, or Windows device management). Those platform features are outside LINK. Exact current product names are **NEEDS VERIFICATION** before any in-app link is added.
- A stolen device that is still unlocked can use sessions until revocation propagates. The user should be told that. Optional later mitigation: require biometric unlock before a session starts. Not in the MVP.

### 9. Session establishment and termination

Pairing is not a session.

- A session is one connected purpose: file transfer now; media later.
- Starting a session requires both device identities to still be trusted and the requested permission to be on.
- Either side can end it.
- Network loss ends the live session and leaves an interrupted transfer, which is not the same as revocation.
- Session keys, once a protocol exists, are discarded at the end. They are not reused from a QR secret.

### 10. Threats

| Threat | What the lifecycle must do | Status |
| --- | --- | --- |
| Replay of a QR or pairing message | Expiry plus single use | Requirement. Mechanism unresolved |
| Impersonation of a device name | Bind trust to a public key and a compared check value | Requirement. Mechanism unresolved |
| Unauthorized pairing by a nearby radio attacker | No trust without the one-time secret and the confirmation | Requirement |
| Man-in-the-middle during first contact | Out-of-band check that covers both public keys | Requirement. Mechanism unresolved |
| Stolen QR photo | Short lifetime and attempt limit | Requirement. Durations unresolved |
| Revoked device reconnecting on LAN only | Local trust store must learn revocation. If it has not been online, a LAN peer might still be trusted. This gap must be written in the UI and closed as well as the platform allows | Open problem |
| Confusing Nearby "connection accepted" with LINK account pairing | Keep the two steps distinct in the UI until a reviewer says one step is enough | Open |

## Local pairing without internet

This is required where the radios work.

Proposed shape: the QR or short code carries enough public information for the two devices to finish trust without the backend. The backend record is written later. The open problem is revocation of a device that only ever paired locally and has no account. Proposed product rule: local-only trusted devices can always be removed on the device that stored them, and an account is required before remote access or dashboard revoke is offered.

## What not to do

- Do not put a long-lived API token in a QR code.
- Do not treat Bluetooth MAC addresses or LAN IP addresses as identity.
- Do not auto-accept a device because it was paired in Android's system Bluetooth settings. That is a different trust domain.
- Do not implement a custom cipher or a homemade signature format.
- Do not mark this flow accepted in the decision log until a named protocol and a security review exist.
