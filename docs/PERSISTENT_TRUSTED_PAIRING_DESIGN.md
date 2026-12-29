# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.1, Revision 3.3.1)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.1 (independent protocol-accuracy and security-specification corrections `CHT-01`–`CHT-10` applied to Revision 3.3, preserving `F-01`–`F-13`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. **NO pairing, QR, reconnect, TLS, Forget, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `c516c29284df704c3bdf41e74872b5fd26795fa2` (18 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol, TLS 1.3 encrypted transport / `SSLEngine` framing, `Payload.Type.STREAM` support, Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` advertising, `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`c516c29284df704c3bdf41e74872b5fd26795fa2`):

| Capability | Verified Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator CI does **not** prove physical offline connectivity). Accepts **`Payload.Type.BYTES` only** (ignores non-`BYTES`; **no `STREAM`**, **no `getRawAuthenticationToken()`**, **not TLS-ready**). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed connect / digits `7442` / bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `nearby/NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `protocol/PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `nearby/NearbyConnectionsAdapter.kt`, `state/PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing with 16-hex `sessionId` correlation (≤1,024 B; v1 rejected) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `protocol/PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `permissions/NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `transport/LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256, `setUserAuthenticationRequired(false)`) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/AndroidKeystoreDeviceIdentityProvider.kt` (line 105) |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(Exposes `insertPendingPeer`, `revokePeer`, `deletePendingPeer`, `renameDisplayLabel`, `forgetDisplayLabel`, `updateLastSeen` — **`insertActivePeer` and `forgetActivePeer` do NOT exist yet**)* | `trust/TrustedDeviceStore.kt`, `trust/SqliteTrustedDeviceStore.kt`, `trust/TrustedDeviceSchema.kt` |
| Existing `CapabilityCodec.decodeStrict()` | **Verified (permits `.trim()` / `removeSurrounding("\"")` / duplicate-key leniency — NOT canonical for cross-platform signing)** | `trust/TrustedDeviceModels.kt` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `identity/LocalIdentityBootstrap.kt`, `state/PrototypeViewModel.kt`, `ui/screens/HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `state/PrototypeViewModel.kt`, `nearby/NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `insertActivePeer`, `forgetActivePeer`, QR pairing (`LKPR`), TLS 1.3 encrypted transport, binary capability codec, `RECONNECT` & E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.1 Independent Audit Corrections (`CHT-01`–`CHT-10`)

| ID | Issue Identified in Rev 3.3 Audit | Revision 3.3.1 Correction | Section / Status |
| --- | --- | --- | --- |
| **CHT-01** | Same RFC 9266 exporter reused across Flow A and Flow B on the same TLS connection | Treated Flow A and Flow B as **two distinct authentication-mechanism instances**; Flow B opens a **separate TLS 1.3 connection** with its own fresh RFC 9266 exporter (Connection 1 closes immediately after Flow A). Documented exact RFC 9266 inputs (`"EXPORTER-Channel-Binding"`, zero-length context ≠ `null`, 32 B output, NOT an AEAD key) and trade-offs vs. single-instance alternative. | §3.1, §3.2, §7.1 / **`U-1` Open** |
| **CHT-02** | Imprecise `"cannot complete the TLS handshake"` wording conflated transparent forwarding with terminating MitM | Split relay threat model into (1) **transparent byte-forwarding relay** (shared TLS session & exporter; DoS/metadata possible; TLS does **not** prove physical proximity) and (2) **terminating MitM relay** (two TLS sessions, different exporters; outer TLS handshake may complete, app-layer auth fails closed). | §3.5 / **Resolved** |
| **CHT-03** | Called ephemeral-cert TLS 1.3 + app-layer P-256 signature `"mTLS"` | Renamed precisely to **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**; reserved `mTLS` strictly for pinned cert auth inside TLS. Separated all 4 security properties explicitly. | §3.1, §3.5 / **Resolved** |
| **CHT-04** | Stock Android TLS exporter API compatibility understated for API 26–30 | Added explicit API 26–28 / 29–30 / 31–35 matrix (`SSLEngines` API 29, `exportKeyingMaterial` API 31; `byte[0]` ≠ `null`; bundled `org.conscrypt` caveats & unverified runtime items). | §3.3 / **Open (`U-1`)** |
| **CHT-05** | `.NET` `SslStream.ExportKeyingMaterial` availability phrased ambiguously | Recorded verified `dotnet/runtime#112529` status (`open`, `api-approved`, milestone **`Future`**, **NOT released** as of 2026-10-01), exact 2026-09-29 approved signature, prototype Linux/Windows/macOS/Android backing, and Schannel TLS 1.3 Windows 11/Server 2022+ note. Preserved as blocker. | §3.3 / **Open (`U-1`, `U-9`)** |
| **CHT-06** | Described Nearby `Payload.Type.STREAM` as `"continuous duplex streams"` | Corrected: each `STREAM` payload is **one-way** (`InputStream`/`ParcelFileDescriptor`); compared two paired one-way `STREAM`s vs. reliable ordered framed `BYTES` adapter (≤32 KB). Noted `NearbyConnectionsAdapter.kt` is `BYTES`-only today. | §3.4 / **Resolved** |
| **CHT-07** | `sessionGeneration` check/use race during `Forget`/`Revoke` | Specified **per-peer serial actor / operation gate** with explicit linearization point, revocation/forget barrier, cancellation/await of in-flight ops, honest caveat for irreversible OS/network side effects, and zero UI-thread locks over disk I/O. | §6.2, §6.4 / **Resolved** |
| **CHT-08** | Proposed SQL lacked exact schema v1 column names and `(fingerprint, device_id)` collision checks | Wrote exact parameterized SQL predicates using actual `TrustedDeviceSchema.kt` v1 columns for `insertActivePeer` (checking **both** `public_key_fingerprint` & `device_id` + mismatch handling), `forgetActivePeer`, `revokePeer`, and legacy `PENDING` cleanup. | §6.1–§6.3 / **Resolved** |
| **CHT-09** | Missing literal binary golden test vectors | Generated and embedded exact, reproducible Python 3.15.0 binary golden test vectors (3 valid + 11 invalid `cap_list` cases, `RFC9266_LABEL`, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, consent/reconnect sig input hashes) with exact inputs and script note; marked KT/.NET execution as future. | §4.6 / **Resolved** |
| **CHT-10** | Broken `Section 9.1` cross-reference and unspecified tentative pre-`0x03` rate limits | Added `### 9.1` with explicit tentative per-endpoint, global, window, max-concurrent, and cooldown policy (`U-6`), unauth-vs-auth contrast table, and burst/sustained spam abuse tests in §10.1. Verified zero dangling cross-references. | §9.1, §10.1 / **Resolved** |

### 2.2 Third Security Review Finding Matrix (`F-01`–`F-13`, Preserved)

| ID | Severity | Finding (Third Review, 2026-12-29) | Revision 3.3 / 3.3.1 Disposition | Status |
| --- | --- | --- | --- | --- |
| **F-01** | **Critical** | `getRawAuthenticationToken()` lacks documented min length, entropy, and uniqueness guarantees (`U-1`) | Preserved `U-1` as **HARD BLOCKER**; 3-way comparison updated with RFC 9266 §4.1 lifecycle, Android API 26–35 matrix, `.NET #112529` status, and Nearby `STREAM` vs. `BYTES` semantics (§3). | **Open — Hard Blocker (`U-1`)** |
| **F-02** | **High** | 80-bit SAS displayed without explicit user match-confirmation gate (`U-3`) | Mandatory 3-gate state machine before `0x05 PAIR_CONSENT` (§5.3 Step 8). | **Specified (needs review)** |
| **F-03** | **High** | Missing `insertActivePeer` / `forgetActivePeer` contracts, lock/I/O gap, Forget vs. in-flight race, directional storage ambiguity (`U-5`) | Exact SQL predicates on v1 schema, per-peer serial actor revocation barrier, attempt latch, and local-only grant honesty (§6). | **Specified (needs review)** |
| **F-04** | **High** | Non-canonical JSON capability encoding risks Kotlin / C#/.NET signature divergence | Strict binary canonical `cap_list` + reproducible golden vectors + TCB caveat (§4.1, §4.4, §4.6). | **Specified (needs review)** |
| **F-05** | **High** | Flow A → Flow B transition race | Under Rev 3.3.1 (`CHT-01`), Connection 1 **closes** after Flow A completes; Flow B opens a **separate TLS 1.3 connection** with its own exporter (plus bounded `COMMITTING_A` state guard for premature reconnects, §7.2). | **Specified (needs review)** |
| **F-06** | **High** | Lack of end-to-end payload confidentiality against terminating relays (`U-10`) | Preserved `U-10` as **hard gate before any data feature**; separated transparent vs. terminating relay models (§3.5). | **Open — Hard Gate (`U-10`)** |
| **F-07** | **Medium** | Observable `endpoint_tag` enables zero-camera QR-burn DoS | Pre-`0x03` unauthenticated noise rate-limited (does not burn QR) per §9.1; authenticated invalid proof consumes QR. | **Specified (needs review)** |
| **F-08** | **Medium** | `0x11 RECONNECT_INIT` discloses static peer IDs & `pairing_hash` before Responder proves key | Outer authenticated encrypted channel (`U-10` / TLS 1.3) required before reusing `RECONNECT` on LAN/remote (§7.3). | **Specified (needs review)** |
| **F-09** | **Medium** | Unsigned `PAIR_ABORT` (`0x06`) must be scoped to active `peerId` | Required strict `event.peerId == activeAttempt.peerId` (§4.5). | **Specified (needs review)** |
| **F-10** | **Medium** | Responder must not send application requests before verifying `0x13` | Send prohibition enforced for both roles (§7.4). | **Specified (needs review)** |
| **F-11** | **Low** | 36-byte `"LK1:"` + 32-hex `endpoint_tag` needs API 26–28 BLE ad length check | Physical test `P10` (§5.1, §10.2). | **Specified (test pending)** |
| **F-12** | **Low** | QR decoder libraries (e.g., ZXing) produce immutable `String` copies of `qr_secret` | Documented explicitly (§5.2, §9.2). | **Documented** |
| **F-13** | **Low** | Key possession vs. human tap caveat; unified generic external error on DB insert fail | Unified `0x06(0x0004)` + explicit TCB caveat (§4.4, §4.5, §5.3). | **Specified (needs review)** |

---

## 3. Channel Binding (`U-1`), TLS 1.3 Comparison & End-to-End Encryption (`U-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *`U-1` remains a hard blocker; `U-10` remains a hard gate before file/screen/clipboard/control features.*

### 3.1 Three-Way Secure Channel Architecture Comparison (`CHT-03`)

| Criterion | Option A: Nearby `getRawAuthenticationToken()` + `LKPR` | **Option B (Recommended to Evaluate): TLS 1.3 Encrypted Transport (RFC 8446) + Channel-Bound App-Layer Device Auth (RFC 9266)** | Option C: WebRTC DTLS-SRTP/DataChannel or Noise Protocol (`XX`/`IK`) |
| --- | --- | --- | --- |
| **Terminology precision (`CHT-03`)** | Bespoke `LKPR` over undocumented Play Services token | With ephemeral/self-signed certs + post-handshake Keystore P-256 sig: **NOT mTLS** — accurately called **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**. *(True TLS 1.3 mTLS applies only if pinned client/server certs are validated inside TLS `Certificate`/`CertificateVerify`.)* | **WebRTC:** DTLS 1.2/1.3 + SRTP + SCTP DataChannel. **Noise:** DH handshake framework (exact cipher suite must be selected). |
| **Standard / review maturity** | Bespoke over undocumented token contract | IETF RFC 8446 (TLS 1.3) + RFC 9266 (`tls-exporter`) | **WebRTC:** IETF standard. **Noise:** formally studied framework. |
| **Channel binding (`U-1`)** | **BLOCKED:** Google docs omit min length, entropy, and uniqueness guarantees. | **Native:** RFC 9266 `tls-exporter` binds app-layer P-256 signatures to the TLS 1.3 session transcript. **Must NOT be reused across separate auth-mechanism instances (RFC 9266 §4.1, see §3.2).** | **WebRTC:** DTLS fingerprint pinned via authenticated signaling. **Noise:** handshake hash `h`. |
| **E2E confidentiality (`U-10`)** | **NONE** beyond outer Nearby link (terminating relay sees plaintext). | **Full E2E AEAD** (`TLS_AES_128_GCM_SHA256` / `TLS_AES_256_GCM_SHA384` / `TLS_CHACHA20_POLY1305_SHA256`). | **Full E2E AEAD** (DTLS-SRTP/SCTP or Noise AEAD). |
| **Android Keystore P-256 integration** | Direct (`SHA256withECDSA`). | **Preferred clean design:** ephemeral TLS 1.3 cert + post-handshake P-256 `AndroidKeyStore` signature over RFC 9266 exporter (avoids unverified Conscrypt/BoringSSL proxy-key `CertificateVerify` pitfalls). | **WebRTC:** ephemeral cert + P-256 binding. **Noise:** software ephemeral DH + Keystore static sig. |
| **Android exporter API (`CHT-04`)** | N/A | Stock `SSLEngines.exportKeyingMaterial` requires **API 31+** (Project LINK minSdk is **26**). Requires fallback evaluation (e.g., bundled `org.conscrypt:conscrypt-android`, §3.3). | **WebRTC:** large native binary (`~15–30 MB`). **Noise:** no first-party stdlib. |
| **C#/.NET Windows interop (`CHT-05`)** | Custom binary parser & signer. | `SslStream` supports TLS 1.3, **but** `ExportKeyingMaterial` is **`api-approved` / milestone `Future` — NOT released** (`dotnet/runtime#112529`, §3.3). **Windows blocker.** | Separate native/third-party library required. |
| **Nearby transport fit (`CHT-06`)** | `Payload.Type.BYTES` (≤32 KB). | Framed `BYTES` adapter (TLS records ≤16 KB) **or** **two paired one-way `STREAM` payloads** (§3.4). Current `NearbyConnectionsAdapter.kt` is `BYTES`-only. | **WebRTC:** built for UDP/ICE. **Noise:** fits `BYTES`. |
| **Initial QR trust bootstrap** | QR pins `issuer_spki_sha256`, `qr_secret`, `endpoint_tag`. | Same 98-byte QR. Establish TLS 1.3, extract RFC 9266 exporter (32 B), run Flow A `LKPR` QR auth, **close TLS Connection 1 immediately**; open **separate TLS Connection 1b** for Flow B (§3.2, §7.1). | Same QR; binds `h`/DTLS fingerprint to `qr_secret`. |
| **Migration cost & risk** | Low code change, **unacceptable unverified risk (`U-1`, `U-10`)**. | Moderate (Android API 26–30 exporter + `.NET #112529` blocker + `SSLEngine` framing over `LocalTransport`). | **High** locally; reserve WebRTC for Phase 4+ remote NAT traversal. |

### 3.2 Exact RFC 9266 `tls-exporter` Inputs & §4.1 Single-Use Lifecycle (`CHT-01`)

**Exact RFC 9266 §2 inputs (mandatory for Option B; zero deviation permitted):**
- **Label:** ASCII `EXPORTER-Channel-Binding` — exact **24 bytes**, **NO terminating NUL** (`0x4558504f525445522d4368616e6e656c2d42696e64696e67`).
- **Context:** **zero-length byte string** (`ByteArray(0)` in Kotlin, `ReadOnlySpan<byte>.Empty` in C#). **MUST NOT pass `null`!** (RFC 5705 differentiates absent/`null` context from an explicit zero-length context, producing completely different bytes.)
- **Output length:** **32 bytes**.
- **Usage restriction:** The exporter output is a **channel-binding input only**. It **MUST NOT** be used directly as an AEAD encryption key, MAC key, or general-purpose secret.

**RFC 9266 §4.1 lifecycle decision (`CHT-01`):**
RFC 9266 §4.1 requires that `tls-exporter` **MUST NOT** be used for more than one authentication-mechanism instance on a given TLS connection, and the TLS connection **MUST** close immediately after the upper-layer authentication protocol concludes.

- **Selected design (Revision 3.3.1 — strict separation):** Treat **Flow A** (initial QR pairing, `0x01`–`0x05`) and **Flow B** (immediate post-consent confirmation, `0x11`–`0x13`) as **two distinct authentication-mechanism instances**. Therefore:
  1. **Flow A** runs on **TLS Connection 1** with `exporter_A`. Immediately after Flow A completes (both `0x05` exchanged & local DB commit attempted, or abort), **TLS Connection 1 MUST be closed**.
  2. **Flow B** opens a **separate TLS Connection 1b** (with a fresh TLS 1.3 handshake and **fresh** `exporter_B != exporter_A`) before exchanging `0x11`–`0x13` with fresh 32-byte nonces.
  3. **Flow C** (later reconnect) opens **TLS Connection 2** with its own **fresh** `exporter_C`.
  - **Trade-off:** Adds one TLS 1.3 handshake (and transport session reset if running 1-to-1 over Nearby) immediately after pairing consent, in exchange for unambiguous RFC 9266 §4.1 compliance and preserving Flow B as a genuinely fresh post-commit confirmation handshake.
  - **Rejected alternative (recorded for reviewers):** Defining `Flow A → Flow B` as a *single* upper-layer authentication-mechanism instance with one exporter and one completion point (closing TLS only after `0x13`). Not adopted here because it changes Flow B's semantics from an independent post-commit handshake to a continuation phase of Flow A; `U-1` remains **open** until reviewers ratify the chosen lifecycle.
  - **Explicit prohibition:** Do **NOT** reuse a single TLS exporter across separate authentication-mechanism instances merely by adding different ASCII domain labels or hash prefixes.

### 3.3 Android & .NET Exporter API Compatibility Matrices (`CHT-04`, `CHT-05`)

**Android API 26–35 compatibility matrix (`CHT-04`):**

| Android API Level | Stock `android.net.ssl.SSLEngines` | Stock `exportKeyingMaterial` | Option B Support Status | Notes & Caveats |
| --- | --- | --- | --- | --- |
| **API 26–28** (Android 8.0–9) | Unavailable (added API 29) | Unavailable (added API 31) | **Unsupported on stock platform** | Needs bundled provider (e.g., `org.conscrypt:conscrypt-android`) or raising `minSdk` to 31 (not decided). |
| **API 29–30** (Android 10–11) | Available | Unavailable (added API 31) | **Unsupported on stock platform** | Same gap as API 26–28; hidden `com.android.org.conscrypt` is restricted and prohibited. |
| **API 31–35** (Android 12–15) | Available | Available (`SSLEngines.exportKeyingMaterial(engine, label, context, length)`) | **Released platform API** (runtime check still PENDING) | Returns `null` if handshake incomplete/closed. Pass `ByteArray(0)` — **never `null`** — for RFC 9266 zero-length context! |
| **Bundled `org.conscrypt:conscrypt-android`** (API 26–35 evaluation) | Ships own `Conscrypt` provider | `Conscrypt.exportKeyingMaterial(...)` | **Experimental / UNVERIFIED in Project LINK** | Requires spike verifying: exact pinned version, API 26–35 compatibility, native `.so` APK size & ABIs, supply-chain/CVE update cadence, and interaction with `AndroidKeyStore` (avoided if using ephemeral TLS cert + post-handshake Keystore signature). |

**`.NET` Windows / cross-platform status (`CHT-05` — verified via GitHub API on `dotnet/runtime#112529`):**

| Item | Verified Status | Details |
| --- | --- | --- |
| **Issue** | `dotnet/runtime#112529` (`open`) | *"[API Proposal]: Export Keying Material for TLS sessions"*, updated `2026-10-01`. |
| **Labels / Milestone** | `api-approved`, `area-System.Net.Security`, milestone **`Future`** | **NOT released in any shipping .NET runtime.** Treat as an **explicit architecture blocker** under `U-1` / `U-9` until shipped or replaced by a verified library/native bridge. |
| **Approved API shape (2026-09-29)** | Proposed for `System.Net.Security.SslStream` | `ExportKeyingMaterial(ReadOnlySpan<byte> label, Span<byte> destination)` and `ExportKeyingMaterial(ReadOnlySpan<byte> label, ReadOnlySpan<byte> context, Span<byte> destination)` *(note ongoing placement discussion on `#112529` regarding `SslStream` vs. `TlsSession`)*. |
| **Linux / Unix backing** | OpenSSL `SSL_export_keying_material` | Validated in community prototype (`rzikm/dotnet-runtime`), not yet merged. |
| **Windows backing** | User-mode Schannel `SECPKG_ATTR_KEYING_MATERIAL_INFO` / `SECPKG_ATTR_KEYING_MATERIAL` | Validated in prototype; native TLS 1.3 requires **Windows 11 / Windows Server 2022+**. Kernel-mode Schannel unsupported. |
| **macOS / Android backing** | `PlatformNotSupportedException` in prototype | Not covered by `#112529` prototype. |

### 3.4 Nearby Connections Transport Framing Comparison (`CHT-06`)

*Verified repo fact:* `NearbyConnectionsAdapter.kt` currently accepts **`Payload.Type.BYTES` only** (ignores non-`BYTES`, caps at 32 KB, does **not** implement `STREAM`, and is **not** TLS-ready).

| Criterion | Option (a): Two Paired One-Way `Payload.Type.STREAM` Payloads | Option (b): Reliable Ordered Framed Byte-Stream Adapter over `Payload.Type.BYTES` (≤32 KB) |
| --- | --- | --- |
| **Directionality** | `Payload.fromStream` wraps an `InputStream`/`ParcelFileDescriptor` outgoing and `payload.asStream().asInputStream()` incoming. **Each `STREAM` payload is strictly one-way (NOT a bidirectional `DuplexStream`).** Requires sending 1 `STREAM` A→B and 1 `STREAM` B→A, paired explicitly by control metadata. | Reuses single logical bidirectional channel of `BYTES` payloads (each tagged with sequence/stream header + length). |
| **Close / EOF semantics** | Closing sender's `OutputStream` sends EOF / auto-closes receiver's `InputStream`; abrupt drops surface via `PayloadTransferUpdate` status. | Explicit close/reset frame + existing `onDisconnected` / `sessionGeneration` cleanup. |
| **TLS 1.3 record fit (≤16 KB)** | Natural streaming fit, **but** requires managing 2 concurrent stream threads, pairing order, and cancellation races. | Simple fit: TLS record max plaintext is 16 KB (≤17 KB with record header + AEAD tag), fitting comfortably inside Nearby's 32 KB `BYTES` limit without fragmentation. |
| **Backpressure & buffering** | OS pipe buffer handles blocking I/O; deadlocks possible if read/write loops aren't strictly decoupled. | Explicit bounded queue + `PayloadTransferUpdate.Status.SUCCESS` flow control prevents OOM or silent drops. |
| **Implementation status** | **Not implemented** in `NearbyConnectionsAdapter.kt`. | **Not implemented** (current adapter only sends standalone `LINKPROTO` v2 datagrams). |

**Spike recommendation (NOT approved):** Benchmark Option (b) first for TLS 1.3 control/handshake records (≤16 KB fits cleanly inside 32 KB `BYTES` with single-channel framing), and evaluate Option (a) only if large continuous file transfers show throughput/backpressure gains.

### 3.5 Separation of Security Properties & Relay Threat Model (`CHT-02`, `CHT-03`, `U-10`)

| Property | Provided By | NOT Provided By |
| --- | --- | --- |
| **1. Transport peer authentication** | Pinned certificate verified inside TLS handshake (true mTLS only) | Unpinned ephemeral/self-signed TLS cert |
| **2. Channel confidentiality & integrity** | TLS 1.3 AEAD (`AES-GCM` / `ChaCha20-Poly1305`) or WebRTC DTLS-SRTP | Plain `ECDSA` signatures, `HMAC` tags, or unencrypted Nearby `BYTES` |
| **3. App-layer P-256 identity verification** | ECDSA signatures verified against QR `issuer_spki_sha256` or stored `ACTIVE` SPKI over RFC 9266 exporter | Nearby `authenticationDigits`, display names, or outer Wi-Fi encryption |
| **4. User consent & local app authorization** | Mandatory 3-gate local approval + 5-point server-side check against local `ACTIVE` DB grant | Remote signatures or global `both_ready` Booleans |

**Relay Threat Model (`CHT-02`):**
1. **Transparent byte-forwarding relay (`A ↔ M ↔ B`, unmodified ciphertext):**
   - M forwards raw TLS records between A and B without terminating TLS.
   - Genuine endpoints A and B share the **same** TLS 1.3 session and the **same** RFC 9266 `tls-exporter` value.
   - M **cannot** decrypt, read, or modify application payloads, **but CAN** forward, delay, drop packets (DoS), and observe metadata (timing, frame sizes, endpoints).
   - **Critical caveat:** **TLS 1.3 does NOT prove physical proximity!** A transparent relay can make a distant device appear reachable locally; user verification of physical device presence (SAS / physical QR scan) remains necessary.
2. **Terminating MitM relay (`A ↔ M` and `M ↔ B`, two separate TLS sessions):**
   - M terminates two independent TLS 1.3 connections — yielding **different** `exporter_AM != exporter_MB` values.
   - With ephemeral/self-signed transport certs, the **outer TLS 1.3 handshake MAY succeed** on both legs.
   - **Defense:** Application-layer authentication (pinned QR/DB P-256 signatures over the RFC 9266 exporter) **fails closed** because `exporter_AM != exporter_MB`, preventing trust establishment and aborting before any app data is accepted.

**Mandatory relay-interception test (before closing `U-1` / `U-10`):** Test both (1) transparent forwarding (verify ciphertext confidentiality, inability to tamper, and honest documentation of metadata/DoS/proximity limits) and (2) terminating MitM relay (verify app-layer auth fails closed under Option B despite outer TLS completing; verify plaintext exposure baseline under Option A without E2E TLS).

---

## 4. Formal Binary Protocol & Canonical Capability Encoding

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 4.1 Encoding Primitives, Safe Integers & Binary Capability List (`F-04`)

| Primitive | Exact Binary Representation |
| --- | --- |
| `uint8` / `uint16_be` / `uint32_be` | Unsigned 1 / 2 / 4 bytes, big-endian (network byte order) |
| `LP(x)` | `uint32_be(byte_length(x)) \|\| x` (empty = `0x00000000`, never omitted) |
| ASCII constant | Strict 7-bit US-ASCII, exact case, no null, no BOM, no trailing whitespace |
| `unverified_display_label` | Valid UTF-8 scalar values, sanitized (`SafeDisplayLabel.sanitize`: ≤40 code points, ≤120 UTF-8 bytes). Never hashed/signed. |
| `nonce` | 32 raw bytes from CSPRNG, fresh per attempt/handshake |
| `spki_der` | Canonical DER X.509 `SubjectPublicKeyInfo`, NIST P-256 (`secp256r1`, OID `1.2.840.10045.3.1.7`), **uncompressed point only** (exact **91 bytes**) |
| `spki_sha256` | `SHA-256(spki_der)` (exact **32 raw bytes**) |
| `device_id` | Locally derived only: `"dev_"` + 64 lowercase hex chars of `spki_sha256` |

**Strict Binary Canonical Capability Encoding (`cap_list`, replaces free-form JSON inside signed wire messages):**
```text
cap_list =
    uint16_be(count)           // 0 <= count <= MAX_CAP_COUNT (16)
    || LP(cap_key_1)           // strict 7-bit ASCII [a-z0-9_], 1 <= len <= MAX_CAP_KEY_LEN (32)
    || LP(cap_key_2)           // strictly ascending unsigned ASCII byte order: cap_key_i < cap_key_(i+1)
    || ...                     // NO duplicates permitted
    || LP(cap_key_count)
```
- **Rejection rules (Kotlin & C#/.NET):** `count > 16`; empty key; key length `> 32`; any byte outside `[a-z0-9_]`; unsorted or duplicate keys (`cap_key[i] >= cap_key[i+1]`); unknown/unapproved capability key (today **only** `"ping_pong"` is approved).
- Existing `CapabilityCodec.decodeStrict()` in `trust/TrustedDeviceModels.kt` is **lenient JSON** (allows `.trim()`, `removeSurrounding("\"")`, and duplicate keys) and must **NOT** be used as a wire/signing canonicalizer.
- **Safe unsigned 32-bit length handling:** Widen `body_len` and `LP(x)` lengths to unsigned 64-bit (`and 0xFFFF_FFFFL` in Kotlin; `BinaryPrimitives.ReadUInt32BigEndian` in C#). Bounds-check `length <= maxAllowed && length <= remainingBytes` **before** casting to signed `Int`/`int` or allocating buffers.

### 4.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

```text
frame =
    magic       (4 bytes, ASCII "LKPR")
    || version  (2 bytes, uint16_be = 0x0001)   // Pairing wire protocol v1 (Design Rev 3.3.1)
    || msg_type (1 byte,  uint8)
    || body_len (4 bytes, uint32_be)
    || body     (exact body_len bytes)
```

Header = **11 bytes**; `11 + body_len <= 2,048` (`body_len <= 2,037`). All valid frames are `< 400` bytes.

### 4.3 Strict Receiver Parsing Rules

Reject and abort (without modifying any `ACTIVE` or `REVOKED` DB row) on any of:
1. `received_bytes.size < 11` or `> 2,048`.
2. `magic != "LKPR"` or `version != 0x0001` (no downgrade).
3. Unregistered `msg_type`, or `msg_type` invalid for current role/state (see §7.2).
4. `body_len > 2,037` or `11 + body_len != received_bytes.size`.
5. Truncated/missing/trailing field bytes or wrong fixed length (`invitation_id != 16 B`, `endpoint_tag != 16 B`, `nonce != 32 B`, `spki_sha256 != 32 B`, `pairing_hash != 32 B`, `qr_tag != 32 B`, `reason_code != 2 B`).
6. Duplicate `msg_type` from the same peer on the same connection.
7. Invalid UTF-8 or `> 120` UTF-8 bytes in `unverified_display_label`.
8. Invalid `cap_list` (unsorted, duplicate, `> 16` items, `> 32` B key, bad chars, unknown/unapproved key).

### 4.4 Cryptographic Primitives & TCB Honesty

- `SHA-256` (FIPS 180-4), `HMAC-SHA-256` (RFC 2104, constant-time compare via `MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`), `ECDSA` NIST P-256 (`secp256r1`) + `SHA-256` (`SHA256withECDSA` ↔ `.NET` `Rfc3279DerSequence`).
- **SPKI:** Exact NIST P-256 parameter equivalence (`ECFieldFp`, `p`, `a`, `b`, `G`, `n`, `h=1`). **Reject compressed EC points unconditionally**; reject `POINT_INFINITY`, off-curve, explicit params, RSA, P-384, P-521, Ed25519, non-canonical DER.
- **Signatures:** Strict ASN.1 DER `SEQUENCE { r, s }` (no BER, no trailing bytes, no P1363). Low-S policy open (`U-4`); never use raw signature bytes as replay keys.
- **Self-pairing rejection:** Reject if `issuer_spki_sha256 == scanner_spki_sha256` (constant time).
- **TCB caveat (`F-04` / `F-13`):** A valid `0x05 PAIR_CONSENT` signature proves **possession of the peer's device identity key** — **NOT** cryptographically that a human physically tapped **Approve** on a compromised or rooted peer OS.

### 4.5 Registered `msg_type` Table & Peer-ID-Scoped Unsigned `PAIR_ABORT` (`F-09` / `F-13`)

**Roles (ALWAYS derived from local `connectionInfo.isIncomingConnection`, NEVER from peer input):**
- `QR_FIRST_PAIR`: `true` → `"ISSUER"`, `false` → `"SCANNER"`.
- `RECONNECT` (Flows B & C): `true` → `"RESPONDER"`, `false` → `"INITIATOR"`.

| Code | Name | Direction | Phase |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | Initial QR pairing (Stage 1, Conn 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | Initial QR pairing (Stage 1, Conn 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | Initial QR pairing (Stage 2, Conn 1) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | Initial QR pairing (Stage 2, Conn 1) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | Initial QR pairing (Step 8, Conn 1) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (never mutates DB) |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | Flow B (Conn 1b) or Flow C (Conn 2) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | Flow B (Conn 1b) or Flow C (Conn 2) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | Flow B (Conn 1b) or Flow C (Conn 2) |

**`PAIR_ABORT` (`msg_type = 0x06`, unsigned terminal notice):**
- Field: `LP(uint16_be(reason_code))` (exact 2 bytes). Never mutates DB rows.
- **Peer-ID scoping (`F-09`):** Receiver **must** verify `event.peerId == activeAttempt.peerId` before honoring `0x06`; unrelated/stale endpoint aborts are logged and ignored.
- **Generic reason codes (`F-13`):** `0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_OR_POLICY_REJECTED` *(unified generic code for unknown, existing `ACTIVE`, `REVOKED`, legacy `PENDING`, invalid sig, invalid HMAC, and DB insert failure — zero DB-state oracle!)*, `0x0005` `INVITATION_UNAVAILABLE`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `RATE_LIMITED`.

### 4.6 Reproducible Binary Golden Test Vectors (`CHT-09`)

> **Generation provenance:** All hex outputs below were computed directly with **Python 3.15.0** standard library (`hashlib`, `hmac`, `struct`) using synthetic test-only placeholder byte strings (NOT real keys, real QR secrets, or production exporters). **Cross-platform Kotlin and C#/.NET test execution is FUTURE work** (not yet run).

**Valid `cap_list` vectors:**

| Case | Keys | Bytes | Exact Hex |
| --- | --- | ---: | --- |
| `empty` | `[]` | 2 | `0000` |
| `single_ping_pong` | `["ping_pong"]` | 15 | `00010000000970696e675f706f6e67` |
| `multi_sorted_parser_only` *(parser test only; policy still rejects unknown caps)* | `["clipboard_read", "file_send", "ping_pong"]` | 46 | `00030000000e636c6970626f6172645f726561640000000966696c655f73656e640000000970696e675f706f6e67` |

**Invalid `cap_list` vectors (MUST reject in both Kotlin & C#/.NET):**

| Case | Bytes | Exact Hex |
| --- | ---: | --- |
| `unsorted` (`["ping_pong", "file_send"]`) | 28 | `00020000000970696e675f706f6e670000000966696c655f73656e64` |
| `duplicate` (`["ping_pong", "ping_pong"]`) | 28 | `00020000000970696e675f706f6e670000000970696e675f706f6e67` |
| `invalid_ascii_upper` (`["Ping_Pong"]`) | 15 | `00010000000950696e675f506f6e67` |
| `invalid_ascii_space` (`["ping pong"]`) | 15 | `00010000000970696e6720706f6e67` |
| `empty_key` (`[""]`) | 6 | `000100000000` |
| `unknown_cap` (`["screen_share"]`) | 18 | `00010000000c73637265656e5f7368617265` |
| `over_count_17` (`c00`..`c16`) | 121 | `00110000000363303000000003633031000000036330320000000363303300000003633034000000036330350000000363303600000003633037000000036330380000000363303900000003633130000000036331310000000363313200000003633133000000036331340000000363313500000003633136` |
| `over_key_len_33` (`"a" * 33`) | 39 | `000100000021616161616161616161616161616161616161616161616161616161616161616161` |
| `truncated_lp` (declares 9 B, has 5 B) | 11 | `00010000000970696e675f` |
| `trailing_bytes` (`["ping_pong"]` + `0xff`) | 16 | `00010000000970696e675f706f6e67ff` |
| `u32_high_bit_len` (`0x80000000`) | 6 | `000180000000` |

**Synthetic transcript golden vectors (`version = 0x0001`, big-endian `LP(x) = uint32_be(len) || x`):**
- Fixed test-only inputs:
  - `invitation_id` (16 B) = `0102030405060708090a0b0c0d0e0f10`
  - `endpoint_tag` (16 B) = `1112131415161718191a1b1c1d1e1f20`
  - `channel_binding` Flow A (32 B) = `0xAA` repeated 32 times
  - `issuer_spki_sha256` (32 B) = `0x11` repeated 32 times
  - `scanner_spki_sha256` (32 B) = `0x22` repeated 32 times
  - `issuer_nonce` (32 B) = `0x33` repeated 32 times
  - `scanner_nonce` (32 B) = `0x44` repeated 32 times
  - `qr_secret` (32 B) = `0x55` repeated 32 times
  - `rec_cb` Flow B/C separate exporter (32 B) = `0xBB` repeated 32 times
  - `rec_init_nonce` (32 B, initiator = scanner) = `0x66` repeated 32 times
  - `rec_resp_nonce` (32 B, responder = issuer) = `0x77` repeated 32 times
- Computed outputs:
  - `RFC9266_LABEL` (24 B, ASCII `"EXPORTER-Channel-Binding"`, no NUL): `4558504f525445522d4368616e6e656c2d42696e64696e67`
  - `E` (`len(input) = 236` B): `67b7630445e10a4ed65c2425f905a84b6e15403b20dc1a86a454426c1bb25ebb`
  - `T` (`len(input) = 307` B): `74b6148abf0fbec99250673f5b4027227cc3c8a7afed0c5c2fcac8105e1ed630`
  - `qr_tag` (`len(input) = 82` B, HMAC-SHA-256 with `qr_secret`): `a01a293ea969c93f14b94584c6c8aef5c7336ccbc778373e00b5da19ece5ba4f`
  - `sas_digest` (`len(input) = 63` B): `3a06255cdabb30607f1f4624a3ee2a87ff3aab21688844535ae7bfdfb5a80ee7`
  - `sas_80bit` (first 10 B): `3a06255cdabb30607f1f` (grouped: `3a06 255c dabb 3060 7f1f`)
  - `R` (`len(input) = 268` B, using separate `rec_cb`): `a391a9e6de56c67c51d2c53bcf4c2d47fdf6903d1a813ae976eeaee5f547339b`
  - `SHA-256(consent_scanner_input)` (`ROLE:SCANNER`, `["ping_pong"]`, `len = 108` B): `953270032542bdcc8cf4b11bae4886aefed0187d67a18b76029450a09554e1c2`
  - `SHA-256(reconnect_responder_input)` (`ROLE:RESPONDER`, `[]`, `len = 98` B): `1a070c2614be95f3127ab5e255d7ac2062c238c439d8e72983f97c44657c8ecd`

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row is written in this flow.*

### 5.1 QR Payload (98 Bytes), `endpoint_tag` & DoS-Safe Consumption (`F-07`, `F-11`)

- **Payload:** `version (2 B, uint16_be 0x0001) || invitation_id (16 B) || issuer_spki_sha256 (32 B) || qr_secret (32 B) || endpoint_tag (16 B)` = `82` B base + `16` B `endpoint_tag` = **`98` bytes** → **Base64URL without padding** (`131` chars).
- **`endpoint_tag` in Nearby metadata (`F-11`):** Fixed 36-byte pure 7-bit ASCII string `"LK1:" || lowercase_hex(endpoint_tag)`. Exact byte comparison only. **Pending physical check (`P10`):** verify 36-byte `endpointName` is never truncated/rejected on API 26–28 BLE fallback.
- **Monotonic timeouts (`SystemClock.elapsedRealtime()`):** QR display expiry `120 s`; per-message timeout `30 s`; user-consent timeout `60 s`.
- **DoS-safe invitation consumption (`F-07`):**
  - **Pre-proof noise (does NOT permanently consume the QR):** Unauthenticated connection connect/disconnect before `0x03`, or `0x01 PAIR_INIT` with wrong `invitation_id` / malformed frame. Release `IN_USE → UNUSED` and enforce the tentative rate limits in **§9.1**.
  - **Terminal consumption (`→ CONSUMED`, requires fresh QR):** (a) Pairing completed, (b) **authenticated** proof failure (invalid `qr_tag` or invalid `scanner_full_sig` in `0x03`), (c) user explicitly cancels, (d) post-proof failure/timeout/disconnect, or (e) 120 s monotonic expiry reached.

### 5.2 Canonical Transcripts `E`, `T`, `qr_tag`, `sas_80bit` & Secret Handling (`F-12`)

```text
channel_binding = <mandatory raw_auth_token under Option A (BLOCKED: U-1),
                   OR 32-byte RFC 9266 "EXPORTER-Channel-Binding" of Connection 1 under Option B>

E = SHA-256(
    LP("PROJECTLINK-PAIR-V1-EARLY") || LP(uint16_be(0x0001)) || LP("QR_FIRST_PAIR")
    || LP(invitation_id) || LP(endpoint_tag) || LP(channel_binding)
    || LP(issuer_spki_sha256) || LP(issuer_nonce) || LP(scanner_nonce)
)

T = SHA-256(
    LP("PROJECTLINK-PAIR-V1-FULL") || LP(uint16_be(0x0001)) || LP("QR_FIRST_PAIR")
    || LP(invitation_id) || LP(endpoint_tag) || LP(channel_binding)
    || LP(issuer_spki_sha256) || LP(scanner_spki_sha256)
    || LP(issuer_nonce) || LP(scanner_nonce) || LP(E)
)

early_issuer_sig_input = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER")  || LP("STAGE:EARLY") || LP(E)
scanner_full_sig_input = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:SCANNER") || LP("STAGE:FULL")  || LP(T)
issuer_full_sig_input  = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER")  || LP("STAGE:FULL")  || LP(T)
qr_tag_input           = LP("PROJECTLINK-PAIR-V1-QR-TAG") || LP("ROLE:SCANNER") || LP(T)
qr_tag                 = HMAC-SHA-256(key = qr_secret, msg = qr_tag_input)

sas_digest             = SHA-256(LP("PROJECTLINK-PAIR-V1-SAS") || LP(T))
sas_80bit              = sas_digest[0..9]   // 80 bits -> 20 hex chars (5x4 groups)
```
- **Best-effort memory zeroing (`F-12`):** Scanner zeros mutable `qr_secret` bytes immediately after computing `qr_tag` (before sending `0x03`); Issuer zeros immediately after checking `qr_tag` (pass or fail). Managed GC runtimes (ART/JVM, .NET GC) and QR decoder libraries (e.g., ZXing immutable `java.lang.String`) can leave transient heap copies beyond caller zeroing.

### 5.3 Ordered Message Flow & Mandatory 3-Gate SAS Confirmation (`F-02`)

- **Stage 0:** Verify `isIncomingConnection` role; obtain mandatory `channel_binding` (fail closed `0x06(0x0007)` if unavailable).
- **Scanner early local DB check (before `0x01`):** Check QR's `issuer_spki_sha256`; abort locally on `REVOKED`, `ACTIVE`, or legacy `PENDING` (zero Scanner data disclosed).
- **`0x01 PAIR_INIT` (`SCANNER → ISSUER`):** `LP(invitation_id) || LP(scanner_nonce)`. *(Zero Scanner identity disclosed.)* Issuer checks `UNUSED` + not expired, locks `IN_USE`, generates `issuer_nonce`, computes `E` & `issuer_early_sig`.
- **`0x02 PAIR_ISSUER_HELLO` (`ISSUER → SCANNER`):** `LP(issuer_spki_der) || LP(issuer_nonce) || LP(issuer_early_sig) || LP(issuer_display_label)`.
- **Step 3 (Scanner local):** Validate canonical uncompressed P-256 `issuer_spki_der`, verify `SHA-256(issuer_spki_der) == qr.issuer_spki_sha256` (constant time), compute `E`, verify `issuer_early_sig`.
- **`0x03 PAIR_SCANNER_PROOF` (`SCANNER → ISSUER`):** Compute `T`, `scanner_full_sig`, `qr_tag`; **best-effort zero `qr_secret`**; send `LP(scanner_spki_der) || LP(scanner_full_sig) || LP(qr_tag) || LP(scanner_display_label)`.
- **Step 5 (Issuer local):** Authenticate Scanner's key + `qr_tag` (constant time) + `scanner_full_sig`, **best-effort zero `qr_secret`** (pass/fail), reject self-pairing. On failure → consume QR, increment retry counter, send `0x06(0x0004)`. Check local DB: on `REVOKED` / `ACTIVE` / legacy `PENDING`, send generic `0x06(0x0004)` + show clear local-only message + consume QR.
- **`0x04 PAIR_ISSUER_PROOF` (`ISSUER → SCANNER`):** `LP(issuer_full_sig)`.
- **Step 7 (Scanner local):** Reject self-pairing; verify `issuer_full_sig`.
- **Step 8 — Mandatory 3-Gate Confirmation (`F-02`, 60 s monotonic timeout):**
  `0x05 PAIR_CONSENT` **MUST remain disabled and untransmittable** until **all 3 gates** are sequentially satisfied locally:
  1. **Gate 1:** Cryptographic pairing valid (Steps 3–7 passed).
  2. **Gate 2:** Explicit SAS match confirmation (`sas_80bit`, `5×4` hex groups; full 64-hex SHA-256 fingerprints in Device Details; separate tap/checkbox confirming *"Both phones show this exact code"*).
     - *Honest limitations:* Against a **copied QR**, attacker C and victim A show the same `sas_80bit` — SAS protects **only** if the victim compares both physical phones and rejects because B does not show that code. Against a **3-device relay**, SAS detects the relay **only** if `channel_binding` differs per leg (guaranteed under Option B terminating MitM; **NOT** proven under Option A `U-1`!).
  3. **Gate 3:** Explicit local capability approval (`cap_list`: what the *peer* may do on *this* device).
- **`0x05 PAIR_CONSENT` (both directions independently, once each):**
  `LP(granted_cap_list) || LP(consent_sig)`
  where `consent_sig` signs:
  `LP("PROJECTLINK-PAIR-V1-CONSENT") || LP(uint16_be(0x0001)) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(granted_cap_list)`
- **Step 9 — Commit `ACTIVE` directly (NO `PENDING` row!), then close TLS Connection 1 immediately (§3.2, §6.1, §7.2).**

---

## 6. Proposed Storage Contracts, Concurrency & `Forget` / `Revoke` (`F-03`, `CHT-07`, `CHT-08`)

**`PROPOSED — NOT YET IMPLEMENTED`** *(Actual schema table `trusted_peers` in `trust/TrustedDeviceSchema.kt` v1 has columns: `public_key_fingerprint`, `device_id`, `public_key_spki_der`, `display_label`, `platform`, `pairing_protocol_version`, `pairing_hash`, `status`, `created_at_epoch_ms`, `last_seen_at_epoch_ms`, `revoked_at_epoch_ms`, `revoked_reason`, `capabilities_json`. Existing `TrustedDeviceStore.kt` does NOT have `insertActivePeer` or `forgetActivePeer`.)*

### 6.1 `insertActivePeer` — Exact SQL & Collision Handling (`CHT-08`)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun insertActivePeer(request: NewActivePeerRequest): TrustStoreWriteResult
```
- **Local derivation & validation (before DB write):** Validate canonical uncompressed P-256 `public_key_spki_der`, compute `fp = lowercase_hex(SHA-256(spki_der))` (64 chars), derive `derived_id = "dev_" + fp` locally (never accept peer-supplied `device_id`), require `pairing_hash` length == 32 bytes, sanitize `display_label`, serialize only local approved `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`).
- **Transaction:** Single-writer **off-main-thread** executor using `BEGIN IMMEDIATE` (acquires reserved write lock immediately). *Note: Existing `SqliteTrustedDeviceStore.kt` currently uses `db.beginTransaction()` inside `synchronized(writeLock)`; proposed `insertActivePeer` retains atomic write locking with zero UI-thread blocking.*
- **Exact parameterized SQL conflict checks (checks BOTH `public_key_fingerprint` AND `device_id` uniqueness!):**
  ```sql
  -- Step 1: check by public_key_fingerprint (PRIMARY KEY)
  SELECT public_key_fingerprint, device_id, status
    FROM trusted_peers
   WHERE public_key_fingerprint = ?1
   LIMIT 1;

  -- Step 2: check by device_id (UNIQUE)
  SELECT public_key_fingerprint, device_id, status
    FROM trusted_peers
   WHERE device_id = ?2
   LIMIT 1;
  ```
  - If **neither** returns a row → proceed to Step 3.
  - If Step 1 and Step 2 return **different** rows, OR a returned row violates `device_id = 'dev_' || public_key_fingerprint` → **mismatched `(fingerprint, device_id)` collision** → roll back immediately, do **not** overwrite anything, return `DatabaseError("Integrity collision between public_key_fingerprint and device_id")`.
  - If existing `status = 'ACTIVE'` → return `ConflictActiveExists` (no overwrite).
  - If existing `status = 'REVOKED'` → return `ConflictRevokedExists` (no overwrite/delete).
  - If existing `status = 'PENDING'` → return `ConflictLegacyPendingExists` (no overwrite).
- **Step 3 — Conflict-safe insert (NO `INSERT OR REPLACE`!):**
  ```sql
  INSERT OR IGNORE INTO trusted_peers (
      public_key_fingerprint, device_id, public_key_spki_der, display_label,
      platform, pairing_protocol_version, pairing_hash, status,
      created_at_epoch_ms, last_seen_at_epoch_ms, revoked_at_epoch_ms,
      revoked_reason, capabilities_json
  ) VALUES (
      ?1, ?2, ?3, ?4, ?5, ?6, ?7, 'ACTIVE', ?8, NULL, NULL, NULL, ?9
  );
  ```
  Verify `changes() == 1` (`rowId != -1L`); if `0` / `-1L`, re-run Step 1 & Step 2 and return the exact typed conflict/collision result. Commit only on `changes() == 1`.
- **Directional storage honesty (Schema v1):** `trusted_peers.capabilities_json` persists **only the local grant** (what the *peer* may do on *this* device). The peer's grant (what *this* device may request) is kept **in memory only** from verified `0x05`/`0x12`/`0x13`.

### 6.2 `forgetActivePeer` — Per-Peer Serial Actor Barrier & Exact SQL (`CHT-07`, `CHT-08`)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun forgetActivePeer(fingerprintHex: String): TrustStoreWriteResult
```
- **Mandatory execution sequence (closes `sessionGeneration` check/use race, `CHT-07`):**
  1. Enqueue `ForgetBarrier` onto the peer's **per-peer serial actor** (runs off the main thread; **zero UI-thread locks across disk I/O**).
  2. **Linearization point:** Inside the serial actor, bump `sessionGeneration++`, transition gate state to `CLOSING`, clear in-memory effective capabilities to `emptySet()`, and reject all subsequently queued/incoming operations carrying any older `sessionGeneration`.
  3. Cooperatively cancel any cancellable in-flight operation and **await** completion (or confirm fence exit) before proceeding.
     - **Honest side-effect caveat:** Side effects already handed irreversibly to the OS/network before the linearization point (e.g., bytes already passed to `ConnectionsClient.sendPayload`) **cannot be undone** after dispatch.
  4. Initiate transport disconnect; stale callbacks arriving with an older `sessionGeneration` are discarded silently.
  5. On single-writer DB executor (`BEGIN IMMEDIATE`): inspect `status` by `public_key_fingerprint` — refuse `'REVOKED'` (`OperationBlocked`) and `'PENDING'` (`OperationBlocked`); execute:
     ```sql
     DELETE FROM trusted_peers
      WHERE public_key_fingerprint = ?1
        AND status = 'ACTIVE';
     ```
     Verify `deletedRows == 1` before committing; otherwise roll back and return `NotFound` / `DatabaseError`.
- Does **not** create a `REVOKED` tombstone; does **not** touch the remote device's DB; permits fresh QR pairing later.

### 6.3 `revokePeer` & Legacy `PENDING` Cleanup (`CHT-08`)

- **`revokePeer` (DB method exists; proposed per-peer serial actor wrapper NOT yet implemented):** Enters the exact same `RevokeBarrier` linearization point (§6.2) **before** executing:
  ```sql
  UPDATE trusted_peers
     SET status = 'REVOKED',
         revoked_at_epoch_ms = ?1,
         revoked_reason = ?2,
         capabilities_json = '{}'
   WHERE public_key_fingerprint = ?3
     AND status != 'REVOKED';
  ```
  Verify `updatedRows == 1`; retains immutable tombstone and 32-byte `pairing_hash`.
- **Legacy `PENDING` cleanup (existing `deletePendingPeer`):** Untrusted, zero caps, ineligible for reconnect. Requires explicit user confirmation:
  ```sql
  DELETE FROM trusted_peers
   WHERE public_key_fingerprint = ?1
     AND status = 'PENDING';
  ```

### 6.4 Attempt Latch & Cancel-vs-Commit Serialization (`F-03`, `CHT-07`)

- Run all pairing attempt transitions on a dedicated **single-threaded off-main-thread state actor** (`ACTIVE_ATTEMPT → COMMITTING → COMMITTED | TERMINATED`).
- When local Gate 3 approval and verified peer `0x05` are both present, transition atomically to `COMMITTING` and invoke `insertActivePeer` off the main thread.
- Cancel during `ACTIVE_ATTEMPT` → `TERMINATED`, discard late `0x05`, zero DB writes.
- Cancel during `COMMITTING` → set `cancelRequested = true`; after `insertActivePeer` completes: on DB failure → `TERMINATED`; on DB success → prompt user with **`Forget`** or **`Revoke`** (never silently discard a committed row!).

### 6.5 Asymmetric Recovery Procedure (A Forgets B, B Still `ACTIVE`)

1. A runs `forgetActivePeer(B)`. Next reconnect from B fails at A with generic `0x06(0x0004)`.
2. If A shows QR & B scans: B sees existing `ACTIVE` for A locally **before `0x01`**, shows *"Already saved — Tap Forget first to re-pair"*.
3. If B shows QR & A scans: after `0x03`, B sees existing `ACTIVE` for A, sends generic `0x06(0x0004)`, shows the same local prompt on B.
4. User taps **Forget** on B (`forgetActivePeer`). Both hold `Unknown` → fresh QR pairing succeeds cleanly (`REVOKED` tombstones untouched).

---

## 7. Flows A / B / C, Separate-Connection Lifecycle & Directional Enforcement (`CHT-01`, `F-05`, `F-08`, `F-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C (`CHT-01` Compliant)

| Flow | Underlying Transport | `channel_binding` | Roles (`isIncomingConnection`) | Messages |
| --- | --- | --- | --- | --- |
| **A. Initial QR pairing** | **TLS Connection 1** (closed immediately after Flow A concludes!) | `exporter_A` (Conn 1) | `ISSUER` (`true`) / `SCANNER` (`false`) | `0x01 → 0x02 → 0x03 → 0x04 → 0x05 (both)` |
| **B. Immediate post-consent confirmation** | **SEPARATE TLS Connection 1b** (fresh TLS 1.3 handshake!) | **FRESH `exporter_B != exporter_A`** (Conn 1b) | From Conn 1b's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |
| **C. Later trusted reconnect** | **NEW TLS Connection 2** after disconnect | **FRESH `exporter_C`** (Conn 2) | From Conn 2's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |

*(Under Option A — blocked by `U-1` — Connection 1 could not satisfy RFC 9266 §4.1.)*

### 7.2 Flow A → Flow B Transition Guard (`CHT-01`, `F-05`)

1. After both `0x05` are exchanged and each side finishes its own `insertActivePeer` commit, **Connection 1 MUST close cleanly** (per RFC 9266 §4.1).
2. `SCANNER` / `INITIATOR` opens **Connection 1b** for Flow B. If `INITIATOR` finishes committing slightly faster and `0x11` arrives on Connection 1b while `RESPONDER` is still inside `COMMITTING_A` finalizing its DB write, `RESPONDER` may **buffer at most ONE `0x11 RECONNECT_INIT`** (≤2,048 B, 30 s monotonic timer).
3. Duplicate `0x11`, premature `0x12`/`0x13`, or oversized frame during `COMMITTING_A` aborts immediately (`0x06(0x0003)`).
4. If `COMMITTING_A` fails/cancels → discard buffer and send generic `0x06(0x0004)`. If Flow B times out or drops → **do NOT auto-`Forget`**; user retries via **Flow C**.

### 7.3 Canonical Reconnect Transcript `R` & Identity Disclosure Limit (`F-08`)

```text
R = SHA-256(
    LP("PROJECTLINK-RECONNECT-V1-FULL") || LP(uint16_be(0x0001)) || LP("RECONNECT")
    || LP(channel_binding)                 // FRESH exporter_B (Flow B) or exporter_C (Flow C)
    || LP(original_pairing_hash)           // 32 bytes: stored T
    || LP(initiator_spki_sha256)           // 32 bytes
    || LP(responder_spki_sha256)           // 32 bytes
    || LP(initiator_nonce)                 // 32 bytes CSPRNG
    || LP(responder_nonce)                 // 32 bytes CSPRNG
)
responder_sig_input = LP("PROJECTLINK-RECONNECT-V1-SIG") || LP(uint16_be(0x0001)) || LP("ROLE:RESPONDER") || LP(R) || LP(responder_cap_list)
initiator_sig_input = LP("PROJECTLINK-RECONNECT-V1-SIG") || LP(uint16_be(0x0001)) || LP("ROLE:INITIATOR") || LP(R) || LP(initiator_cap_list)
```
- **`0x11 RECONNECT_INIT` (`INITIATOR → RESPONDER`):** `LP(original_pairing_hash) || LP(initiator_spki_sha256) || LP(responder_spki_sha256) || LP(initiator_nonce)`.
  - **Confidentiality limit (`F-08`):** Static IDs and `original_pairing_hash` precede Responder key proof. **Over untrusted LAN or remote transports, `RECONNECT` MUST run strictly inside an authenticated encrypted outer channel (`U-10` / TLS 1.3).**
- **`0x12 RECONNECT_RESPONDER_PROOF` (`RESPONDER → INITIATOR`):** `LP(responder_nonce) || LP(responder_cap_list) || LP(responder_sig)`.
- **`0x13 RECONNECT_INITIATOR_PROOF` (`INITIATOR → RESPONDER`):** `LP(initiator_cap_list) || LP(initiator_sig)`.
- Pre-check both sides BEFORE signing: local DB row is `ACTIVE`, stored key matches, `T` matches. Failed reconnect never modifies/erases/downgrades any existing row.

### 7.4 Directional Send Restriction & 5-Point Local Authorization (`F-10`, `CHT-07`)

- **Send prohibition before proof verification (`F-10`):** Responder MUST NOT transmit any app-level request until `0x13` is received and verified; Initiator MUST NOT transmit until `0x12` is verified AND `0x13` send succeeded.
- **Lost `0x13`:** Responder keeps Initiator's effective permissions at `{}` and serves zero requests.
- **Every incoming application operation MUST pass all 5 local checks inside the peer's serial actor (current `sessionGeneration`):**
  1. Local DB row is `ACTIVE` (not `REVOKED`, not legacy `PENDING`).
  2. Peer's fresh signature (`0x12`/`0x13`) verified on this session against stored key and matching `T`.
  3. Operation is in **this device's local grant** (`capabilities_json`).
  4. App security policy permits the operation.
  5. Required user-presence / action-specific authorization satisfied.
- Clear effective permissions immediately on disconnect, timeout, abort, `Forget`, `Revoke`, or verification failure.

---

## 8. Preserved Storage Protections & Identity-Key Auth Policy

- **Task 3.3B-2 invariants preserved:** Zero `INSERT OR REPLACE`; no `ACTIVE` overwrite; immutable `REVOKED` tombstones; retained 32-byte `pairing_hash`; `PENDING`/`REVOKED` carry `'{}'`; DB in `noBackupFilesDir` with WAL + `dataExtractionRules` + `fullBackupContent`.
- **Identity-key auth policy (`U-7`, awaiting review; NO code modified):** Verified `identity/AndroidKeystoreDeviceIdentityProvider.kt` line `105` uses `.setUserAuthenticationRequired(false)`. Proposed direction retains `false` for routine device auth/reconnect (avoiding `KeyPermanentlyInvalidatedException` identity loss), while requiring separate explicit authorization / user-presence / auth-bound keys for sensitive capabilities (screen capture, high-risk file access, device reset/revocation).

---

## 9. Retry, Cooldown, Rate-Limiting Policy & Offline QR Library

### 9.1 Proposed Unauthenticated Pre-Proof Rate-Limiting Policy (`CHT-10`, `U-6` Tentative)

> **Status: TENTATIVE / PROPOSED — awaiting security review under `U-6`.** Separate from the authenticated failure counter so nearby noise cannot burn every displayed QR.

| Parameter | Proposed Tentative Value | Behavior When Triggered |
| --- | --- | --- |
| **Per-endpoint pre-`0x03` limit** | **3** unauthenticated attempts per `endpointId` per **60 s** rolling window | Reject further connections from that `endpointId` for **30 s** cooldown (`0x06(0x0008)` `RATE_LIMITED`); **do NOT burn QR**. |
| **Global pre-`0x03` limit** | **10** unauthenticated attempts across all endpoints per **60 s** rolling window while a QR is displayed | Apply **15 s** global accept cool-off (`0x06(0x0008)`); **do NOT burn QR** and keep QR display visible to user. |
| **Max concurrent pre-`0x03` slots** | **1** active unauthenticated slot at a time | Extra simultaneous attempts rejected immediately with `0x06(0x0008)` without displacing the active slot. |
| **Per-attempt pre-`0x03` idle timeout** | **10 s** (monotonic) to receive valid `0x01` / `0x03` | Release `IN_USE → UNUSED` and increment pre-`0x03` counters. |

**Contrast: Unauthenticated Noise vs. Authenticated Proof Failure:**

| Event Type | Example | Consumes QR? | Increments Authenticated Cooldown? |
| --- | --- | --- | --- |
| **Unauthenticated pre-`0x03`** | Connect/disconnect before `0x03`, wrong `invitation_id`, malformed `0x01`, idle timeout | **NO** (releases `IN_USE → UNUSED`) | **NO** (counts against §9.1 limits only) |
| **Authenticated proof failure** | Invalid `qr_tag`, invalid `scanner_full_sig`, malformed `0x03`, SPKI/self-pair failure | **YES** (`→ CONSUMED`) | **YES** (3 fails → 60 s → 120 s → 240 s → 480 s → **900 s max**, no permanent lockout) |

### 9.2 Offline QR Library Assessment (`U-8`)

- Prefer offline Play-Services-free `CameraX + zxing-core`; request `CAMERA` only on Scan click; explicitly account for immutable `java.lang.String` heap exposure of decoded QR payloads (`F-12`). No dependency added yet.

---

## 10. Comprehensive Security Test Matrix

### 10.1 Automated JVM, Localhost & API 35 Emulator Tests (Future Implementation Gate)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes; peer-first `0x05` held in RAM only | Rev 3.2 | JVM + Emulator |
| 2 | Explicit 3-gate SAS confirmation blocks `0x05` until match + caps approved | **F-02** | JVM |
| 3 | `insertActivePeer` conflicts (`ACTIVE`, `REVOKED`, legacy `PENDING`, bad caps, bad `device_id`, **mismatched `(fingerprint, device_id)` collision**) | **F-03 / CHT-08** | Emulator |
| 4 | DB rollback on `insertActivePeer` failure + generic `0x06(0x0004)` | **F-03 / F-13** | Emulator |
| 5 | `forgetActivePeer` deletes `ACTIVE` only, refuses `REVOKED`/legacy `PENDING` | **F-03 / CHT-08** | Emulator |
| 6 | Per-peer serial actor revocation barrier: post-barrier ops rejected, in-flight ops fenced/awaited, stale callbacks dropped, irreversible send caveat honored | **F-03 / CHT-07** | JVM + Emulator |
| 7 | Cancel vs. incoming `0x05` / `COMMITTING` serialized by single-writer actor | **F-03** | JVM |
| 8 | All 3 valid + 11 invalid `cap_list` golden vectors (§4.6) | **F-04 / CHT-09** | Shared KT/.NET (future) |
| 9 | Transcript golden vectors (`RFC9266_LABEL`, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, sig hashes, §4.6) | **F-04 / CHT-09** | Shared KT/.NET (future) |
| 10 | **RFC 9266 §4.1 lifecycle:** Flow A closes Connection 1; Flow B opens **separate** Connection 1b with `exporter_B != exporter_A`; exporter reuse rejected | **CHT-01 / F-05** | JVM / Localhost |
| 11 | Flow A → B commit orderings + buffered `0x11` on Conn 1b + Flow C fallback | **F-05 / CHT-01** | JVM |
| 12 | **Transparent byte-forwarding relay** (shared session; ciphertext intact, tampering fails) vs. **terminating MitM relay** (two TLS sessions; outer TLS may succeed, app auth fails closed) | **CHT-02 / F-06 / U-10** | JVM / Localhost |
| 13 | Android exporter API guard: API 26–30 unavailable/fallback path vs. API 31–35; **explicit `byte[0]` vs. `null` context test** | **CHT-04** | JVM + Emulator |
| 14 | Nearby framing: **two paired one-way `STREAM`s** vs. **ordered framed `BYTES` adapter** (close/EOF, ≤16 KB TLS record, backpressure) | **CHT-06** | JVM |
| 15 | **Burst & sustained pre-`0x03` spam** (per-endpoint >3/60 s, global >10/60 s, concurrent >1): returns `0x06(0x0008)` without burning QR or hitting auth cooldown | **F-07 / CHT-10** | JVM |
| 16 | Authenticated invalid `qr_tag` in `0x03` permanently consumes QR & increments auth cooldown | **F-07** | JVM |
| 17 | Stray `0x06 PAIR_ABORT` from wrong `peerId` ignored | **F-09** | JVM |
| 18 | Responder attempts app request before verifying `0x13` (blocked) & lost `0x13` | **F-10** | JVM |
| 19 | Directional capability grant independence (A→B ≠ B→A) + 5-point server check | Rev 3.2 | JVM |
| 20 | One-sided `ACTIVE` recovery (`Forget` + fresh QR, no endless loop) | Rev 3.2 | Emulator |
| 21 | Stale/mismatched `T` in `RECONNECT` aborted (`0x06(0x0004)`); `ACTIVE` untouched | Rev 3.2 | JVM |
| 22 | Missing/`null`/empty `channel_binding` fails closed (`0x06(0x0007)`) | **F-01** | JVM |
| 23 | Compressed EC point, safe `uint32_be` overflow (`0x80000000`), truncated/trailing fuzz | **F-04** | Shared KT/.NET (future) |
| 24 | `RECONNECT` confidentiality gate (no unencrypted LAN/remote reuse) | **F-08** | JVM |
| 25 | Sensitive action requires separate auth/user-presence beyond identity proof | `U-7` | JVM |

### 10.2 Mandatory Physical-Phone Tests (Not Proven by JVM/Emulator)

| # | Scenario | Finding |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality (if Option A tested) | **F-01 / U-1** |
| P2 | ≥10 independent connections token smoke test (**NOT proof of uniqueness/entropy**) | **F-01 / U-1** |
| P3 | Three-device relay test (`A ↔ M ↔ B`): transparent forward + terminating MitM across Option A vs. Option B | **F-01 / CHT-02 / F-06** |
| P4 | API 26–35 + Play Services matrix (API 26–30 exporter gap / Conscrypt + token contract) | **F-01 / CHT-04 / U-1** |
| P5 | 80-bit SAS explicit confirmation UI + Device Details full 64-hex comparison | **F-02 / U-3** |
| P6 | Offline / airplane-mode-only Nearby pairing & reconnect | Core |
| P7 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Core |
| P8 | Real Android D2D backup migration (DB, WAL/SHM, identity do not migrate) | `U-9` |
| P9 | Real camera QR scan + `CAMERA` timing + ZXing `String` assessment | **F-12 / U-8** |
| P10 | API 26–28 BLE fallback check for 36-byte `"LK1:"` `endpoint_tag` advertisement | **F-11** |

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard selection — Option A (`getRawAuthenticationToken()`, undocumented min length/entropy/uniqueness) vs. **Option B (`TLS 1.3 encrypted transport + channel-bound app-layer device auth` via RFC 8446 + RFC 9266 `EXPORTER-Channel-Binding`; separate TLS connection per Flow A / B / C; blocked on Android API 26–30 exporter & `.NET #112529`!)** vs. Option C (WebRTC DTLS-SRTP for remote / Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** Review 3-gate **80-bit SAS** UX & explicit *"Both phones show this exact code"* confirmation.
- **`U-4`:** Low-S ECDSA normalization policy (Android Keystore `SHA256withECDSA` does not promise low-S).
- **`U-5`:** Approve proposed `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, single-writer actor, and legacy `PENDING` discard UX (schema v1 stores local grant only).
- **`U-6`:** Ratify authenticated retry/cooldown numbers (3 fails, 60 s → 15 min) + **tentative §9.1 pre-`0x03` rate limits** (3/endpoint/60 s, 10 global/60 s, 1 concurrent, 30 s / 15 s cooldowns) + revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Select offline QR library (`CameraX + zxing-core` vs. alternative), `CAMERA` timing, and `String` exposure handling.
- **`U-9`:** `.NET` **`dotnet/runtime#112529`** (`api-approved`, milestone **`Future`**, unreleased!) runtime exporter check for Windows/LAN + physical D2D migration test.
- **`U-10` (Hard Gate before data features):** End-to-end encrypted data channel providing payload confidentiality/integrity across Nearby, LAN, and future Windows/remote transports.

---

## 12. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0 (Task 3.3A) | 2026-12-28 | Antigravity | Initial codebase audit and pairing design. |
| Revision 1 (Task 3.3A Rev 1) | 2026-12-28 | Antigravity | QR-only pairing proposal, `PENDING`/`ACTIVE` model, strict tombstones, backup rules. |
| Revision 2 (Task 3.3B) | 2026-12-28 | Antigravity | `uint16_be` version, 82 B + 16 B = 98 B QR payload, `endpoint_tag`, no `INSERT OR REPLACE`, backup rules. |
| Revision 2 notes (Tasks 3.3C–3.3E.3) | 2026-12-28 | Antigravity | Local identity bootstrap, v1 two-phone test (`7442`), `LINKPROTO` v2, automated CI vs. pending offline/v2 checks. |
| Revision 3 (Task 3.3G) | 2026-12-29 | Antigravity | Formalized `LKPR` binary framing, mandatory `raw_auth_token` (`U-1`), two-stage QR pairing, `RECONNECT` (`R`), key-auth policy (`U-7`). |
| Revision 3.1 (Task 3.3G.1) | 2026-12-29 | Antigravity | Split `RECONCILE_STATE`, mandatory bilateral verify, expiry/clock-rollback, effective caps separation. |
| Revision 3.2 (Task 3.3G.2) | 2026-12-29 | Antigravity | Removed persisted `PENDING`, `Forget`/`Revoke`/legacy `PENDING`, generic `0x06(0x0004)`, `T` in `R`, Flows A/B/C, 80-bit SAS, `U-10`. |
| Revision 3.3 (Task 3.3G.3) | 2026-12-29 | Antigravity | Addressed `F-01`–`F-13`: 3-way channel-binding comparison, 3-gate SAS, `insertActivePeer`/`forgetActivePeer`, binary `cap_list`, `COMMITTING_A`, DoS-safe QR consumption, `0x11` outer-encryption rule, peer-ID-scoped `0x06`, Responder send ban before `0x13`, API 26–28 BLE test, ZXing caveat, unified `0x06(0x0004)`. |
| **Revision 3.3.1 (Task 3.3G.3.1)** | **2026-12-29** | **Antigravity** | **Applied independent technical-audit corrections `CHT-01`–`CHT-10`:** enforced separate TLS 1.3 connection for Flow B per RFC 9266 §4.1 with exact zero-length context inputs (`CHT-01`); split transparent-forwarding vs. terminating-MitM relay models (`CHT-02`); replaced imprecise `mTLS` wording with `TLS 1.3 encrypted transport + channel-bound application-layer device authentication` (`CHT-03`); added Android API 26–35 exporter compatibility matrix (`CHT-04`); recorded verified `dotnet/runtime#112529` status (`open`, `api-approved`, milestone `Future`, unreleased) (`CHT-05`); corrected Nearby `Payload.Type.STREAM` to one-way and noted `NearbyConnectionsAdapter.kt` is `BYTES`-only (`CHT-06`); specified per-peer serial actor revocation barrier (`CHT-07`); added exact parameterized SQL using real `TrustedDeviceSchema.kt` v1 columns + `(fingerprint, device_id)` collision check (`CHT-08`); embedded reproducible Python 3.15.0 binary golden test vectors (`CHT-09`); added missing `§9.1` tentative rate-limiting policy & burst/sustained spam tests (`CHT-10`). Fixed `AndroidKeystoreDeviceIdentityProvider.kt` line `105` reference. Expanded automated test matrix to 25 items. **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `U-1` and `U-10` remain hard blockers/gates.** |
