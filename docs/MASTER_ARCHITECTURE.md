# Master architecture

Status: **proposed design**. No component is implemented. Candidates below are not decisions until [AI_DECISION_LOG.md](AI_DECISION_LOG.md) marks them accepted.

Related: [requirements](PRODUCT_REQUIREMENTS.md), [security](SECURITY_ARCHITECTURE.md), [pairing](PAIRING.md), [API](API.md), [connectivity](CONNECTIVITY_ENGINE.md).

## System outline

```text
+----------------+     nearby or LAN      +----------------+
| Android app    | <--------------------> | Android app    |
+----------------+                        +----------------+
        ^                                          ^
        | local or remote session                  |
        v                                          v
+----------------+     files stay here    +----------------+
| Windows        | <--------------------> | user devices   |
| companion      |                        +----------------+
+----------------+
        ^
        | account, device list, signaling metadata
        v
+----------------+        reads status       +----------------+
| Backend API    | <-----------------------> | Web dashboard  |
| + database     |                           +----------------+
+----------------+
```

The browser talks to the backend. It does not become the Windows companion. Privileged Windows work (filesystem access outside the browser sandbox, a resident local listener, native pairing UI) needs the companion. That limit is a platform constraint, not a temporary omission.

## Components

### Android native application

Proposed client for phone and tablet.

- Owns the on-device private key.
- Runs discovery, pairing confirmation, transfer UI, and later consent flows for capture.
- Speaks local transports directly to the peer when possible.
- Talks to the backend for account, device registration, and signaling when internet is available.
- Must keep working for an already paired local transfer if the internet is down, on hardware that supports the chosen nearby or LAN path.

Candidate stack: Kotlin and Jetpack Compose. Android's own docs describe Kotlin as the language Android development is optimized for, and Compose as Android's modern UI toolkit built on Kotlin. Sources: [Kotlin and Android](https://developer.android.com/kotlin), [Jetpack Compose](https://developer.android.com/jetpack/compose).

### Windows companion application

Proposed native app, installed by the user.

- Shows pairing confirmation on the PC.
- Sends and receives files through the Windows filesystem APIs the user has access to.
- Hosts the local end of nearby, LAN, or WebRTC sessions.
- Exposes only a local, authenticated channel to the signed-in dashboard if the dashboard needs to display companion status. The shape of that local channel is **NEEDS VERIFICATION**.

A page in the browser cannot, by itself, open arbitrary user folders, listen on local radios, or keep a transfer running with the browser closed.

Candidate stack: C# on modern .NET. Microsoft documents C# as the primary .NET language and .NET as the supported cross-platform runtime. Sources: [Introduction to .NET](https://learn.microsoft.com/en-us/dotnet/core/introduction), [C# documentation](https://learn.microsoft.com/en-us/dotnet/csharp/). The UI toolkit (WinUI, WPF, or another) is **NEEDS VERIFICATION**.

### Web dashboard

Proposed signed-in site.

- Shows the user's devices, online or offline status, and active sessions.
- Starts or confirms only the operations the API allows from a browser.
- Revokes devices.
- Does not render a Windows file tree by scraping the disk from the browser.
- Does not display screen contents that the backend was not supposed to receive.

Candidate stack: Next.js and TypeScript. Next.js is documented as a React framework for full-stack web applications. Sources: [Next.js docs](https://nextjs.org/docs), [TypeScript docs](https://www.typescriptlang.org/docs/).

### Backend and API services

Proposed coordination service.

- Accounts and sessions for the dashboard and remote clients.
- Device registration of public identity material.
- Short-lived pairing records.
- Signaling messages for internet sessions.
- Transfer metadata: id, direction, byte size, state. Not file bytes.
- Authorization checks.

Candidate stack: NestJS on Node.js with TypeScript. Nest documents a TypeScript-first structure and first-party WebSocket gateways (socket.io and `ws`). Sources: [NestJS docs](https://docs.nestjs.com/), [WebSocket gateways](https://docs.nestjs.com/websockets/gateways). Whether socket.io or a plain WebSocket library is the signaling choice is **NEEDS VERIFICATION**; plain WebSockets are the closer match to non-browser Android and Windows clients.

### Database and device identity

Proposed store: PostgreSQL. Official documentation: [PostgreSQL current docs](https://www.postgresql.org/docs/current/).

Proposed stored rows:

- User account identifiers and password verifier or external identity subject. Not a plaintext password.
- Device id, display name, platform, public key, revoked-at time.
- Pairing attempts with expiry.
- Session and transfer metadata.

Not stored: private keys, file contents, screen frames, clipboard text, notification bodies, access tokens in source control.

Each install generates its own key on the device. Android's Keystore system can hold key material outside the app process and can bind it to secure hardware when the device supports the chosen algorithm. Source: [Android Keystore system](https://developer.android.com/privacy-and-security/keystore). Windows key storage (CNG, DPAPI, or TPM-backed keys) is **NEEDS VERIFICATION**.

### Signaling and connectivity services

Signaling only helps two peers find each other and exchange connection setup. It is not the file pipe.

- Proposed signaling transport: authenticated WebSockets.
- Proposed remote media and data path: WebRTC, which MDN describes as peer-to-peer media and arbitrary data (`RTCPeerConnection`, `RTCDataChannel`) after the peers exchange setup information. Source: [MDN WebRTC API](https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API).
- STUN helps a peer learn a reachable address. TURN relays packets when a direct path cannot be built. Operating a TURN server, and its cost, is **NEEDS VERIFICATION** before remote access is scheduled as a commitment.
- Nearby Android connectivity candidate: Google Nearby Connections, which documents offline discovery and encrypted peer links using Bluetooth, BLE, and Wi-Fi, with both sides accepting the connection. Source: [Nearby Connections overview](https://developers.google.com/nearby/connections/overview). The data-collection section of that page identifies the API as the Google Play services Nearby SDK. Devices without Play services cannot use this candidate. That is a product constraint, not a small footnote.

## Communication modes

| Mode | When it is used | Internet required? |
| --- | --- | --- |
| Nearby | Devices are physically close and the radio API is supported | No |
| Local network | Devices already share a LAN or Wi-Fi | No, once they can address each other |
| Direct remote | Peers can form a WebRTC path after signaling | Yes, at least for signaling; media may then be direct |
| Relay remote | Direct path fails and TURN or another approved relay is available | Yes |
| Unavailable | Peer powered off, revoked, or no path | Command is not delivered |

Local connectivity is the preferred path. Remote is not a silent upgrade that sends files through the application server.

## Lifecycle

1. **Discovery.** Nearby advertisement, LAN discovery, or an already trusted device list. A device that is off does not appear as reachable.
2. **Pairing.** Short-lived attempt, confirmation, identity registration. Protocol details are unresolved in [PAIRING.md](PAIRING.md).
3. **Session.** Authenticated channel for one purpose: file transfer, and later media. Sessions have an expiry and an explicit end.
4. **Disconnect.** User cancel, network loss, expiry, or revocation. In-flight transfers move to interrupted, not to success.
5. **Reconnect.** A queued metadata request may be shown after the device returns. It still needs authorization. It is not applied while the device is off.

## Data flow

**Local file, proposed:**

1. Sender selects a file and creates transfer metadata (name, size, hash algorithm — algorithm **NEEDS VERIFICATION**).
2. Receiver accepts.
3. Bytes move on the local transport.
4. Receiver checks the hash and commits the file.
5. Optional status ping to the backend if internet exists. The ping has no file bytes.

**Remote file, proposed:**

1. Both devices authenticate to the backend.
2. They exchange WebRTC setup over signaling.
3. Bytes move on a data channel, direct or via TURN.
4. The backend stores state transitions only.

**Screen, future:**

1. Android shows the system capture consent.
2. Frames move on the peer path.
3. Stopping consent, the foreground service, or the session stops the frames.

## Trust boundaries

| Boundary | Trust assumption |
| --- | --- |
| App process | Can be compromised. Private keys should be non-exportable where the platform allows. |
| User device | Trusted only after pairing and until revocation. A stolen unlocked phone is a real attacker scenario. |
| Local network | Hostile. Discovery names are not authentication. |
| Backend operators and database | Trusted with account and metadata, not with file or screen plaintext. |
| TURN relay | Trusted to forward packets, not to read contents. Encryption has to be end to end for that to hold. |
| Browser origin | Trusted only as the signed-in dashboard. Not trusted as the Windows user session. |
| Other apps on Android | Not trusted. Platform permissions are the fence. |

## Failure handling

- Discovery timeout leaves the device list unchanged and says that nothing new was found.
- Pairing expiry deletes the attempt. The user starts again.
- Transport drop marks the transfer interrupted and keeps enough local state to retry.
- Signaling disconnect does not delete a local session that is still moving bytes on a nearby path.
- Revocation is checked at session start and on a regular revalidation when internet exists. The revalidation interval is **NEEDS VERIFICATION**.
- Backend outage: local paired transfer still works. New remote sessions do not.
- Clock skew can break short-lived pairing. The allowed skew is an open protocol issue.

## Technology candidates

None of these are accepted architecture.

### Android: Kotlin and Jetpack Compose

- **Why it is the candidate:** Official Android guidance is Kotlin-first, and Compose is the recommended native UI toolkit, including adaptive layouts for phones and tablets.
- **Alternative:** Java with View-based XML. Still supported, and more legacy code uses it. New UI would fight the current Android docs.
- **Trade-off:** Compose skill ramp versus long-term alignment with Android samples.
- **Constraint:** Nearby radios and MediaProjection are platform APIs. Compose does not remove permission or version rules.
- **Still to verify:** minimum SDK that still supports the chosen nearby API on the founder's devices.

### Windows: C# and .NET

- **Why it is the candidate:** First-party language and runtime for Windows applications, with maintained UI stacks documented by Microsoft (WPF and Windows Forms are named from the C# guide; WinUI was not separately verified in this pass).
- **Alternative:** a native C++ companion, or a cross-platform UI such as .NET MAUI. MAUI is named by Microsoft's C# docs as a mobile and desktop option. Whether it can host the Wi-Fi and filesystem behavior LINK needs is **NEEDS VERIFICATION**.
- **Trade-off:** C# is productive on Windows. A cross-platform UI can hide the Win32 APIs the companion actually needs.
- **Constraint:** the companion must be a real Windows process. Electron or a browser shell is not assumed and is not proposed as the native path.
- **Still to verify:** Wi-Fi Direct or other nearby stacks available to a desktop .NET app. Android's Wi-Fi Direct guide does not document a Windows peer.

### Web: Next.js and TypeScript

- **Why it is the candidate:** One TypeScript codebase for the signed-in dashboard, with server-side routes if the dashboard needs them.
- **Alternative:** a static frontend plus the Nest API only. Simpler operationally.
- **Trade-off:** Next.js can blur "website" and "backend." Project LINK should still keep device signaling and authorization in the API service so Android and Windows are not special-cased through a website.
- **Constraint:** browser sandbox. No privileged Windows operations.
- **Still to verify:** hosting choice. Not part of this task.

### Backend: NestJS and TypeScript

- **Why it is the candidate:** Structured TypeScript services and a documented WebSocket gateway model.
- **Alternative:** a smaller HTTP framework (Nest itself names Express, Fastify, and Hono as underlying or alternative styles) or a different language the security reviewer prefers.
- **Trade-off:** Nest adds structure and dependencies. A small API might not need it for phase 1.
- **Constraint:** long-lived signaling connections. Serverless timeouts are a risk if someone later deploys this as a short-lived function. **NEEDS VERIFICATION** against the chosen host.
- **Still to verify:** auth library. No library is selected here.

### Database: PostgreSQL

- **Why it is the candidate:** A maintained relational database for users, devices, and session metadata. Current official docs were reviewed at a documentation-home-page level.
- **Alternative:** SQLite for a single-node prototype. Poor fit once more than one API instance must share device state.
- **Trade-off:** PostgreSQL is another service to run. Metadata volume for LINK should stay small if contents are not stored.
- **Constraint:** backups will contain public keys and account identifiers. Backup access is an operator trust issue.
- **Still to verify:** hosting, encryption at rest, and the migration tool. No migration is created in this task.

### Signaling: WebSockets

- **Why it is the candidate:** Both peers can receive signaling as soon as it is sent.
- **Alternative:** HTTP long polling. Simpler on hostile networks, worse latency, easy to get stuck behind caches.
- **Trade-off:** WebSockets need a process that stays up. Nest's gateway docs also warn that connection hooks are not, by themselves, an authorization gate. Guards or connection middleware must authenticate the socket.
- **Constraint:** authenticate before accepting a signaling message. An open socket is not authorization.
- **Still to verify:** socket.io versus `ws`, and how Android and .NET clients will speak the same protocol.

### Remote realtime: WebRTC with STUN and TURN

- **Why it is the candidate:** Documented peer connections for media and for arbitrary data, with ICE for NAT traversal.
- **Alternative:** a TLS connection that always relays through the backend. Easier to debug and easier to violate the "backend does not see contents" rule if termination happens on the server.
- **Trade-off:** WebRTC setup is harder, especially on native Android and Windows, where a browser API is not automatically present. Native WebRTC libraries are **NEEDS VERIFICATION**.
- **Constraint:** signaling is still required. STUN does not punch through every NAT. TURN is the fallback and sees packet sizes and addresses even when payload encryption holds.
- **Still to verify:** library choice, mobile battery cost, and whether file transfer should use WebRTC data channels or a separate authenticated HTTPS upload that is still end-to-end encrypted. The second option is not designed here.

### Nearby: Nearby Connections, Wi-Fi Direct, and Bluetooth

- **Nearby Connections:** Offline, both sides accept, bytes (32 KB limit documented), files of any size, and streams. Point-to-point strategy is the documented high-bandwidth one-to-one option, with an approximate radio range of about 100 m that will vary in real rooms. Sources: [overview](https://developers.google.com/nearby/connections/overview), [strategies](https://developers.google.com/nearby/connections/strategies). Depends on Google Play services. Windows support is **NEEDS VERIFICATION** and is not described in the overview that was read.
- **Wi-Fi Direct:** Android documents peer links without an access point, WPA2, and no need for an internet connection. Apps targeting Android 13 or higher declare `NEARBY_WIFI_DEVICES`. Discovery APIs also require location mode. Android does not support Wi-Fi ad-hoc mode. Source: [Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct). Windows interoperability is **NEEDS VERIFICATION**.
- **Bluetooth:** Android documents Classic Bluetooth for connections and data, and BLE for lower power. Source: [Bluetooth overview](https://developer.android.com/develop/connectivity/bluetooth). Appropriate role: discovery assistance or small control messages. Not the pipe for a 1 GB movie. Nearby Connections already uses Bluetooth or BLE as part of a wider stack and uses Wi-Fi for the high-bandwidth cases. That is a reason to prefer Nearby Connections on supported Android devices instead of writing a Bluetooth file sender.

## What is intentionally not decided

- Final pairing cryptography.
- Minimum Android and Windows versions.
- TURN hosting.
- Whether phase 1 needs a user account or only device keys.
- Native WebRTC library.
- Windows UI toolkit.
- How a device without Google Play services gets a nearby path.
