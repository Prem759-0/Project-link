# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.4, Revision 3.3.4)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE, JOURNAL & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.4 (addresses ChatGPT independent review findings `CA-11`–`CA-14` on Revision 3.3.3; preserves `CA-01`–`CA-10`, `CHT-01`–`CHT-13`, and `F-01`–`F-13`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. Adversarial reviews produced `CA-01`–`CA-10` (Rev 3.3.3) and `CA-11`–`CA-14` (Rev 3.3.4). **NO pairing, QR, reconnect, TLS, Forget, journal, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `e138178e01878c9471bba33c50c207a33111f34b` (21 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol (incl. `0x07 PAIR_ACTIVE_COMMIT_ACK` and `RECONNECT-V2` `0x11`–`0x14`), `LKBS` chunk adapter, TLS 1.3 transport / `SSLEngine` framing, `Payload.Type.STREAM`, Nearby `getRawAuthenticationToken()`, `LK1:` / `LKB1:` rendezvous advertising, `insertActivePeer`, `forgetActivePeer`, attempt-scoped cancel cleanup, proposed schema v2 `pending_trust_ops` journal, durable-first Forget/Revoke barrier, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.
> - **Open blockers & gates preserved:** **`F-08`** (open pending `CA-11` approval), **`U-1`** (hard blocker), **`U-5`** (hard blocker for pairing implementation until commit, cancellation, journal/migration, storage, and revocation contracts are approved), **`U-9`** (blocker for Windows channel-binding implementation), and **`U-10`** (hard gate before file, screen, clipboard, or remote-control payloads).

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`e138178e01878c9471bba33c50c207a33111f34b`):

| Capability | Verified Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator CI does **not** prove physical offline connectivity). Accepts **`Payload.Type.BYTES` only** (no `STREAM`, no multiplexed TLS, no `getRawAuthenticationToken()`, not TLS-ready). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed connect / digits `7442` / bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `nearby/NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `protocol/PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `nearby/NearbyConnectionsAdapter.kt`, `state/PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing (16-hex `sessionId`; ≤1,024 B; conservative `NEARBY_HARD_LIMIT_BYTES = 32_768`) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `protocol/PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `permissions/NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `transport/LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256, `setUserAuthenticationRequired(false)`) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/AndroidKeystoreDeviceIdentityProvider.kt` (line 105) |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(No `insertActivePeer`, `forgetActivePeer`, attempt-scoped cleanup, or `pending_trust_ops` journal yet)* | `trust/TrustedDeviceStore.kt`, `trust/SqliteTrustedDeviceStore.kt`, `trust/TrustedDeviceSchema.kt` |
| Existing `CapabilityCodec.decodeStrict()` | **Verified (lenient JSON — NOT canonical for cross-platform signing)** | `trust/TrustedDeviceModels.kt` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `identity/LocalIdentityBootstrap.kt`, `state/PrototypeViewModel.kt`, `ui/screens/HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session hardening, atomic `PING` & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `state/PrototypeViewModel.kt`, `nearby/NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `LKBS`, `insertActivePeer`, `forgetActivePeer`, `pending_trust_ops`, QR pairing (`LKPR`), `0x07`, `RECONNECT-V2` (`0x11`–`0x14`), TLS 1.3 transport, binary `cap_list`, E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-9`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.4 Review Corrections (`CA-11`–`CA-14`, New)

| ID | Severity | Finding (Review of Rev 3.3.3) | Revision 3.3.4 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-11** | **Medium** | `0x11 RECONNECT_INIT` leaked `original_pairing_hash`, `initiator_spki_sha256`, and `responder_spki_sha256` to unauthenticated Nearby candidates spoofing `LKB1:` / `LINK-Rcv-` (`F-08`) | Replaced with **staged Responder-first `RECONNECT-V2` (`0x11`–`0x14`)**: `0x11` sends **only 32 random bytes** (`initiator_nonce`); Responder proves expected saved P-256 key in `0x12` (**no** `pairing_hash`, **no** caps) over `(channel_binding, initiator_nonce, responder_nonce)`; Initiator verifies exact saved peer **before** disclosing `original_pairing_hash`, `initiator_spki_der`, or caps in `0x13`; Responder verifies & confirms in `0x14`. Zero new shared secret invented; zero schema migration required. Documented Responder-side privacy caveat, future `lookup_secret` option, and Flow B/C spoofing analysis (incl. bounded 3-candidate retry & UX-only 4-digit hint). | §3.5–§3.6, §4.5–§4.6, §7.1, §7.3, §7.5 / **Design completed — needs independent review (`F-08` stays OPEN)** |
| **CA-12** | **Medium** | 4,096 B max decrypted `LKPR` buffer cannot hold a full 16,384 B TLS 1.3 `TLSPlaintext` record during `SSLEngine.unwrap()` | Separated **3 distinct buffers**: (1) encrypted TLS network-input buffer (`netInBuf`, sized via `getPacketBufferSize()`, cap 65,536 B), (2) TLS plaintext scratch buffer (`appScratchBuf`, sized via `getApplicationBufferSize()`, min 16,384 B, cap 32,768 B), and (3) incremental `LKPR` decoder buffer (`lkprDecoderBuf`, retained 4,096 B, 2,048 B max LKPR frame). Added explicit `OK`, `BUFFER_OVERFLOW`, `BUFFER_UNDERFLOW`, `CLOSED` handling, fail-closed oversized-provider-buffer rule, and slice-by-slice drain backpressure. | §3.4, §10.1 / **Design completed — needs review & prototype validation** |
| **CA-13** | **Medium** | In-memory fail-closed gate does **not** survive process death if `insertActivePeer` or Forget/Revoke was interrupted | Proposed **durable schema v2 `pending_trust_ops` journal** (**NOT implemented**) distinguishing all 7 cancellation stages, atomic intent + cleanup + journal removal, and **mandatory fail-closed startup recovery gate** before any Nearby/Flow B/C. Revised `CA-06` restart behavior explicitly (honest statement when crash occurs *before* intent row commits). | §6.2–§6.5, §10.1 / **Design completed — needs review & schema-migration approval (`U-5` Hard Blocker)** |
| **CA-14** | **Low/Medium** | §3.6 said `"Zero application-level LKPR messages ... before proof stage"` — contradicting auth-control frames `0x01`–`0x07` / `0x11`–`0x14` | Explicitly separated **authentication-control frames** (`0x01`–`0x07` in Flow A, incl. `0x05`/`0x07` as control NOT app data; `0x11`–`0x14` in Flow B/C) from **prohibited pre-auth application data / privileged operations**, and pinned the exact transition point (`0x14` verified on Initiator; `0x13` verified & `0x14` send succeeded on Responder; NEVER on Conn 1). | §3.6, §4.5, §7.4, §10.1 / **Design completed — needs review** |

### 2.2 Revision 3.3.3 Adversarial Review Corrections (`CA-01`–`CA-10`, Preserved)

| ID | Finding (Rev 3.3.2 Review) | Revision 3.3.3 / 3.3.4 Disposition | Section / Status |
| --- | --- | --- | --- |
| **CA-01** | Explicit cancellation during `COMMITTING_A` / `AWAIT_PEER_COMMIT_ACK` could leave usable `ACTIVE` row | All 6 cancel points + attempt-scoped SQLite cleanup; crash durability strengthened in Rev 3.3.4 via proposed `pending_trust_ops` journal (`CA-13`). | §6.4 / **Needs review (`U-5` Hard Blocker)** |
| **CA-02** | Closing Conn 1 left Flow B / C rediscovery undefined | Privacy-preserving Nearby rendezvous (`LK1:`, `LKB1:`, `LINK-Rcv-`); spoofing analysis deepened in Rev 3.3.4 (`CA-11`). | §7.1, §7.5 / **Needs review & physical validation** |
| **CA-03** | TLS lifetime ambiguity vs. RFC 9266 §4.1 | `LKPR-PAIR-V1` (Conn 1) vs. `LKPR-SESSION-V1` (Conn 1b/2, 1 auth instance + app session + close). | §3.2, §7.1, §7.6 / **Needs review (`U-1` Open)** |
| **CA-04** | Missing Nearby `BYTES`-to-TLS byte-stream adapter | 3-layer `BYTES` → `LKBS` → incremental `LKPR` adapter; plaintext scratch buffer fixed in Rev 3.3.4 (`CA-12`). | §3.4 / **Needs review & prototype validation** |
| **CA-05** | Missing `0x07` drain, `onDisconnected` race, `0x06` table & terminal precedence | Single-threaded actor serialization, `0x07` drain (≤3 s), bounded `onDisconnected` drain, `0x06` in every state, deterministic precedence. | §4.5, §7.2 / **Needs review** |
| **CA-06** | `Forget`/`Revoke` waited on in-flight work before durable DB write | 7-step durable-first sequence; crash-before-intent honesty refined in Rev 3.3.4 (`CA-13`). | §6.2–§6.3 / **Needs review (`U-5` Hard Blocker)** |
| **CA-07** | Schannel `cbLabel` omitted NUL terminator | `SecPkgContext_KeyingMaterialInfo`: **`cbLabel = 25`** (incl. NUL; stripped by Schannel; RFC label stays 24 B); `pbContextValue = NULL` when `cbContextValue = 0`. | §3.3, §4.6 / **Parity unverified (`U-9`)** |
| **CA-08** | Missing dedicated TLS 1.3 setup & config section | Dedicated §3.6 (TLS 1.3 only, ephemeral per-engine cert, no global trust-all, no 0-RTT, resumption disabled in v1, `exporter_secret` only); auth-control wording fixed in Rev 3.3.4 (`CA-14`). | §3.6 / **Needs review & prototype validation** |
| **CA-09** | Copied-QR availability risk overstated SAS protection | Residual DoS risk acknowledged honestly; exact Gate 2 UI wording + Cancel & New QR. | §5.1, §5.2 / **Documented residual availability risk** |
| **CA-10** | Ambiguous `"run Forget"` recovery wording | Explicit `"On this phone..."` / `"On the other phone..."` device-specific instructions everywhere. | §6.4–§6.5, §7.2 / **Needs review** |

### 2.3 Earlier Audit Matrices (`CHT-01`–`CHT-13` & `F-01`–`F-13`, Preserved)

| Matrix | Summary of Preserved Dispositions | Open / Blocked Items |
| --- | --- | --- |
| **`CHT-11`–`CHT-13`** | `CHT-11`: **RFC 9846** (July 2026, obsoletes RFC 8446, updates RFC 5705) §7.5 (`null` == empty on TLS 1.3; TLS 1.2 excluded), `conscrypt-android:2.10.0`, Schannel empty-context note (+ `CA-07`), `dotnet/runtime#112529` (`open`/`api-approved`/`Future`). `CHT-12`: signed `0x07` Flow A commit barrier. `CHT-13`: malformed `0x03`, invalid `qr_tag`, and invalid `scanner_full_sig` do **not** burn QR or zero Issuer's `qr_secret`. | `U-1`, `U-5`, `U-6`, `U-9` |
| **`CHT-01`–`CHT-10`** | `CHT-01`: distinct Conn 1 / 1b / 2 (`CA-03`). `CHT-02`: transparent vs. terminating relay. `CHT-03`: `TLS 1.3 encrypted transport + channel-bound app-layer device auth`. `CHT-04`: API 26–35 matrix. `CHT-05`: `.NET #112529` unreleased. `CHT-06`: one-way `STREAM` & `BYTES`-only adapter (`CA-04`). `CHT-07`: serial actor (`CA-06`). `CHT-08`: exact v1 schema SQL (+ `CA-01`, `CA-13`). `CHT-09`: Python 3.15.0 golden vectors (+ `RECONNECT-V2`). `CHT-10`: §9.1 tentative rate limits. | `U-1`, `U-5`, `U-6`, `U-9` |
| **`F-01`–`F-13`** | `F-01`: `raw_auth_token` undocumented (`U-1`). `F-02`: 3-gate SAS + `CA-09`. `F-03`: storage/cancel/revocation (`U-5`). `F-04`: binary `cap_list` + TCB caveat. `F-05`: `0x07` barrier. `F-06`: E2E encryption (`U-10`). `F-07`: DoS-safe QR (`CHT-13`/`CA-09`). **`F-08`: pre-auth ID leak (`CA-11` — stays OPEN until approved!)**. `F-09`: peer-ID-scoped `0x06`. `F-10`: send ban until final proof (`0x14`/`0x13`). `F-11`: BLE ad lengths (`P12`). `F-12`: ZXing `String` caveat. `F-13`: unified `0x06(0x0004)` + TCB caveat. | **`F-08` OPEN**, `U-1`, `U-5`, `U-6`, `U-10` |

---

## 3. Channel Binding (`U-1`), RFC 9846 TLS 1.3, Buffer Model & TLS Config

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *`U-1` hard blocker; `U-10` hard gate before data features.*

### 3.1 Three-Way Secure Channel Comparison (`CHT-03`, `CHT-11`)

| Criterion | Option A: Nearby `getRawAuthenticationToken()` | **Option B (Evaluate): TLS 1.3 Encrypted Transport (RFC 9846) + Channel-Bound App-Layer Device Auth (RFC 9266)** | Option C: WebRTC / Noise |
| --- | --- | --- | --- |
| **Terminology** | Bespoke over undocumented token | **`TLS 1.3 encrypted transport + channel-bound application-layer device authentication`** *(NOT mTLS with ephemeral certs)* | WebRTC DTLS-SRTP / Noise |
| **Standard** | Undocumented Play Services contract | **RFC 9846** (July 2026; obsoletes RFC 8446, updates RFC 5705) + **RFC 9266** (`tls-exporter`). **TLS 1.2 excluded.** | IETF WebRTC / Noise |
| **Channel binding (`U-1`)** | **BLOCKED** | RFC 9846 §7.5 `exporter_secret` (never `early_exporter_secret`); 1 auth instance per TLS conn (§3.2, §7.6). | DTLS fp / Noise `h` |
| **E2E confidentiality (`U-10`)** | **NONE** beyond outer Nearby link | Full E2E AEAD (`AES-GCM` / `ChaCha20-Poly1305`). | Full E2E AEAD |
| **Android exporter API** | N/A | Stock API 31+ (`minSdk = 26`). Evaluate `org.conscrypt:conscrypt-android:2.10.0` (drops API ≤ 23). | Large native / no stdlib |
| **Windows / .NET (`U-9`)** | Custom | `dotnet/runtime#112529` **`open` / `api-approved` / milestone `Future` — NOT released**. Schannel `cbLabel = 25` (§3.3). | Third-party lib |
| **Nearby fit (`CA-04`, `CA-12`)** | `BYTES` | 1 TLS 1.3 session per Nearby conn via `LKBS` over `BYTES` (`≤16,384` B/chunk). `NearbyConnectionsAdapter.kt` is `BYTES`-only today. | WebRTC: UDP/ICE |

### 3.2 RFC 9846 §7.5 Exporter & RFC 9266 §4.1 Single-Protocol Lifetime (`CHT-01`, `CHT-11`, `CA-03`)

- **Formula (RFC 9846 §7.5):** `HKDF-Expand-Label(Derive-Secret(Secret, label, ""), "exporter", Hash(context_value), key_length)`. Under TLS 1.3, absent/`null` context produces the **exact same value** as empty context `""` (historical distinction applies to TLS 1.2 / RFC 5705 only). Always pass explicit `ByteArray(0)` / `ReadOnlySpan<byte>.Empty` and **reject TLS 1.2**.
- **Secret (`CA-08`):** Use **`exporter_secret`** exclusively (never `early_exporter_secret`).
- **RFC 9266 §2 inputs:** Label ASCII `EXPORTER-Channel-Binding` (24 B, **no NUL** on Android/OpenSSL; Schannel struct uses `cbLabel = 25`, §3.3), zero-length context, **32-byte** output (channel-binding input only — never an AEAD/MAC key).
- **RFC 9266 §4.1 lifetime (`CA-03`, §7.6):** Conn 1 (`LKPR-PAIR-V1`, Flow A only, 0 app data, close right after `FLOW_A_COMPLETE`); Conn 1b/Conn 2 (`LKPR-SESSION-V1`, 1 auth instance `0x11`–`0x14` + authenticated app session on same TLS conn + immediate close on session end). **Zero second auth mechanism or exporter reuse.**

### 3.3 Platform Exporter Compatibility (`CHT-04`, `CHT-05`, `CHT-11`, `CA-07`)

| Platform / API | Availability | Label & Context Representation | Status |
| --- | --- | --- | --- |
| **Android `SSLEngines.exportKeyingMaterial`** | `SSLEngines` API 29+; method **API 31+** (unavailable on stock API 26–30) | `"EXPORTER-Channel-Binding"` (24 B, **no NUL**); always pass `ByteArray(0)`, reject TLS 1.2. *(Javadoc reflects RFC 5705; Conscrypt/BoringSSL maps `null` == empty on TLS 1.3.)* | API 31–35 released (parity PENDING); API 26–30 unsupported on stock |
| **Bundled `org.conscrypt:conscrypt-android`** | **`2.10.0`** (2026-11-24); drops API ≤ 23 (covers API 26–35) | 24 B, **no NUL**; `null` == empty on TLS 1.3, distinct on TLS 1.2 | Experimental / UNVERIFIED |
| **Windows Schannel (`SecPkgContext_KeyingMaterialInfo`)** | Win 11 / Server 2022+ for native TLS 1.3 (user-mode only) | **`cbLabel = 25`** (includes trailing NUL; stripped before mixing); `pbContextValue = NULL` when `cbContextValue = 0`. *(Do **not** copy `+1` NUL elsewhere!)* | Parity **UNVERIFIED (`U-9`)** |
| **`.NET` (`dotnet/runtime#112529`)** | `open`, `api-approved`, milestone **`Future`** (updated `2026-10-01`) | `ReadOnlySpan<byte>` approved shape (`SslStream` vs. `TlsSession` open); prototype Win/Linux (`PlatformNotSupportedException` macOS/Android) | **NOT released — blocker (`U-1`/`U-9`)** |

### 3.4 Three-Layer `Nearby BYTES` → `LKBS` → `SSLEngine` Buffers → `LKPR` (`CA-04`, `CA-12`)

*Verified Nearby facts:* Same-type (`BYTES` with `BYTES`) payloads arrive in send order (no cross-type guarantee). Google's current `MAX_BYTES_DATA_SIZE` is `1,047,552` B; repo enforces conservative `32,768` B (`PingPongProtocol.kt`). `NearbyConnectionsAdapter.kt` is `BYTES`-only (no `STREAM`, not TLS-ready).

1. **Layer 1 — Nearby `BYTES`:** Discrete payloads carrying 1 `LKBS` chunk each (≤`16,384` B).
2. **Layer 2 — `LKBS` chunk envelope (10-byte header):**
   `magic ("LK", 2 B) || ver (0x01, 1 B) || flags (0x00 DATA | 0x01 EOF_CLOSE, 1 B) || seq (uint32_be starting at 0, +1 strict, 4 B) || len (uint16_be, 0..16,374; 0 if EOF_CLOSE, 2 B) || data (len B)`
   - Strict monotonic `seq`: gap, out-of-order, duplicate, `seq` overflow past `2^32 - 1`, or data after `EOF_CLOSE` → fatal abort. Serial single-sender coroutine; backpressure pauses producer at `65,536` B outbound queue until `PayloadTransferUpdate.Status.SUCCESS`.
3. **Layer 3 — Three distinct `SSLEngine` & decoder buffers (RFC 9846 + Oracle `SSLEngine` docs, `CA-12`):**

| Buffer | Sizing Rule | Hard Ceiling | Purpose |
| --- | --- | ---: | --- |
| **1. `netInBuf` (encrypted TLS network input)** | `max(session.packetBufferSize, 17_408)` | **`65,536` B** (64 KB) | Holds inbound encrypted `LKBS` bytes waiting for `SSLEngine.unwrap()`. |
| **2. `appScratchBuf` (TLS plaintext unwrap destination)** | `max(session.applicationBufferSize, 16_384)` | **`32,768` B** (32 KB) | Holds up to one full **16,384-byte TLS 1.3 `TLSPlaintext` record** directly from `SSLEngine.unwrap()` (replaces invalid 4 KB assumption!). |
| **3. `lkprDecoderBuf` (incremental `LKPR` decoder)** | Fixed | **`4,096` B** (`2 × 2,048` B) | Retains partial header/body across reads; enforces **2,048-byte max `LKPR` frame**. |

- **Provider-limit fail-closed rule:** If `session.applicationBufferSize <= 0 || > 32,768` OR `session.packetBufferSize <= 0 || > 65,536` → **abort session immediately** (never allocate unbounded memory!).
- **Exact `SSLEngine.unwrap()` status handling:**
  - **`OK`:** Stream produced plaintext slice-by-slice from `appScratchBuf` into `lkprDecoderBuf`, decoding complete `LKPR` frames immediately (checking `magic`, `version`, and `body_len <= 2,037` at byte 11 **before** waiting for full body!).
  - **`BUFFER_OVERFLOW`:** Re-query `session.applicationBufferSize`. If `<= 32,768` and larger than `appScratchBuf`, grow **once** up to ceiling and retry. If already at ceiling or provider requests `> 32,768` → **fail closed** (fatal TLS error, close connection).
  - **`BUFFER_UNDERFLOW`:** Compact `netInBuf`; ensure capacity up to `min(session.packetBufferSize, 65,536)`; wait for next `LKBS` chunk (never spin-loop). If `EOF_CLOSE` already received with trailing bytes → fatal truncation error.
  - **`CLOSED`:** Drain any complete decoded frames already in `lkprDecoderBuf`, then finalize graceful close / terminal state.
- **Backpressure:** While `appScratchBuf` holds undrained plaintext bytes (because `lkprDecoderBuf` / actor queue is full), the TLS reader **MUST pause calling `unwrap()`** — guaranteeing strictly bounded memory under sustained input!

### 3.5 Relay Threat Model (`CHT-02`, `CHT-03`, `U-10`)

- **Transparent byte-forwarding relay (`A ↔ M ↔ B`):** Genuine endpoints share TLS session & exporter; M cannot decrypt/modify, **can** forward/delay/drop/observe metadata; **TLS does NOT prove physical proximity**.
- **Terminating MitM relay (`A ↔ M` and `M ↔ B`):** Different exporters; outer TLS handshake may complete on ephemeral certs; app-layer P-256 auth fails closed. *(See `CA-11` / §7.3 for preventing pre-auth identity leaks to fake TLS candidates!)*

### 3.6 Safe TLS 1.3 Setup & Configuration (`CA-08`, `CA-14`)

1. **TLS 1.3 ONLY** (`enabledProtocols = arrayOf("TLSv1.3")`). Reject TLS 1.2/1.1/1.0 unconditionally.
2. **Roles:** `isIncomingConnection == true` (Advertiser) = TLS **Server**; `false` (Discoverer) = TLS **Client**.
3. **Ephemeral per-engine cert & TrustManager isolation:** Fresh in-memory EC keypair + self-signed cert per connection. **PROHIBITED:** any process-wide/global trust-all `X509TrustManager` or `SSLContext.setDefault(...)`. Any ephemeral cert acceptance is scoped strictly to that single `SSLEngine`.
4. **Authentication-control vs. application-data separation (`CA-14`):**
   - **PERMITTED before authentication completes** (strictly scoped to connection type, role, and state):
     - **`LKPR-PAIR-V1` (Conn 1 / Flow A):** `0x01`–`0x07` only (`0x05 PAIR_CONSENT` and `0x07 PAIR_ACTIVE_COMMIT_ACK` are **pairing/authentication control frames, NOT ordinary application data**).
     - **`LKPR-SESSION-V1` (Conn 1b / Conn 2 / Flows B & C):** `0x11`–`0x14` only, subject to revised **`CA-11`** ordering (§7.3).
   - **STRICTLY PROHIBITED before authentication completes:** Application requests & responses; file, screen, clipboard, remote-control, or other user data; any capability operation; any message causing a privileged side effect. *(No app message types invented or data features authorized in this revision.)*
   - **Exact transition point when app operations become permitted:**
     - **Conn 1 (`LKPR-PAIR-V1`):** **NEVER** (closes after `0x07`).
     - **Conn 1b / Conn 2 (`LKPR-SESSION-V1`):** **Initiator** after verifying `0x12`, sending `0x13`, **and** verifying `0x14`; **Responder** after verifying `0x13` **and** `sendBytes` of `0x14` succeeding!
   - Any non-auth-control / app-data frame received early → **reject immediately (`0x06(0x0003)`), close connection, zero side effects.**
5. **0-RTT disabled & `exporter_secret` only:** **NO 0-RTT early data.** Always use post-handshake **`exporter_secret`**, never `early_exporter_secret` (RFC 9846 §7.5).
6. **TLS session resumption disabled in v1** (fresh ephemeral ECDHE per connection; *honest note:* RFC 9266 does **not** require disabling resumption; provider knobs need spike verification).
7. **Fail-closed:** Any TLS 1.3 unavailability, unsupported/null exporter, invalid cert config, version mismatch, or proof failure → abort immediately. **Never** fall back to plaintext, TLS 1.2, or unverified identity.

---

## 4. Formal Binary Protocol & Canonical Capability Encoding

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 4.1 Primitives & Binary `cap_list` (`F-04`)

`uint8`/`uint16_be`/`uint32_be` (big-endian), `LP(x) = uint32_be(len) || x`, strict 7-bit ASCII constants, `unverified_display_label` (≤40 code points / ≤120 UTF-8 B, never signed), 32 B CSPRNG nonces, canonical uncompressed P-256 `spki_der` (91 B), `spki_sha256` (32 B), locally derived `device_id = "dev_" + 64 lowercase hex`.
```text
cap_list = uint16_be(count) || LP(cap_key_1) || ... || LP(cap_key_count)
// 0 <= count <= 16; [a-z0-9_], 1 <= len <= 32; strictly ascending ASCII; NO duplicates; only "ping_pong" approved today.
```
Existing `CapabilityCodec.decodeStrict()` is lenient JSON — **never** use for signing. Widen lengths to unsigned 64-bit before bounds checks.

### 4.2 Canonical Frame Envelope & 4.3 Strict Parsing Rules

```text
frame = magic ("LKPR", 4 B) || version (uint16_be 0x0001, 2 B) || msg_type (uint8, 1 B) || body_len (uint32_be, 4 B) || body (body_len B)
```
Header = **11 B**; max complete frame = **2,048 B** (`body_len <= 2,037`). Parsed incrementally from `lkprDecoderBuf` (§3.4). Reject on invalid magic/version, oversized `body_len`, unregistered or wrong-state/wrong-protocol `msg_type`, wrong fixed lengths, duplicate `msg_type` on same conn, invalid UTF-8, invalid `cap_list`, or **early app-data frame before auth completes (`CA-14`)**. *(Malformed `0x03` does NOT burn QR, §5.1 / §9.1.)*

### 4.4 Cryptographic Primitives & TCB Honesty

`SHA-256`, `HMAC-SHA-256` (constant-time), `ECDSA` P-256 + `SHA-256` (strict ASN.1 DER; low-S open `U-4`), exact NIST P-256 SPKI (reject compressed EC points, `POINT_INFINITY`, off-curve, RSA, P-384, Ed25519), reject self-pairing. Signed `0x05`/`0x07` prove identity-key possession — not physical tap or honest commit on a compromised OS.

### 4.5 Registered `msg_type` Table (`CA-11`, `CA-14`, `CHT-12`)

**Roles (ALWAYS from local `connectionInfo.isIncomingConnection`):**
- `LKPR-PAIR-V1` (Conn 1): `true` → `"ISSUER"` (TLS Server), `false` → `"SCANNER"` (TLS Client).
- `LKPR-SESSION-V1` (Conn 1b / Conn 2): `true` → `"RESPONDER"` (TLS Server), `false` → `"INITIATOR"` (TLS Client).

| Code | Name | Direction | Protocol / Class |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` auth-control (Conn 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | `LKPR-PAIR-V1` auth-control (Conn 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` auth-control (Conn 1) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | `LKPR-PAIR-V1` auth-control (Conn 1) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | `LKPR-PAIR-V1` **auth-control** (Conn 1, NOT app data) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (auth-control; never mutates DB; `event.peerId == activeAttempt.peerId`) |
| `0x07` | `PAIR_ACTIVE_COMMIT_ACK` | Both directions (once each) | `LKPR-PAIR-V1` **auth-control** (Conn 1, strictly post-local-commit & uncancelled) |
| **`0x11`** | **`RECONNECT_HELLO`** *(V2)* | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` auth-control — **ONLY `LP(initiator_nonce)` (0 static IDs, 0 `pairing_hash`!)** |
| **`0x12`** | **`RECONNECT_RESPONDER_PROOF`** *(V2)* | `RESPONDER → INITIATOR` | `LKPR-SESSION-V1` auth-control — `LP(responder_spki_der) \|\| LP(responder_nonce) \|\| LP(resp_chal_sig)` (**0 `pairing_hash`, 0 caps!**) |
| **`0x13`** | **`RECONNECT_INITIATOR_PROOF`** *(V2)* | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` auth-control — sent **ONLY after `0x12` matches saved peer!** |
| **`0x14`** | **`RECONNECT_RESPONDER_CONFIRM`** *(V2)* | `RESPONDER → INITIATOR` | `LKPR-SESSION-V1` auth-control — `LP(responder_cap_list) \|\| LP(responder_confirm_sig)` |

- `0x06 PAIR_ABORT` reason codes: `0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_OR_POLICY_REJECTED` (unified generic incl. DB fail), `0x0005` `INVITATION_UNAVAILABLE`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `RATE_LIMITED`.
- `0x07 PAIR_ACTIVE_COMMIT_ACK`: `LP(commit_ack_sig)` signing `LP("PROJECTLINK-PAIR-V1-COMMIT-ACK") || LP(uint16_be(0x0001)) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(flow_a_channel_binding)`.

### 4.6 Reproducible Binary Golden Test Vectors (`CHT-09`, `CHT-12`, `CA-02`, `CA-07`, `CA-11`)

> **Provenance:** Computed with **Python 3.15.0** stdlib (`hashlib`, `hmac`, `struct`) using synthetic test-only placeholder inputs. **Kotlin & C#/.NET execution is FUTURE work.**

- **Valid `cap_list`:** `empty` `0000` (2 B) | `single_ping_pong` `00010000000970696e675f706f6e67` (15 B) | `multi_sorted_parser_only` `00030000000e636c6970626f6172645f726561640000000966696c655f73656e640000000970696e675f706f6e67` (46 B, parser-only)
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
- **Synthetic Flow A inputs (`version = 0x0001`):** `invitation_id` `0102030405060708090a0b0c0d0e0f10`, `endpoint_tag` `1112131415161718191a1b1c1d1e1f20`, `channel_binding` `0xAA×32`, `issuer_spki_sha256` `0x11×32`, `scanner_spki_sha256` `0x22×32`, `issuer_nonce` `0x33×32`, `scanner_nonce` `0x44×32`, `qr_secret` `0x55×32`.
  - `RFC9266_LABEL` (24 B, no NUL): `4558504f525445522d4368616e6e656c2d42696e64696e67`
  - `SCHANNEL_LABEL` (`cbLabel = 25`, incl. NUL, Schannel struct only): `4558504f525445522d4368616e6e656c2d42696e64696e6700`
  - `E` (236 B): `67b7630445e10a4ed65c2425f905a84b6e15403b20dc1a86a454426c1bb25ebb`
  - `T` (307 B): `74b6148abf0fbec99250673f5b4027227cc3c8a7afed0c5c2fcac8105e1ed630`
  - `qr_tag` (82 B): `a01a293ea969c93f14b94584c6c8aef5c7336ccbc778373e00b5da19ece5ba4f`
  - `sas_digest` (63 B): `3a06255cdabb30607f1f4624a3ee2a87ff3aab21688844535ae7bfdfb5a80ee7` → `sas_80bit`: `3a06 255c dabb 3060 7f1f`
  - `SHA-256(consent_scanner_input)` (108 B): `953270032542bdcc8cf4b11bae4886aefed0187d67a18b76029450a09554e1c2`
  - `SHA-256(commit_ack_issuer_input)` (`0x07`, 127 B): `be6d42f198ab86a7aab56f139e592593b1249ffb72d37031d69f5c340325a297`
  - `SHA-256(commit_ack_scanner_input)` (`0x07`, 128 B): `1f786886161c06cb32475ef68b010527c3fb4b97db067d2edb6b5c54572114e4`
  - `rendezvous_tag_b` (16 B): `56b6c57146532756b6e034a90ba0055e` (`"LKB1:56b6c57146532756b6e034a90ba0055e"`, 37 B ASCII)
- **Synthetic `RECONNECT-V2` inputs (`version = 0x0002`, `rec_cb = 0xBB×32`, `init_spki = 0x22×32`, `resp_spki = 0x11×32`, `init_nonce = 0x66×32`, `resp_nonce = 0x77×32`, `CA-11`):**
  - `SHA-256(resp_chal_input)` (`0x12`, 147 B): `e22b08d328d28a2e85fc4bc09d26c911c6be79cd070adb333bfca50425020fff`
  - `R_v2` (268 B): `fe9358827128b399b55bd267f042b2f14082d55b85319fea398ce363ba98473b`
  - `SHA-256(init_sig_input)` (`0x13`, `["ping_pong"]`, 111 B): `c300c19357ec955d89cd3103d6a07b3a60202e62898142e7b2e02ba734666219`
  - `SHA-256(resp_confirm_input)` (`0x14`, `[]`, 98 B): `2f6d2a2ac6c121f752eb21337022095e6b346a79c8ab4b729b0027ace2d0cca3`

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`, `CHT-13`, `CA-09`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row.*

### 5.1 QR Payload, Invitation Consumption & Copied-QR Residual Risk (`CHT-13`, `CA-09`)

- 98-byte payload (`version || invitation_id || issuer_spki_sha256 || qr_secret || endpoint_tag`) → Base64URL no padding (131 chars); `"LK1:" + hex(endpoint_tag)` (36 B ASCII, BLE check `P12`).
- Timeouts: QR `120 s`; msg `30 s` (incl. `AWAIT_PEER_COMMIT_ACK`); consent `60 s`; pre-`0x03` idle `10 s`; outbound `0x07` drain `3 s`.
- Pre-`0x03` noise, malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret` (`IN_USE → UNUSED`, §9.1 limits). Valid `qr_tag` + valid `scanner_full_sig` **zeros Issuer's `qr_secret` immediately** (best-effort; GC/ZXing `String` caveat `F-12`). Post-Step-5 timeout/abort/cancel/disconnect, `FLOW_A_COMPLETE`, local cancel, or `120 s` expiry marks QR `CONSUMED`.
- **Residual copied-QR availability risk (`CA-09`):** Gate 2 SAS does **NOT** prevent an attacker with a copied QR from racing the legitimate scanner and consuming `qr_secret` (DoS / forced QR reissue). Required UI copy: **`"Continue only if the phone you are physically pairing shows this exact code now."`** Mismatch offers immediate **Cancel & New QR**.

### 5.2 Ordered `LKPR-PAIR-V1` Flow (Connection 1 — `0x01`–`0x07` auth-control only, ZERO app data)

Same ordered sequence as Rev 3.3.3 (`0x01 → 0x02 → Step 3 → 0x03 → Step 5 → 0x04 → Step 7 → Step 8 [3-gate SAS] → 0x05 [both] → Step 9 [COMMITTING_A → 0x07 → AWAIT_PEER_COMMIT_ACK → FLOW_A_COMPLETE → drain 0x07 → close_notify → EOF_CLOSE → disconnect Conn 1]`), with Step 9 cancellation backed by the durable `pending_trust_ops` journal (§6.4, `CA-13`).

---

## 6. Storage Contracts, Crash-Safe Cancellation Journal, Durable Revocation & Recovery

**`PROPOSED — NOT YET IMPLEMENTED`** *(`U-5` **HARD BLOCKER** for pairing implementation! Existing schema v1 has `local_device_identity` and `trusted_peers` only; **`pending_trust_ops` is a proposed Schema v2 migration — NOT implemented!**)*

### 6.1 `insertActivePeer` (`CHT-08`)

Single-writer off-main-thread executor (`BEGIN IMMEDIATE`; existing `SqliteTrustedDeviceStore.kt` uses `db.beginTransaction()` inside `synchronized(writeLock)`). Validate canonical P-256 SPKI, derive `fp` and `device_id = "dev_" + fp` locally, require 32 B `pairing_hash`, local-only `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`). Query both `public_key_fingerprint` and `device_id`; mismatch → roll back + `DatabaseError`; existing `ACTIVE`/`REVOKED`/`PENDING` → typed conflict; else `INSERT OR IGNORE ... 'ACTIVE'`, require `changes() == 1`. Zero `INSERT OR REPLACE`. Schema v1 stores **local grant only**.

### 6.2 Proposed Durable Operation Journal (`pending_trust_ops` — Schema v2 Proposal, `CA-13`)

*Because an in-memory gate / `sessionGeneration` counter does **NOT** survive process death, durable crash-safe recovery requires persistent intent state:*
```sql
-- PROPOSED SCHEMA v2 ONLY — NOT IMPLEMENTED, NO MIGRATION CREATED (`U-5`)
CREATE TABLE pending_trust_ops (
    op_id                  TEXT PRIMARY KEY NOT NULL,
    op_type                TEXT NOT NULL CHECK (op_type IN ('CANCEL_PAIRING', 'FORGET_PEER', 'REVOKE_PEER')),
    public_key_fingerprint TEXT NOT NULL CHECK (length(public_key_fingerprint) = 64 AND public_key_fingerprint NOT GLOB '*[^0-9a-f]*'),
    device_id              TEXT NOT NULL CHECK (device_id = 'dev_' || public_key_fingerprint),
    pairing_hash           BLOB,              -- exact 32 B required for CANCEL_PAIRING
    revoked_reason         TEXT,              -- required for REVOKE_PEER
    requested_at_epoch_ms  INTEGER NOT NULL CHECK (requested_at_epoch_ms >= 0),
    state                  TEXT NOT NULL CHECK (state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS')),
    CHECK (op_type != 'CANCEL_PAIRING' OR (pairing_hash IS NOT NULL AND length(pairing_hash) = 32)),
    CHECK (op_type != 'REVOKE_PEER' OR revoked_reason IS NOT NULL)
);
```
- **Mandatory startup recovery gate (runs BEFORE any Nearby/Flow B/Flow C!):** Query `SELECT * FROM pending_trust_ops`. If **any** row exists, immediately **fail closed** for that `public_key_fingerprint` (block Flow B/C, zero caps), display blocking recovery banner (*"On this phone, an interrupted [Cancel / Forget / Revoke] for [device] did not finish before the app closed. It is blocked until completed. Tap Retry Cleanup on this phone."*), and retry atomically until cleared.

### 6.3 Durable-First `forgetActivePeer` & `revokePeer` (`CA-06`, `CA-13`)

**7-step durable-first sequence (never waits indefinitely on in-flight work before DB commit!):**
1. Close in-memory per-peer gate (`CLOSING`), bump `sessionGeneration++`, clear effective caps, reject new/stale ops.
2. **Persist durable intent + target DB change IMMEDIATELY (`BEGIN IMMEDIATE`, single-writer executor):**
   - `forgetActivePeer`: `DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND status = 'ACTIVE'` (refuse `REVOKED`/`PENDING`; require `changes() == 1`; remove matching `pending_trust_ops` row in same transaction if present).
   - `revokePeer`: `UPDATE trusted_peers SET status = 'REVOKED', revoked_at_epoch_ms = ?1, revoked_reason = ?2, capabilities_json = '{}' WHERE public_key_fingerprint = ?3 AND status != 'REVOKED'` (preserve tombstone + 32 B `pairing_hash`).
3. **Only after** durable DB commit succeeds: cancel/await remaining cancellable in-flight work (bounded 5 s) and disconnect transport. *(Irreversible OS/network side effects already dispatched cannot be undone.)*
- **Crash & failure honesty (`CA-06`, `CA-13`):**
  - **DB fail:** Never claim durable success; keep in-memory gate fail-closed; prompt *"On this phone, Forget/Revoke [device] has not been saved yet — restarting may restore it. Tap Retry."*
  - **Process dies after in-memory gate closes, BEFORE DB transaction (or intent row) commits:** An in-memory gate does **NOT** survive process death — on restart the peer **still appears `ACTIVE`** with **no** false claim of completed Forget/Revoke; user must tap Forget/Revoke again!
  - **Process dies after `pending_trust_ops` intent commits, BEFORE target DB change commits:** Startup gate (§6.2) **automatically fails closed** — the old `ACTIVE` row **never** silently becomes usable!
  - **Process dies after target DB commit, BEFORE cancel/disconnect finishes:** Durable Forget/Revoke **survived restart**; transport drops on exit; future Flow C rejects (`0x06(0x0004)`).
  - **In-flight op hangs:** DB already committed; transport torn down after 5 s bound.
  - **Repeated calls:** Idempotent (`NotFound` on repeated Forget; `ConflictRevokedExists` on repeated Revoke).
- **Legacy `PENDING` cleanup** (`deletePendingPeer`): explicit user confirmation (`DELETE ... WHERE public_key_fingerprint = ?1 AND status = 'PENDING'`).

### 6.4 Crash-Safe Cancellation Protocol — All 7 Stages & 6 Points (`CA-01`, `CA-13`, `CA-10`)

Single-threaded off-main-thread actor: `ACTIVE_ATTEMPT → COMMITTING_A → AWAIT_PEER_COMMIT_ACK → FLOW_A_COMPLETE | CANCELLING_A | TERMINATED`.

**7 explicit lifecycle stages:** (1) Cancellation requested in UI → (2) Accepted by actor (gate closed, `sessionGeneration++`, clear caps, suppress unsent `0x07`) → (3) Durable `CANCEL_PAIRING` intent written to `pending_trust_ops` *(points 2/3/4/5)* → (4) Local DB cleanup started (`CLEANUP_IN_PROGRESS`, attempt-scoped SQL below) → (5) Cleanup **and** journal removal committed atomically → (6) Cancellation acknowledged to user → (7) Process-death restart gate (§6.2) if interrupted between Stages 3 and 5.

**Attempt-scoped cleanup SQL (NEVER unconditional `DELETE`!):**
```sql
DELETE FROM trusted_peers
 WHERE public_key_fingerprint = ?1
   AND device_id = ?2
   AND pairing_hash = ?3
   AND status = 'ACTIVE';
```
*(Never deletes a pre-existing row, another pairing attempt, or a `REVOKED` tombstone!)*

| # | Cancellation Point | Behavior | Local DB / Restart Result | `0x07` Sent? |
| ---: | --- | --- | --- | --- |
| 1 | Before `COMMITTING_A` | Zero `qr_secret`, `0x06(0x0001)` → `TERMINATED` | No row | **NO** |
| 2 | During `COMMITTING_A` | `cancelRequested = true`, await DB: fail → `0x06(0x0004)`; success → Stage 3–6 journaled cleanup + `0x06(0x0001)` | Removed cleanly or blocked on startup | **NO** |
| 3 | After commit, before `0x07` | Stage 2–6 journaled cleanup + `0x06(0x0001)` | Removed cleanly or blocked on startup | **NO** |
| 4 | After `0x07` sent (`AWAIT_PEER_COMMIT_ACK`) | Stage 2–6 journaled cleanup + `0x06(0x0001)` (best effort), close Conn 1 | Removed cleanly or blocked on startup | Already sent |
| 5 | Racing with peer `0x07` | Actor serializes deterministically: `Cancel` first → `CANCELLING_A` wins (cleanup); valid `0x07` first → `FLOW_A_COMPLETE` wins (offer Forget/Revoke) | Deterministic | Per winner |
| 6 | After `FLOW_A_COMPLETE` | Cannot cancel retroactively — offer **`Forget [device]`** or **`Revoke [device]`** on this phone | `ACTIVE` until Forget/Revoke | Exchanged |

- **Hard honesty gap (`CA-13`):** If the process dies **after `insertActivePeer` commits AND before the user taps Cancel OR before the `CANCEL_PAIRING` intent row commits**, the unpersisted intent is lost — after restart the device appears `ACTIVE` until explicit Forget/Revoke. *(Never claim otherwise!)*
- **Distributed-state honesty (`CA-01`, `CA-10`):** Show when peer may have committed: *"On this phone, pairing was cancelled and [device] was removed. On the other phone, [this device] may still be saved as paired — open the other phone and tap Forget [this device] before starting a new QR pairing."*

### 6.5 Device-Specific Asymmetric Recovery (`CA-10`, `CA-13`)

| Scenario | Phone A DB | Phone B DB | Required Action on Phone A | Required Action on Phone B | Fresh QR? |
| --- | --- | --- | --- | --- | --- |
| **A forgot B; B still has A** | None | `ACTIVE` | Wait or show fresh QR after B clears. | *"On this phone (B), [A] is still saved. Tap Forget [A] on this phone before pairing again."* | Yes |
| **A cancelled (pt 4/5); B committed** | None | `ACTIVE` | *"On this phone (A), pairing was cancelled and [B] was removed."* | *"On this phone (B), the saved record for [A] was not completed on the other phone. Tap Forget [A] on this phone."* | Yes |
| **A crashed w/ `pending_trust_ops` row** | `ACTIVE` + **journal row** | Unknown/`ACTIVE` | **Blocked on startup:** *"On this phone (A), interrupted [Cancel/Forget/Revoke] for [B] did not finish. Tap Retry Cleanup on this phone."* | *"On the other phone (B), [A] may still be saved — tap Forget [A] if listed."* | Yes |
| **B is `REVOKED` on A** | `REVOKED` tombstone | `ACTIVE`/None | Tombstone preserved (Forget blocked). | Flow C fails (`0x06(0x0004)`); may tap Forget [A] on B. | Blocked while `REVOKED` |

---

## 7. Rendezvous, Staged `RECONNECT-V2`, Disconnect Ordering & RFC 9266 Lifetime

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C Summary (`CA-02`, `CA-03`, `CA-11`)

| Flow | Upper-Layer Protocol | Carrier | Rendezvous Metadata | Adv / TLS Server | Disc / TLS Client | Auth-Control Messages |
| --- | --- | --- | --- | --- | --- | --- |
| **A. QR pairing** | `LKPR-PAIR-V1` (0 app data) | Conn 1 (closed post-`0x07`) | `"LK1:" + hex(endpoint_tag)` (36 B) | QR Issuer | QR Scanner | `0x01`–`0x05` → DB → `0x07` |
| **B. Post-pair session** | `LKPR-SESSION-V1` (1 auth + app session) | Fresh Conn 1b | `"LKB1:" + hex(rendezvous_tag_b)` (37 B) | Flow A Issuer | Flow A Scanner | **`0x11`–`0x14`** → app ops → close |
| **C. Later reconnect** | `LKPR-SESSION-V1` (1 auth + app session) | Fresh Conn 2 | `"LINK-Rcv-" + random_8_hex` (17 B) | User: **Ready to Receive** | User: **Connect to [device]** | **`0x11`–`0x14`** → app ops → close |

### 7.2 Actor Serialization, ACK Drain, `0x06` Table & Terminal Precedence (`CA-05`)

All Nearby callbacks & UI actions enqueue sequentially into one single-threaded state actor. Outbound `0x07` drains until `PayloadTransferUpdate.Status.SUCCESS` (or `FAILURE`/`CANCELED` or **`3 s`**) before `close_notify` → `EOF_CLOSE` → `disconnectFromEndpoint`. Inbound `onDisconnected` marks `transportClosed = true`, drains already-enqueued bounded frames (max **4 frames / 8 KB**), then finalizes terminal state. Precedence: **`REVOKED` > `FORGOTTEN` > `CANCELLED` > `ABORTED (0x06)` > `PROTOCOL_ERROR` > `TIMEOUT` > `DISCONNECTED` > `FLOW_A_COMPLETE`**. `0x06` (scoped to `event.peerId == activeAttempt.peerId`, never mutates DB) handled in every state identically to Rev 3.3.3.

### 7.3 Staged Privacy-Preserving `RECONNECT-V2` Protocol (`CA-11`, `F-08` stays OPEN)

> **Security property achieved:** A fake or unauthenticated Nearby candidate acting as TLS server **NEVER** receives `initiator_spki_sha256`, `initiator_spki_der`, `original_pairing_hash`, or `initiator_cap_list`!
> **Why `T` / `pairing_hash` is NOT used as a lookup secret:** `T` is a transcript hash, not a dedicated secret PRF key — do not invent a hidden secret! A future Schema v2 `lookup_secret` (derived via `HKDF-SHA-256` during Flow A) is noted below as an optional future enhancement.

1. **`0x11 RECONNECT_HELLO` (`INITIATOR → RESPONDER`) — ZERO static IDs, ZERO `pairing_hash`!**
   ```text
   0x11 body = LP(initiator_nonce)    // exact 32 random CSPRNG bytes ONLY
   ```
   *(Fake Responder learns only 32 random bytes!)*
2. **`0x12 RECONNECT_RESPONDER_PROOF` (`RESPONDER → INITIATOR`) — Responder proves saved P-256 key FIRST (no `pairing_hash`, no caps!):**
   ```text
   resp_chal_input =
       LP("PROJECTLINK-RECONNECT-V2-RESP")
       || LP(uint16_be(0x0002))
       || LP(channel_binding)          // fresh exporter_B or exporter_C of this TLS 1.3 conn
       || LP(initiator_nonce)          // 32 B
       || LP(responder_nonce)          // 32 B CSPRNG
   0x12 body = LP(responder_spki_der) || LP(responder_nonce) || LP(resp_chal_sig)
   ```
   - *Honest Responder-side privacy caveat:* A passive fake Initiator connecting while Responder is in *Ready to Receive* learns Responder's public `responder_spki_der` (still NOT `pairing_hash`, NOT caps, NOT any peer ID). Hiding Responder's SPKI too would require a future Schema v2 pairwise `lookup_secret` derived in Flow A (`U-5`).
3. **Initiator strict verification gate (BEFORE sending `0x13`!):**
   - Validate canonical uncompressed P-256 `responder_spki_der`.
   - Compute `SHA-256(responder_spki_der)` and compare **constant-time** against the **exact expected locally saved peer** (`ACTIVE`, not `REVOKED`/`PENDING`).
   - Verify `resp_chal_sig` with the saved public key over `resp_chal_input`.
   - **On ANY failure:** Send `0x06(0x0004)`, close TLS immediately, add `endpointId` to bounded per-attempt **failed-candidate denylist** — **zero Initiator identifiers, `pairing_hash`, or caps ever leave the device!**
4. **`0x13 RECONNECT_INITIATOR_PROOF` (`INITIATOR → RESPONDER`) — sent ONLY after Step 3 passes!**
   ```text
   R_v2 = SHA-256(
       LP("PROJECTLINK-RECONNECT-V2-FULL") || LP(uint16_be(0x0002)) || LP("RECONNECT")
       || LP(channel_binding) || LP(original_pairing_hash)
       || LP(initiator_spki_sha256) || LP(responder_spki_sha256)
       || LP(initiator_nonce) || LP(responder_nonce)
   )
   initiator_sig_input = LP("PROJECTLINK-RECONNECT-V2-SIG") || LP(uint16_be(0x0002)) || LP("ROLE:INITIATOR") || LP(R_v2) || LP(initiator_cap_list)
   0x13 body = LP(original_pairing_hash) || LP(initiator_spki_der) || LP(initiator_cap_list) || LP(initiator_sig)
   ```
5. **Responder verification:** Validate `initiator_spki_der`; check local DB row is `ACTIVE` (not `REVOKED`/`PENDING`), key matches, `pairing_hash == original_pairing_hash`; verify `initiator_sig` over `R_v2`. Failure → `0x06(0x0004)` + close.
6. **`0x14 RECONNECT_RESPONDER_CONFIRM` (`RESPONDER → INITIATOR`) — directional grant + final binding!**
   ```text
   responder_confirm_input = LP("PROJECTLINK-RECONNECT-V2-SIG") || LP(uint16_be(0x0002)) || LP("ROLE:RESPONDER") || LP(R_v2) || LP(responder_cap_list)
   0x14 body = LP(responder_cap_list) || LP(responder_confirm_sig)
   ```

### 7.4 Directional Send Restriction & 5-Point Local Authorization (`F-10`, `CA-14`)

- **Initiator** MUST NOT send any application request/data until `0x14` is received and verified.
- **Responder** MUST NOT send any application request/data until `0x13` is verified **AND** `sendBytes` of `0x14` succeeded.
- Every incoming app op passes all 5 local checks inside the peer's serial actor (current `sessionGeneration`, DB `ACTIVE`, fresh `RECONNECT-V2` sigs verified, op in **this device's** local grant, policy + user-presence satisfied).

### 7.5 Nearby Rendezvous & Flow B / Flow C Spoofing Analysis (`CA-02`, `CA-11`)

- `P2P_POINT_TO_POINT`, service ID `dev.projectlink.nearby.v1`, 1 TLS 1.3 session per Nearby conn, `endpointId` ephemeral (never trusted/persisted), simultaneous adv+disc rejected for v1. Zero stable IDs, fingerprints, `pairing_hash`, caps, or private labels in pre-auth discovery metadata.
- **Spoofing & multi-candidate analysis (`CA-11`):**
  - *Malicious device copying visible `LKB1:` (Flow B):* Initiator connects, sends only 32 random bytes (`0x11`), checks `0x12`, **fails closed immediately with zero Initiator static identity or `pairing_hash` disclosed**, adds fake `endpointId` to bounded failed-candidate denylist, tries up to **max 3 distinct candidates** within the 30 s window!
  - *Fake `LINK-Rcv-` advertiser / multiple candidates (Flow C, 60 s window):* Receiving phone shows an **ephemeral 4-digit visual hint** (CSPRNG per session, e.g., `"Ready to Receive — Hint: 4821"`) alongside `"LINK-Rcv-XXXXXXXX"` purely to help humans pick the candidate in a crowded room. **SECURITY LIMIT: the 4-digit hint is UX sorting ONLY — NOT authentication (a nearby attacker can copy it in real time).** Real authentication is `0x12` P-256 verification against the locally saved `public_key_fingerprint`. Any fake fails `0x12` with **zero Initiator identity leak**; failed `endpointId` is denylisted for that attempt so **Retry** / continued discovery connects to the genuine phone arriving later.

### 7.6 RFC 9266 §4.1 Compliant Connection Lifetime (`CA-03`)

One upper-layer protocol & at most **one** `tls-exporter` authentication-mechanism instance per TLS connection: `LKPR-PAIR-V1` (Conn 1: Flow A only, 0 app data, immediate close post-`0x07`) and `LKPR-SESSION-V1` (Conn 1b/2: `0x11`–`0x14` binding exporter **once** → app ops continue on same TLS conn → immediate `close_notify` + `EOF_CLOSE` + Nearby disconnect at session end). Re-authentication on an open TLS conn is forbidden.

---

## 8. Preserved Storage Protections & Identity-Key Auth Policy

Task 3.3B-2 invariants preserved (zero `INSERT OR REPLACE`; immutable `REVOKED` tombstones; 32 B `pairing_hash`; `noBackupFilesDir` + WAL + backup exclusions). `identity/AndroidKeystoreDeviceIdentityProvider.kt` line `105` uses `.setUserAuthenticationRequired(false)` (`U-7` awaiting review).

---

## 9. Retry, Cooldown, Rate-Limiting Policy & Offline QR Library

### 9.1 Proposed Pre-Verification Rate-Limiting Policy (`CHT-10`, `CHT-13`, `U-6` Tentative)

Per-endpoint: **3** / **60 s** → **30 s** cooldown (`0x06(0x0008)`). Global: **10** / **60 s** → **15 s** cool-off. Max concurrent slots: **1**. Pre-proof idle timeout: **10 s**. Malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret`. Post-Step-5/reconnect cooldown: 3 fails → 60 s → 120 s → 240 s → 480 s → **900 s max**.

### 9.2 Offline QR Library (`U-8`)

Prefer `CameraX + zxing-core` (offline, Play-Services-free; `CAMERA` on Scan click; immutable `String` caveat `F-12`). No dependency added.

---

## 10. Comprehensive Security Test Matrix *(ALL NEW TESTS ARE FUTURE / PLANNED — NONE EXECUTED)*

### 10.1 Automated JVM, Localhost & Cross-Platform Tests (Planned)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes; peer-first `0x05` held in RAM only | Rev 3.2 | JVM + Emulator |
| 2 | 3-gate SAS blocks `0x05` + exact `CA-09` UI copy & Cancel/New QR | **F-02 / CA-09** | JVM |
| 3 | `insertActivePeer` conflicts (`ACTIVE`, `REVOKED`, legacy `PENDING`, bad caps, bad `device_id`, mismatch collision) | **F-03 / CHT-08** | Emulator |
| 4 | DB rollback on `insertActivePeer` failure + generic `0x06(0x0004)` (no `0x07`) | **F-03 / F-13 / CHT-12** | Emulator |
| 5 | `forgetActivePeer` deletes `ACTIVE` only, refuses `REVOKED`/legacy `PENDING` | **F-03 / CHT-08** | Emulator |
| 6 | **Cancel matrix (`CA-01`):** all 6 points + attempt-scoped cleanup (wrong `pairing_hash` / `REVOKED` untouched) + deterministic `Cancel` vs. `0x07` race + no later Flow C after completed cancel | **CA-01 / CA-10 / F-03** | JVM + Emulator |
| 7 | **Crash-safe journal & restart tests (`CA-13`):** process death (a) after `insertActivePeer` commits before Cancel starts *(honesty test)*; (b) after `CANCEL_PAIRING` recorded before cleanup; (c) during cleanup tx; (d) after cleanup commits before user ack; (e) restart after successful cancel; (f) restart after incomplete Forget; (g) restart after incomplete Revoke; (h) verify no cancelled/forgotten peer becomes usable via Flow C | **CA-13 / CA-06 / U-5** | JVM + Emulator |
| 8 | **Durable-first Forget/Revoke (`CA-06`):** hung in-flight op doesn't block DB; DB fail stays fail-closed; repeated calls; irreversible send caveat | **CA-06 / CHT-07** | JVM + Emulator |
| 9 | All 3 valid + 11 invalid `cap_list` golden vectors (§4.6) | **F-04 / CHT-09** | Shared KT/.NET |
| 10 | All transcript vectors (incl. `SCHANNEL_LABEL`, `0x07`, `rendezvous_tag_b`, **`RECONNECT-V2` `0x12`/`R_v2`/`0x13`/`0x14`**) | **CHT-09 / CA-02 / CA-07 / CA-11** | Shared KT/.NET |
| 11 | **RFC 9846 §7.5 & RFC 9266 output:** empty context, `null` == empty on TLS 1.3, client/server equality | **CHT-11** | Shared KT/.NET |
| 12 | **TLS 1.2 rejection, no 0-RTT, resumption disabled, trust-config isolation, `exporter_secret` only** | **CA-08 / CHT-11** | JVM / Localhost |
| 13 | **Auth-control vs. app-data separation (`CA-14`):** valid `0x01`–`0x07` / `0x11`–`0x14` accepted pre-auth; early app-data frame rejected (`0x06(0x0003)`, zero side effects); Conn 1 rejects all app data | **CA-14** | JVM |
| 14 | **Staged `RECONNECT-V2` privacy (`CA-11` / `F-08`):** fake `LKB1:` / `LINK-Rcv-` advertiser receives **only** 32 random bytes (`0x11`) — **zero** `initiator_spki_sha256`, `original_pairing_hash`, or caps! Multi-candidate bounded retry (max 3 Flow B), failed-candidate denylist, genuine peer arriving after fake succeeds | **CA-11 / F-08 / CA-02** | JVM |
| 15 | **RFC 9266 §4.1 lifecycle:** 1 auth instance per TLS conn; app ops continue post-`0x14`; second auth/exporter reuse rejected; close on session end | **CA-03 / CHT-01** | JVM / Localhost |
| 16 | **Flow A `0x07` barrier:** fast/slow orderings; missing/invalid/wrong-role/transcript/cb/duplicate/premature `0x07` | **CHT-12** | JVM + Emulator |
| 17 | **`LKBS` + `SSLEngine` buffers (`CA-04`, `CA-12`):** full **16,384 B TLS plaintext record**; **`BUFFER_OVERFLOW`** grow-once & ceiling fail; **`BUFFER_UNDERFLOW`**; **`CLOSED`**; multiple `LKPR` frames from 1 unwrap; 1 `LKPR` frame split across multiple unwraps; chunk split/coalesce/dup/out-of-order/missing `seq`; oversized chunk & provider buffer; **bounded memory under sustained input (backpressure)**; EOF/close | **CA-04 / CA-12** | JVM |
| 18 | **Drain & `0x06` ordering (`CA-05`):** last `0x07` drain (`SUCCESS`/3 s); callback racing `onDisconnected`; `0x06` in every state; stale/wrong-`peerId` `0x06` ignored | **CA-05 / F-09** | JVM |
| 19 | **Transparent forwarding vs. terminating MitM relay** | **CHT-02 / F-06 / U-10** | JVM / Localhost |
| 20 | **Invitation DoS (`CHT-13`/`CA-09`):** malformed `0x03`, invalid HMAC, wrong `invitation_id`, valid HMAC + invalid sig → zero QR burn & `qr_secret` retained; valid proof zeros `qr_secret`; rate limits | **CHT-13 / CHT-10 / CA-09** | JVM |
| 21 | **Device-specific recovery copy checks (`CA-10`)** across all 4 rows in §6.5 | **CA-10** | JVM |
| 22 | Initiator send ban before `0x14` & Responder send ban before `0x13`+`0x14` send | **F-10 / CA-11** | JVM |
| 23 | Directional cap independence + 5-point server check | Rev 3.2 | JVM |
| 24 | Stale/mismatched `T` in `0x13` aborted (`0x06(0x0004)`); `ACTIVE` untouched | Rev 3.2 | JVM |
| 25 | Missing/`null`/empty `channel_binding` fails closed (`0x06(0x0007)`) | **F-01** | JVM |
| 26 | Compressed EC point, `uint32_be` overflow (`0x80000000`), truncated/trailing fuzz | **F-04** | Shared KT/.NET |
| 27 | Sensitive action requires separate auth/user-presence | `U-7` | JVM |

### 10.2 Mandatory Physical-Device & Runtime Parity Tests (Planned — None Executed)

| # | Scenario | Finding |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality (if Option A tested) | **F-01 / U-1** |
| P2 | ≥10 independent connections token smoke test (**NOT proof of uniqueness/entropy**) | **F-01 / U-1** |
| P3 | Three-device relay (`A ↔ M ↔ B`): transparent forward + terminating MitM | **F-01 / CHT-02 / F-06** |
| P4 | Android API 31–35 `SSLEngines` vs. bundled `conscrypt-android:2.10.0` (API 26–35): RFC 9846 null-vs-empty, resumption-disable, `getApplicationBufferSize()`, parity | **CHT-04 / CHT-11 / CA-08 / CA-12 / U-1** |
| P5 | Windows 11 / Server 2022+ Schannel (`cbLabel = 25` incl. NUL, `cbContextValue = 0`, `pbContextValue = NULL`) vs. Conscrypt/OpenSSL RFC 9266 parity | **CHT-11 / CA-07 / U-9** |
| P6 | Real Nearby Flow A → Conn 1 close → Flow B `LKB1:` & Flow C `LINK-Rcv-` (incl. spoofed `LKB1:` / `LINK-Rcv-`, 4-digit UX hint, new endpoint IDs, latency) | **CA-02 / CA-11 / CHT-12** |
| P7 | 80-bit SAS confirmation UI (`CA-09` copy) + Device Details full 64-hex comparison | **F-02 / CA-09 / U-3** |
| P8 | Offline / airplane-mode-only Nearby pairing & reconnect | Core |
| P9 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Core |
| P10 | Real Android D2D backup migration (DB, WAL/SHM, identity do not migrate) | `U-9` |
| P11 | Real camera QR scan + `CAMERA` timing + ZXing `String` assessment | **F-12 / U-8** |
| P12 | API 26–28 BLE fallback check for 36-byte `"LK1:"` and 37-byte `"LKB1:"` advertisements | **F-11 / CA-02** |

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard (Option A undocumented token vs. Option B RFC 9846 + RFC 9266 TLS 1.3 vs. Option C WebRTC/Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** 3-gate **80-bit SAS** UX & `CA-09` copied-QR copy.
- **`U-4`:** Low-S ECDSA normalization policy.
- **`U-5` (Hard Blocker for pairing implementation):** Approve `insertActivePeer`, durable-first `forgetActivePeer`/`revokePeer`, attempt-scoped cancel cleanup, **proposed Schema v2 `pending_trust_ops` journal & startup recovery gate (`CA-13`)**, optional future pairwise `lookup_secret` (`CA-11`), `0x07`, actor drain/precedence, and legacy `PENDING` discard UX.
- **`U-6`:** Ratify §9.1 pre-verification rate limits, post-Step-5/reconnect cooldowns, valid-`qr_tag`/invalid-sig policy (`CHT-13`), residual copied-QR availability risk (`CA-09`), and revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Offline QR library (`CameraX + zxing-core` vs. alt), `CAMERA` timing, `String` exposure handling.
- **`U-9` (Blocker for Windows channel-binding implementation):** `.NET` `dotnet/runtime#112529` (unreleased) + Win 11 / Server 2022+ Schannel `cbLabel = 25` RFC 9266 parity + D2D migration test.
- **`U-10` (Hard Gate before data features):** E2E encrypted data channel across Nearby, LAN, and Windows/remote transports.

---

## 12. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0–Rev 3.2 | 2026-12-28–29 | Antigravity | Audit, QR-only proposal, 98 B payload, `LKPR`, removed persisted `PENDING`, `Forget`/`Revoke`, Flows A/B/C, 80-bit SAS, `U-10`. |
| Revision 3.3–3.3.2 | 2026-12-29 | Antigravity | `F-01`–`F-13`, `CHT-01`–`CHT-13` (RFC 9846 §7.5, `0x07` commit barrier, DoS-safe QR policy, Python 3.15.0 vectors). |
| Revision 3.3.3 | 2026-12-30 | Antigravity | `CA-01`–`CA-10` (6 cancel points, Nearby rendezvous, RFC 9266 §4.1 lifecycle, `LKBS`, actor drain, durable-first Forget/Revoke, Schannel `cbLabel = 25`, §3.6 TLS config, `CA-09` copy, `CA-10` recovery). |
| **Revision 3.3.4 (Task 3.3G.3.4)** | **2026-12-30** | **Antigravity** | **Closed remaining gaps `CA-11`–`CA-14`:** staged Responder-first **`RECONNECT-V2` (`0x11`–`0x14`)** preventing static identity / `pairing_hash` disclosure to fake `LKB1:` / `LINK-Rcv-` candidates (`CA-11`, `F-08` stays OPEN, new Python 3.15.0 vectors); 3-buffer `SSLEngine` model (`netInBuf` / `appScratchBuf` ≥16,384 B, cap 32,768 B / `lkprDecoderBuf` 4,096 B) + `BUFFER_OVERFLOW`/`BUFFER_UNDERFLOW`/`CLOSED`/`OK` & backpressure (`CA-12`); proposed Schema v2 **`pending_trust_ops` durable journal** + 7-stage cancel lifecycle + startup fail-closed recovery gate & honest crash-before-intent semantics (`CA-13`); explicit auth-control (`0x01`–`0x07`, `0x11`–`0x14`) vs. prohibited pre-auth app-data separation (`CA-14`). Updated test matrix (**27 grouped automated + 12 physical/runtime, all PLANNED / unexecuted**). **Status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `F-08`, `U-1`, `U-5`, `U-9`, and `U-10` remain open.** |
