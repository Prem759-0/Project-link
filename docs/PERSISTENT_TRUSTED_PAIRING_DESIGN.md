# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.3, Revision 3.3.3)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.3 (addresses Claude Account 1 adversarial review findings `CA-01`–`CA-10` on Revision 3.3.2; preserves `CHT-01`–`CHT-13` and `F-01`–`F-13`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. Adversarial review of Revision 3.3.2 produced `CA-01`–`CA-10`. **NO pairing, QR, reconnect, TLS, Forget, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `ba0a1c500d0ef29ecb5e79ac40e45849ceadbabc` (20 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol (including `0x07 PAIR_ACTIVE_COMMIT_ACK`), `LKBS` byte-stream chunk adapter, TLS 1.3 encrypted transport / `SSLEngine` framing, `Payload.Type.STREAM` support, Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` / `LKB1:` rendezvous advertising, `insertActivePeer`, `forgetActivePeer`, attempt-scoped cancellation cleanup, durable-first Forget/Revoke barrier, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.
> - **Hard gates preserved:** **`U-1`** (hard blocker), **`U-5`** (hard blocker for pairing implementation until commit, cancellation, storage, and revocation contracts are approved), **`U-10`** (hard gate before data features), and **`U-9`** (blocker for Windows channel-binding implementation).

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`ba0a1c500d0ef29ecb5e79ac40e45849ceadbabc`):

| Capability | Verified Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator CI does **not** prove physical offline connectivity). Accepts **`Payload.Type.BYTES` only** (ignores non-`BYTES`; **no `STREAM`**, **no multiplexed TLS**, **no `getRawAuthenticationToken()`**, **not TLS-ready**). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed connect / digits `7442` / bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `nearby/NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `protocol/PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `nearby/NearbyConnectionsAdapter.kt`, `state/PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing with 16-hex `sessionId` correlation (≤1,024 B; v1 rejected; conservative `NEARBY_HARD_LIMIT_BYTES = 32_768`) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `protocol/PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `permissions/NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `transport/LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256, `setUserAuthenticationRequired(false)`) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/AndroidKeystoreDeviceIdentityProvider.kt` (line 105) |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(Exposes `insertPendingPeer`, `revokePeer`, `deletePendingPeer`, `renameDisplayLabel`, `forgetDisplayLabel`, `updateLastSeen` — **`insertActivePeer`, `forgetActivePeer`, and attempt-scoped cancel cleanup do NOT exist yet**)* | `trust/TrustedDeviceStore.kt`, `trust/SqliteTrustedDeviceStore.kt`, `trust/TrustedDeviceSchema.kt` |
| Existing `CapabilityCodec.decodeStrict()` | **Verified (permits `.trim()` / `removeSurrounding("\"")` / duplicate-key leniency — NOT canonical for cross-platform signing)** | `trust/TrustedDeviceModels.kt` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `identity/LocalIdentityBootstrap.kt`, `state/PrototypeViewModel.kt`, `ui/screens/HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `state/PrototypeViewModel.kt`, `nearby/NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `LKBS` adapter, `insertActivePeer`, `forgetActivePeer`, attempt-scoped cancel cleanup, QR pairing (`LKPR`), `0x07` ACK, TLS 1.3 encrypted transport, binary capability codec, `RECONNECT` & E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-9`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.3 Adversarial Review Corrections (`CA-01`–`CA-10`, New)

| ID | Finding (Claude Account 1 Review of Rev 3.3.2) | Revision 3.3.3 Disposition | Section / Status |
| --- | --- | --- | --- |
| **CA-01** | Explicit cancellation during `COMMITTING_A` or `AWAIT_PEER_COMMIT_ACK` could leave a usable local `ACTIVE` row | Specified distinct behavior for all **6 cancellation points**, **attempt-scoped SQLite cleanup** (`public_key_fingerprint`, `device_id`, `pairing_hash`, `status = 'ACTIVE'`), fail-closed cleanup error handling, actor-serialized `Cancel` vs. peer `0x07` precedence, zero surviving caps, and explicit distributed-state limitation + device-specific UI. | §6.4 / **Design completed — needs review (`U-5` Hard Blocker)** |
| **CA-02** | Closing Nearby Conn 1 left Flow B / Flow C rediscovery & rendezvous undefined | Defined complete privacy-preserving Nearby rendezvous model for Flows A, B, and C (advertiser/discoverer, TLS Client/Server, `P2P_POINT_TO_POINT`, service ID, `LK1:` / ephemeral `LKB1:` / `LINK-Rcv-` metadata, zero stable IDs leaked, multi-candidate handling, stale `endpointId` clearing, bounded timeouts, rejected simultaneous-dual-mode alternative). | §3.4, §7.1, §7.5 / **Design completed — needs review & physical validation** |
| **CA-03** | TLS connection lifetime ambiguity vs. RFC 9266 §4.1 after `0x13` | Formally defined **`LKPR-PAIR-V1`** (Conn 1: Flow A only, zero app data, close right after `FLOW_A_COMPLETE`) and **`LKPR-SESSION-V1`** (Conn 1b / Conn 2: **exactly 1** auth-mechanism instance `0x11`–`0x13` binding exporter once, followed by authenticated app ops on that **same** TLS conn, no second auth mechanism, close immediately when session ends). Documented rejected alternatives. | §3.2, §7.1, §7.6 / **Design completed — needs review (`U-1` Open)** |
| **CA-04** | Missing Nearby `BYTES`-to-TLS ordered byte-stream adapter | Specified 3-layer stack (`BYTES` → **`LKBS` 10-byte chunk envelope** → incremental `LKPR` stream decoder), strict monotonic `seq`, 16,374 B max chunk (≤16,384 B total), 64 KB inbound/outbound bounds, backpressure, send serialization, EOF/close, fragmentation/coalescing, and partial/multi-frame decrypted reads. | §3.4, §4.2–§4.3 / **Design completed — needs review & prototype validation** |
| **CA-05** | Missing `0x07` drain, `onDisconnected` race, `0x06` in every state, and terminal precedence | Serialized **all** Nearby callbacks & UI actions in one single-threaded actor; defined outbound `0x07` `PayloadTransferUpdate.Status.SUCCESS` drain (≤3 s), bounded inbound drain on `onDisconnected`, deterministic terminal-state precedence, `0x06` table for every state, and process-death recovery. | §4.5, §7.2 / **Design completed — needs review** |
| **CA-06** | `Forget`/`Revoke` waited for cancellable in-flight work before durable DB write | Reordered **7-step durable-first sequence**: close gate → `sessionGeneration++` → clear caps → reject new/stale ops → **persist DB Forget/Revoke immediately** → cancel/await in-flight work & disconnect. Defined DB failure, crash-before-commit, crash-after-commit, hung op, and repeated call handling. | §6.2–§6.3 / **Design completed — needs review (`U-5` Hard Blocker)** |
| **CA-07** | Schannel `cbLabel` omitted terminating NUL requirement | Corrected `SecPkgContext_KeyingMaterialInfo` spec: `pszLabel` is NUL-terminated ASCII, **`cbLabel = 25`** (includes trailing NUL; Schannel removes it before mixing; RFC label remains 24 B without NUL); `pbContextValue = NULL` when `cbContextValue == 0`. Do **NOT** copy `+1` NUL rule to Android/OpenSSL. Parity remains unverified. | §3.3 / **Design completed — runtime parity unverified (`U-9`)** |
| **CA-08** | Missing dedicated TLS 1.3 setup & configuration specification | Added dedicated **§3.6**: TLS 1.3 only, TLS 1.2 rejection, client/server roles, ephemeral per-engine cert, **no global trust-all manager**, zero app messages before proof, **no 0-RTT** & `exporter_secret` vs. `early_exporter_secret` (RFC 9846 §7.5), explicit v1 session-resumption-disabled decision (noting RFC 9266 does **not** require disabling it), and fail-closed errors. | §3.6 / **Design completed — needs review & prototype validation** |
| **CA-09** | Copied-QR availability risk overstated SAS protection | Clarified Gate 2 SAS is an **authentication/integrity safeguard**, **NOT** a DoS defense against a copied-QR race consuming `qr_secret`. Added exact UI wording: *"Continue only if the phone you are physically pairing shows this exact code now."* + immediate cancel/reissue flow. Residual availability risk acknowledged. | §5.1, §5.3 / **Documented residual availability risk** |
| **CA-10** | Ambiguous recovery wording (`"run Forget"`) | Rewrote §6.5 and all recovery/cancellation prompts to **explicitly name each phone** (*"On this phone, tap Forget [device]."* / *"On the other phone, the saved device record may still need to be forgotten..."*), state which phone has `ACTIVE`, required action per phone, and when a fresh QR is needed. | §6.4–§6.5, §7.2 / **Design completed — needs review** |

### 2.2 Revision 3.3.2 Independent Audit Corrections (`CHT-11`–`CHT-13`, Preserved)

| ID | Issue Identified in Rev 3.3.1 Review | Revision 3.3.2 / 3.3.3 Disposition | Section / Status |
| --- | --- | --- | --- |
| **CHT-11** | Cited obsoleted RFC 8446 and overstated `null` vs. zero-length exporter divergence under TLS 1.3 | Updated to **RFC 9846** (July 2026, obsoletes RFC 8446, updates RFC 5705), **§7.5** (`null`/absent == empty `byte[0]` on TLS 1.3); reconciled Android Javadoc; added `conscrypt-android:2.10.0`; clarified Schannel empty-context note (+ `CA-07` `cbLabel = 25`); excluded TLS 1.2; re-verified `dotnet/runtime#112529`. | §3.1–§3.3 / **`U-1` Open** |
| **CHT-12** | `0x05` proved consent, not local `ACTIVE` DB commit completion | Added signed **`0x07 PAIR_ACTIVE_COMMIT_ACK`** (bound to `T`, role, Flow A `channel_binding`), emitted only after local `insertActivePeer` commits. Updated in Rev 3.3.3 by `CA-01`, `CA-02`, `CA-03`, `CA-05`. | §3.4, §4.5–§4.6, §5.3, §7.1–§7.2 / **Needs review (`U-5`)** |
| **CHT-13** | Malformed `0x03` / invalid `qr_tag` misclassified as "authenticated failures" burning QR | Malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret` prematurely. Copied-QR caveat refined by `CA-09`. | §5.1–§5.3, §9.1 / **Needs review (`U-6`)** |

### 2.3 Revision 3.3.1 Independent Audit Corrections (`CHT-01`–`CHT-10`, Preserved)

| ID | Issue Identified in Rev 3.3 Audit | Revision 3.3.1–3.3.3 Disposition | Section / Status |
| --- | --- | --- | --- |
| **CHT-01** | Same RFC 9266 exporter reused across Flow A and Flow B | Distinct TLS connections (Conn 1 vs. Conn 1b vs. Conn 2); lifecycle formalized cleanly in Rev 3.3.3 (`CA-03`). | §3.2, §7.1, §7.6 / **`U-1` Open** |
| **CHT-02** | Conflated transparent forwarding with terminating MitM | Split relay models explicitly; TLS does **not** prove physical proximity. | §3.5 / **Specified** |
| **CHT-03** | Called ephemeral-cert TLS 1.3 + app-layer sig `"mTLS"` | Renamed to **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**. | §3.1, §3.5 / **Specified** |
| **CHT-04** | Android API 26–30 exporter gap understated | API 26–35 matrix + `conscrypt-android:2.10.0` evaluation caveats. | §3.3 / **Open (`U-1`)** |
| **CHT-05** | `.NET` `SslStream.ExportKeyingMaterial` status ambiguous | Verified `dotnet/runtime#112529`: `open`, `api-approved`, milestone **`Future`**, **NOT released** (updated `2026-10-01`). | §3.3 / **Open (`U-1`, `U-9`)** |
| **CHT-06** | Called Nearby `Payload.Type.STREAM` `"duplex streams"` | Corrected: each `STREAM` is **one-way**; `NearbyConnectionsAdapter.kt` is `BYTES`-only. Rev 3.3.3 adds `LKBS` adapter (`CA-04`). | §3.4 / **Specified** |
| **CHT-07** | `sessionGeneration` check/use race during `Forget`/`Revoke` | Per-peer serial actor; Rev 3.3.3 reorders **durable DB write BEFORE waiting on in-flight work** (`CA-06`). | §6.2–§6.4 / **Needs review (`U-5`)** |
| **CHT-08** | Proposed SQL lacked real v1 schema columns / collision checks | Exact parameterized SQL using `TrustedDeviceSchema.kt` v1 columns (+ attempt-scoped cleanup `CA-01`). | §6.1–§6.4 / **Needs review (`U-5`)** |
| **CHT-09** | Missing literal binary golden test vectors | Reproducible Python 3.15.0 vectors (incl. `0x07`, `LKB1:` Flow B rendezvous tag, Schannel 25 B label). | §4.6 / **Specified** |
| **CHT-10** | Broken `Section 9.1` cross-ref & unspecified rate limits | `### 9.1` tentative limits (`U-6`) + burst/sustained spam tests. | §9.1, §10.1 / **Needs review (`U-6`)** |

### 2.4 Third Security Review Finding Matrix (`F-01`–`F-13`, Preserved)

| ID | Severity | Finding (Third Review, 2026-12-29) | Revision 3.3–3.3.3 Disposition | Status |
| --- | --- | --- | --- | --- |
| **F-01** | **Critical** | `getRawAuthenticationToken()` undocumented contract (`U-1`) | Preserved `U-1` as **HARD BLOCKER**; RFC 9846 + RFC 9266 + Conscrypt/Schannel/`.NET #112529` analysis (§3). | **Open — Hard Blocker (`U-1`)** |
| **F-02** | **High** | 80-bit SAS without explicit match gate (`U-3`) | Mandatory 3-gate state machine before `0x05` + `CA-09` exact UI wording (§5.3 Step 8). | **Needs review** |
| **F-03** | **High** | Missing `insertActivePeer` / `forgetActivePeer`, lock/I/O, cancel/revocation races (`U-5`) | Exact v1 SQL, attempt-scoped cancel cleanup (`CA-01`), durable-first Forget/Revoke (`CA-06`). | **Open — Hard Blocker (`U-5`)** |
| **F-04** | **High** | Non-canonical JSON capability encoding | Binary canonical `cap_list` + reproducible golden vectors + TCB caveat (§4.1, §4.4, §4.6). | **Needs review** |
| **F-05** | **High** | Flow A → Flow B transition race | Bilateral `0x07` barrier + Conn 1 close + Flow B rendezvous + `CA-05` drain/precedence (§7.1–§7.2, §7.5). | **Needs review (`U-5`)** |
| **F-06** | **High** | Lack of E2E payload confidentiality (`U-10`) | Preserved `U-10` as **HARD GATE before data features**; relay threat model (§3.5). | **Open — Hard Gate (`U-10`)** |
| **F-07** | **Medium** | Zero-camera QR-burn DoS | `CHT-13` + `CA-09` (residual copied-QR availability risk documented honestly). | **Needs review (`U-6`)** |
| **F-08** | **Medium** | `0x11` discloses static peer IDs before Responder proves key | Outer TLS 1.3 channel (`U-10`) required before reusing `RECONNECT` on LAN/remote (§7.3). | **Needs review** |
| **F-09** | **Medium** | Unsigned `0x06` must be scoped to active `peerId` | Required `event.peerId == activeAttempt.peerId` (§4.5, §7.2). | **Needs review** |
| **F-10** | **Medium** | Responder must not send app requests before `0x13` | Send prohibition enforced for both roles (§7.4). | **Needs review** |
| **F-11** | **Low** | 36-byte `"LK1:"` (and 37-byte `"LKB1:"`) BLE ad length check | Physical test `P12` (§5.1, §7.5, §10.2). | **Test pending** |
| **F-12** | **Low** | ZXing produces immutable `String` copies of `qr_secret` | Documented honestly (§5.2, §9.2). | **Documented** |
| **F-13** | **Low** | Key possession vs. human tap; generic DB-fail error code | Unified `0x06(0x0004)` + explicit TCB caveat (§4.4, §4.5, §5.3). | **Needs review** |

---

## 3. Channel Binding (`U-1`), RFC 9846 TLS 1.3, Transport Framing & TLS Config

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *`U-1` remains a hard blocker; `U-10` remains a hard gate before file/screen/clipboard/control features.*

### 3.1 Three-Way Secure Channel Architecture Comparison (`CHT-03`, `CHT-11`)

| Criterion | Option A: Nearby `getRawAuthenticationToken()` + `LKPR` | **Option B (Recommended to Evaluate): TLS 1.3 Encrypted Transport (RFC 9846) + Channel-Bound App-Layer Device Auth (RFC 9266)** | Option C: WebRTC DTLS-SRTP/DataChannel or Noise Protocol (`XX`/`IK`) |
| --- | --- | --- | --- |
| **Terminology precision (`CHT-03`)** | Bespoke `LKPR` over undocumented Play Services token | With ephemeral/self-signed certs + post-handshake Keystore P-256 sig: **NOT mTLS** — accurately called **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`**. *(True TLS 1.3 mTLS applies only if pinned client/server certs are validated inside TLS `Certificate`/`CertificateVerify`.)* | **WebRTC:** DTLS 1.2/1.3 + SRTP + SCTP DataChannel. **Noise:** DH handshake framework. |
| **Authoritative standard (`CHT-11`)** | Bespoke over undocumented token contract | **RFC 9846** (TLS 1.3, July 2026; **obsoletes RFC 8446**, updates RFC 5705) + **RFC 9266** (`tls-exporter`). **TLS 1.2 strictly excluded.** | **WebRTC:** IETF standard. **Noise:** formally studied framework. |
| **Channel binding (`U-1`)** | **BLOCKED:** Google docs omit min length, entropy, and uniqueness guarantees. | **Native:** RFC 9266 `tls-exporter` via RFC 9846 §7.5 `exporter_secret` (never `early_exporter_secret`). **Single auth-mechanism instance per TLS conn (§3.2, §7.6).** | **WebRTC:** DTLS fingerprint via signaling. **Noise:** handshake hash `h`. |
| **E2E confidentiality (`U-10`)** | **NONE** beyond outer Nearby link. | **Full E2E AEAD** (`TLS_AES_128_GCM_SHA256` / `TLS_AES_256_GCM_SHA384` / `TLS_CHACHA20_POLY1305_SHA256`). | **Full E2E AEAD**. |
| **Android Keystore P-256 integration** | Direct (`SHA256withECDSA`). | **Preferred clean design:** ephemeral per-engine TLS 1.3 cert + post-handshake P-256 `AndroidKeyStore` sig over RFC 9266 exporter. | **WebRTC:** ephemeral cert + P-256. **Noise:** software DH + Keystore static sig. |
| **Android exporter API (`CHT-04`, `CHT-11`)** | N/A | Stock `SSLEngines.exportKeyingMaterial` requires **API 31+** (`minSdk = 26`). Evaluate bundled `org.conscrypt:conscrypt-android:2.10.0` (drops API ≤ 23; covers API 26–35, §3.3). | **WebRTC:** ~15–30 MB native binary. **Noise:** no first-party stdlib. |
| **C#/.NET Windows interop (`CHT-05`, `CA-07`)** | Custom binary parser & signer. | `SslStream` supports TLS 1.3, **but** `ExportKeyingMaterial` is **`open` / `api-approved` / milestone `Future` — NOT released** (`dotnet/runtime#112529`). Schannel requires `cbLabel = 25` (incl. NUL, §3.3). | Third-party library required. |
| **Nearby transport fit (`CA-04`)** | `Payload.Type.BYTES`. | **1 TLS 1.3 session per Nearby connection** via **`LKBS` chunk adapter** over `BYTES` (≤16,384 B/chunk, §3.4). Current `NearbyConnectionsAdapter.kt` is `BYTES`-only. | **WebRTC:** UDP/ICE. **Noise:** fits `BYTES`. |
| **Migration cost & risk** | Low code change, **unacceptable unverified risk (`U-1`, `U-10`)**. | Moderate (API 26–30 exporter + `.NET #112529` blocker + `LKBS`/`SSLEngine` adapter). | **High** locally; reserve WebRTC for Phase 4+ remote NAT traversal. |

### 3.2 RFC 9846 §7.5 Exporter Semantics & RFC 9266 §4.1 Single-Protocol Lifetime (`CHT-01`, `CHT-11`, `CA-03`)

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
- **Context equivalence (`CHT-11`):** Under RFC 9846 §7.5, omitting context yields the **exact same value** as passing a zero-length byte string (`""`) under TLS 1.3. *(Historical distinction applies to TLS 1.2 / RFC 5705 only.)* Future specs must not allow both absent and empty context with the same label; new uses *SHOULD* explicitly pass context even when empty.
- **Secret selection (`CA-08`):** Use **`exporter_secret`** exclusively (post-handshake). **NEVER** use `early_exporter_secret` (0-RTT early data is disabled, §3.6).
- **Exact RFC 9266 §2 `tls-exporter` inputs:**
  - Label: ASCII `EXPORTER-Channel-Binding` — exact **24 bytes**, **no terminating NUL** (`0x4558504f525445522d4368616e6e656c2d42696e64696e67`). *(Note Schannel's API-level `cbLabel = 25` NUL-terminated struct representation in §3.3 — do **not** apply that to Android/OpenSSL!)*
  - Context value: zero-length byte string (`ByteArray(0)` / `ReadOnlySpan<byte>.Empty`).
  - Output length: **32 bytes**. Channel-binding input **only** (never an AEAD key or MAC key).
- **RFC 9266 §4.1 lifetime compliance (`CA-03` — see full spec in §7.6):**
  Each TLS 1.3 connection hosts **exactly ONE** upper-layer protocol instance with **at most ONE** channel-bound authentication-mechanism instance:
  - **Conn 1 (`LKPR-PAIR-V1`):** Flow A only (`0x01`–`0x05`, `insertActivePeer`, `0x07`). Zero app data. Close immediately upon `FLOW_A_COMPLETE` / abort / cancel.
  - **Conn 1b (`LKPR-SESSION-V1`, Flow B) & Conn 2 (`LKPR-SESSION-V1`, Flow C):** Single upper-layer session protocol consisting of (1) **one** auth-mechanism instance (`0x11`–`0x13` binding that connection's exporter **once**), (2) the resulting authenticated app requests/responses on that **same** TLS connection, and (3) immediate `close_notify` + disconnect when the session concludes. **No second channel-bound auth mechanism or re-authentication may ever reuse the exporter on an open TLS connection!**

### 3.3 Platform Exporter Compatibility Assessment (`CHT-04`, `CHT-05`, `CHT-11`, `CA-07`)

| Platform / API | Availability & Version | Label & Context Representation | Option B Status & Required Verification |
| --- | --- | --- | --- |
| **Android `android.net.ssl.SSLEngines.exportKeyingMaterial`** | `SSLEngines`: API 29+. `exportKeyingMaterial(engine, label, context, length)`: **API 31+** (Android 12–15). **Unavailable on stock API 26–30.** | Label: `"EXPORTER-Channel-Binding"` (24 ASCII chars, **NO NUL**). Javadoc reflects RFC 5705 (`null` vs. `new byte[0]` distinct), while platform Conscrypt/BoringSSL treats both identically on TLS 1.3 per RFC 9846 §7.5. Project LINK **always passes `ByteArray(0)`** and **rejects TLS 1.2**. | **API 31–35:** Released API; real-device RFC 9266 parity PENDING. **API 26–30:** **Unsupported on stock platform** (hidden `com.android.org.conscrypt` prohibited). |
| **Bundled Conscrypt (`org.conscrypt:conscrypt-android`)** | Latest verified release: **`2.10.0`** (2026-11-24). Drops API ≤ 23 (**compatible with `minSdk 26` — API 26–35**). *`2.5.3` only needed for API ≤ 23.* | Label: `"EXPORTER-Channel-Binding"` (24 ASCII chars, **NO NUL**). Tracks BoringSSL/RFC specs (`null` == empty on TLS 1.3, distinct on TLS 1.2). Returns `null` if handshake incomplete/closed. | **Experimental / UNVERIFIED in Project LINK.** Spike must verify `2.10.0` (or latest patched), ABIs, APK size, CVEs, session-resumption config (`CA-08`), and **cross-provider parity**. |
| **Windows Schannel (`SecPkgContext_KeyingMaterialInfo`)** | User-mode SSPI (Win 10 / Server 2016+); **native TLS 1.3 requires Windows 11 / Server 2022+**. Kernel-mode unsupported. | **Exact Microsoft spec (`CA-07`):** `pszLabel` is **NUL-terminated ASCII**; **`cbLabel` includes the NUL terminator** → for 24-byte `"EXPORTER-Channel-Binding"`, **`cbLabel = 25`** (`4558504f525445522d4368616e6e656c2d42696e64696e6700`); Schannel **removes the NUL** before mixing! When `cbContextValue = 0`, **`pbContextValue` MUST be `NULL`**. *(Do **NOT** copy `+1` NUL to Android/OpenSSL!)* | **Runtime parity UNVERIFIED (`U-9`).** Absence of non-NULL empty context is **NOT** automatically an RFC 9846 TLS 1.3 blocker (`CHT-11`). Verify real Win 11 / Server 2022+ byte-for-byte parity vs. Conscrypt & OpenSSL. |
| **`.NET` (`dotnet/runtime#112529`)** | Verified via GitHub API: **`state=open`**, labels **`api-approved, area-System.Net.Security`**, milestone **`Future`** (updated `2026-10-01`, 22 comments). **NOT released in any shipping .NET runtime.** | Approved shape (`2026-09-29`): `SslStream.ExportKeyingMaterial(ReadOnlySpan<byte> label, Span<byte> destination)` / `(label, context, destination)` *(placement `SslStream` vs. `TlsSession` open)*. Prototype (`rzikm/dotnet-runtime`): Linux OpenSSL, Win user-mode Schannel, `PlatformNotSupportedException` on macOS/Android. | **Explicit blocker (`U-1`, `U-9`).** Never describe an approved proposal as a released API. |

*Note: Do not assume byte-for-byte parity from parameter names or docs alone — every provider pair must be validated by real cross-platform tests (§10.1, §10.2).*

### 3.4 Three-Layer Nearby `BYTES` → Ordered TLS Stream → `LKPR` Adapter (`CA-04`, `CHT-06`)

*Verified official Nearby facts (`developers.google.com`):*
- `ConnectionsClient` guarantees **same-type payloads (`BYTES` with `BYTES`) arrive in the order they were sent** (no ordering guarantee across *different* payload types).
- Current `ConnectionsClient.MAX_BYTES_DATA_SIZE` documentation lists `1,047,552` bytes (~1 MB), while our repo's `PingPongProtocol.NEARBY_HARD_LIMIT_BYTES` enforces a conservative **`32,768` B** cap.
- `NearbyConnectionsAdapter.kt` currently accepts **`Payload.Type.BYTES` only** (no `STREAM`, no multiplexed TLS, no `getRawAuthenticationToken()`, not TLS-ready).
- `Payload.Type.STREAM` payloads are **strictly one-way** (`InputStream`/`ParcelFileDescriptor`), not bidirectional duplex streams.

**Strict 3-layer separation (NEVER assume `1 Nearby payload = 1 TLS record = 1 LKPR frame`!):**
1. **Layer 1 — Nearby `Payload.Type.BYTES`:** Discrete byte payloads carrying one `LKBS` chunk each (max `16,384` B total, well below both `32,768` B and `1,047,552` B).
2. **Layer 2 — `LKBS` ordered byte-stream chunk envelope (10-byte header):**
   ```text
   lkbs_chunk =
       magic     (2 bytes, ASCII "LK")
       || ver    (1 byte,  uint8 = 0x01)
       || flags  (1 byte,  uint8: 0x00 = DATA, 0x01 = EOF_CLOSE)
       || seq    (4 bytes, uint32_be, starts at 0 per direction, strictly +1 per chunk)
       || len    (2 bytes, uint16_be, 0 <= len <= 16,374; MUST be 0 when flags == 0x01)
       || data   (exact len bytes)
   ```
   - **Limits & bounds (enforced BEFORE allocation):**
     - `MAX_LKBS_CHUNK_TOTAL = 16,384` B (`MAX_LKBS_DATA = 16,374` B).
     - `MAX_INBOUND_TLS_BUFFER = 65,536` B (64 KB). Overflow → fatal transport error & immediate close.
     - `MAX_OUTBOUND_QUEUED_BYTES = 65,536` B (64 KB). Backpressure pauses producer until `PayloadTransferUpdate.Status.SUCCESS` frees queued bytes.
     - `MAX_DECRYPTED_LKPR_BUFFER = 4,096` B (`2 × MAX_LKPR_FRAME_SIZE`).
   - **Ordering, gap & duplicate handling:** Check `magic == "LK"`, `ver == 0x01`, `flags in {0x00, 0x01}`, `chunk.size == 10 + len`, and `seq == expectedNextSeq`. Any gap, out-of-order chunk, duplicate `seq`, `seq` overflow past `2^32 - 1` (close & reconnect instead of wrapping!), or data chunk after `EOF_CLOSE` → **fatal transport abort** (no unbounded reordering buffer!).
   - **Send serialization:** Single dedicated outbound coroutine serializes `SSLEngine.wrap()` → chunk split (`≤ 16,374` B) → `sendBytes()` calls strictly in `seq` order.
   - **Cancellation & EOF:** On graceful close, wait for queued outbound data drain (or cancel timeout), send TLS `close_notify` wrapped into `DATA` chunk(s), then send `EOF_CLOSE` (`flags = 0x01, len = 0`). Receiving `EOF_CLOSE` signals EOF to the `SSLEngine` reader. Abrupt `onDisconnected` / `PayloadTransferUpdate.FAILURE` surfaces EOF/IOError immediately to the state actor (§7.2).
   - **Fragmentation & coalescing:** Outbound TLS records (≤~17 KB ciphertext) may span 2 `LKBS` chunks, or multiple tiny TLS records may coalesce into 1 `LKBS` chunk. Inbound `SSLEngine.unwrap()` reads continuously from the 64 KB inbound byte buffer.
3. **Layer 3 — Incremental decrypted `LKPR` stream decoder:**
   - Because TLS is a byte stream, a single decrypted read may return **partial header/body**, **a frame split across multiple reads**, or **multiple `LKPR` frames coalesced into one read**.
   - Accumulate decrypted bytes in the bounded 4,096 B buffer:
     1. Wait until ≥11 bytes available; read `magic` (`"LKPR"`), `version` (`0x0001`), `msg_type`, and unsigned 32-bit `body_len` (widened to 64-bit).
     2. Reject immediately **before waiting for body** if `magic != "LKPR"`, `version != 0x0001`, or `body_len > 2,037`.
     3. Wait until `11 + body_len` bytes are present; extract exactly one frame and dispatch to the state actor; preserve any trailing bytes as the start of the next frame!

*(**Carrier rule, `CHT-12`:** Exactly 1 TLS 1.3 session per Nearby connection — Conn 1 closes cleanly and disconnects via `disconnectFromEndpoint` before Conn 1b opens. No epoch-multiplexed single Nearby carrier in v1. Spike compares `LKBS` over `BYTES` vs. paired one-way `STREAM`s for throughput only after `U-1` review.)*

### 3.5 Separation of Security Properties & Relay Threat Model (`CHT-02`, `CHT-03`, `U-10`)

| Property | Provided By | NOT Provided By |
| --- | --- | --- |
| **1. Transport peer authentication** | Pinned certificate verified inside TLS handshake (true mTLS only) | Unpinned ephemeral/self-signed TLS cert |
| **2. Channel confidentiality & integrity** | TLS 1.3 AEAD (`AES-GCM` / `ChaCha20-Poly1305`) or WebRTC DTLS-SRTP | Plain `ECDSA` signatures, `HMAC` tags, or unencrypted Nearby `BYTES` |
| **3. App-layer P-256 identity verification** | ECDSA signatures verified against QR `issuer_spki_sha256` or stored `ACTIVE` SPKI over RFC 9266 exporter | Nearby `authenticationDigits`, display names, or outer Wi-Fi encryption |
| **4. User consent & local app authorization** | Mandatory 3-gate local approval + 5-point server-side check against local `ACTIVE` DB grant | Remote signatures or global `both_ready` Booleans |

1. **Transparent byte-forwarding relay (`A ↔ M ↔ B`):** Genuine endpoints share the **same** TLS 1.3 session and `tls-exporter`. M cannot decrypt or modify payloads, **but CAN** forward, delay, drop packets (DoS), and observe metadata. **TLS 1.3 does NOT prove physical proximity!**
2. **Terminating MitM relay (`A ↔ M` and `M ↔ B`):** Produces **different** `exporter_AM != exporter_MB`. Outer TLS 1.3 handshake MAY succeed on both legs (ephemeral certs), **but** app-layer P-256 auth over the RFC 9266 exporter **fails closed**.

### 3.6 Safe TLS 1.3 Setup & Configuration (`CA-08`)

1. **Protocol version:** **TLS 1.3 ONLY** (`enabledProtocols = arrayOf("TLSv1.3")`). Reject TLS 1.2, 1.1, 1.0 unconditionally before exporting keying material or sending any `LKPR` byte.
2. **Roles:** Device with `connectionInfo.isIncomingConnection == true` (Advertiser) = **TLS Server** (`useClientMode = false`); `false` (Discoverer) = **TLS Client** (`useClientMode = true`).
3. **Ephemeral per-engine certificates & strict TrustManager isolation:**
   - Generate a fresh ephemeral EC keypair + minimal self-signed cert in memory **per connection** (never reuse across connections; never export `AndroidKeyStore` identity key).
   - **PROHIBITED:** Installing any global/process-wide trust-all `X509TrustManager`, calling `SSLContext.setDefault(...)`, or modifying global `HttpsURLConnection` defaults.
   - Any ephemeral cert acceptance (`X509ExtendedTrustManager`) MUST be instantiated **exclusively for that single pairing/session `SSLEngine`**, isolated in the transport package, and documented with explicit lint/review guards preventing reuse elsewhere.
4. **App-layer identity binding gate:** Zero application-level `LKPR` messages (and zero user data) may be transmitted or processed until the channel-bound P-256 proof stage completes (`0x05`/`0x07` for Flow A; `0x12`/`0x13` for Flow B/C).
5. **0-RTT disabled & `exporter_secret` enforcement:** **NO 0-RTT early data.** Never accept or transmit `early_data`. Always extract the channel binding via the standard post-handshake **`exporter_secret`** API — **never** `early_exporter_secret` (RFC 9846 §7.5).
6. **TLS session resumption (explicit v1 policy):** **Disabled in v1** (do not store, offer, or accept TLS session tickets / PSK resumption; every Conn 1, 1b, and 2 runs a full ephemeral ECDHE TLS 1.3 handshake).
   - *Standards honesty:* **RFC 9266 does NOT require disabling TLS 1.3 session resumption.** Disabling it in v1 simplifies provider auditing, removes ticket-cache attack surface, and ensures fresh ephemeral forward secrecy on every connection. Provider knobs to disable resumption cleanly (e.g., `sessionContext.sessionCacheSize = 0` / ticket flags) **require spike verification on Android Conscrypt & Windows Schannel**.
7. **Fail-closed error behavior:** Unavailable TLS 1.3, missing/unsupported exporter API, cert generation/config failure, exporter returning `null`/throwing, negotiated version `!= TLSv1.3`, or peer proof failure → immediately abort (`0x06(0x0007)` / `0x06(0x0004)` if TLS is up, else immediate transport disconnect). **NEVER** fall back silently to plaintext, TLS 1.2, or unverified peer identity.

---

## 4. Formal Binary Protocol & Canonical Capability Encoding

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 4.1 Encoding Primitives, Safe Integers & Binary Capability List (`F-04`)

| Primitive | Exact Binary Representation |
| --- | --- |
| `uint8` / `uint16_be` / `uint32_be` | Unsigned 1 / 2 / 4 bytes, big-endian |
| `LP(x)` | `uint32_be(byte_length(x)) \|\| x` (empty = `0x00000000`) |
| ASCII constant | Strict 7-bit US-ASCII, exact case, no null, no BOM, no trailing whitespace |
| `unverified_display_label` | Valid UTF-8 scalar values (`SafeDisplayLabel.sanitize`: ≤40 code points, ≤120 UTF-8 bytes). Never hashed/signed. |
| `nonce` | 32 raw bytes from CSPRNG, fresh per attempt/handshake |
| `spki_der` | Canonical DER X.509 `SubjectPublicKeyInfo`, NIST P-256 (`secp256r1`), **uncompressed point only** (exact **91 bytes**) |
| `spki_sha256` | `SHA-256(spki_der)` (exact **32 raw bytes**) |
| `device_id` | Locally derived only: `"dev_"` + 64 lowercase hex chars of `spki_sha256` |

```text
cap_list = uint16_be(count) || LP(cap_key_1) || ... || LP(cap_key_count)
// 0 <= count <= 16; strict [a-z0-9_], 1 <= len <= 32; strictly ascending ASCII; NO duplicates; only "ping_pong" approved today.
```
- Existing `CapabilityCodec.decodeStrict()` in `trust/TrustedDeviceModels.kt` is **lenient JSON** and must **NOT** be used as a wire/signing canonicalizer.
- Widen `body_len` and `LP(x)` lengths to unsigned 64-bit before bounds-checking `<= maxAllowed && <= remainingBytes`.

### 4.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

```text
frame = magic ("LKPR", 4 B) || version (uint16_be 0x0001, 2 B) || msg_type (uint8, 1 B) || body_len (uint32_be, 4 B) || body (body_len B)
```
Header = **11 bytes**; `11 + body_len <= 2,048` (`body_len <= 2,037`). Parsed incrementally from the TLS byte stream (§3.4 Layer 3).

### 4.3 Strict Receiver Parsing Rules

Reject and abort (without modifying any `ACTIVE` or `REVOKED` DB row; **malformed `0x03` does NOT burn the QR**, §5.1 / §9.1) on:
1. Frame `< 11` or `> 2,048` B; `body_len > 2,037`; `magic != "LKPR"`; `version != 0x0001`.
2. Unregistered `msg_type` or invalid for current connection type (`LKPR-PAIR-V1` vs. `LKPR-SESSION-V1`), role, or state.
3. Truncated/trailing field bytes or wrong fixed length (`invitation_id`/`endpoint_tag` = 16 B; `nonce`/`spki_sha256`/`pairing_hash`/`qr_tag` = 32 B; `reason_code` = 2 B).
4. Duplicate `msg_type` from same peer on same connection (incl. duplicate `0x07`).
5. Invalid UTF-8 / `> 120` B in `unverified_display_label`.
6. Invalid `cap_list` (unsorted, duplicate, `> 16`, `> 32` B key, bad chars, unknown/unapproved key).

### 4.4 Cryptographic Primitives & TCB Honesty

- `SHA-256`, `HMAC-SHA-256` (constant-time compare), `ECDSA` NIST P-256 + `SHA-256` (strict ASN.1 DER `SEQUENCE { r, s }`; low-S policy open `U-4`).
- Exact NIST P-256 SPKI equivalence; reject compressed EC points, `POINT_INFINITY`, off-curve, explicit params, RSA, P-384, P-521, Ed25519, non-canonical DER.
- Reject self-pairing (`issuer_spki_sha256 == scanner_spki_sha256`).
- **TCB caveat (`F-04`/`F-13`):** Signed `0x05`/`0x07` prove identity-key possession — **not** physical human tap or honest durable commit on a compromised peer OS.

### 4.5 Registered `msg_type` Table & `PAIR_ABORT` / `PAIR_ACTIVE_COMMIT_ACK` (`F-09`, `F-13`, `CHT-12`, `CA-05`)

**Roles (ALWAYS derived from local `connectionInfo.isIncomingConnection`):**
- `LKPR-PAIR-V1` (Flow A): `true` → `"ISSUER"` (TLS Server), `false` → `"SCANNER"` (TLS Client).
- `LKPR-SESSION-V1` (Flows B & C): `true` → `"RESPONDER"` (TLS Server), `false` → `"INITIATOR"` (TLS Client).

| Code | Name | Direction | Protocol / Connection |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` Stage 1 (Conn 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | `LKPR-PAIR-V1` Stage 1 (Conn 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` Stage 2 (Conn 1) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | `LKPR-PAIR-V1` Stage 2 (Conn 1) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | `LKPR-PAIR-V1` Step 8 (Conn 1) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (never mutates DB; scoped to `event.peerId == activeAttempt.peerId`) |
| `0x07` | `PAIR_ACTIVE_COMMIT_ACK` | Both directions (once each) | `LKPR-PAIR-V1` Step 9 — strictly AFTER local `insertActivePeer` commits & NOT cancelled (Conn 1) |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` (Conn 1b / Conn 2) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | `LKPR-SESSION-V1` (Conn 1b / Conn 2) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` (Conn 1b / Conn 2) |

- **`0x06 PAIR_ABORT`:** `LP(uint16_be(reason_code))`. Reason codes: `0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_OR_POLICY_REJECTED` (unified generic code incl. DB fail), `0x0005` `INVITATION_UNAVAILABLE`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `RATE_LIMITED`.
- **`0x07 PAIR_ACTIVE_COMMIT_ACK`:** `LP(commit_ack_sig)` signing `LP("PROJECTLINK-PAIR-V1-COMMIT-ACK") || LP(uint16_be(0x0001)) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(flow_a_channel_binding)`. Never sent before local commit succeeds or after cancellation (`CA-01`).

### 4.6 Reproducible Binary Golden Test Vectors (`CHT-09`, `CHT-12`, `CA-02`, `CA-07`)

> **Provenance:** Computed with **Python 3.15.0** stdlib (`hashlib`, `hmac`, `struct`) using synthetic test-only placeholder inputs. **Kotlin & C#/.NET execution is FUTURE work.**

- **Valid `cap_list`:** `empty` (2 B) `0000` | `single_ping_pong` (15 B) `00010000000970696e675f706f6e67` | `multi_sorted_parser_only` (46 B, parser-only) `00030000000e636c6970626f6172645f726561640000000966696c655f73656e640000000970696e675f706f6e67`
- **Invalid `cap_list` (must reject):**
  - `unsorted` (28 B): `00020000000970696e675f706f6e670000000966696c655f73656e64`
  - `duplicate` (28 B): `00020000000970696e675f706f6e670000000970696e675f706f6e67`
  - `invalid_ascii_upper` (15 B): `00010000000950696e675f506f6e67`
  - `invalid_ascii_space` (15 B): `00010000000970696e6720706f6e67`
  - `empty_key` (6 B): `000100000000`
  - `unknown_cap` (18 B): `00010000000c73637265656e5f7368617265`
  - `over_count_17` (121 B): `00110000000363303000000003633031000000036330320000000363303300000003633034000000036330350000000363303600000003633037000000036330380000000363303900000003633130000000036331310000000363313200000003633133000000036331340000000363313500000003633136`
  - `over_key_len_33` (39 B): `000100000021616161616161616161616161616161616161616161616161616161616161616161`
  - `truncated_lp` (11 B): `00010000000970696e675f`
  - `trailing_bytes` (16 B): `00010000000970696e675f706f6e67ff`
  - `u32_high_bit_len` (6 B): `000180000000`
- **Synthetic transcript inputs (`version = 0x0001`):** `invitation_id` `0102030405060708090a0b0c0d0e0f10`, `endpoint_tag` `1112131415161718191a1b1c1d1e1f20`, `channel_binding` `0xAA×32`, `issuer_spki_sha256` `0x11×32`, `scanner_spki_sha256` `0x22×32`, `issuer_nonce` `0x33×32`, `scanner_nonce` `0x44×32`, `qr_secret` `0x55×32`, `rec_cb` `0xBB×32`, `rec_init_nonce` `0x66×32`, `rec_resp_nonce` `0x77×32`.
- **Outputs:**
  - `RFC9266_LABEL` (24 B, **no NUL** — Android/OpenSSL): `4558504f525445522d4368616e6e656c2d42696e64696e67`
  - `SCHANNEL_LABEL` (`cbLabel = 25`, **with NUL** — Schannel API struct only, `CA-07`): `4558504f525445522d4368616e6e656c2d42696e64696e6700`
  - `E` (236 B): `67b7630445e10a4ed65c2425f905a84b6e15403b20dc1a86a454426c1bb25ebb`
  - `T` (307 B): `74b6148abf0fbec99250673f5b4027227cc3c8a7afed0c5c2fcac8105e1ed630`
  - `qr_tag` (82 B): `a01a293ea969c93f14b94584c6c8aef5c7336ccbc778373e00b5da19ece5ba4f`
  - `sas_digest` (63 B): `3a06255cdabb30607f1f4624a3ee2a87ff3aab21688844535ae7bfdfb5a80ee7` → `sas_80bit`: `3a06 255c dabb 3060 7f1f`
  - `R` (268 B): `a391a9e6de56c67c51d2c53bcf4c2d47fdf6903d1a813ae976eeaee5f547339b`
  - `SHA-256(consent_scanner_input)` (108 B): `953270032542bdcc8cf4b11bae4886aefed0187d67a18b76029450a09554e1c2`
  - `SHA-256(commit_ack_issuer_input)` (`0x07`, 127 B): `be6d42f198ab86a7aab56f139e592593b1249ffb72d37031d69f5c340325a297`
  - `SHA-256(commit_ack_scanner_input)` (`0x07`, 128 B): `1f786886161c06cb32475ef68b010527c3fb4b97db067d2edb6b5c54572114e4`
  - `SHA-256(reconnect_responder_input)` (98 B): `1a070c2614be95f3127ab5e255d7ac2062c238c439d8e72983f97c44657c8ecd`
  - `rendezvous_tag_b` (16 B, `HMAC-SHA-256(T, LP("PROJECTLINK-RENDEZVOUS-V1-FLOWB") || LP(endpoint_tag))[0..15]`, `CA-02`): `56b6c57146532756b6e034a90ba0055e` (`"LKB1:56b6c57146532756b6e034a90ba0055e"`, 37 B ASCII)

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`, `CHT-13`, `CA-09`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row.*

### 5.1 QR Payload, Invitation Consumption & Copied-QR Residual Risk (`CHT-13`, `CA-09`)

- **Payload:** `version (2 B, 0x0001) || invitation_id (16 B) || issuer_spki_sha256 (32 B) || qr_secret (32 B) || endpoint_tag (16 B)` = **98 bytes** → Base64URL without padding (`131` chars).
- **`endpoint_tag`:** 36-byte ASCII `"LK1:" || lowercase_hex(endpoint_tag)` (physical API 26–28 BLE check `P12` pending).
- **Monotonic timeouts:** QR display `120 s`; per-message `30 s` (incl. `AWAIT_PEER_COMMIT_ACK`); user-consent `60 s`; pre-`0x03` idle `10 s`; outbound `0x07` drain `3 s`.

| Event | Establishes | Burns QR? | Issuer `qr_secret` | Handling |
| --- | --- | --- | --- | --- |
| Pre-`0x03` disconnect, wrong `invitation_id`, bad `0x01` | Unauthenticated noise | **NO** | **Retained** | §9.1 limits (`0x06(0x0008)`) |
| Malformed `0x03` | Unauthenticated | **NO** | **Retained** | `0x06(0x0003)` + §9.1 limits |
| Invalid `qr_tag` / failed HMAC | Unauthenticated | **NO** | **Retained** | `0x06(0x0004)` + §9.1 limits |
| Valid `qr_tag`, invalid `scanner_full_sig` / SPKI / self-pair | Secret known only, NOT identity | **NO** *(explicit policy)* | **Retained** | `0x06(0x0004)` + §9.1 limits |
| Valid `qr_tag` + valid `scanner_full_sig` | Secret + key possession | Proceeds (Step 5 DB conflict → `CONSUMED`) | **Zeroed immediately** (best-effort) | `0x04` → 3-gate SAS |
| Post-Step-5 timeout / abort / cancel / disconnect | Attempt ended after `qr_secret` zeroed | **YES** | Already zeroed | User generates fresh QR |
| `FLOW_A_COMPLETE`, local cancel, or `120 s` expiry | Terminal | **YES** | **Zeroed immediately** | — |

> **Acknowledged residual availability risk (`CA-09`):**
> The Gate 2 80-bit SAS comparison is an **authentication and integrity safeguard** — it does **NOT** stop an attacker holding a copied QR from racing the legitimate scanner, submitting valid `qr_tag` + their own valid `scanner_full_sig`, consuming `qr_secret`, refusing the intended scanner, and forcing the owner to reissue a new QR. **Do NOT claim SAS prevents denial of service.**
> - **Required UI copy on Gate 2:** **`"Continue only if the phone you are physically pairing shows this exact code now."`**
> - **On mismatch:** Show *"Codes do not match — someone else may have scanned this QR. Reject this pairing and generate a new QR."* with an immediate **Cancel & New QR** button.

### 5.2 Canonical Transcripts & Memory Zeroing (`F-12`, `CHT-13`)

`E`, `T`, `early_issuer_sig_input`, `scanner_full_sig_input`, `issuer_full_sig_input`, `qr_tag`, and `sas_80bit` unchanged from Rev 3.3.2 (`channel_binding` = Conn 1's 32-byte RFC 9266 `exporter_secret` under Option B). Scanner zeros `qr_secret` immediately before sending `0x03`; Issuer zeros **only** on Step 5 success, local cancel, or `120 s` expiry (never on failed HMAC/sig). Managed GC / ZXing immutable `String` caveat remains (`F-12`).

### 5.3 Ordered `LKPR-PAIR-V1` Flow (Connection 1)

- **Stage 0:** Derive `ISSUER`/`SCANNER` from `isIncomingConnection`; enforce TLS 1.3 only, no 0-RTT, no resumption (§3.6); extract `exporter_A` (fail closed `0x06(0x0007)`).
- **Scanner DB pre-check (before `0x01`):** Abort locally if `issuer_spki_sha256` is `ACTIVE`, `REVOKED`, or legacy `PENDING`.
- **`0x01` → `0x02` → Step 3 (Scanner verifies `issuer_spki_der` hash + `issuer_early_sig`) → `0x03` (Scanner zeros `qr_secret`).**
- **Step 5 (Issuer):** (1) strict parse `0x03`, (2) constant-time `qr_tag`, (3) `scanner_spki_der` + no self-pair + `scanner_full_sig` *(failures release `IN_USE → UNUSED`, retain `qr_secret`, apply §9.1)*, (4) **best-effort zero `qr_secret`**, (5) DB check (`ACTIVE`/`REVOKED`/`PENDING` → `CONSUMED` + `0x06(0x0004)` + device-specific local prompt).
- **`0x04` → Step 7 (Scanner verifies `issuer_full_sig`, no self-pair).**
- **Step 8 — Mandatory 3-Gate Confirmation (60 s):** (1) Crypto valid → (2) Explicit SAS match with **`"Continue only if the phone you are physically pairing shows this exact code now."`** (+ Cancel & New QR button) → (3) Local capability grant (`cap_list`). Only then enable `0x05 PAIR_CONSENT`.
- **Step 9 — Direct `ACTIVE` commit + `0x07` barrier (`CA-01`, `CA-05`, `CHT-12`):** `COMMITTING_A` (`insertActivePeer`) → on failure `0x06(0x0004)` → on success & not cancelled, send `0x07` → `AWAIT_PEER_COMMIT_ACK` (30 s) → on verified peer `0x07`, `FLOW_A_COMPLETE` → drain outbound `0x07` (`PayloadTransferUpdate.Status.SUCCESS` or ≤3 s) → TLS `close_notify` → `EOF_CLOSE` → disconnect Nearby Conn 1 → enter Flow B rendezvous (§7.5).

---

## 6. Proposed Storage Contracts, Cancellation Cleanup, Durable Revocation & Recovery

**`PROPOSED — NOT YET IMPLEMENTED`** *(`trusted_peers` v1 columns: `public_key_fingerprint`, `device_id`, `public_key_spki_der`, `display_label`, `platform`, `pairing_protocol_version`, `pairing_hash`, `status`, `created_at_epoch_ms`, `last_seen_at_epoch_ms`, `revoked_at_epoch_ms`, `revoked_reason`, `capabilities_json`. Zero `INSERT OR REPLACE`; zero new schema columns added.)*

### 6.1 `insertActivePeer` (`CHT-08`)

Single-writer off-main-thread executor (`BEGIN IMMEDIATE`; note existing `SqliteTrustedDeviceStore.kt` uses `db.beginTransaction()` inside `synchronized(writeLock)`). Validate canonical P-256 SPKI, derive `fp` and `device_id = "dev_" + fp` locally, require 32-byte `pairing_hash`, local-only `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`). Query both `public_key_fingerprint` and `device_id` uniqueness; mismatched rows → roll back + `DatabaseError`; existing `ACTIVE`/`REVOKED`/`PENDING` → typed conflict without overwrite; else `INSERT OR IGNORE ... 'ACTIVE'` and require `changes() == 1`. Schema v1 stores **only local grant** (peer's grant kept in RAM).

### 6.2 `forgetActivePeer` — Durable-First 7-Step Sequence (`CA-06`, `CHT-07`, `CHT-08`)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved (`U-5`).
fun forgetActivePeer(fingerprintHex: String): TrustStoreWriteResult
```
1. Immediately close in-memory per-peer operation gate (`gateState = CLOSING`).
2. Increment `sessionGeneration++`.
3. Clear effective session capabilities to `emptySet()`.
4. Reject all new operations and stale callbacks carrying any older `sessionGeneration`.
5. **Persist DB deletion IMMEDIATELY on single-writer DB executor (`BEGIN IMMEDIATE`) — do NOT wait indefinitely for cancellable in-flight work first!** Refuse `'REVOKED'` / `'PENDING'` (`OperationBlocked`); execute:
   ```sql
   DELETE FROM trusted_peers
    WHERE public_key_fingerprint = ?1
      AND status = 'ACTIVE';
   ```
   Verify `deletedRows == 1` before committing; otherwise roll back and return `NotFound` / `DatabaseError`.
6. **Only after** the durable DB commit finishes: cancel/await remaining cancellable in-flight work (bounded 5 s timeout) and disconnect transport.
7. **Irreversible side-effect caveat:** Bytes/actions already handed to OS/network before Step 1 cannot be undone.

**Failure & crash semantics (`CA-06`):**
- **DB succeeds:** Report durable Forget succeeded; finish Step 6 cleanup asynchronously.
- **DB fails:** **NEVER** report durable success. Keep in-memory gate fail-closed (`FAILED_PENDING_DURABLE_RETRY`), display: *"On this phone, Forget [device] has not been saved yet — restarting may restore it. Tap Retry Forget [device]."*
- **Process dies after Step 1, before Step 5:** Old `ACTIVE` row remains on disk (never falsely reported as durable); visible on restart so user can retry Forget.
- **Process dies after Step 5, before Step 6:** Durable Forget **survived restart**; transport drops on exit and future Flow C rejects (`0x06(0x0004)`).
- **In-flight op hangs / never returns:** Step 5 **already committed**; transport torn down after bounded 5 s wait without blocking DB durability.
- **Repeated Forget calls:** Idempotent/deterministic — returns `NotFound` without erroring out or touching `REVOKED` tombstones.

### 6.3 `revokePeer` & Legacy `PENDING` Cleanup (`CA-06`, `CHT-08`)

- **`revokePeer`** (DB method exists; proposed durable-first barrier wrapper NOT yet implemented): executes exact same **Steps 1–7** (§6.2), persisting:
  ```sql
  UPDATE trusted_peers
     SET status = 'REVOKED',
         revoked_at_epoch_ms = ?1,
         revoked_reason = ?2,
         capabilities_json = '{}'
   WHERE public_key_fingerprint = ?3
     AND status != 'REVOKED';
  ```
  Verify `updatedRows == 1`; preserves immutable tombstone and 32-byte `pairing_hash`. Repeated `revokePeer` returns `ConflictRevokedExists` (never clears tombstone). Same DB-fail / crash / hung-op semantics as §6.2.
- **Legacy `PENDING` cleanup** (existing `deletePendingPeer`): requires explicit user confirmation:
  `DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND status = 'PENDING';`

### 6.4 Attempt-Scoped Cancellation Cleanup & All 6 Cancellation Points (`CA-01`, `CA-10`)

Single-threaded off-main-thread pairing state actor: `ACTIVE_ATTEMPT → COMMITTING_A → AWAIT_PEER_COMMIT_ACK → FLOW_A_COMPLETE | CANCELLING_A | TERMINATED`.

**Attempt-scoped cleanup SQL (NEVER unconditional `DELETE`!):**
```sql
-- PROPOSED ONLY — runs inside BEGIN IMMEDIATE on single-writer DB executor
DELETE FROM trusted_peers
 WHERE public_key_fingerprint = ?1
   AND device_id = ?2
   AND pairing_hash = ?3
   AND status = 'ACTIVE';
```
Verify `changes() == 1`. Scoped strictly to the **exact `(public_key_fingerprint, device_id, pairing_hash, 'ACTIVE')`** inserted by the current attempt — **never** deletes a pre-existing peer row, a different pairing attempt (`pairing_hash` mismatch), or a `REVOKED` tombstone!

| # | Cancellation Point | Required Behavior | Local DB After Cancel | `0x07` Sent? |
| ---: | --- | --- | --- | --- |
| 1 | Before `COMMITTING_A` | Zero `qr_secret`, send `0x06(0x0001)`, transition `TERMINATED` | No row | **NO** |
| 2 | While `insertActivePeer` executing (`COMMITTING_A`) | Set `cancelRequested = true`, await DB result: fail → `TERMINATED` + `0x06(0x0004)`; **success → run attempt-scoped cleanup immediately**, send `0x06(0x0001)` | Removed if cleanup succeeds; blocked if fails | **NO** |
| 3 | After `insertActivePeer` succeeds, before `0x07` send | Close gate, run attempt-scoped cleanup, send `0x06(0x0001)` | Removed if cleanup succeeds; blocked if fails | **NO** |
| 4 | After local `0x07` sent, in `AWAIT_PEER_COMMIT_ACK` | Close gate (`sessionGeneration++`, clear caps), run attempt-scoped cleanup, send `0x06(0x0001)` (best effort), close Conn 1 | Removed if cleanup succeeds; blocked if fails | Already sent |
| 5 | Racing with receipt/verification of peer `0x07` | **Single-threaded actor serializes both events deterministically:** `Cancel` first → `CANCELLING_A` wins (late `0x07` ignored, cleanup runs); valid `0x07` first → `FLOW_A_COMPLETE` wins (completed pairing; offer Forget/Revoke, do NOT claim retroactively cancelled!) | Deterministic (either removed by cleanup, or completed pairing) | Per winner |
| 6 | After `FLOW_A_COMPLETE` | Pairing already completed — **cannot cancel retroactively**; offer **`Forget [device]`** or **`Revoke [device]`** on this phone | `ACTIVE` until Forget/Revoke | Already exchanged |

- **Fail-closed cleanup failure:** **Never** report cancellation success until cleanup commits (`changes() == 1`). On DB error or process death before cleanup commits: keep in-memory gate fail-closed (zero caps, block Flow B/C), show *"On this phone, cancellation cleanup did not finish — Tap Retry Forget [device] before closing."*
- **Distributed-state honesty (`CA-01`, `CA-10`):** One phone cannot roll back the other phone's SQLite commit. When cancellation runs after the peer may have committed (points 4/5 or race), show on the cancelled phone:
  > *"On this phone, pairing was cancelled and [device] was removed. On the other phone, [this device] may still be saved as paired — open the other phone and tap Forget [this device] before starting a new QR pairing."*

### 6.5 Device-Specific Asymmetric Recovery (`CA-10`)

| Scenario | Phone A DB | Phone B DB | Required Action on Phone A | Required Action on Phone B | Fresh QR Needed? |
| --- | --- | --- | --- | --- | --- |
| **A forgot B; B still has A** | None (no row) | `ACTIVE` (for A) | Wait or show fresh QR after B forgets A. | *"On this phone (B), [A] is still saved. Tap Forget [A] on this phone before pairing again."* | **Yes**, after B taps Forget [A] |
| **A cancelled at point 4/5; B committed** | None (cleaned up) | `ACTIVE` (for A) | *"On this phone (A), pairing was cancelled and [B] was removed."* (Flow C rejects B with `0x06(0x0004)`.) | *"On this phone (B), the saved record for [A] was not completed on the other phone. Tap Forget [A] on this phone before pairing again."* | **Yes**, after B taps Forget [A] |
| **A's cleanup failed** | `ACTIVE` (blocked locally) | Unknown or `ACTIVE` | *"On this phone (A), cancellation cleanup did not finish. Tap Retry Forget [B] on this phone."* | *"On the other phone (B), [A] may still be saved — check and tap Forget [A] if listed."* | **Yes**, after both phones are cleared |
| **B is `REVOKED` on A** | `REVOKED` tombstone | `ACTIVE` or None | Tombstone preserved (Forget **blocked**). Owner explicitly sees *"This device was revoked on this phone."* | Flow C fails (`0x06(0x0004)`). User may tap Forget [A] on B to clear B's list. | Cannot re-pair while `REVOKED` tombstone exists |

---

## 7. Rendezvous, Flows A/B/C, Disconnect Ordering & RFC 9266 Session Lifetime

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C Summary (`CA-02`, `CA-03`, `CHT-12`)

| Flow | Upper-Layer Protocol | Nearby + TLS Carrier | Rendezvous Metadata | Advertiser / TLS Server | Discoverer / TLS Client | Messages |
| --- | --- | --- | --- | --- | --- | --- |
| **A. QR pairing** | `LKPR-PAIR-V1` (1 auth instance; **0 app data**) | Conn 1 (closed right after `FLOW_A_COMPLETE`) | `"LK1:" + hex(endpoint_tag)` (36 B) | QR Issuer (`isIncoming = true`) | QR Scanner (`isIncoming = false`) | `0x01`–`0x05` → `insertActivePeer` → `0x07` |
| **B. Post-pair session** | `LKPR-SESSION-V1` (1 auth instance + **app session on same TLS conn**) | Fresh Conn 1b (after Conn 1 closes) | `"LKB1:" + hex(rendezvous_tag_b)` (37 B) | Flow A's Issuer | Flow A's Scanner | `0x11`–`0x13` → app ops → close |
| **C. Later reconnect** | `LKPR-SESSION-V1` (1 auth instance + **app session on same TLS conn**) | Fresh Conn 2 | `"LINK-Rcv-" + random_8_hex` (17 B) | User taps **Ready to Receive** | User taps **Connect to [device]** | `0x11`–`0x13` → app ops → close |

### 7.2 Actor Serialization, ACK Drain, `0x06` Handling & Terminal Precedence (`CA-05`)

- **Single-threaded state actor:** **All** Nearby callbacks (`onPayloadReceived`, `onPayloadTransferUpdate`, `onDisconnected`, `onConnectionResult`) and **all** UI actions (`Cancel`, `Forget`, `Revoke`) enqueue sequentially into the **same** state actor — **zero assumptions** about undocumented Nearby callback thread ordering.
- **Outbound `0x07` drain:** After calling `sendBytes` for `0x07`, wait for `PayloadTransferUpdate.Status.SUCCESS` (or `FAILURE`/`CANCELED`, or **`3 s` drain timeout**) before sending TLS `close_notify` → `EOF_CLOSE` → `disconnectFromEndpoint`.
- **Inbound `onDisconnected` drain:** Mark `transportClosed = true`; drain any **already-enqueued** bounded in-actor payload events (max **4 frames / 8 KB** — never unbounded!); then finalize terminal state. Ignore any payload callback arriving after terminal state.
- **Deterministic terminal-state precedence (highest wins):**
  `REVOKED` > `FORGOTTEN` > `CANCELLED` > `ABORTED (0x06)` > `PROTOCOL_ERROR` > `TIMEOUT` > `DISCONNECTED` > `FLOW_A_COMPLETE` *(once `FLOW_A_COMPLETE` is processed by the actor, later `Cancel`/`0x06` cannot retroactively un-complete it — ordinary `Forget`/`Revoke` applies!).*
- **`0x06 PAIR_ABORT` in every state** (always require `event.peerId == activeAttempt.peerId`; never mutates DB):
  - `AWAIT_INIT` / `AWAIT_HELLO` / `AWAIT_SCANNER_PROOF` / `AWAIT_ISSUER_PROOF` / `AWAIT_CONSENT`: release `IN_USE → UNUSED` if pre-Step-5 (retain `qr_secret`), else `CONSUMED`; close Conn 1.
  - `COMMITTING_A`: mark peer aborted; do **not** send `0x07`; if local DB succeeded, keep local `ACTIVE` with zero caps + show device-specific recovery (*"On this phone, [device] was saved, but the other phone cancelled. Tap Forget [device] on this phone, or retry Connect."*).
  - `AWAIT_PEER_COMMIT_ACK`: keep local `ACTIVE` with zero caps; close Conn 1; show *"Pairing incomplete — peer cancelled or disconnected"* + explicit **Retry Connect (Flow C)** / **Forget [device]**.
  - `FLOW_A_COMPLETE` / `TERMINATED`: late/duplicate `0x06` ignored.
- **One-sided commit / process death before callbacks:** Recovered cleanly via **Flow C** (succeeds if both committed) or **Forget [device]** on the phone holding `ACTIVE` (§6.5).

### 7.3 Canonical Reconnect Transcript `R` & Identity Disclosure Limit (`F-08`)

`R`, `responder_sig_input`, `initiator_sig_input`, `0x11`, `0x12`, `0x13` unchanged from Rev 3.3.2 (`channel_binding` = fresh `exporter_B` or `exporter_C` of that TLS conn). Static IDs and `original_pairing_hash` in `0x11` precede Responder key proof → **strictly require outer TLS 1.3 channel (`U-10`) on LAN/remote**.

### 7.4 Directional Send Restriction & 5-Point Local Authorization (`F-10`, `CHT-07`)

Responder sends zero app requests until `0x13` verified; Initiator until `0x12` verified **and** `0x13` sent cleanly. Every incoming app op passes all 5 local checks inside the peer's serial actor (`sessionGeneration` current, DB `ACTIVE`, fresh `0x12`/`0x13` sig verified, op in **this device's** local grant, policy + user-presence satisfied).

### 7.5 Privacy-Preserving Nearby Rendezvous Design (`CA-02`)

Verified official API behavior (`developers.google.com`): `Strategy.P2P_POINT_TO_POINT` (1-to-1, highest local bandwidth), matching `serviceId` (`dev.projectlink.nearby.v1`), simultaneous adv+disc is API-supported **but rejected for v1** (dual-connection glare / ambiguous TLS Client/Server roles). **Nearby `endpointId` is strictly ephemeral — cleared on `onDisconnected`, never persisted or trusted as identity.**

**Strict pre-auth privacy rule:** **NEVER** advertise `device_id`, `public_key_fingerprint`, `pairing_hash`, capability lists, or private display labels!

- **Flow A:** QR Issuer advertises `"LK1:" + hex(endpoint_tag)` (36 B); Scanner discovers exact match, calls `requestConnection` as `"LINK-Scan-" + random_4_hex`. User sees both phones proceed through Gate 1–3 consent.
- **Flow B (30 s window after Conn 1 closes):** Flow A's Issuer advertises ephemeral `"LKB1:" + hex(rendezvous_tag_b)` (37 B, derived via HMAC from `T` and `endpoint_tag` — **never** `T` or fingerprint in plaintext!); Flow A's Scanner discovers exact match, calls `requestConnection` as `"LINK-Pair-" + random_4_hex`. On `onConnectionInitiated`, both accept Nearby transport automatically **only** to enter TLS 1.3 + `0x11`–`0x13` *(NO app trust or caps granted by Nearby transport accept — cryptographic `0x11`–`0x13` verifies the exact expected `public_key_fingerprint` & `T`!)*. On timeout / peer unavailable → show *"Saved [device]. Tap Connect later when both phones are ready."* (no unbounded retry loop!).
- **Flow C (60 s window, explicit user-selected roles):**
  - Target phone taps **Ready to Receive** → advertises `"LINK-Rcv-" + random_8_hex` (17 B) → TLS Server.
  - Initiating phone taps **Connect to [Saved Device]** → discovers `"LINK-Rcv-..."` candidates → TLS Client.
  - **Multiple candidates:** User picks an ephemeral candidate (never trusted by name!), connects, runs TLS 1.3 + `0x11`–`0x13`; any malicious advertiser pretending to be `"LINK-Rcv-..."` fails cryptographic verification (`0x06(0x0004)`) and closes immediately.
  - **Disconnect / retry / stale endpoint ID:** Clear `endpointId` immediately; explicit **Retry** button (never unbounded background reconnect). Local Nearby rendezvous is strictly separate from future internet/remote connectivity.

### 7.6 RFC 9266 §4.1 Compliant Connection Lifetime (`CA-03`)

- **One upper-layer protocol instance per TLS connection; at most one `tls-exporter` authentication-mechanism instance per TLS connection.**
  - **`LKPR-PAIR-V1` (Conn 1):** Starts at TLS 1.3 handshake completion → consumes `exporter_A` **once** (Flow A) → concludes at `FLOW_A_COMPLETE` / abort / cancel → immediate `close_notify` + `EOF_CLOSE` + Nearby disconnect. **Zero app ops on Conn 1.**
  - **`LKPR-SESSION-V1` (Conn 1b / Conn 2):** Starts at TLS 1.3 handshake completion → consumes `exporter_B`/`exporter_C` **once** (`0x11`–`0x13`) → **authenticated app requests/responses continue over this same encrypted TLS connection** → concludes on user disconnect, timeout, `Forget`, `Revoke`, fatal error, or process exit → immediate `close_notify` + `EOF_CLOSE` + Nearby disconnect.
- **Explicit prohibition:** Never run a second independent authentication mechanism or re-authentication reusing the exporter on an open TLS connection — close and open a new connection with a fresh exporter instead!
- **Rejected alternatives:**
  - *True TLS 1.3 mTLS inside handshake:* avoids `tls-exporter` but requires unverified `AndroidKeyStore` hardware proxy-key delegation in Conscrypt/BoringSSL + separate QR bootstrap + Windows cert validation.
  - *Noise Protocol (`XX`/`IK`):* no first-party Android/Windows stdlib.
  - *Re-authenticating on same TLS connection:* **violates RFC 9266 §4.1**.

---

## 8. Preserved Storage Protections & Identity-Key Auth Policy

Task 3.3B-2 invariants preserved: zero `INSERT OR REPLACE`; no `ACTIVE` overwrite; immutable `REVOKED` tombstones; retained 32-byte `pairing_hash`; `PENDING`/`REVOKED` carry `'{}'`; DB in `noBackupFilesDir` with WAL + backup exclusions. `identity/AndroidKeystoreDeviceIdentityProvider.kt` line `105` uses `.setUserAuthenticationRequired(false)` (`U-7` awaiting review; separate auth/user-presence for high-risk actions).

---

## 9. Retry, Cooldown, Rate-Limiting Policy & Offline QR Library

### 9.1 Proposed Pre-Verification Rate-Limiting Policy (`CHT-10`, `CHT-13`, `U-6` Tentative)

Per-endpoint: **3** unverified attempts / **60 s** → **30 s** cooldown (`0x06(0x0008)`). Global: **10** / **60 s** → **15 s** cool-off. Max concurrent slots: **1**. Pre-proof idle timeout: **10 s**. Malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret`; only Step 5 success (valid `qr_tag` + valid `scanner_full_sig`), local cancel, or `120 s` expiry zeros `qr_secret`. Post-Step-5/reconnect cooldown: 3 fails → 60 s → 120 s → 240 s → 480 s → **900 s max** (no permanent lockout).

### 9.2 Offline QR Library Assessment (`U-8`)

Prefer offline Play-Services-free `CameraX + zxing-core`; request `CAMERA` only on Scan click; immutable `java.lang.String` heap exposure caveat (`F-12`). No dependency added.

---

## 10. Comprehensive Security Test Matrix *(ALL NEW TESTS ARE FUTURE / PLANNED — NONE EXECUTED)*

### 10.1 Automated JVM, Localhost & Cross-Platform Tests (Planned)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes; peer-first `0x05` held in RAM only | Rev 3.2 | JVM + Emulator |
| 2 | Explicit 3-gate SAS blocks `0x05` + exact `CA-09` UI copy & Cancel/New QR button | **F-02 / CA-09** | JVM |
| 3 | `insertActivePeer` conflicts (`ACTIVE`, `REVOKED`, legacy `PENDING`, bad caps, bad `device_id`, mismatched `(fingerprint, device_id)`) | **F-03 / CHT-08** | Emulator |
| 4 | DB rollback on `insertActivePeer` failure + generic `0x06(0x0004)` (no `0x07`) | **F-03 / F-13 / CHT-12** | Emulator |
| 5 | `forgetActivePeer` deletes `ACTIVE` only, refuses `REVOKED`/legacy `PENDING` | **F-03 / CHT-08** | Emulator |
| 6 | **Cancel matrix (`CA-01`):** before commit; while executing `COMMITTING_A`; after commit before `0x07`; after `0x07` before peer ACK; racing with peer `0x07` (deterministic winner); cleanup DB fail (stays blocked + retry); kill/restart after cancel; peer already committed (device-specific prompt); **no later local Flow C succeeds after successful cancel** | **CA-01 / CA-10 / F-03** | JVM + Emulator |
| 7 | **Attempt-scoped cancel cleanup:** refuses to delete row with different `pairing_hash` or `REVOKED` status | **CA-01** | Emulator |
| 8 | **Durable-first Forget/Revoke (`CA-06`):** hung in-flight op does not block DB write; crash after gate close before DB commit; crash after DB commit before cancel/disconnect; DB fail stays fail-closed; restart after Forget; restart after Revoke; repeated calls; irreversible side effect already dispatched | **CA-06 / CHT-07** | JVM + Emulator |
| 9 | All 3 valid + 11 invalid `cap_list` golden vectors (§4.6) | **F-04 / CHT-09** | Shared KT/.NET |
| 10 | Transcript golden vectors (`RFC9266_LABEL`, `SCHANNEL_LABEL`, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, `0x05`, `0x07`, `rendezvous_tag_b`) | **CHT-09 / CHT-12 / CA-02 / CA-07** | Shared KT/.NET |
| 11 | **RFC 9846 §7.5 & RFC 9266 output:** empty context, `null` == empty on TLS 1.3, client/server equality | **CHT-11** | Shared KT/.NET |
| 12 | **TLS 1.2 rejection, no 0-RTT, session resumption disabled, trust-config isolation, no app msgs before proof** | **CA-08 / CHT-11** | JVM / Localhost |
| 13 | **RFC 9266 §4.1 lifecycle (`CA-03`):** 1 auth instance per TLS conn; app ops continue on `LKPR-SESSION-V1` after `0x13`; second auth/exporter reuse rejected; close on session end; Conn 1 carries zero app data | **CA-03 / CHT-01** | JVM / Localhost |
| 14 | **Flow A `0x07` barrier:** both commit; fast/slow ordering; missing/invalid/wrong-role/wrong-transcript/wrong-cb/duplicate/premature `0x07` | **CHT-12** | JVM + Emulator |
| 15 | **Nearby `LKBS` framing (`CA-04`):** LKPR frame split across TLS reads; multiple LKPR coalesced in 1 read; chunks split/coalesced; duplicate/out-of-order chunk; missing `seq`; oversized chunk; 64 KB buffer overflow; backpressure; EOF & graceful close | **CA-04** | JVM |
| 16 | **Drain & `0x06` ordering (`CA-05`):** last `0x07` before disconnect (wait `SUCCESS`/3 s); payload callback racing `onDisconnected`; `0x06` in **every** state; stale callback after terminal state ignored; stray wrong-`peerId` `0x06` ignored | **CA-05 / F-09** | JVM |
| 17 | **Rendezvous (`CA-02`):** Flow B rediscovery after Conn 1 closes; Flow C rediscovery; new endpoint IDs after disconnect; one unavailable; multiple unrelated devices; stale ID; wrong candidate identity proof; timeout/retry; zero stable IDs in discovery metadata | **CA-02** | JVM |
| 18 | **Transparent forwarding vs. terminating MitM relay** | **CHT-02 / F-06 / U-10** | JVM / Localhost |
| 19 | **Invitation DoS (`CHT-13` / `CA-09`):** malformed `0x03`, invalid HMAC, wrong `invitation_id`, valid HMAC + invalid sig → zero QR burn & `qr_secret` retained; valid proof zeros `qr_secret`; post-Step-5 timeout & `120 s` expiry burn QR; copied-QR race documented; rate-limit boundaries & concurrency | **CHT-13 / CHT-10 / CA-09** | JVM |
| 20 | **Device-specific recovery copy checks (`CA-10`)** across all 4 rows in §6.5 | **CA-10** | JVM |
| 21 | Responder send ban before `0x13` & lost `0x13` | **F-10** | JVM |
| 22 | Directional capability independence + 5-point server check | Rev 3.2 | JVM |
| 23 | Stale/mismatched `T` in `RECONNECT` aborted (`0x06(0x0004)`); `ACTIVE` untouched | Rev 3.2 | JVM |
| 24 | Missing/`null`/empty `channel_binding` fails closed (`0x06(0x0007)`) | **F-01** | JVM |
| 25 | Compressed EC point, `uint32_be` overflow (`0x80000000`), truncated/trailing fuzz | **F-04** | Shared KT/.NET |
| 26 | `RECONNECT` confidentiality gate (no unencrypted LAN/remote reuse) | **F-08** | JVM |
| 27 | Sensitive action requires separate auth/user-presence | `U-7` | JVM |

### 10.2 Mandatory Physical-Device & Runtime Parity Tests (Planned — None Executed)

| # | Scenario | Finding |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality (if Option A tested) | **F-01 / U-1** |
| P2 | ≥10 independent connections token smoke test (**NOT proof of uniqueness/entropy**) | **F-01 / U-1** |
| P3 | Three-device relay (`A ↔ M ↔ B`): transparent forward + terminating MitM | **F-01 / CHT-02 / F-06** |
| P4 | Android API 31–35 `SSLEngines` vs. bundled `conscrypt-android:2.10.0` (API 26–35): RFC 9846 null-vs-empty, resumption-disable knobs, parity | **CHT-04 / CHT-11 / CA-08 / U-1** |
| P5 | **Windows 11 / Server 2022+ Schannel** (`cbLabel = 25` incl. NUL, `cbContextValue = 0`, `pbContextValue = NULL`) vs. Conscrypt/OpenSSL RFC 9266 parity | **CHT-11 / CA-07 / U-9** |
| P6 | Real Nearby Flow A → Conn 1 close → Flow B `LKB1:` rediscovery & Flow C `LINK-Rcv-` (both foregrounded, new endpoint IDs, latency UX, consent) | **CA-02 / CHT-12** |
| P7 | 80-bit SAS confirmation UI (with `CA-09` copy) + Device Details full 64-hex comparison | **F-02 / CA-09 / U-3** |
| P8 | Offline / airplane-mode-only Nearby pairing & reconnect | Core |
| P9 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Core |
| P10 | Real Android D2D backup migration (DB, WAL/SHM, identity do not migrate) | `U-9` |
| P11 | Real camera QR scan + `CAMERA` timing + ZXing `String` assessment | **F-12 / U-8** |
| P12 | API 26–28 BLE fallback check for 36-byte `"LK1:"` and 37-byte `"LKB1:"` advertisements | **F-11 / CA-02** |

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard selection — Option A (`getRawAuthenticationToken()`, undocumented contract) vs. **Option B (`TLS 1.3 encrypted transport + channel-bound app-layer device auth`, RFC 9846 + RFC 9266, TLS 1.2 excluded, `LKPR-PAIR-V1` / `LKPR-SESSION-V1` single-protocol lifecycle; blocked on API 26–30 exporter spike, cross-platform parity, and unreleased `.NET #112529`)** vs. Option C (WebRTC remote / Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** Review 3-gate **80-bit SAS** UX & `CA-09` copied-QR wording.
- **`U-4`:** Low-S ECDSA normalization policy.
- **`U-5` (Hard Blocker for pairing implementation):** Approve `insertActivePeer`, durable-first `forgetActivePeer`/`revokePeer` (`CA-06`), attempt-scoped cancellation cleanup (`CA-01`), `0x07 PAIR_ACTIVE_COMMIT_ACK`, actor drain/precedence (`CA-05`), and legacy `PENDING` discard UX.
- **`U-6`:** Ratify §9.1 pre-verification rate limits, post-Step-5/reconnect cooldowns, valid-`qr_tag`/invalid-sig policy (`CHT-13`), residual copied-QR availability risk (`CA-09`), and revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Select offline QR library (`CameraX + zxing-core` vs. alternative), `CAMERA` timing, and `String` exposure handling.
- **`U-9` (Blocker for Windows channel-binding implementation):** `.NET` **`dotnet/runtime#112529`** (`open`, `api-approved`, milestone **`Future`**, unreleased) + Windows 11/Server 2022+ Schannel `cbLabel = 25` RFC 9266 parity (`CA-07`) + physical D2D migration test.
- **`U-10` (Hard Gate before data features):** End-to-end encrypted data channel providing payload confidentiality/integrity across Nearby, LAN, and future Windows/remote transports.

---

## 12. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0 (Task 3.3A) | 2026-12-28 | Antigravity | Initial codebase audit and pairing design. |
| Revision 1 (Task 3.3A Rev 1) | 2026-12-28 | Antigravity | QR-only pairing proposal, `PENDING`/`ACTIVE` model, strict tombstones, backup rules. |
| Revision 2 (Task 3.3B) | 2026-12-28 | Antigravity | `uint16_be` version, 98 B QR payload, `endpoint_tag`, no `INSERT OR REPLACE`, backup rules. |
| Revision 2 notes (Tasks 3.3C–3.3E.3) | 2026-12-28 | Antigravity | Local identity bootstrap, v1 two-phone test (`7442`), `LINKPROTO` v2, automated CI vs. pending offline/v2 checks. |
| Revision 3 (Task 3.3G) | 2026-12-29 | Antigravity | `LKPR` binary framing, mandatory `raw_auth_token` (`U-1`), two-stage QR pairing, `RECONNECT` (`R`), key-auth policy (`U-7`). |
| Revision 3.1 (Task 3.3G.1) | 2026-12-29 | Antigravity | Split `RECONCILE_STATE`, mandatory bilateral verify, expiry/clock-rollback, effective caps separation. |
| Revision 3.2 (Task 3.3G.2) | 2026-12-29 | Antigravity | Removed persisted `PENDING`, `Forget`/`Revoke`, generic `0x06(0x0004)`, `T` in `R`, Flows A/B/C, 80-bit SAS, `U-10`. |
| Revision 3.3 (Task 3.3G.3) | 2026-12-29 | Antigravity | Addressed `F-01`–`F-13`. |
| Revision 3.3.1 (Task 3.3G.3.1) | 2026-12-29 | Antigravity | Applied `CHT-01`–`CHT-10`. |
| Revision 3.3.2 (Task 3.3G.3.2) | 2026-12-29 | Antigravity | Applied `CHT-11`–`CHT-13` (RFC 9846 §7.5, `0x07`, invitation DoS). |
| **Revision 3.3.3 (Task 3.3G.3.3)** | **2026-12-30** | **Antigravity** | **Addressed Claude Account 1 adversarial review findings `CA-01`–`CA-10`:** all 6 cancellation points + attempt-scoped SQLite cleanup (`CA-01`); privacy-preserving Nearby rendezvous for Flows A/B/C (`LK1:`, `LKB1:`, `LINK-Rcv-`, `CA-02`); RFC 9266 §4.1 compliant `LKPR-PAIR-V1` / `LKPR-SESSION-V1` single-protocol TLS lifetime (`CA-03`); 3-layer `BYTES` → `LKBS` → incremental `LKPR` adapter (`CA-04`); single-actor callback serialization, `0x07` drain, `onDisconnected` bounded drain, `0x06` in every state & terminal precedence (`CA-05`); durable-first 7-step Forget/Revoke before waiting on in-flight work (`CA-06`); Schannel `cbLabel = 25` incl. NUL (`CA-07`); dedicated §3.6 TLS 1.3 setup/config (no 0-RTT, no global trust-all, resumption disabled in v1, `exporter_secret` only, `CA-08`); honest copied-QR availability risk & exact Gate 2 UI copy (`CA-09`); explicit device-specific recovery wording (`CA-10`). Updated test matrices (**27 grouped automated + 12 physical/runtime, all PLANNED / unexecuted**). **Status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `U-1`, `U-5`, `U-9`, and `U-10` remain open blockers/gates.** |
