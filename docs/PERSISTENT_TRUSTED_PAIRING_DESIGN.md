# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.2, Revision 3.3.2)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.2 (applies findings `CHT-11`–`CHT-13` to Revision 3.3.1; preserves `CHT-01`–`CHT-10` and `F-01`–`F-13`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. **NO pairing, QR, reconnect, TLS, Forget, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `8a4c283bdc4c4838ca9f11d7725316d09be00f75` (19 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol (including `0x07 PAIR_ACTIVE_COMMIT_ACK`), TLS 1.3 encrypted transport / `SSLEngine` framing, `Payload.Type.STREAM` support, Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` advertising, `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`8a4c283bdc4c4838ca9f11d7725316d09be00f75`):

| Capability | Verified Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator CI does **not** prove physical offline connectivity). Accepts **`Payload.Type.BYTES` only** (ignores non-`BYTES`; **no `STREAM`**, **no multiplexed TLS**, **no `getRawAuthenticationToken()`**, **not TLS-ready**). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed connect / digits `7442` / bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `nearby/NearbyConnectionsAdapter.kt` |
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
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `insertActivePeer`, `forgetActivePeer`, QR pairing (`LKPR`), `0x07` ACK, TLS 1.3 encrypted transport, binary capability codec, `RECONNECT` & E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.2 Independent Audit Corrections (`CHT-11`–`CHT-13`, New)

| ID | Issue Identified in Rev 3.3.1 Review | Revision 3.3.2 Correction | Section / Status |
| --- | --- | --- | --- |
| **CHT-11** | Cited obsoleted RFC 8446 and overstated `null` vs. zero-length exporter divergence under TLS 1.3; missing RFC 9846 & Schannel analysis | Updated authoritative TLS 1.3 standard to **RFC 9846** (July 2026, obsoletes RFC 8446, updates RFC 5705), specifically **§7.5** where **no context (`null`/absent) equals empty context (`byte[0]`) under TLS 1.3**. Reconciled Android `SSLEngines` Javadoc (RFC 5705/TLS 1.2 wording) vs. Conscrypt/BoringSSL, added `org.conscrypt:conscrypt-android:2.10.0` (drops API ≤ 23; covers API 26–35), clarified Windows Schannel `cbContextValue = 0, pbContextValue = NULL` is **NOT automatically a TLS 1.3 blocker**, explicitly excluded TLS 1.2 from Option B, and re-verified `dotnet/runtime#112529` (`open`, `api-approved`, milestone `Future`, unreleased). | §3.1–§3.3, §10.1 / **`U-1` Open** |
| **CHT-12** | `0x05 PAIR_CONSENT` proves consent, not local `ACTIVE` DB commit completion; premature `0x11` & Nearby Connection 1b carrier lifecycle undefined | Adopted signed **`0x07 PAIR_ACTIVE_COMMIT_ACK`** (bound to `T`, local role, and Flow A `channel_binding`), emitted **only after** local `insertActivePeer` commits. Eliminated premature `0x11` buffering (`0x11` forbidden until `FLOW_A_COMPLETE` & Connection 1 closed). Defined **1 TLS 1.3 session per Nearby connection** (clean close + `disconnectFromEndpoint` + new Nearby Connection 1b for Flow B) and golden vectors for `0x07`. | §3.4, §4.5–§4.6, §5.3, §7.1–§7.2, §10.1 / **Specified (needs review)** |
| **CHT-13** | Malformed `0x03` and invalid `qr_tag` (failed HMAC) were misclassified as "authenticated failures" that burned the QR (and prematurely zeroed `qr_secret`) | Reclassified all pre-verification failures cleanly: malformed `0x03`, invalid `qr_tag`, **and** valid `qr_tag` with invalid `scanner_full_sig` do **NOT** permanently burn the QR (`IN_USE → UNUSED`) and do **NOT** zero Issuer's `qr_secret` prematurely. Issuer zeros `qr_secret` only after valid `qr_tag` + valid `scanner_full_sig` (Step 5) or terminal consumption. Documented copied-QR limit honestly; kept finite tentative §9.1 rate limits under `U-6`. | §5.1–§5.3, §9.1, §10.1 / **Specified (needs review)** |

### 2.2 Revision 3.3.1 Independent Audit Corrections (`CHT-01`–`CHT-10`, Preserved)

| ID | Issue Identified in Rev 3.3 Audit | Revision 3.3.1 / 3.3.2 Disposition | Section / Status |
| --- | --- | --- | --- |
| **CHT-01** | Same RFC 9266 exporter reused across Flow A and Flow B on the same TLS connection | Treated Flow A and Flow B as **two distinct authentication-mechanism instances**; Connection 1 closes after `FLOW_A_COMPLETE` (post-`0x07`), Flow B opens **separate TLS Connection 1b** with fresh `exporter_B != exporter_A`. Exact RFC 9266 inputs preserved; context semantics updated to RFC 9846 §7.5 (`CHT-11`). | §3.1, §3.2, §7.1 / **`U-1` Open** |
| **CHT-02** | Imprecise `"cannot complete the TLS handshake"` wording conflated transparent forwarding with terminating MitM | Separated (1) **transparent byte-forwarding relay** (shared TLS session & exporter; DoS/metadata; TLS does **not** prove physical proximity) and (2) **terminating MitM relay** (two TLS sessions, different exporters; outer TLS handshake may complete, app-layer auth fails closed). | §3.5 / **Specified** |
| **CHT-03** | Called ephemeral-cert TLS 1.3 + app-layer P-256 signature `"mTLS"` | Renamed precisely to **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**; reserved `mTLS` strictly for pinned cert auth inside TLS. | §3.1, §3.5 / **Specified** |
| **CHT-04** | Stock Android TLS exporter API compatibility understated for API 26–30 | API 26–28 / 29–30 / 31–35 matrix (`SSLEngines` API 29, `exportKeyingMaterial` API 31); updated in Rev 3.3.2 with `conscrypt-android:2.10.0` & RFC 9846 §7.5 (`CHT-11`). | §3.3 / **Open (`U-1`)** |
| **CHT-05** | `.NET` `SslStream.ExportKeyingMaterial` availability phrased ambiguously | Verified `dotnet/runtime#112529`: `open`, `api-approved`, `area-System.Net.Security`, milestone **`Future`** (**NOT released** as of `2026-10-01`). Preserved as blocker. | §3.3 / **Open (`U-1`, `U-9`)** |
| **CHT-06** | Described Nearby `Payload.Type.STREAM` as `"continuous duplex streams"` | Corrected: each `STREAM` payload is **one-way** (`InputStream`/`ParcelFileDescriptor`). Noted `NearbyConnectionsAdapter.kt` is `BYTES`-only today; Rev 3.3.2 defines 1-TLS-session-per-Nearby-connection carrier lifecycle (`CHT-12`). | §3.4 / **Specified** |
| **CHT-07** | `sessionGeneration` check/use race during `Forget`/`Revoke` | Specified **per-peer serial actor / operation gate** with explicit linearization point, revocation/forget barrier, cancellation/await of in-flight ops, irreversible side-effect caveat, and zero UI-thread locks over disk I/O. | §6.2, §6.4 / **Specified** |
| **CHT-08** | Proposed SQL lacked exact schema v1 column names and `(fingerprint, device_id)` collision checks | Exact parameterized SQL predicates using actual `TrustedDeviceSchema.kt` v1 columns for `insertActivePeer`, `forgetActivePeer`, `revokePeer`, and legacy `PENDING` cleanup. | §6.1–§6.3 / **Specified** |
| **CHT-09** | Missing literal binary golden test vectors | Embedded reproducible Python 3.15.0 binary golden test vectors (3 valid + 11 invalid `cap_list`, `RFC9266_LABEL`, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, consent/reconnect/**and `0x07` commit-ack** sig input hashes). KT/.NET execution is future work. | §4.6 / **Specified** |
| **CHT-10** | Broken `Section 9.1` cross-reference and unspecified tentative pre-`0x03` rate limits | Added `### 9.1` tentative rate-limiting policy (`U-6`), updated in Rev 3.3.2 per `CHT-13`, plus burst/sustained spam abuse tests in §10.1. | §9.1, §10.1 / **Specified** |

### 2.3 Third Security Review Finding Matrix (`F-01`–`F-13`, Preserved)

| ID | Severity | Finding (Third Review, 2026-12-29) | Revision 3.3 / 3.3.1 / 3.3.2 Disposition | Status |
| --- | --- | --- | --- | --- |
| **F-01** | **Critical** | `getRawAuthenticationToken()` lacks documented min length, entropy, and uniqueness guarantees (`U-1`) | Preserved `U-1` as **HARD BLOCKER**; updated to **RFC 9846 §7.5** + RFC 9266 §4.1 lifecycle + Android API 26–35 / Conscrypt / Schannel / `.NET #112529` analysis (§3). | **Open — Hard Blocker (`U-1`)** |
| **F-02** | **High** | 80-bit SAS displayed without explicit user match-confirmation gate (`U-3`) | Mandatory 3-gate state machine before `0x05 PAIR_CONSENT` (§5.3 Step 8). | **Specified (needs review)** |
| **F-03** | **High** | Missing `insertActivePeer` / `forgetActivePeer` contracts, lock/I/O gap, Forget vs. in-flight race, directional storage ambiguity (`U-5`) | Exact SQL predicates on v1 schema, per-peer serial actor revocation barrier, attempt latch, and local-only grant honesty (§6). | **Specified (needs review)** |
| **F-04** | **High** | Non-canonical JSON capability encoding risks Kotlin / C#/.NET signature divergence | Strict binary canonical `cap_list` + reproducible golden vectors + TCB caveat (§4.1, §4.4, §4.6). | **Specified (needs review)** |
| **F-05** | **High** | Flow A → Flow B transition race | Superseded cleanly by bilateral **`0x07 PAIR_ACTIVE_COMMIT_ACK`** commit barrier + Connection 1 close + separate Nearby/TLS Connection 1b (`CHT-12`, §7.1–§7.2). | **Specified (needs review)** |
| **F-06** | **High** | Lack of end-to-end payload confidentiality against terminating relays (`U-10`) | Preserved `U-10` as **hard gate before any data feature**; separated transparent vs. terminating relay models (§3.5). | **Open — Hard Gate (`U-10`)** |
| **F-07** | **Medium** | Observable `endpoint_tag` enables zero-camera QR-burn DoS | Strengthened by `CHT-13`: malformed `0x03`, invalid `qr_tag`, and invalid `scanner_full_sig` do **not** burn QR; rate-limited under §9.1. | **Specified (needs review)** |
| **F-08** | **Medium** | `0x11 RECONNECT_INIT` discloses static peer IDs & `pairing_hash` before Responder proves key | Outer authenticated encrypted channel (`U-10` / TLS 1.3) required before reusing `RECONNECT` on LAN/remote (§7.3). | **Specified (needs review)** |
| **F-09** | **Medium** | Unsigned `PAIR_ABORT` (`0x06`) must be scoped to active `peerId` | Required strict `event.peerId == activeAttempt.peerId` (§4.5). | **Specified (needs review)** |
| **F-10** | **Medium** | Responder must not send application requests before verifying `0x13` | Send prohibition enforced for both roles (§7.4). | **Specified (needs review)** |
| **F-11** | **Low** | 36-byte `"LK1:"` + 32-hex `endpoint_tag` needs API 26–28 BLE ad length check | Physical test `P10` (§5.1, §10.2). | **Specified (test pending)** |
| **F-12** | **Low** | QR decoder libraries (e.g., ZXing) produce immutable `String` copies of `qr_secret` | Documented explicitly (§5.2, §9.2). | **Documented** |
| **F-13** | **Low** | Key possession vs. human tap caveat; unified generic external error on DB insert fail | Unified `0x06(0x0004)` + explicit TCB caveat (§4.4, §4.5, §5.3). | **Specified (needs review)** |

---

## 3. Channel Binding (`U-1`), Current TLS 1.3 Standard (RFC 9846) & E2E Encryption (`U-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *`U-1` remains a hard blocker; `U-10` remains a hard gate before file/screen/clipboard/control features.*

### 3.1 Three-Way Secure Channel Architecture Comparison (`CHT-03`, `CHT-11`)

| Criterion | Option A: Nearby `getRawAuthenticationToken()` + `LKPR` | **Option B (Recommended to Evaluate): TLS 1.3 Encrypted Transport (RFC 9846) + Channel-Bound App-Layer Device Auth (RFC 9266)** | Option C: WebRTC DTLS-SRTP/DataChannel or Noise Protocol (`XX`/`IK`) |
| --- | --- | --- | --- |
| **Terminology precision (`CHT-03`)** | Bespoke `LKPR` over undocumented Play Services token | With ephemeral/self-signed certs + post-handshake Keystore P-256 sig: **NOT mTLS** — accurately called **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**. *(True TLS 1.3 mTLS applies only if pinned client/server certs are validated inside TLS `Certificate`/`CertificateVerify`.)* | **WebRTC:** DTLS 1.2/1.3 + SRTP + SCTP DataChannel. **Noise:** DH handshake framework (exact cipher suite must be selected). |
| **Authoritative standard (`CHT-11`)** | Bespoke over undocumented token contract | **RFC 9846** (TLS 1.3, published **July 2026**; **obsoletes RFC 8446**, updates RFC 5705) + **RFC 9266** (`tls-exporter`). **TLS 1.2 strictly excluded / rejected.** | **WebRTC:** IETF standard. **Noise:** formally studied framework. |
| **Channel binding (`U-1`)** | **BLOCKED:** Google docs omit min length, entropy, and uniqueness guarantees. | **Native:** RFC 9266 `tls-exporter` derived via RFC 9846 §7.5 binds app-layer P-256 signatures to the TLS 1.3 session. **Single-use per auth-mechanism instance (RFC 9266 §4.1, see §3.2).** | **WebRTC:** DTLS fingerprint pinned via authenticated signaling. **Noise:** handshake hash `h`. |
| **E2E confidentiality (`U-10`)** | **NONE** beyond outer Nearby link (terminating relay sees plaintext). | **Full E2E AEAD** (`TLS_AES_128_GCM_SHA256` / `TLS_AES_256_GCM_SHA384` / `TLS_CHACHA20_POLY1305_SHA256`). | **Full E2E AEAD** (DTLS-SRTP/SCTP or Noise AEAD). |
| **Android Keystore P-256 integration** | Direct (`SHA256withECDSA`). | **Preferred clean design:** ephemeral TLS 1.3 cert + post-handshake P-256 `AndroidKeyStore` signature over RFC 9266 exporter (avoids unverified Conscrypt/BoringSSL proxy-key `CertificateVerify` pitfalls). | **WebRTC:** ephemeral cert + P-256 binding. **Noise:** software ephemeral DH + Keystore static sig. |
| **Android exporter API (`CHT-04`, `CHT-11`)** | N/A | Stock `SSLEngines.exportKeyingMaterial` requires **API 31+** (Project LINK minSdk is **26**). Evaluate bundled `org.conscrypt:conscrypt-android:2.10.0` (drops API ≤ 23; covers API 26–35, §3.3). | **WebRTC:** large native binary (`~15–30 MB`). **Noise:** no first-party stdlib. |
| **C#/.NET Windows interop (`CHT-05`, `CHT-11`)** | Custom binary parser & signer. | `SslStream` supports TLS 1.3, **but** `ExportKeyingMaterial` is **`api-approved` / milestone `Future` — NOT released** (`dotnet/runtime#112529`, §3.3). Schannel empty-context note is NOT automatically a TLS 1.3 blocker (`CHT-11`). | Separate native/third-party library required. |
| **Nearby transport fit (`CHT-06`, `CHT-12`)** | `Payload.Type.BYTES` (≤32 KB). | **1 TLS 1.3 session per Nearby connection** using framed `BYTES` adapter (TLS records ≤16 KB) or paired one-way `STREAM`s (§3.4). Current `NearbyConnectionsAdapter.kt` is `BYTES`-only. | **WebRTC:** built for UDP/ICE. **Noise:** fits `BYTES`. |
| **Initial QR trust bootstrap** | QR pins `issuer_spki_sha256`, `qr_secret`, `endpoint_tag`. | Same 98-byte QR. Establish TLS 1.3 (Conn 1), run Flow A (`0x01`–`0x05` → `insertActivePeer` → **`0x07`**), **close TLS + Nearby Connection 1**; open **separate Nearby + TLS Connection 1b** for Flow B (§3.2, §7.1–§7.2). | Same QR; binds `h`/DTLS fingerprint to `qr_secret`. |
| **Migration cost & risk** | Low code change, **unacceptable unverified risk (`U-1`, `U-10`)**. | Moderate (Android API 26–30 exporter + `.NET #112529` blocker + `SSLEngine` framing over `LocalTransport`). | **High** locally; reserve WebRTC for Phase 4+ remote NAT traversal. |

### 3.2 RFC 9846 §7.5 Exporter Semantics & RFC 9266 Inputs / §4.1 Lifecycle (`CHT-01`, `CHT-11`)

**Current TLS 1.3 exporter formula (RFC 9846, July 2026, Section 7.5 — obsoletes RFC 8446, updates RFC 5705):**
```text
TLS-Exporter(label, context_value, key_length) =
    HKDF-Expand-Label(
        Derive-Secret(Secret, label, ""),
        "exporter",
        Hash(context_value),
        key_length
    )
```
- **Context equivalence correction (`CHT-11`):** Under **RFC 9846 §7.5**, if no context is supplied in TLS 1.3, `context_value` defaults to the zero-length byte string (`""`). Therefore, **providing no context (`null`/absent) computes the EXACT same value as providing an explicit empty context (`byte[0]`) under TLS 1.3!**
  - *Historical contrast:* Only **older TLS versions (TLS 1.2 / RFC 5705)** distinguished omitted/no context from explicitly empty context.
  - *Normative rule in RFC 9846 §7.5:* Future specifications **MUST NOT** permit both an empty context and no context with the same label, and new uses *SHOULD* explicitly pass a context value even when empty.
- **TLS 1.2 exclusion (mandatory for Option B):** Option B **MUST negotiate TLS 1.3 strictly** and **reject/abort** any TLS 1.2 (or older) connection before invoking the exporter or running `LKPR`.

**Exact RFC 9266 §2 `tls-exporter` inputs (mandatory for Option B):**
- **Label:** ASCII `EXPORTER-Channel-Binding` — exact **24 bytes**, **NO terminating NUL** (`0x4558504f525445522d4368616e6e656c2d42696e64696e67`).
- **Context value:** **zero-length byte string** (`ByteArray(0)` in Kotlin, `ReadOnlySpan<byte>.Empty` in C# — always pass explicitly where the API permits).
- **Output length:** **32 bytes**.
- **Usage restriction:** Channel-binding input **only** — **MUST NOT** be used directly as an AEAD encryption key, MAC key, or general-purpose secret.

**RFC 9266 §4.1 lifecycle decision (`CHT-01`):**
RFC 9266 §4.1 mandates that `tls-exporter` **MUST NOT** be used for more than one authentication-mechanism instance on a given TLS connection, and the TLS connection **MUST** close immediately after the upper-layer authentication protocol concludes.
- **Flow A** (`0x01`–`0x05`, `insertActivePeer`, **`0x07`**) runs on **TLS Connection 1** (`exporter_A`). After `FLOW_A_COMPLETE`, **TLS Connection 1 closes immediately**.
- **Flow B** (`0x11`–`0x13`) runs on **separate TLS Connection 1b** (fresh TLS 1.3 handshake, fresh `exporter_B != exporter_A`).
- **Flow C** (`0x11`–`0x13`, later reconnect) runs on **new TLS Connection 2** (fresh `exporter_C`).
- **Explicit prohibition:** Never reuse one exporter across separate authentication-mechanism instances merely by adding different ASCII domain labels or hash prefixes.

### 3.3 Platform Exporter Compatibility Assessment (`CHT-04`, `CHT-05`, `CHT-11`)

| Platform / API | Availability & Version | Empty vs. `null` Context Semantics | Option B Status & Required Verification |
| --- | --- | --- | --- |
| **Android `android.net.ssl.SSLEngines.exportKeyingMaterial`** | `SSLEngines`: API 29+. `exportKeyingMaterial(engine, label, context, length)`: **API 31+** (Android 12–15). **Unavailable on stock API 26–30.** | **Doc discrepancy noted (`CHT-11`):** Android Javadoc states `null` ("no context") differs from `new byte[0]` ("empty context"), reflecting **RFC 5705 / TLS 1.2** wording. Under platform **Conscrypt/BoringSSL** on **TLS 1.3**, `null` and `new byte[0]` map identically per RFC 9846 §7.5 (distinct only on TLS 1.2). Project LINK **always passes `ByteArray(0)`** and **rejects TLS 1.2**. | **API 31–35:** Released API; real-device RFC 9266 parity & `null`-vs-empty test **PENDING**. **API 26–30:** **Unsupported on stock platform** (hidden `com.android.org.conscrypt` prohibited). |
| **Bundled Conscrypt (`org.conscrypt:conscrypt-android`)** | Latest verified release: **`2.10.0`** (released **2026-11-24**). Drops API ≤ 23 (**compatible with `minSdk 26` — API 26–35**). *Legacy note: `2.5.3` only needed for API ≤ 23.* Supports TLS 1.3 + `Conscrypt.exportKeyingMaterial(...)`. | Tracks BoringSSL/RFC specs: **distinct on TLS 1.2 (RFC 5705)**, **identical on TLS 1.3 (RFC 9846 §7.5)**. Returns `null` if handshake incomplete/closed; label must be ASCII. | **Experimental / UNVERIFIED in Project LINK.** Spike must verify pinned `2.10.0` (or latest patched release), API 26–35 runtime loading, native `.so` size/ABIs, CVE maintenance, and **cross-provider parity** against stock API 31–35 & Windows Schannel. |
| **Windows Schannel (`SECPKG_ATTR_KEYING_MATERIAL_INFO` / `SECPKG_ATTR_KEYING_MATERIAL`)** | User-mode SSPI (introduced Windows 10 / Server 2016); **native TLS 1.3 requires Windows 11 / Windows Server 2022+**. Kernel-mode Schannel unsupported. | Empty context represented as **`cbContextValue = 0`, `pbContextValue = NULL`**. **Architectural correction (`CHT-11`):** Schannel's inability to distinguish explicitly empty from absent context is **NOT automatically an RFC 9846 TLS 1.3 blocker**, because RFC 9846 §7.5 makes both identical under TLS 1.3! | **Runtime parity UNVERIFIED.** Must validate actual Windows 11 / Server 2022+ Schannel TLS 1.3 output (with `cbContextValue = 0, pbContextValue = NULL`, label `"EXPORTER-Channel-Binding"`, 32 B) directly against RFC 9266, Conscrypt, and OpenSSL before claiming compatibility. |
| **`.NET` (`dotnet/runtime#112529`)** | Freshly verified via GitHub API: **`state=open`**, labels **`api-approved, area-System.Net.Security`**, milestone **`Future`** (updated **`2026-10-01`**, 22 comments). **NOT released in any shipping .NET runtime.** | Approved shape (`2026-09-29`): `SslStream.ExportKeyingMaterial(ReadOnlySpan<byte> label, Span<byte> destination)` and `(ReadOnlySpan<byte> label, ReadOnlySpan<byte> context, Span<byte> destination)` *(placement discussion `SslStream` vs. `TlsSession` open)*. Prototype (`rzikm/dotnet-runtime`): Linux OpenSSL, Windows user-mode Schannel, **`PlatformNotSupportedException` on macOS/Android**. | **Explicit architecture blocker (`U-1` / `U-9`).** Do **NOT** describe this approved proposal as a released API. |

*Note: Do not assume compatibility from parameter names alone — every platform path must prove byte-for-byte **RFC 9266 / RFC 9846** parity in cross-platform tests (§10.1).*

### 3.4 Nearby Connections Transport Framing & Carrier Lifecycle (`CHT-06`, `CHT-12`)

*Verified repo fact:* `NearbyConnectionsAdapter.kt` currently accepts **`Payload.Type.BYTES` only** (ignores non-`BYTES`, caps at 32 KB, **no `STREAM`**, **no multiplexed TLS**, **no `getRawAuthenticationToken()`**, **not TLS-ready**).

**TLS record framing options (per single Nearby connection):**

| Criterion | Option (a): Two Paired One-Way `Payload.Type.STREAM` Payloads | Option (b): Reliable Ordered Framed Byte-Stream Adapter over `Payload.Type.BYTES` (≤32 KB) |
| --- | --- | --- |
| **Directionality** | `Payload.fromStream` wraps an `InputStream`/`ParcelFileDescriptor` outgoing and `payload.asStream().asInputStream()` incoming. **Each `STREAM` payload is strictly one-way (NOT a bidirectional `DuplexStream`).** Requires 1 `STREAM` A→B and 1 `STREAM` B→A paired by control metadata. | Reuses single logical bidirectional channel of `BYTES` payloads (tagged with sequence/length header). |
| **Close / EOF semantics** | Closing sender's `OutputStream` sends EOF / auto-closes receiver's `InputStream`; abrupt drops surface via `PayloadTransferUpdate`. | Explicit close/reset frame + `onDisconnected` / `sessionGeneration` cleanup. |
| **TLS 1.3 record fit (≤16 KB)** | Natural streaming fit, but requires 2 stream threads, pairing order, and cancellation handling. | Simple fit: TLS record max plaintext is 16 KB (≤17 KB with header + AEAD tag), fitting comfortably inside Nearby's 32 KB `BYTES` limit. |
| **Implementation status** | **Not implemented** in `NearbyConnectionsAdapter.kt`. | **Not implemented** (current adapter only sends standalone `LINKPROTO` v2 datagrams). |

**Decisive carrier lifecycle for Flow A → Flow B (`CHT-12`, recommended for v1):**
- **Policy: Exactly 1 TLS 1.3 session per Nearby connection.**
  1. **Flow A** runs on **Nearby Connection 1** carrying **TLS Connection 1** (`exporter_A`).
  2. Upon reaching **`FLOW_A_COMPLETE`** (local `insertActivePeer` committed **and** peer `0x07 PAIR_ACTIVE_COMMIT_ACK` verified), both devices send TLS `close_notify`, wait up to `2 s` for graceful TLS close, and **disconnect Nearby Connection 1** (`disconnectFromEndpoint`).
  3. **Flow B** opens a **fresh Nearby Connection 1b** (carrying a fresh **TLS Connection 1b** and `exporter_B != exporter_A`) before sending `0x11 RECONNECT_INIT`. *(Neither device may start Flow B until Connection 1 has closed!)*
  4. **Rationale:** Eliminates any need for an epoch-multiplexed framing layer over `BYTES`, eliminates stale Flow A `BYTES` leaking into Flow B's `SSLEngine`, keeps `isIncomingConnection` role derivation clean on every connection, and enforces RFC 9266 §4.1 cleanly.
  5. **Rejected alternative for v1:** Reusing one open Nearby `BYTES` carrier with an `epoch_id` demux wrapper (`epoch 1 → close_notify → epoch 2`). Deferred unless future physical-device benchmarks prove Nearby disconnect/reconnect latency harms UX.
- **Spike recommendation (NOT approved):** Benchmark Option (b) framed `BYTES` first for TLS 1.3 handshake/control records; evaluate Option (a) paired one-way `STREAM`s only if large continuous file transfers show measurable gains.

### 3.5 Separation of Security Properties & Relay Threat Model (`CHT-02`, `CHT-03`, `U-10`)

| Property | Provided By | NOT Provided By |
| --- | --- | --- |
| **1. Transport peer authentication** | Pinned certificate verified inside TLS handshake (true mTLS only) | Unpinned ephemeral/self-signed TLS cert |
| **2. Channel confidentiality & integrity** | TLS 1.3 AEAD (`AES-GCM` / `ChaCha20-Poly1305`) or WebRTC DTLS-SRTP | Plain `ECDSA` signatures, `HMAC` tags, or unencrypted Nearby `BYTES` |
| **3. App-layer P-256 identity verification** | ECDSA signatures verified against QR `issuer_spki_sha256` or stored `ACTIVE` SPKI over RFC 9266 exporter | Nearby `authenticationDigits`, display names, or outer Wi-Fi encryption |
| **4. User consent & local app authorization** | Mandatory 3-gate local approval + 5-point server-side check against local `ACTIVE` DB grant | Remote signatures or global `both_ready` Booleans |

**Relay Threat Model (`CHT-02`):**
1. **Transparent byte-forwarding relay (`A ↔ M ↔ B`, unmodified ciphertext):** Genuine endpoints share the **same** TLS 1.3 session and **same** RFC 9266 `tls-exporter`. M cannot decrypt or modify payloads, **but CAN** forward, delay, drop packets (DoS), and observe metadata (timing, sizes, endpoints). **TLS 1.3 does NOT prove physical proximity!**
2. **Terminating MitM relay (`A ↔ M` and `M ↔ B`, two separate TLS sessions):** Produces **different** `exporter_AM != exporter_MB`. With ephemeral/self-signed transport certs, the **outer TLS 1.3 handshake MAY succeed** on both legs, **but** app-layer authentication (pinned QR/DB P-256 signatures over the RFC 9266 exporter) **fails closed** because exporter values disagree.

**Mandatory relay-interception test (before closing `U-1` / `U-10`):** Test both transparent byte forwarding and terminating MitM relay (plus plaintext-exposure baseline under Option A without E2E TLS).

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
- Existing `CapabilityCodec.decodeStrict()` in `trust/TrustedDeviceModels.kt` is **lenient JSON** and must **NOT** be used as a wire/signing canonicalizer.
- **Safe unsigned 32-bit length handling:** Widen `body_len` and `LP(x)` lengths to unsigned 64-bit (`and 0xFFFF_FFFFL` in Kotlin; `BinaryPrimitives.ReadUInt32BigEndian` in C#). Bounds-check `length <= maxAllowed && length <= remainingBytes` **before** casting to signed `Int`/`int` or allocating buffers.

### 4.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

```text
frame =
    magic       (4 bytes, ASCII "LKPR")
    || version  (2 bytes, uint16_be = 0x0001)   // Pairing wire protocol v1 (Design Rev 3.3.2)
    || msg_type (1 byte,  uint8)
    || body_len (4 bytes, uint32_be)
    || body     (exact body_len bytes)
```

Header = **11 bytes**; `11 + body_len <= 2,048` (`body_len <= 2,037`). All valid frames are `< 400` bytes.

### 4.3 Strict Receiver Parsing Rules

Reject and abort (without modifying any `ACTIVE` or `REVOKED` DB row; **see §5.1 / §9.1 for QR-consumption rules — malformed `0x03` does NOT burn the QR!**) on any of:
1. `received_bytes.size < 11` or `> 2,048`.
2. `magic != "LKPR"` or `version != 0x0001` (no downgrade).
3. Unregistered `msg_type`, or `msg_type` invalid for current role/state (e.g., `0x07` before both `0x05` verified, or `0x11` on Connection 1 / before `FLOW_A_COMPLETE`, §7.2).
4. `body_len > 2,037` or `11 + body_len != received_bytes.size`.
5. Truncated/missing/trailing field bytes or wrong fixed length (`invitation_id != 16 B`, `endpoint_tag != 16 B`, `nonce != 32 B`, `spki_sha256 != 32 B`, `pairing_hash != 32 B`, `qr_tag != 32 B`, `reason_code != 2 B`).
6. Duplicate `msg_type` from the same peer on the same connection (including duplicate `0x07 PAIR_ACTIVE_COMMIT_ACK`).
7. Invalid UTF-8 or `> 120` UTF-8 bytes in `unverified_display_label`.
8. Invalid `cap_list` (unsorted, duplicate, `> 16` items, `> 32` B key, bad chars, unknown/unapproved key).

### 4.4 Cryptographic Primitives & TCB Honesty

- `SHA-256` (FIPS 180-4), `HMAC-SHA-256` (RFC 2104, constant-time compare via `MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`), `ECDSA` NIST P-256 (`secp256r1`) + `SHA-256` (`SHA256withECDSA` ↔ `.NET` `Rfc3279DerSequence`).
- **SPKI:** Exact NIST P-256 parameter equivalence (`ECFieldFp`, `p`, `a`, `b`, `G`, `n`, `h=1`). **Reject compressed EC points unconditionally**; reject `POINT_INFINITY`, off-curve, explicit params, RSA, P-384, P-521, Ed25519, non-canonical DER.
- **Signatures:** Strict ASN.1 DER `SEQUENCE { r, s }` (no BER, no trailing bytes, no P1363). Low-S policy open (`U-4`); never use raw signature bytes as replay keys.
- **Self-pairing rejection:** Reject if `issuer_spki_sha256 == scanner_spki_sha256` (constant time).
- **TCB caveat (`F-04` / `F-13`):** A valid `0x05 PAIR_CONSENT` or `0x07 PAIR_ACTIVE_COMMIT_ACK` signature proves **possession of the peer's device identity key** — **NOT** cryptographically that a human physically tapped **Approve** or that an untrusted OS genuinely committed to durable storage.

### 4.5 Registered `msg_type` Table & Peer-ID-Scoped Unsigned `PAIR_ABORT` (`F-09`, `F-13`, `CHT-12`)

**Roles (ALWAYS derived from local `connectionInfo.isIncomingConnection`, NEVER from peer input):**
- `QR_FIRST_PAIR`: `true` → `"ISSUER"`, `false` → `"SCANNER"`.
- `RECONNECT` (Flows B & C): `true` → `"RESPONDER"`, `false` → `"INITIATOR"`.

| Code | Name | Direction | Phase / Connection |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | Flow A Stage 1 (Conn 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | Flow A Stage 1 (Conn 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | Flow A Stage 2 (Conn 1) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | Flow A Stage 2 (Conn 1) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | Flow A Step 8 (Conn 1) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (never mutates DB) |
| **`0x07`** | **`PAIR_ACTIVE_COMMIT_ACK`** | **Both directions (once each)** | **Flow A Step 9 — strictly AFTER local `insertActivePeer` commits (Conn 1)** |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | Flow B (Conn 1b) or Flow C (Conn 2) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | Flow B (Conn 1b) or Flow C (Conn 2) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | Flow B (Conn 1b) or Flow C (Conn 2) |

**`PAIR_ABORT` (`msg_type = 0x06`, unsigned terminal notice):**
- Field: `LP(uint16_be(reason_code))` (exact 2 bytes). Never mutates DB rows.
- **Peer-ID scoping (`F-09`):** Receiver **must** verify `event.peerId == activeAttempt.peerId` before honoring `0x06`; unrelated/stale endpoint aborts are logged and ignored.
- **Generic reason codes (`F-13`):** `0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_OR_POLICY_REJECTED` *(unified generic code for unknown, existing `ACTIVE`, `REVOKED`, legacy `PENDING`, invalid sig, invalid HMAC, and DB insert failure — zero DB-state oracle!)*, `0x0005` `INVITATION_UNAVAILABLE`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `RATE_LIMITED`.

**`PAIR_ACTIVE_COMMIT_ACK` (`msg_type = 0x07`, signed commit barrier, `CHT-12`):**
- Field: `LP(commit_ack_sig)` (strict ASN.1 DER P-256 ECDSA signature).
- Signature input (domain-separated, bound to `T`, local role, and Flow A `channel_binding`):
  ```text
  commit_ack_sig_input =
      LP("PROJECTLINK-PAIR-V1-COMMIT-ACK")
      || LP(uint16_be(0x0001))
      || LP("ROLE:<ISSUER|SCANNER>")
      || LP(T)
      || LP(flow_a_channel_binding)
  ```
- **Invariant:** **MUST NEVER** be transmitted before local `insertActivePeer` returns committed `Success`. Does **not** carry capabilities.

### 4.6 Reproducible Binary Golden Test Vectors (`CHT-09`, `CHT-12`)

> **Generation provenance:** All hex outputs below were computed directly with **Python 3.15.0** standard library (`hashlib`, `hmac`, `struct`) using synthetic test-only placeholder byte strings (NOT real keys, real QR secrets, or production exporters). **Cross-platform Kotlin and C#/.NET execution is FUTURE work** (not yet run).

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
  - **`SHA-256(commit_ack_issuer_input)`** (`0x07`, `ROLE:ISSUER`, `len = 127` B): `be6d42f198ab86a7aab56f139e592593b1249ffb72d37031d69f5c340325a297`
  - **`SHA-256(commit_ack_scanner_input)`** (`0x07`, `ROLE:SCANNER`, `len = 128` B): `1f786886161c06cb32475ef68b010527c3fb4b97db067d2edb6b5c54572114e4`
  - `SHA-256(reconnect_responder_input)` (`ROLE:RESPONDER`, `[]`, `len = 98` B): `1a070c2614be95f3127ab5e255d7ac2062c238c439d8e72983f97c44657c8ecd`

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`, `CHT-13`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row is written in this flow.*

### 5.1 QR Payload (98 Bytes), `endpoint_tag` & DoS-Safe Invitation Consumption (`CHT-13`)

- **Payload:** `version (2 B, uint16_be 0x0001) || invitation_id (16 B) || issuer_spki_sha256 (32 B) || qr_secret (32 B) || endpoint_tag (16 B)` = `82` B base + `16` B `endpoint_tag` = **`98` bytes** → **Base64URL without padding** (`131` chars).
- **`endpoint_tag` in Nearby metadata (`F-11`):** Fixed 36-byte pure 7-bit ASCII string `"LK1:" || lowercase_hex(endpoint_tag)`. Exact byte comparison only. **Pending physical check (`P10`):** verify 36-byte `endpointName` is never truncated/rejected on API 26–28 BLE fallback.
- **Monotonic timeouts (`SystemClock.elapsedRealtime()`):** QR display expiry `120 s`; per-message timeout `30 s` (including `AWAIT_PEER_COMMIT_ACK`); user-consent timeout `60 s`; pre-`0x03` idle timeout `10 s`.

**Strict Invitation-Consumption Policy (`CHT-13` — NO attacker-controlled permanent QR burn!):**

| Event | Establishes | Burns QR (`→ CONSUMED`)? | `qr_secret` Handling on Issuer | Rate-Limit / Recovery |
| --- | --- | --- | --- | --- |
| Connect/disconnect before `0x03`, wrong `invitation_id`, malformed `0x01` | Unauthenticated noise | **NO** (`IN_USE → UNUSED`) | **Retained** in mutable RAM | §9.1 pre-proof rate limits (`0x06(0x0008)`) |
| **Malformed `0x03`** (parse/size/encoding error) | **Unauthenticated** (no sender auth) | **NO** (`IN_USE → UNUSED`) | **Retained** in mutable RAM | Reject `0x06(0x0003)` + §9.1 limits |
| **Invalid `qr_tag` / failed HMAC in `0x03`** | **Unauthenticated** (no proof of `qr_secret`) | **NO** (`IN_USE → UNUSED`) | **Retained** in mutable RAM | Reject `0x06(0x0004)` + §9.1 limits |
| **Valid `qr_tag`, invalid `scanner_full_sig` / SPKI / self-pair** | Knowledge of `qr_secret` **only** — **NOT** authenticated identity | **NO** (`IN_USE → UNUSED`, unless future explicit threat-model decision changes policy) | **Retained** in mutable RAM | Reject `0x06(0x0004)` + §9.1 limits |
| **Valid `qr_tag` + valid `scanner_full_sig`** | Verified possession of **both** `qr_secret` and private key matching `scanner_spki_der` | Proceeds to Step 5 DB check / `0x04` / 3-gate SAS | **Best-effort zeroed immediately** (never needed again!) | On Step 5 DB conflict → `CONSUMED` + `0x06(0x0004)` |
| **Post-Step-5 timeout / abort / disconnect** *(after `qr_secret` was zeroed)* | Authenticated attempt ended without completing | **YES** (`→ CONSUMED`, fresh QR required) | Already zeroed | User generates a fresh QR |
| **`FLOW_A_COMPLETE`** (`0x07` verified + local commit) | Pairing completed | **YES** (`→ CONSUMED`) | Already zeroed | Proceed to close Conn 1 → Flow B |
| **Explicit local user cancel** | Owner ended invitation | **YES** (`→ CONSUMED`) | **Best-effort zeroed immediately** | — |
| **120 s monotonic QR expiry** | Invitation expired | **YES** (`→ CONSUMED`) | **Best-effort zeroed immediately** | User displays a fresh QR |

- **Copied-QR limitation (honest statement):** Anyone who photographs or intercepts the displayed QR obtains `qr_secret` and can submit a valid `qr_tag` **and** their own valid P-256 `scanner_full_sig`, racing the intended Scanner and triggering Step 5 `qr_secret` zeroing. The **physical defense** is the **mandatory Gate 2 80-bit SAS comparison** (both physical phones must display the exact same 20-hex code; reject if the intended phone does not!) alongside short `120 s` expiry and private screen viewing.

### 5.2 Canonical Transcripts `E`, `T`, `qr_tag`, `sas_80bit` & Secret Handling (`F-12`, `CHT-13`)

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
- **Best-effort memory zeroing (`F-12`, `CHT-13`):**
  - **Scanner:** Zeros mutable `qr_secret` bytes immediately after computing `qr_tag` (before sending `0x03`).
  - **Issuer:** **Do NOT zero `qr_secret` on malformed `0x03`, invalid `qr_tag`, or invalid `scanner_full_sig`** (otherwise a nearby attacker could silently destroy the live QR). Best-effort zero immediately upon **Step 5 passing** (valid `qr_tag` + valid `scanner_full_sig`), explicit local cancel, or `120 s` expiry.
  - Managed GC runtimes (ART/JVM, .NET GC) and QR decoder libraries (e.g., ZXing immutable `java.lang.String`) can still leave transient heap copies beyond caller zeroing.

### 5.3 Ordered Message Flow & Bilateral Commit Barrier (`F-02`, `CHT-12`, `CHT-13`)

- **Stage 0:** Verify `isIncomingConnection` role; confirm TLS 1.3 (reject TLS 1.2) and obtain mandatory `channel_binding` (fail closed `0x06(0x0007)` if unavailable).
- **Scanner early local DB check (before `0x01`):** Check QR's `issuer_spki_sha256`; abort locally on `REVOKED`, `ACTIVE`, or legacy `PENDING` (zero Scanner data disclosed).
- **`0x01 PAIR_INIT` (`SCANNER → ISSUER`):** `LP(invitation_id) || LP(scanner_nonce)`. *(Zero Scanner identity disclosed.)* Issuer checks `UNUSED` + not expired, locks `IN_USE`, generates `issuer_nonce`, computes `E` & `issuer_early_sig`.
- **`0x02 PAIR_ISSUER_HELLO` (`ISSUER → SCANNER`):** `LP(issuer_spki_der) || LP(issuer_nonce) || LP(issuer_early_sig) || LP(issuer_display_label)`.
- **Step 3 (Scanner local):** Validate canonical uncompressed P-256 `issuer_spki_der`, verify `SHA-256(issuer_spki_der) == qr.issuer_spki_sha256` (constant time), compute `E`, verify `issuer_early_sig`.
- **`0x03 PAIR_SCANNER_PROOF` (`SCANNER → ISSUER`):** Compute `T`, `scanner_full_sig`, `qr_tag`; **best-effort zero Scanner's `qr_secret`**; send `LP(scanner_spki_der) || LP(scanner_full_sig) || LP(qr_tag) || LP(scanner_display_label)`.
- **Step 5 (Issuer local — strictly ordered per `CHT-13`):**
  1. Strict parse `0x03`. Malformed → release `IN_USE → UNUSED`, apply §9.1 limits, send `0x06(0x0003)`. *(Do **not** zero `qr_secret` or consume QR.)*
  2. Constant-time verify `qr_tag`. Failure → release `IN_USE → UNUSED`, apply §9.1 limits, send `0x06(0x0004)`. *(Do **not** zero `qr_secret` or consume QR.)*
  3. Validate canonical uncompressed P-256 `scanner_spki_der`, reject self-pairing, verify `scanner_full_sig`. Failure → release `IN_USE → UNUSED`, apply §9.1 limits, send `0x06(0x0004)`. *(Do **not** zero `qr_secret` or consume QR.)*
  4. **Now** both `qr_secret` and key possession are verified → **best-effort zero Issuer's `qr_secret`** immediately.
  5. Check local DB: on `REVOKED` / `ACTIVE` / legacy `PENDING`, mark QR `CONSUMED`, send generic `0x06(0x0004)`, show clear local-only message.
- **`0x04 PAIR_ISSUER_PROOF` (`ISSUER → SCANNER`):** `LP(issuer_full_sig)`.
- **Step 7 (Scanner local):** Reject self-pairing; verify `issuer_full_sig`.
- **Step 8 — Mandatory 3-Gate Confirmation (`F-02`, 60 s monotonic timeout):**
  `0x05 PAIR_CONSENT` **MUST remain disabled and untransmittable** until **all 3 gates** are sequentially satisfied locally:
  1. **Gate 1:** Cryptographic pairing valid (Steps 3–7 passed).
  2. **Gate 2:** Explicit SAS match confirmation (`sas_80bit`, `5×4` hex groups; full 64-hex SHA-256 fingerprints in Device Details; separate tap/checkbox confirming *"Both phones show this exact code"*).
  3. **Gate 3:** Explicit local capability approval (`cap_list`: what the *peer* may do on *this* device).
- **`0x05 PAIR_CONSENT` (both directions independently, once each):**
  `LP(granted_cap_list) || LP(consent_sig)` where `consent_sig` signs `LP("PROJECTLINK-PAIR-V1-CONSENT") || LP(uint16_be(0x0001)) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(granted_cap_list)`.
- **Step 9 — Direct `ACTIVE` Commit & Bilateral `0x07` Commit Barrier (`CHT-12`, NO `PENDING` row!):**
  1. Once both local Gate 3 consent and verified peer `0x05` are present, enter **`COMMITTING_A`** and run `insertActivePeer` off the main thread.
  2. **On local commit failure:** Never send `0x07`. Send generic `0x06(0x0004)`, close Connection 1.
  3. **On local commit success (and NOT cancelled):** Transmit signed **`0x07 PAIR_ACTIVE_COMMIT_ACK`** (bound to `T`, role, `flow_a_channel_binding`) and enter **`AWAIT_PEER_COMMIT_ACK`** (`30 s` monotonic timer).
  4. **On receiving & verifying peer `0x07`** (and own `0x07` sent): enter **`FLOW_A_COMPLETE`**, mark QR `CONSUMED`, gracefully close TLS Connection 1 (`close_notify`, wait ≤`2 s`), disconnect Nearby Connection 1, and only then permit **Flow B** on a fresh Nearby + TLS Connection 1b (§3.4, §7.2).

---

## 6. Proposed Storage Contracts, Concurrency & `Forget` / `Revoke` (`F-03`, `CHT-07`, `CHT-08`)

**`PROPOSED — NOT YET IMPLEMENTED`** *(Actual schema table `trusted_peers` in `trust/TrustedDeviceSchema.kt` v1 has columns: `public_key_fingerprint`, `device_id`, `public_key_spki_der`, `display_label`, `platform`, `pairing_protocol_version`, `pairing_hash`, `status`, `created_at_epoch_ms`, `last_seen_at_epoch_ms`, `revoked_at_epoch_ms`, `revoked_reason`, `capabilities_json`. Existing `TrustedDeviceStore.kt` does NOT have `insertActivePeer` or `forgetActivePeer`.)*

### 6.1 `insertActivePeer` — Exact SQL & Collision Handling (`CHT-08`)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun insertActivePeer(request: NewActivePeerRequest): TrustStoreWriteResult
```
- **Local derivation & validation:** Validate canonical uncompressed P-256 `public_key_spki_der`, compute `fp = lowercase_hex(SHA-256(spki_der))` (64 chars), derive `derived_id = "dev_" + fp` locally (never accept peer-supplied `device_id`), require `pairing_hash` length == 32 bytes, sanitize `display_label`, serialize only local approved `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`).
- **Transaction:** Single-writer **off-main-thread** executor using `BEGIN IMMEDIATE`. *Note: Existing `SqliteTrustedDeviceStore.kt` currently uses `db.beginTransaction()` inside `synchronized(writeLock)`; proposed `insertActivePeer` retains atomic write locking with zero UI-thread blocking.*
- **Exact parameterized SQL conflict checks (checks BOTH `public_key_fingerprint` AND `device_id` uniqueness):**
  ```sql
  SELECT public_key_fingerprint, device_id, status
    FROM trusted_peers
   WHERE public_key_fingerprint = ?1
   LIMIT 1;

  SELECT public_key_fingerprint, device_id, status
    FROM trusted_peers
   WHERE device_id = ?2
   LIMIT 1;
  ```
  - If the two queries return **different** rows, OR a returned row violates `device_id = 'dev_' || public_key_fingerprint` → **mismatched `(fingerprint, device_id)` collision** → roll back immediately, overwrite nothing, return `DatabaseError("Integrity collision between public_key_fingerprint and device_id")`.
  - Existing `'ACTIVE'` → `ConflictActiveExists`; `'REVOKED'` → `ConflictRevokedExists`; `'PENDING'` → `ConflictLegacyPendingExists`.
- **Conflict-safe insert (NO `INSERT OR REPLACE`):**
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
  Verify `changes() == 1` (`rowId != -1L`); if `0`/`-1L`, re-check both uniqueness queries and return the exact typed conflict/collision result.
- **Directional storage honesty (Schema v1):** `trusted_peers.capabilities_json` persists **only the local grant** (what the *peer* may do on *this* device). The peer's grant is kept **in memory only** from verified `0x05`/`0x12`/`0x13`.

### 6.2 `forgetActivePeer` — Per-Peer Serial Actor Barrier & Exact SQL (`CHT-07`, `CHT-08`)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun forgetActivePeer(fingerprintHex: String): TrustStoreWriteResult
```
1. Enqueue `ForgetBarrier` onto the peer's **per-peer serial actor** (off main thread; zero UI-thread locks across disk I/O).
2. **Linearization point:** Bump `sessionGeneration++`, transition gate to `CLOSING`, clear in-memory effective capabilities to `emptySet()`, and reject all post-barrier operations carrying an older `sessionGeneration`.
3. Cooperatively cancel cancellable in-flight ops and **await** completion/fence exit. *(Honest caveat: OS/network side effects already irreversibly dispatched before the linearization point cannot be undone.)*
4. Initiate transport disconnect; discard stale callbacks carrying an older `sessionGeneration`.
5. Single-writer DB executor (`BEGIN IMMEDIATE`): refuse `'REVOKED'` and `'PENDING'` (`OperationBlocked`); execute:
   ```sql
   DELETE FROM trusted_peers
    WHERE public_key_fingerprint = ?1
      AND status = 'ACTIVE';
   ```
   Verify `deletedRows == 1` before committing; otherwise roll back and return `NotFound` / `DatabaseError`.

### 6.3 `revokePeer` & Legacy `PENDING` Cleanup (`CHT-08`)

- **`revokePeer`** (DB method exists; proposed per-peer serial actor wrapper NOT yet implemented): enters same `RevokeBarrier` linearization point (§6.2) **before**:
  ```sql
  UPDATE trusted_peers
     SET status = 'REVOKED',
         revoked_at_epoch_ms = ?1,
         revoked_reason = ?2,
         capabilities_json = '{}'
   WHERE public_key_fingerprint = ?3
     AND status != 'REVOKED';
  ```
  Verify `updatedRows == 1`; preserves immutable tombstone and 32-byte `pairing_hash`.
- **Legacy `PENDING` cleanup (existing `deletePendingPeer`):** Requires explicit user confirmation:
  ```sql
  DELETE FROM trusted_peers
   WHERE public_key_fingerprint = ?1
     AND status = 'PENDING';
  ```

### 6.4 Attempt Latch & Cancel-vs-Commit Serialization (`F-03`, `CHT-07`, `CHT-12`)

Run pairing attempt transitions on a dedicated **single-threaded off-main-thread state actor**:
`ACTIVE_ATTEMPT → COMMITTING_A → AWAIT_PEER_COMMIT_ACK → FLOW_A_COMPLETE | TERMINATED`
- Cancel during `ACTIVE_ATTEMPT` → `TERMINATED`, zero DB writes, zero `0x07`, best-effort zero `qr_secret`.
- Cancel during `COMMITTING_A` → set `cancelRequested = true`; once `insertActivePeer` returns:
  - DB failure → send `0x06(0x0004)`, `TERMINATED`.
  - DB success → **do NOT send `0x07`**; send `0x06(0x0001)` (`USER_CANCELLED`), close Connection 1, and surface explicit prompt offering **`Forget`** or **`Revoke`** (never silently auto-delete or leave unacknowledged!).
- Cancel during `AWAIT_PEER_COMMIT_ACK` → send `0x06(0x0001)`, close Connection 1, prompt user with **`Forget`** or **`Revoke`** (local row is already `ACTIVE`, zero active session caps).

### 6.5 Asymmetric Recovery Procedure (A Forgets B, B Still `ACTIVE`)

1. A runs `forgetActivePeer(B)`. Next reconnect from B fails at A with generic `0x06(0x0004)`.
2. If A shows QR & B scans: B sees existing `ACTIVE` for A locally **before `0x01`**, shows *"Already saved — Tap Forget first to re-pair"*.
3. If B shows QR & A scans: after `0x03`, B sees existing `ACTIVE` for A, sends generic `0x06(0x0004)`, shows same local prompt on B.
4. User taps **Forget** on B (`forgetActivePeer`). Both hold `Unknown` → fresh QR pairing succeeds cleanly (`REVOKED` tombstones untouched).

---

## 7. Flows A / B / C, Bilateral Commit Barrier & Directional Enforcement (`CHT-01`, `CHT-12`, `F-08`, `F-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C (`CHT-01` & `CHT-12` Compliant)

| Flow | Nearby & TLS Carrier | `channel_binding` | Roles (`isIncomingConnection`) | Messages |
| --- | --- | --- | --- | --- |
| **A. Initial QR pairing** | **Nearby + TLS Connection 1** *(closed immediately after `FLOW_A_COMPLETE`)* | `exporter_A` (Conn 1) | `ISSUER` (`true`) / `SCANNER` (`false`) | `0x01 → 0x02 → 0x03 → 0x04 → 0x05 (both) → insertActivePeer →` **`0x07 (both)`** |
| **B. Immediate post-consent confirmation** | **FRESH Nearby + TLS Connection 1b** *(opened only after Conn 1 closes!)* | **FRESH `exporter_B != exporter_A`** (Conn 1b) | From Conn 1b's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |
| **C. Later trusted reconnect** | **NEW Nearby + TLS Connection 2** after disconnect | **FRESH `exporter_C`** (Conn 2) | From Conn 2's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |

*(Under Option A — blocked by `U-1` — Connection 1 could not satisfy RFC 9266 §4.1.)*

### 7.2 Bilateral Commit Barrier Rules (`CHT-12` — Replaces Premature `0x11` Buffering)

1. **Both commit fast or one commits faster:** While Device A is in `COMMITTING_A` executing `insertActivePeer`, it may buffer **at most ONE** valid-sized incoming **`0x07 PAIR_ACTIVE_COMMIT_ACK`** from the peer (≤2,048 B). Once A's DB write succeeds and A sends its own `0x07`, A immediately verifies the buffered `0x07` and transitions to **`FLOW_A_COMPLETE`**.
2. **Duplicate / out-of-order `0x07`:** A second `0x07` from the same peer on Connection 1, or a `0x07` received before both `0x05` were verified, aborts immediately (`0x06(0x0003)`).
3. **Invalid `0x07`:** Invalid DER sig, wrong role (`ROLE:ISSUER` vs. `ROLE:SCANNER`), wrong `T`, or wrong `flow_a_channel_binding` → abort (`0x06(0x0004)`), close Connection 1; **do NOT modify or erase any already-committed local `ACTIVE` row**.
4. **No premature Flow B:** Any `0x11 RECONNECT_INIT` arriving on Connection 1 or before `FLOW_A_COMPLETE` is rejected immediately (`0x06(0x0003)`).
5. **Timeout (`30 s`) or disconnect while in `AWAIT_PEER_COMMIT_ACK` (one-sided commit risk):**
   - **NEVER auto-`Forget` or auto-`Revoke`.**
   - Keep local `ACTIVE` row with **zero active session capabilities**; show *"Pairing incomplete — peer confirmation missing"*.
   - **Recovery:** User taps **Retry Connect (Flow C)** — if the peer actually committed too, Flow C succeeds cleanly; if the peer did NOT commit, Flow C returns `0x06(0x0004)` and the user explicitly runs **Forget** + fresh QR (§6.5).
6. **Flow B failure after `FLOW_A_COMPLETE`:** Never auto-`Forget` or auto-`Revoke`; user retries via **Flow C**.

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

### 9.1 Proposed Pre-Verification Rate-Limiting Policy (`CHT-10`, `CHT-13`, `U-6` Tentative)

> **Status: TENTATIVE / PROPOSED — awaiting security review under `U-6`.** Finite rolling-window rate limiting prevents nearby noise or invalid proofs from burning a live QR or creating an attacker-controlled permanent lockout.

| Parameter | Proposed Tentative Value | Behavior When Triggered |
| --- | --- | --- |
| **Per-endpoint failure limit** | **3** unverified attempts per `endpointId` per **60 s** rolling window | Reject further connections from that `endpointId` for **30 s** cooldown (`0x06(0x0008)` `RATE_LIMITED`); **do NOT burn QR**. |
| **Global failure limit** | **10** unverified attempts across all endpoints per **60 s** rolling window while a QR is displayed | Apply **15 s** global accept cool-off (`0x06(0x0008)`); **do NOT burn QR** and keep QR visible. |
| **Max concurrent slots** | **1** active unverified pairing slot at a time | Extra simultaneous attempts rejected immediately with `0x06(0x0008)` without displacing the active slot. |
| **Per-attempt pre-proof idle timeout** | **10 s** (monotonic) to complete `0x01` / `0x03` | Release `IN_USE → UNUSED` and increment pre-verification counters. |

**Contrast: Unverified / Invalid Inputs vs. Terminal Invitation Consumption (`CHT-13`):**

| Event Type | Example | Consumes QR? | Zeros Issuer `qr_secret`? | Counter Affected |
| --- | --- | --- | --- | --- |
| **Unauthenticated noise** | Connect/disconnect before `0x03`, wrong `invitation_id`, malformed `0x01`, idle timeout | **NO** | **NO** | §9.1 pre-verification rate limit |
| **Malformed `0x03`** | Truncated/oversized/bad UTF-8/bad frame | **NO** | **NO** | §9.1 pre-verification rate limit |
| **Invalid `qr_tag` (HMAC fail)** | Wrong/forged tag | **NO** | **NO** | §9.1 pre-verification rate limit |
| **Valid `qr_tag`, invalid `scanner_full_sig` / SPKI / self-pair** | Secret known, identity sig failed | **NO** *(policy explicit)* | **NO** | §9.1 pre-verification rate limit |
| **Valid `qr_tag` + valid `scanner_full_sig`** | Verified proof of secret + key | Proceeds to Step 5 DB check / `0x04` / SAS | **YES** (best-effort zero immediately) | Post-Step-5 timeout/conflict consumes QR |
| **Completion / local cancel / 120 s expiry** | Terminal state | **YES** | **YES** (if still present) | None |

*(Note: Finite exponential cooldown for repeated post-Step-5 / reconnect auth failures remains proposed under `U-6`: 3 fails → 60 s → 120 s → 240 s → 480 s → **900 s max**, no permanent lockout.)*

### 9.2 Offline QR Library Assessment (`U-8`)

- Prefer offline Play-Services-free `CameraX + zxing-core`; request `CAMERA` only on Scan click; explicitly account for immutable `java.lang.String` heap exposure of decoded QR payloads (`F-12`). No dependency added yet.

---

## 10. Comprehensive Security Test Matrix

### 10.1 Automated JVM, Localhost & Cross-Platform Tests (Future Implementation Gate)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes; peer-first `0x05` held in RAM only | Rev 3.2 | JVM + Emulator |
| 2 | Explicit 3-gate SAS confirmation blocks `0x05` until match + caps approved | **F-02** | JVM |
| 3 | `insertActivePeer` conflicts (`ACTIVE`, `REVOKED`, legacy `PENDING`, bad caps, bad `device_id`, mismatched `(fingerprint, device_id)` collision) | **F-03 / CHT-08** | Emulator |
| 4 | DB rollback on `insertActivePeer` failure + generic `0x06(0x0004)` (no `0x07` emitted) | **F-03 / F-13 / CHT-12** | Emulator |
| 5 | `forgetActivePeer` deletes `ACTIVE` only, refuses `REVOKED`/legacy `PENDING` | **F-03 / CHT-08** | Emulator |
| 6 | Per-peer serial actor revocation barrier: post-barrier ops rejected, in-flight ops fenced/awaited, stale callbacks dropped, irreversible send caveat honored | **F-03 / CHT-07** | JVM + Emulator |
| 7 | All 3 valid + 11 invalid `cap_list` golden vectors (§4.6) | **F-04 / CHT-09** | Shared KT/.NET (future) |
| 8 | Transcript golden vectors (`RFC9266_LABEL`, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, `0x05`, **`0x07` issuer/scanner**, §4.6) | **F-04 / CHT-09 / CHT-12** | Shared KT/.NET (future) |
| 9 | **RFC 9846 §7.5 exporter context semantics & RFC 9266 exact output** (empty-context golden output, `null` == empty under TLS 1.3, client/server equality) | **CHT-11** | Shared KT/.NET / OpenSSL (future) |
| 10 | **TLS 1.2 rejection / exclusion** from Option B channel binding | **CHT-11** | JVM / Localhost (future) |
| 11 | **RFC 9266 §4.1 lifecycle:** Flow A closes Conn 1 after `0x07`; Flow B opens **separate** Nearby+TLS Conn 1b with `exporter_B != exporter_A`; exporter reuse rejected | **CHT-01 / CHT-12** | JVM / Localhost |
| 12 | **Flow A `0x07` commit barrier — happy & race paths:** both commit, one commits faster (buffered single `0x07`), valid `0x07` transitions to `FLOW_A_COMPLETE` | **CHT-12 / F-05** | JVM + Emulator |
| 13 | **Flow A `0x07` commit barrier — failure paths:** missing `0x07` (30 s timeout), invalid sig, wrong role/transcript/channel binding, duplicate `0x07`, premature `0x07` before `0x05` | **CHT-12** | JVM |
| 14 | **Cancel vs. commit (`0x07`):** cancel before commit (no DB, no `0x07`), cancel during `COMMITTING_A` (DB succeeded → no `0x07`, sends `0x06(0x0001)`, prompts `Forget`/`Revoke`), disconnect after 1 local commit (keeps `ACTIVE`, zero caps, Flow C recovery) | **CHT-12 / F-03** | JVM + Emulator |
| 15 | **No premature TLS Conn 1b / `0x11`:** `0x11` on Conn 1 or before `FLOW_A_COMPLETE` rejected (`0x06(0x0003)`) | **CHT-12** | JVM |
| 16 | **Transparent byte-forwarding relay** (shared session; ciphertext intact, tampering fails) vs. **terminating MitM relay** (two TLS sessions; outer TLS may succeed, app auth fails closed) | **CHT-02 / F-06 / U-10** | JVM / Localhost |
| 17 | Nearby framing: two paired one-way `STREAM`s vs. ordered framed `BYTES` adapter (≤16 KB TLS record, EOF/close, backpressure) | **CHT-06** | JVM |
| 18 | **Invitation DoS (`CHT-13`):** malformed `0x03` spam, invalid HMAC (`qr_tag`) spam, wrong `invitation_id` — **ZERO QR burn, `qr_secret` retained**, rate-limited (`0x06(0x0008)`) | **CHT-13 / F-07 / CHT-10** | JVM |
| 19 | **Valid HMAC + invalid `scanner_full_sig`:** rejected without auto-burning QR; `qr_secret` retained | **CHT-13** | JVM |
| 20 | **Valid `qr_tag` + valid `scanner_full_sig`:** zeros Issuer `qr_secret` immediately, proceeds to SAS/consent; post-Step-5 timeout consumes QR; 120 s expiry consumes QR | **CHT-13** | JVM |
| 21 | **Rate-limit boundaries & concurrency:** per-endpoint >3/60 s, global >10/60 s, concurrent >1 slot returns `0x06(0x0008)` without displacing active slot | **CHT-10 / CHT-13** | JVM |
| 22 | Stray `0x06 PAIR_ABORT` from wrong `peerId` ignored | **F-09** | JVM |
| 23 | Responder attempts app request before verifying `0x13` (blocked) & lost `0x13` | **F-10 / CHT-12** | JVM |
| 24 | Directional capability grant independence (A→B ≠ B→A) + 5-point server check | Rev 3.2 | JVM |
| 25 | One-sided `ACTIVE` recovery (`Forget` + fresh QR, no endless loop) | Rev 3.2 | Emulator |
| 26 | Stale/mismatched `T` in `RECONNECT` aborted (`0x06(0x0004)`); `ACTIVE` untouched | Rev 3.2 | JVM |
| 27 | Missing/`null`/empty `channel_binding` fails closed (`0x06(0x0007)`) | **F-01** | JVM |
| 28 | Compressed EC point, safe `uint32_be` overflow (`0x80000000`), truncated/trailing fuzz | **F-04** | Shared KT/.NET (future) |
| 29 | `RECONNECT` confidentiality gate (no unencrypted LAN/remote reuse) | **F-08** | JVM |
| 30 | Sensitive action requires separate auth/user-presence beyond identity proof | `U-7` | JVM |

### 10.2 Mandatory Physical-Device & Runtime Parity Tests (Not Proven by JVM/Emulator)

| # | Scenario | Finding |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality (if Option A tested) | **F-01 / U-1** |
| P2 | ≥10 independent connections token smoke test (**NOT proof of uniqueness/entropy**) | **F-01 / U-1** |
| P3 | Three-device relay test (`A ↔ M ↔ B`): transparent forward + terminating MitM across Option A vs. Option B | **F-01 / CHT-02 / F-06** |
| P4 | **Android API 31–35 platform `SSLEngines` vs. bundled `conscrypt-android:2.10.0` (API 26–35):** RFC 9846 null-vs-empty behavior & client/server exporter parity | **CHT-04 / CHT-11 / U-1** |
| P5 | **Windows 11 / Server 2022+ Schannel** (`cbContextValue = 0, pbContextValue = NULL`) vs. Android Conscrypt / OpenSSL **cross-platform RFC 9266 parity** | **CHT-11 / U-1 / U-9** |
| P6 | Real Nearby Connection 1 disconnect + Connection 1b reconnect latency UX for Flow A → Flow B | **CHT-12** |
| P7 | 80-bit SAS explicit confirmation UI + Device Details full 64-hex comparison | **F-02 / U-3** |
| P8 | Offline / airplane-mode-only Nearby pairing & reconnect | Core |
| P9 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Core |
| P10 | Real Android D2D backup migration (DB, WAL/SHM, identity do not migrate) | `U-9` |
| P11 | Real camera QR scan + `CAMERA` timing + ZXing `String` assessment | **F-12 / U-8** |
| P12 | API 26–28 BLE fallback check for 36-byte `"LK1:"` `endpoint_tag` advertisement | **F-11** |

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard selection — Option A (`getRawAuthenticationToken()`, undocumented min length/entropy/uniqueness) vs. **Option B (`TLS 1.3 encrypted transport + channel-bound app-layer device auth` via RFC 9846 + RFC 9266 `EXPORTER-Channel-Binding`; separate Nearby+TLS connection per Flow A / B / C; TLS 1.2 excluded; blocked on Android API 26–30 exporter spike, cross-platform Schannel/Conscrypt parity, & unreleased `.NET #112529`)** vs. Option C (WebRTC DTLS-SRTP for remote / Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** Review 3-gate **80-bit SAS** UX & explicit *"Both phones show this exact code"* confirmation.
- **`U-4`:** Low-S ECDSA normalization policy (Android Keystore `SHA256withECDSA` does not promise low-S).
- **`U-5`:** Approve proposed `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, single-writer actor, **`0x07 PAIR_ACTIVE_COMMIT_ACK`**, and legacy `PENDING` discard UX (schema v1 stores local grant only).
- **`U-6`:** Ratify post-Step-5/reconnect cooldown numbers (3 fails, 60 s → 15 min) + **tentative §9.1 pre-verification rate limits** (3/endpoint/60 s, 10 global/60 s, 1 concurrent, 10 s idle, 30 s / 15 s cooldowns) + explicit policy for valid `qr_tag` + invalid `scanner_full_sig` (`CHT-13`) + revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Select offline QR library (`CameraX + zxing-core` vs. alternative), `CAMERA` timing, and `String` exposure handling.
- **`U-9`:** `.NET` **`dotnet/runtime#112529`** (`open`, `api-approved`, milestone **`Future`**, unreleased as of `2026-10-01`) + Windows 11/Server 2022+ Schannel TLS 1.3 RFC 9266 parity check + physical D2D migration test.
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
| Revision 3.3.1 (Task 3.3G.3.1) | 2026-12-29 | Antigravity | Applied `CHT-01`–`CHT-10`: separate TLS connection for Flow B, transparent vs. terminating relay models, `TLS 1.3 encrypted transport + channel-bound app-layer device auth` terminology, Android API 26–35 exporter matrix, verified `dotnet/runtime#112529` status, one-way `STREAM`, per-peer serial actor barrier, exact v1 schema SQL, Python 3.15.0 golden vectors, `§9.1` tentative rate-limiting policy. |
| **Revision 3.3.2 (Task 3.3G.3.2)** | **2026-12-29** | **Antigravity** | **Applied `CHT-11`–`CHT-13`:** updated TLS 1.3 standard from obsoleted RFC 8446 to **RFC 9846** (July 2026, §7.5 — no context == empty context on TLS 1.3; TLS 1.2 excluded), reconciled Android `SSLEngines` Javadoc discrepancy, added `conscrypt-android:2.10.0` (drops API ≤ 23), clarified Windows Schannel `cbContextValue = 0, pbContextValue = NULL` is not automatically a TLS 1.3 blocker, re-verified `dotnet/runtime#112529` (`open`, `api-approved`, milestone `Future`, unreleased) (`CHT-11`); added signed **`0x07 PAIR_ACTIVE_COMMIT_ACK`** bilateral Flow A commit barrier, removed premature `0x11` buffering, defined 1-TLS-session-per-Nearby-connection lifecycle (disconnect Conn 1 → fresh Nearby+TLS Conn 1b for Flow B), and added `0x07` golden vectors (`CHT-12`); fixed invitation DoS policy so malformed `0x03`, invalid `qr_tag`, and invalid `scanner_full_sig` do **NOT** burn the QR or zero Issuer's `qr_secret` prematurely (`CHT-13`). Expanded test matrix to **30 automated + 12 physical/runtime** scenarios. **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `U-1` and `U-10` remain hard blockers/gates.** |
