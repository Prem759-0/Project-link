# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.12, Revision 3.3.12 — Final Consolidation)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.12 (**Final planned documentation consolidation** — removes the proposed Schema v2 journal architecture and simplifies Cancel, Forget, and Revoke to single atomic `BEGIN IMMEDIATE` SQLite transactions on existing Schema v1 `trusted_peers`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent review of this consolidated design required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. Prior reviews produced `CA-01`–`CA-29` (Revs 3.3.3–3.3.11); journal-specific proposals from Revs 3.3.4–3.3.11 are **superseded** by Rev 3.3.12 (see §2). **NO pairing, QR, reconnect, TLS, Forget, Revoke, migration, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `65d42afc1ca88fd717425c4f67a622bab40260e5` (29 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol (incl. `0x04` v2 `flow_b_rendezvous_token`, `0x07`, and `RECONNECT-V2` `0x11`–`0x14`), `LKBS` chunk adapter, TLS 1.3 transport / `SSLEngine` framing, `Payload.Type.STREAM`, Nearby `getRawAuthenticationToken()`, `LK1:` / `LKB1:` rendezvous advertising, `insertActivePeer`, atomic `CANCEL_PAIRING` / `FORGET_PEER` / `REVOKE_PEER` operations, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels. *(The previously proposed Schema v2 journal architecture was **removed and superseded** in Revision 3.3.12.)*
> - **Open blockers & gates preserved:** **`F-08`** (open pending `CA-11`/`CA-16` approval), **`U-1`** (hard blocker), **`U-5`** (hard blocker for pairing implementation until `insertActivePeer`, single-transaction Cancel/Forget/Revoke, SPKI verification, commit, and recovery limitations are approved), **`U-9`** (blocker for Windows channel-binding implementation), and **`U-10`** (hard gate before file, screen, clipboard, or remote-control payloads).
> - **Final documentation freeze:** Revision 3.3.12 is the final planned consolidation. Do not create routine micro-revisions or reintroduce defensive journal machinery; wait for independent review of this consolidated design before any implementation.

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`65d42afc1ca88fd717425c4f67a622bab40260e5`):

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
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(Uses `db.beginTransaction()` inside `synchronized(writeLock)` — not `beginTransactionNonExclusive()` / `IMMEDIATE`; no `insertActivePeer`, `CANCEL_PAIRING`, `FORGET_PEER`, or `REVOKE_PEER` yet)* | `trust/TrustedDeviceStore.kt`, `trust/SqliteTrustedDeviceStore.kt`, `trust/TrustedDeviceSchema.kt` |
| Existing `CapabilityCodec.decodeStrict()` | **Verified (lenient JSON — NOT canonical for cross-platform signing)** | `trust/TrustedDeviceModels.kt` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `identity/LocalIdentityBootstrap.kt`, `state/PrototypeViewModel.kt`, `ui/screens/HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session hardening, atomic `PING` & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `state/PrototypeViewModel.kt`, `nearby/NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `LKBS`, `insertActivePeer`, atomic `CANCEL_PAIRING` / `FORGET_PEER` / `REVOKE_PEER`, QR pairing (`LKPR`), `0x04` v2 token, `0x07`, `RECONNECT-V2` (`0x11`–`0x14`), TLS 1.3 transport, binary `cap_list`, E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-9`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.12 — Final Design Simplification & Superseded Journal Proposals

Revision 3.3.12 removes the proposed Schema v2 `pending_trust_ops` journal architecture (including its five `recovery_*` snapshot columns, separate TX 1/TX 2 workflow, startup journal recovery worker, operation-precedence machinery, `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` workflows, journal-specific `RESOLUTION_REQUIRED`/`IDENTITY_RESOLUTION_REQUIRED` states, Path A/Path B journal recovery, orphan-journal cleanup, and journal-only crash/test matrices). **Cancel, Forget, and Revoke are now three independent single atomic `BEGIN IMMEDIATE` (`SQLiteDatabase.beginTransactionNonExclusive()`) operations directly on the existing Schema v1 `trusted_peers` table (§6).**

### 2.2 Disposition of Journal-Related Findings (`CA-13`, `CA-17`, `CA-19`, `CA-20`, `CA-22`–`CA-29`)

| ID | Original Topic | Revision 3.3.12 Disposition | Preserved Non-Journal Safety Rule |
| --- | --- | --- | --- |
| **CA-13** | Durable crash-safe gate across process death | **SUPERSEDED (Rev 3.3.12 — journal removed)** | Honest crash limitation documented (§6.6): uncommitted user intent is **not** guaranteed to survive a crash; startup loads/validates store and never auto-reconnects. |
| **CA-17** | 4-state cancellation, TX 1/TX 2 & journal dedup | **Journal/TX 1–TX 2 parts SUPERSEDED (Rev 3.3.12)** | Distinct user-visible states/outcomes and honest copy preserved (§6.3–§6.5); never claim removed/revoked before commit succeeds. |
| **CA-19** | Distinct terminal outcomes for `CANCEL_PAIRING` | **Preserved (simplified to single transaction)** | `AttemptRowRemoved`, `PairingAttemptMismatch`, `TargetAlreadyAbsent`, `TargetIsRevoked`, `TargetIsLegacyPending`, `TargetIdentityInvalid`, `DatabaseError` (§6.3). |
| **CA-20** | Stale TX 2 worker after journal precedence upgrade | **SUPERSEDED (Rev 3.3.12 — no queued journal workers)** | Single-transaction re-read + `sessionGeneration++` + live snapshot check inside `beginTransactionNonExclusive()` prevents stale mutations (§6.2). |
| **CA-22** | Persisting `DifferentPairingHashExists` as `RESOLUTION_REQUIRED` | **SUPERSEDED (Rev 3.3.12 — journal removed)** | `CANCEL_PAIRING` leaves different-hash `ACTIVE` row untouched, returns `PairingAttemptMismatch`, never auto-reconnects, and requires explicit user action (§6.3). |
| **CA-23** | Reverse TX 2 mismatch & startup recovery worker | **SUPERSEDED (Rev 3.3.12 — journal/worker removed)** | Eliminated completely by removing the two-phase journal and startup worker. |
| **CA-24** | SQLite `CHECK` NULL semantics on `resolution_code` | **SUPERSEDED (Rev 3.3.12 — `pending_trust_ops` removed)** | Principle retained for any future SQL constraints; existing Schema v1 `TrustedDeviceSchema.kt` is unchanged. |
| **CA-25** | Path B complete identity tuple & `TargetIdentityMismatch` | **Path B/journal parts SUPERSEDED (Rev 3.3.12)** | Complete identity tuple + SPKI check preserved directly inside `CANCEL_PAIRING`, `FORGET_PEER`, and `REVOKE_PEER` (§6.2–§6.5). |
| **CA-26** | Dedicated `IDENTITY_RESOLUTION_REQUIRED` state | **SUPERSEDED (Rev 3.3.12 — journal removed)** | Corrupt targets fail closed with `TargetIdentityInvalid`, stay unchanged, block operations on that target, and do not block unrelated valid peers (§6.6). |
| **CA-27** | Five durable `recovery_*` snapshot columns | **SUPERSEDED (Rev 3.3.12 — journal removed)** | In-memory user-confirmed snapshot is compared against the live row inside the single atomic transaction; stale confirmation fails closed (`ConfirmationStale`, §6.2–§6.5). |
| **CA-28** | Path B SPKI verification before Keep & Allow Reconnect | **Path B NOT APPLICABLE (removed in Rev 3.3.12)** | **Cryptographic SPKI parsing + `SHA-256(public_key_spki_der)` verification PRESERVED** inside all three single-transaction operations (§6.2–§6.5). |
| **CA-29** | Orphan-journal cleanup when target record is missing | **Orphan-journal cleanup NOT APPLICABLE (journal removed in Rev 3.3.12)** | **Exact-target missing-record behavior PRESERVED:** `TargetAlreadyAbsent` with no fabricated deletion, no fabricated tombstone, and truthful UI copy (§6.3–§6.5). |

### 2.3 Preserved Non-Journal Audit Findings (`CA-01`–`CA-12`, `CA-14`–`CA-16`, `CA-18`, `CA-21`, `CHT-01`–`CHT-13`, `F-01`–`F-13`)

| Matrix | Summary of Preserved Dispositions | Open / Blocked Items |
| --- | --- | --- |
| **`CA-01`–`CA-12`, `CA-14`–`CA-16`, `CA-18`, `CA-21`** | `CA-01`: 6 cancel points + attempt-scoped single-transaction cleanup (§6.3). `CA-02`: Flows A/B/C rendezvous (`CA-15`). `CA-03`: RFC 9266 §4.1 `LKPR-PAIR-V1`/`LKPR-SESSION-V1`. `CA-04`: `LKBS` adapter (`CA-12`). `CA-05`: actor drain & precedence. `CA-06`: close gate + commit immediately without waiting indefinitely for hung network ops. `CA-07`: Schannel `cbLabel = 25`. `CA-08`: §3.6 TLS config (`CA-14`). `CA-09`: copied-QR residual DoS copy. `CA-10`: device-specific recovery prompts (§6.7). `CA-11`/`CA-16`: `RECONNECT-V2` + Responder SPKI privacy warning (`F-08` stays **OPEN**). `CA-12`/`CA-18`/`CA-21`: 3-buffer `SSLEngine` model + **strict drain-before-retry** (`CA-18` superseded by `CA-21`, §3.4). `CA-14`: auth-control vs. app-data separation. `CA-15`: CSPRNG 128-bit `flow_b_rendezvous_token` bound in `0x04`/`0x05`. | **`F-08` OPEN**, `U-1`, `U-5`, `U-6`, `U-9` |
| **`CHT-01`–`CHT-13`** | `CHT-01`: distinct conns. `CHT-02`: relay models. `CHT-03`: `TLS 1.3 encrypted transport + channel-bound app-layer device auth`. `CHT-04`: API 26–35 matrix. `CHT-05`: `.NET #112529` unreleased. `CHT-06`: one-way `STREAM` / `BYTES`-only. `CHT-07`: serial actor. `CHT-08`: v1 schema SQL. `CHT-09`: Python 3.15.0 vectors (+ `CA-15` v2 vectors). `CHT-10`: §9.1 limits. `CHT-11`: **RFC 9846** §7.5 (TLS 1.2 excluded, `conscrypt-android:2.10.0`). `CHT-12`: signed `0x07` barrier. `CHT-13`: DoS-safe QR consumption. | `U-1`, `U-5`, `U-6`, `U-9` |
| **`F-01`–`F-13`** | `F-01`: `raw_auth_token` (`U-1`). `F-02`: 3-gate SAS. `F-03`: storage/cancel/revocation (`U-5`). `F-04`: binary `cap_list`. `F-05`: `0x07` barrier. `F-06`: E2E encryption (`U-10`). `F-07`: DoS-safe QR. **`F-08`: pre-auth identity leak (`CA-11`/`CA-16` — OPEN!)**. `F-09`: peer-ID `0x06`. `F-10`: send ban pre-`0x14`/`0x13`. `F-11`: BLE ad length (`P12`). `F-12`: ZXing `String`. `F-13`: generic `0x06(0x0004)`. | **`F-08` OPEN**, `U-1`, `U-5`, `U-6`, `U-10` |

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

- **Formula (RFC 9846 §7.5):** `HKDF-Expand-Label(Derive-Secret(Secret, label, ""), "exporter", Hash(context_value), key_length)`. Under TLS 1.3, absent/`null` context == empty context `""` (historical difference is TLS 1.2 / RFC 5705 only). Always pass explicit `ByteArray(0)` / `ReadOnlySpan<byte>.Empty` and **reject TLS 1.2**.
- **Secret (`CA-08`):** Use **`exporter_secret`** exclusively (never `early_exporter_secret`).
- **RFC 9266 §2 inputs:** Label ASCII `EXPORTER-Channel-Binding` (24 B, **no NUL** on Android/OpenSSL; Schannel struct `cbLabel = 25`, §3.3), zero-length context, **32-byte** output (channel-binding input only — never an AEAD/MAC key).
- **RFC 9266 §4.1 lifetime (`CA-03`, §7.6):** Conn 1 (`LKPR-PAIR-V1`, Flow A only, 0 app data, immediate close post-`0x07`); Conn 1b/Conn 2 (`LKPR-SESSION-V1`, 1 auth instance `0x11`–`0x14` + app session on same TLS conn + immediate close on session end). **Zero second auth mechanism or exporter reuse.**

### 3.3 Platform Exporter Compatibility (`CHT-04`, `CHT-05`, `CHT-11`, `CA-07`)

| Platform / API | Availability | Label & Context Representation | Status |
| --- | --- | --- | --- |
| **Android `SSLEngines.exportKeyingMaterial`** | `SSLEngines` API 29+; method **API 31+** (unavailable on stock API 26–30) | `"EXPORTER-Channel-Binding"` (24 B, **no NUL**); always pass `ByteArray(0)`, reject TLS 1.2. | API 31–35 released (parity PENDING); API 26–30 unsupported on stock |
| **Bundled `org.conscrypt:conscrypt-android`** | **`2.10.0`** (2026-11-24); drops API ≤ 23 (covers API 26–35) | 24 B, **no NUL**; `null` == empty on TLS 1.3, distinct on TLS 1.2 | Experimental / UNVERIFIED |
| **Windows Schannel (`SecPkgContext_KeyingMaterialInfo`)** | Win 11 / Server 2022+ for native TLS 1.3 (user-mode only) | **`cbLabel = 25`** (includes trailing NUL; stripped before mixing); `pbContextValue = NULL` when `cbContextValue = 0`. *(Do **not** copy `+1` NUL elsewhere!)* | Parity **UNVERIFIED (`U-9`)** |
| **`.NET` (`dotnet/runtime#112529`)** | `open`, `api-approved`, milestone **`Future`** (updated `2026-10-01`) | `ReadOnlySpan<byte>` approved shape (`SslStream` vs. `TlsSession` open); prototype Win/Linux | **NOT released — blocker (`U-1`/`U-9`)** |

### 3.4 Three-Layer `Nearby BYTES` → `LKBS` → `SSLEngine` Buffers → `LKPR` (`CA-04`, `CA-12`)

*Verified Nearby facts:* Same-type (`BYTES` with `BYTES`) payloads arrive in send order (no cross-type guarantee). Google's current `MAX_BYTES_DATA_SIZE` is `1,047,552` B; repo enforces conservative `32,768` B (`PingPongProtocol.kt`). `NearbyConnectionsAdapter.kt` is `BYTES`-only.

1. **Layer 1 — Nearby `BYTES`:** Discrete payloads carrying 1 `LKBS` chunk each (≤`16,384` B).
2. **Layer 2 — `LKBS` chunk envelope (10-byte header):**
   `magic ("LK", 2 B) || ver (0x01, 1 B) || flags (0x00 DATA | 0x01 EOF_CLOSE, 1 B) || seq (uint32_be starting at 0, +1 strict, 4 B) || len (uint16_be, 0..16,374; 0 if EOF_CLOSE, 2 B) || data (len B)`
   - Strict monotonic `seq`: gap, out-of-order, duplicate, overflow past `2^32 - 1`, or data after `EOF_CLOSE` → fatal abort. Outbound backpressure pauses producer at `65,536` B until `PayloadTransferUpdate.Status.SUCCESS`.
3. **Layer 3 — Three distinct `SSLEngine` & decoder buffers (RFC 9846 + Oracle `SSLEngine` docs, `CA-12`):**

| Buffer | Sizing Rule | Hard Ceiling | Purpose |
| --- | --- | ---: | --- |
| **1. `netInBuf`** (encrypted TLS input) | `max(session.packetBufferSize, 17_408)` | **`65,536` B** | Inbound encrypted `LKBS` bytes for `SSLEngine.unwrap()`. |
| **2. `appScratchBuf`** (TLS plaintext unwrap dst) | `max(session.applicationBufferSize, 16_384)` | **`32,768` B** | Holds up to a full **16,384-byte TLS 1.3 `TLSPlaintext` record** directly from `unwrap()`. |
| **3. `lkprDecoderBuf`** (incremental `LKPR` decoder) | Fixed | **`4,096` B** | Holds partial header/body across reads; enforces **2,048-byte max `LKPR` frame**. |

- **Provider-limit fail-closed rule:** `applicationBufferSize <= 0 || > 32,768` or `packetBufferSize <= 0 || > 65,536` → abort immediately.
- **Exact `SSLEngine.unwrap()` status handling:**
  - **`OK`:** Stream produced plaintext slice-by-slice from `appScratchBuf` into `lkprDecoderBuf`, decoding complete `LKPR` frames immediately (`magic`/`version`/`body_len <= 2,037` validated at byte 11 before waiting for full body).
  - **`BUFFER_OVERFLOW` — Strict Drain-Before-Retry Policy (`CA-12`, `CA-21`; supersedes Rev 3.3.6's conflicting preserved-plaintext reallocation-and-retry exception; ceiling `32,768` B):**
    1. After `BUFFER_OVERFLOW`, **preserve all already-produced plaintext** in `appScratchBuf` (`[0, appScratchBuf.position())`) — **never discard plaintext**.
    2. Drain preserved plaintext incrementally from `appScratchBuf` into `lkprDecoderBuf`, decoding complete `LKPR` frames as permitted.
    3. If `lkprDecoderBuf` is full (cannot accept more bytes), **pause `unwrap()` under backpressure** and wait for the state actor to consume decoded `LKPR` frames.
    4. **Do NOT call `unwrap()` again while ANY undrained plaintext remains in `appScratchBuf`** (`appScratchBuf.position() > 0`).
    5. Only **after** `appScratchBuf` is completely empty (`position() == 0`) may it be cleared/compacted for a retry.
    6. Before retrying `unwrap()`, compute `requiredAppSize = max(session.applicationBufferSize, 16_384)` using 64-bit arithmetic and confirm `appScratchBuf.remaining() >= requiredAppSize`.
    7. If the **empty** buffer cannot provide `requiredAppSize`, grow it **at most once per `BUFFER_OVERFLOW` event** within the `32,768`-byte ceiling (`ByteBuffer.allocate(requiredAppSize.toInt())`). If `requiredAppSize > 32_768L`, **fail closed** (fatal TLS error, close connection).
    8. A second consecutive `BUFFER_OVERFLOW` despite `position() == 0 && appScratchBuf.remaining() >= requiredAppSize` → **fail closed** (fatal TLS error, close connection). No infinite retry loop.

| `BUFFER_OVERFLOW` Case | Exact Required Behavior (`CA-21`, Strict Drain-Before-Retry) |
| --- | --- |
| **`position() == 0` (empty destination)** | Compute `requiredAppSize = max(session.applicationBufferSize, 16_384)`. If `requiredAppSize <= 32_768` and `requiredAppSize > capacity`, allocate `ByteBuffer.allocate(requiredAppSize)` (max 1 reallocation per overflow), swap, and retry `unwrap()`. Else fail closed. |
| **`position() > 0`, decoder has space** | Drain `[0, position())` into `lkprDecoderBuf`, decoding complete frames as permitted. Wait until `position() == 0`; only then clear/compact, verify `remaining() >= requiredAppSize` (growing empty buffer once up to `32,768` if needed), and retry `unwrap()`. |
| **`position() > 0`, decoder is full** | **Pause `unwrap()` under backpressure** until the state actor consumes decoded `LKPR` frames and drains `appScratchBuf` completely to `position() == 0`. **Do NOT reallocate-and-retry while `position() > 0`.** Never discard plaintext! |
| **Partial `LKPR` frame spans reads** | Drain the partial header/body bytes into `lkprDecoderBuf` (max `4,096` B) so `appScratchBuf` empties to `position() == 0`, then verify `remaining() >= requiredAppSize` before retrying `unwrap()`. |
| **Provider reports larger `applicationBufferSize`** | Re-query `requiredAppSize = max(session.applicationBufferSize, 16_384)`. Wait until drained (`position() == 0`), then allocate `requiredAppSize` if `<= 32_768` (max 1 reallocation per overflow) and retry. |
| **`requiredAppSize > 32,768` B ceiling** | Drain any already-produced plaintext to `lkprDecoderBuf` if possible, then **fail closed** (abort TLS session, close connection; never exceed `32,768` B). |
| **Repeated overflow despite sufficient capacity** | If `BUFFER_OVERFLOW` fires again when `position() == 0 && remaining() >= requiredAppSize` (after the 1 allowed reallocation), **fail closed** immediately (fatal TLS error, close connection). |
  - **`BUFFER_UNDERFLOW`:** Compact `netInBuf`; grow up to `min(session.packetBufferSize, 65,536)` if needed; wait for next `LKBS` chunk (never spin-loop). Trailing undecodable bytes after `EOF_CLOSE` → fatal truncation error.
  - **`CLOSED`:** Drain complete decoded frames already in `lkprDecoderBuf`, then finalize graceful close / terminal state.
- **Backpressure:** Reader MUST pause `unwrap()` while `appScratchBuf` holds undrained plaintext bytes.

### 3.5 Relay Threat Model (`CHT-02`, `CHT-03`, `U-10`)

- **Transparent byte-forwarding relay (`A ↔ M ↔ B`):** Genuine endpoints share TLS session & exporter; M cannot decrypt/modify, can forward/delay/drop/observe metadata; **TLS does NOT prove physical proximity**.
- **Terminating MitM relay (`A ↔ M` and `M ↔ B`):** Different exporters; outer TLS may complete on ephemeral certs; app-layer P-256 auth fails closed.

### 3.6 Safe TLS 1.3 Setup & Configuration (`CA-08`, `CA-14`)

1. **TLS 1.3 ONLY** (`enabledProtocols = arrayOf("TLSv1.3")`). Reject TLS 1.2/1.1/1.0 unconditionally.
2. **Roles:** `isIncomingConnection == true` (Advertiser) = TLS **Server**; `false` (Discoverer) = TLS **Client**.
3. **Ephemeral per-engine cert & TrustManager isolation:** Fresh in-memory EC keypair + self-signed cert per connection. **PROHIBITED:** any process-wide/global trust-all `X509TrustManager` or `SSLContext.setDefault(...)`.
4. **Auth-control vs. app-data separation (`CA-14`):** Permitted pre-auth: **`0x01`–`0x07`** (`LKPR-PAIR-V1`; `0x05`/`0x07` are control, **not** app data) and **`0x11`–`0x14`** (`LKPR-SESSION-V1`). Strictly prohibited pre-auth: app requests/responses, file/screen/clipboard/control/user data, capability ops, or privileged side effects. Transition: **Conn 1:** never (closes post-`0x07`); **Conn 1b/2:** Initiator post-`0x14` verification; Responder post-`0x13` verification **and** `0x14` `sendBytes` success. Early app-data frame → reject `0x06(0x0003)` + close.
5. **0-RTT disabled & `exporter_secret` only** (never `early_exporter_secret`, RFC 9846 §7.5).
6. **TLS session resumption disabled in v1** *(RFC 9266 does not require disabling it; provider knobs need spike verification)*.
7. **Fail-closed** on any TLS/exporter/config/version/proof failure (never fall back to plaintext, TLS 1.2, or unverified identity).

---

## 4. Formal Binary Protocol & Canonical Capability Encoding

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 4.1 Primitives & Binary `cap_list` (`F-04`)

`uint8`/`uint16_be`/`uint32_be`, `LP(x) = uint32_be(len) || x`, strict 7-bit ASCII constants, `unverified_display_label` (≤40 code points / ≤120 UTF-8 B), 32 B CSPRNG nonces, uncompressed P-256 `spki_der` (91 B), `spki_sha256` (32 B), locally derived `device_id = "dev_" + 64 lowercase hex`.
```text
cap_list = uint16_be(count) || LP(cap_key_1) || ... || LP(cap_key_count)
// 0 <= count <= 16; [a-z0-9_], 1 <= len <= 32; strictly ascending ASCII; NO duplicates; only "ping_pong" approved today.
```
Existing `CapabilityCodec.decodeStrict()` is lenient JSON — never use for signing. Widen lengths to unsigned 64-bit before bounds checks.

### 4.2 Canonical Frame Envelope & 4.3 Strict Parsing Rules

`frame = magic ("LKPR", 4 B) || version (uint16_be 0x0001, 2 B) || msg_type (uint8, 1 B) || body_len (uint32_be, 4 B) || body (body_len B)` — max complete frame **2,048 B** (`body_len <= 2,037`). Reject on bad magic/version, oversized `body_len`, wrong-state/wrong-protocol/unregistered `msg_type`, wrong fixed length (incl. `flow_b_rendezvous_token != 16 B` in `0x04`, `CA-15`), duplicate `msg_type`, bad UTF-8, invalid `cap_list`, or early app-data frame (`CA-14`). *(Malformed `0x03` does NOT burn QR, §5.1 / §9.1.)*

### 4.4 Cryptographic Primitives & TCB Honesty

`SHA-256`, `HMAC-SHA-256` (constant-time), `ECDSA` P-256 + `SHA-256` (strict ASN.1 DER; low-S open `U-4`), exact NIST P-256 SPKI (reject compressed points, `POINT_INFINITY`, off-curve, RSA, P-384, Ed25519), reject self-pairing. Signed `0x05`/`0x07` prove identity-key possession — not physical tap or honest commit on a compromised OS.

### 4.5 Registered `msg_type` Table (`CA-11`, `CA-14`, `CA-15`, `CHT-12`)

**Roles (from local `connectionInfo.isIncomingConnection`):** `LKPR-PAIR-V1`: `true` → `"ISSUER"` (TLS Server), `false` → `"SCANNER"` (TLS Client). `LKPR-SESSION-V1`: `true` → `"RESPONDER"` (TLS Server), `false` → `"INITIATOR"` (TLS Client).

| Code | Name | Direction | Protocol / Body Notes |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` auth-control: `LP(invitation_id) \|\| LP(scanner_nonce)` |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | `LKPR-PAIR-V1` auth-control: `LP(issuer_spki_der) \|\| LP(issuer_nonce) \|\| LP(issuer_early_sig) \|\| LP(issuer_display_label)` |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | `LKPR-PAIR-V1` auth-control: `LP(scanner_spki_der) \|\| LP(scanner_full_sig) \|\| LP(qr_tag) \|\| LP(scanner_display_label)` |
| **`0x04`** | **`PAIR_ISSUER_PROOF`** *(v2, `CA-15`)* | `ISSUER → SCANNER` | `LKPR-PAIR-V1` auth-control: **`LP(issuer_full_sig_v2) \|\| LP(flow_b_rendezvous_token)`** (`flow_b_rendezvous_token` = exact **16 B CSPRNG**, NOT derived from `T`!) |
| **`0x05`** | **`PAIR_CONSENT`** *(v2, `CA-15`)* | Both (once each) | `LKPR-PAIR-V1` auth-control (NOT app data): `LP(granted_cap_list) \|\| LP(consent_sig_v2)` (binds `flow_b_rendezvous_token`!) |
| `0x06` | `PAIR_ABORT` | Both (terminal, unsigned) | Any state (never mutates DB; `event.peerId == activeAttempt.peerId`; codes `0x0001`–`0x0008`) |
| `0x07` | `PAIR_ACTIVE_COMMIT_ACK` | Both (once each) | `LKPR-PAIR-V1` auth-control (post-local-commit & uncancelled) |
| `0x11` | `RECONNECT_HELLO` *(V2)* | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` auth-control: `LP(initiator_nonce)` only (0 static IDs, 0 `pairing_hash`) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` *(V2)* | `RESPONDER → INITIATOR` | `LKPR-SESSION-V1` auth-control: `LP(responder_spki_der) \|\| LP(responder_nonce) \|\| LP(resp_chal_sig)` (0 `pairing_hash`, 0 caps) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` *(V2)* | `INITIATOR → RESPONDER` | `LKPR-SESSION-V1` auth-control (sent only after `0x12` matches saved peer!) |
| `0x14` | `RECONNECT_RESPONDER_CONFIRM` *(V2)* | `RESPONDER → INITIATOR` | `LKPR-SESSION-V1` auth-control: `LP(responder_cap_list) \|\| LP(responder_confirm_sig)` |

### 4.6 Reproducible Binary Golden Test Vectors (`CHT-09`, `CHT-12`, `CA-07`, `CA-11`, `CA-15`)

> **Provenance:** Computed with **Python 3.15.0** stdlib (`hashlib`, `hmac`, `struct`) using synthetic test-only placeholder inputs. **Kotlin & C#/.NET execution is FUTURE work.**

- **Valid `cap_list`:** `empty` `0000` (2 B) | `single_ping_pong` `00010000000970696e675f706f6e67` (15 B) | `multi_sorted_parser_only` `00030000000e636c6970626f6172645f726561640000000966696c655f73656e640000000970696e675f706f6e67` (46 B)
- **Invalid `cap_list` (must reject):** `unsorted` `00020000000970696e675f706f6e670000000966696c655f73656e64` | `duplicate` `00020000000970696e675f706f6e670000000970696e675f706f6e67` | `upper` `00010000000950696e675f506f6e67` | `space` `00010000000970696e6720706f6e67` | `empty_key` `000100000000` | `unknown` `00010000000c73637265656e5f7368617265` | `over_count_17` (121 B) `00110000000363303000000003633031000000036330320000000363303300000003633034000000036330350000000363303600000003633037000000036330380000000363303900000003633130000000036331310000000363313200000003633133000000036331340000000363313500000003633136` | `over_key_len_33` (39 B) `000100000021616161616161616161616161616161616161616161616161616161616161616161` | `truncated_lp` `00010000000970696e675f` | `trailing_bytes` `00010000000970696e675f706f6e67ff` | `u32_high_bit` `000180000000`
- **Synthetic Flow A inputs (`version = 0x0001`):** `invitation_id` `0102030405060708090a0b0c0d0e0f10`, `endpoint_tag` `1112131415161718191a1b1c1d1e1f20`, `channel_binding` `0xAA×32`, `issuer_spki_sha256` `0x11×32`, `scanner_spki_sha256` `0x22×32`, `issuer_nonce` `0x33×32`, `scanner_nonce` `0x44×32`, `qr_secret` `0x55×32`, **`flow_b_rendezvous_token` (synthetic 128-bit CSPRNG test placeholder, `CA-15`)** `a1b2c3d4e5f60718293a4b5c6d7e8f90`.
  - `RFC9266_LABEL` (24 B, no NUL): `4558504f525445522d4368616e6e656c2d42696e64696e67`
  - `SCHANNEL_LABEL` (`cbLabel = 25`, incl. NUL, Schannel struct only): `4558504f525445522d4368616e6e656c2d42696e64696e6700`
  - `E` (236 B): `67b7630445e10a4ed65c2425f905a84b6e15403b20dc1a86a454426c1bb25ebb`
  - `T` (307 B): `74b6148abf0fbec99250673f5b4027227cc3c8a7afed0c5c2fcac8105e1ed630`
  - `qr_tag` (82 B): `a01a293ea969c93f14b94584c6c8aef5c7336ccbc778373e00b5da19ece5ba4f`
  - `sas_digest` (63 B): `3a06255cdabb30607f1f4624a3ee2a87ff3aab21688844535ae7bfdfb5a80ee7` → `sas_80bit`: `3a06 255c dabb 3060 7f1f`
  - **`FLOW_B_ADV` (`CA-15`, 37 B pure 7-bit ASCII):** `LKB1:a1b2c3d4e5f60718293a4b5c6d7e8f90`
  - **`SHA-256(issuer_full_sig_input_v2)`** (`0x04` v2, binds `flow_b_rendezvous_token`, 118 B): `7a61e9e3def9c3b5dafe793a51a9ef2df119a20253fd70b9d5d381581e568c50`
  - **`SHA-256(consent_scanner_input_v2)`** (`0x05` v2, `["ping_pong"]`, binds `flow_b_rendezvous_token`, 128 B): `95a6cb37902a119e6b8613be7864ea1998f85528aef7ccf4917a17b20db49efa`
  - `SHA-256(commit_ack_issuer_input)` (`0x07`, 127 B): `be6d42f198ab86a7aab56f139e592593b1249ffb72d37031d69f5c340325a297`
  - `SHA-256(commit_ack_scanner_input)` (`0x07`, 128 B): `1f786886161c06cb32475ef68b010527c3fb4b97db067d2edb6b5c54572114e4`
- **Synthetic `RECONNECT-V2` inputs (`version = 0x0002`, `rec_cb = 0xBB×32`, `init_spki = 0x22×32`, `resp_spki = 0x11×32`, `init_nonce = 0x66×32`, `resp_nonce = 0x77×32`, `CA-11`):**
  - `SHA-256(resp_chal_input)` (`0x12`, 147 B): `e22b08d328d28a2e85fc4bc09d26c911c6be79cd070adb333bfca50425020fff`
  - `R_v2` (268 B): `fe9358827128b399b55bd267f042b2f14082d55b85319fea398ce363ba98473b`
  - `SHA-256(init_sig_input)` (`0x13`, `["ping_pong"]`, 111 B): `c300c19357ec955d89cd3103d6a07b3a60202e62898142e7b2e02ba734666219`
  - `SHA-256(resp_confirm_input)` (`0x14`, `[]`, 98 B): `2f6d2a2ac6c121f752eb21337022095e6b346a79c8ab4b729b0027ace2d0cca3`

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`, `CHT-13`, `CA-09`, `CA-15`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row.*

### 5.1 QR Payload, Invitation Consumption & Copied-QR Residual Risk (`CHT-13`, `CA-09`)

98-byte payload (`version || invitation_id || issuer_spki_sha256 || qr_secret || endpoint_tag`) → Base64URL no padding (131 chars); `"LK1:" + hex(endpoint_tag)` (36 B ASCII, BLE check `P12`). Timeouts: QR `120 s`; msg `30 s`; consent `60 s`; pre-`0x03` idle `10 s`; outbound `0x07` drain `3 s`; Flow B rendezvous `30 s`. Pre-`0x03` noise, malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret` (§9.1 limits). Valid `qr_tag` + valid `scanner_full_sig` **zeros Issuer's `qr_secret` immediately** (GC/ZXing `String` caveat `F-12`). Residual copied-QR risk (`CA-09`): Gate 2 SAS does **NOT** stop copied-QR DoS; required copy: **`"Continue only if the phone you are physically pairing shows this exact code now."`** + **Cancel & New QR**.

### 5.2 Ordered `LKPR-PAIR-V1` Flow & `flow_b_rendezvous_token` Binding (`CA-15`)

- `0x01 → 0x02 → Step 3 → 0x03` (Scanner zeros `qr_secret`) → Step 5 (Issuer verifies, zeros `qr_secret`, DB check).
- **Step 6 — Generate & bind `flow_b_rendezvous_token` (`CA-15`, PROPOSED — NOT APPROVED):**
  - Issuer generates **16 random bytes (128 bits)** from `SecureRandom` / CSPRNG.
  - Signs **`issuer_full_sig_input_v2 = LP("PROJECTLINK-PAIR-V1-SIG") || LP(0x0001) || LP("ROLE:ISSUER") || LP("STAGE:FULL") || LP(T) || LP(flow_b_rendezvous_token)`**.
  - Sends **`0x04 PAIR_ISSUER_PROOF`**: `LP(issuer_full_sig_v2) || LP(flow_b_rendezvous_token)` over encrypted TLS 1.3 Conn 1.
- **Step 7 (Scanner):** Require `flow_b_rendezvous_token.size == 16` (missing/wrong length → reject `0x06(0x0003)` and abort!). Verify `issuer_full_sig_v2` over `T` **and** `flow_b_rendezvous_token`. Store token **in memory only** for the Flow B window.
- **Step 8 — 3-Gate Confirmation & `0x05` v2:** Bind `LP(flow_b_rendezvous_token)` into **`consent_sig_input_v2 = LP("PROJECTLINK-PAIR-V1-CONSENT") || LP(0x0001) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(flow_b_rendezvous_token) || LP(granted_cap_list)`** so **both** devices cryptographically confirm the exact same rendezvous token before writing `ACTIVE`.
- **Step 9:** `COMMITTING_A` (`insertActivePeer`, single-transaction cancel on abort, §6.3) → `0x07` → `AWAIT_PEER_COMMIT_ACK` → `FLOW_A_COMPLETE` → drain `0x07` → `close_notify` → `EOF_CLOSE` → disconnect Conn 1 → enter Flow B (§7.5).

---

## 6. Storage Contracts & Single-Transaction Atomic Operations

**`PROPOSED — NOT YET IMPLEMENTED`** *(`U-5` **HARD BLOCKER**! Uses the existing implemented Schema v1 tables `local_device_identity` and `trusted_peers` in `TrustedDeviceSchema.kt` — **no Schema v2 migration or separate journal table is proposed.**)*

### 6.1 `insertActivePeer` (`CHT-08`)

Run off the main thread on the single-writer executor inside one `IMMEDIATE` transaction using Android's **`SQLiteDatabase.beginTransactionNonExclusive()`** *(note: existing v1 `SqliteTrustedDeviceStore.kt` uses `db.beginTransaction()` inside `synchronized(writeLock)`, which is `EXCLUSIVE`, not `IMMEDIATE`)*. Validate canonical NIST P-256 SPKI DER, derive `fp = lower(hex(SHA-256(spki_der)))` and canonical `device_id = 'dev_' || fp` locally, require 32-byte `pairing_hash`, and store local-only `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`). Check both `public_key_fingerprint` and `device_id`; mismatch → roll back + `DatabaseError`; existing `ACTIVE`/`REVOKED`/`PENDING` → typed conflict; else `INSERT OR IGNORE ... 'ACTIVE'`, require `changes() == 1`. **Zero `INSERT OR REPLACE`.**

### 6.2 Common Atomic Transaction Contract & Cryptographic Identity Verification

Every mutating trusted-device operation (**`CANCEL_PAIRING`**, **`FORGET_PEER`**, and **`REVOKE_PEER`**) is completely independent and executes its identity verification and database mutation inside **one single `BEGIN IMMEDIATE` SQLite transaction**.

- **Android SQLite transaction mapping:** Use **`SQLiteDatabase.beginTransactionNonExclusive()`** for `BEGIN IMMEDIATE` *(never describe `beginTransaction()` as `IMMEDIATE` — `beginTransaction()` acquires an `EXCLUSIVE` lock)*. Pair with the single-writer off-main-thread executor (`synchronized(writeLock)`). On `SQLiteDatabaseLockedException` / busy or any exception, roll back cleanly and report an honest error.
- **No slow work inside the transaction:** Never display dialogs, perform network I/O, await peer callbacks, or run unrelated slow work while holding the SQLite transaction open.
- **Mandatory 11-step sequence:**
  1. Close the relevant in-memory session gate for the target peer.
  2. Increment the session generation (`sessionGeneration++`).
  3. Clear active capabilities and reject new/stale operations immediately (durable-first ordering, `CA-06`: do not wait indefinitely for hung in-flight network ops).
  4. Start the `IMMEDIATE` database transaction (`beginTransactionNonExclusive()`).
  5. Re-read **only** the exact target record from `trusted_peers` by `public_key_fingerprint`. *(Do not scan unrelated rows!)*
  6. **Cryptographic identity verification (application code — SQL column equality alone is NEVER proof!):**
     - Parse and validate `trusted_peers.public_key_spki_der` as canonical NIST P-256 SPKI DER (§4.4; reject compressed points, `POINT_INFINITY`, off-curve points, RSA, P-384, Ed25519, or malformed DER).
     - Recompute `computed_fp = SHA-256(trusted_peers.public_key_spki_der)`.
     - Require `lower(hex(computed_fp)) == trusted_peers.public_key_fingerprint` and equal to the requested fingerprint.
     - Require `trusted_peers.device_id == 'dev_' || trusted_peers.public_key_fingerprint`.
     - Validate relevant `status` and 32-byte `pairing_hash`.
  7. Compare live security-relevant fields (`public_key_fingerprint`, `device_id`, `status`, `pairing_hash`, recomputed SPKI digest) against the **user-confirmed snapshot** (or confirmed pairing-attempt context for `CANCEL_PAIRING`) captured when explicit confirmation was obtained.
  8. Perform **only** the requested database mutation using a guarded `WHERE` predicate.
  9. Verify affected-row count (`changes() == 1`).
  10. Commit (`setTransactionSuccessful()` then `endTransaction()`).
  11. Report success **only after commit returns**.
- **On any validation or DB failure:** roll back (`endTransaction()` without `setTransactionSuccessful()`), leave `trusted_peers` unchanged, keep the in-memory gate closed for that session, and return an honest typed error.

### 6.3 `CANCEL_PAIRING` (Attempt-Scoped Single-Transaction Cancel)

Deletes **only** the exact saved record belonging to the confirmed pairing attempt — never another pairing just because it shares the same device identity.

- **Preconditions (inside the single `IMMEDIATE` transaction):**
  - Exact matching `public_key_fingerprint`
  - Canonical `device_id == 'dev_' || public_key_fingerprint`
  - Exact matching 32-byte `pairing_hash` of the cancelled pairing attempt
  - `status = 'ACTIVE'`
  - Valid canonical NIST P-256 SPKI and matching recomputed `SHA-256(public_key_spki_der)`
- **Guarded mutation:**
  ```sql
  DELETE FROM trusted_peers
   WHERE public_key_fingerprint = ?1
     AND device_id = ?2
     AND pairing_hash = ?3
     AND status = 'ACTIVE';
  ```
  Require **`changes() == 1`**, then commit.
- **Outcomes & exact user-visible behavior:**

| Outcome | Database Effect | Required UI & Reconnect Behavior |
| --- | --- | --- |
| **`AttemptRowRemoved`** | Exact matching `ACTIVE` row deleted (`changes() == 1`) | *"On this phone, pairing was cancelled and [device] was removed."* (+ peer reminder if post-consent: *"On the other phone, [this device] may still be saved — open the other phone and tap Forget [this device]."*). |
| **`PairingAttemptMismatch`** | **Untouched** (`ACTIVE` row with different `pairing_hash` preserved) | **Do NOT delete or modify the saved record and do NOT automatically reconnect.** *"On this phone, the previous pairing attempt did not match the existing saved record for [device]. The existing saved record remains on this phone."* |
| **`TargetAlreadyAbsent`** | None (no row existed) | *"On this phone, pairing was cancelled. No saved record for [device] existed."* *(Never claim a row was deleted.)* |
| **`TargetIsRevoked`** | **Untouched** (`REVOKED` tombstone, reason & timestamp preserved) | *"On this phone, [device] is revoked. The revocation record was preserved."* |
| **`TargetIsLegacyPending`** | **Untouched** | *"On this phone, an older incomplete record for [device] was left unchanged. You can remove it manually in Saved Devices."* |
| **`TargetIdentityInvalid`** | **Untouched** (fail closed) | *"On this phone, the saved identity record for [device] could not be verified and was left unchanged."* |
| **`DatabaseError`** | Full rollback | *"On this phone, pairing cancellation could not be saved. Please try again."* |

### 6.4 `FORGET_PEER` (Explicit Single-Transaction Removal)

Requires **explicit user confirmation naming the saved device** (and displaying its fingerprint/status snapshot before opening the DB transaction).

- **Inside one `IMMEDIATE` transaction (`beginTransactionNonExclusive()`):**
  - Re-read target by `public_key_fingerprint`, verify canonical `device_id`, canonical NIST P-256 SPKI + recomputed `SHA-256(public_key_spki_der)`, and exact match against the user-confirmed UI snapshot.
  - Guarded deletion for `ACTIVE` target only:
    ```sql
    DELETE FROM trusted_peers
     WHERE public_key_fingerprint = ?1
       AND device_id = ?2
       AND pairing_hash = ?3
       AND status = 'ACTIVE';
    ```
    Require **`changes() == 1`**, commit, and only then report success.
- **Outcomes & rules:**
  - **`PeerForgotten`:** Exact `ACTIVE` record deleted (`changes() == 1`) and committed. UI: *"On this phone, [device] was forgotten and removed."*
  - **`TargetAlreadyAbsent`:** No row exists for `public_key_fingerprint`. *(Do **not** promise an idempotent `AlreadyCompleted` outcome — without a durable completion marker, absence is reported honestly as `TargetAlreadyAbsent`.)* UI: *"No saved record for [device] exists on this phone."*
  - **`TargetIsRevoked`:** **Preserve `REVOKED` tombstones unconditionally.** Refuse deletion; leave row untouched. UI: *"On this phone, [device] is revoked. Revocation records cannot be removed with Forget."*
  - **`TargetIsLegacyPending`:** Normal `FORGET_PEER` leaves legacy `PENDING` rows untouched. Removing a legacy `PENDING` row requires a separate explicit `deletePendingPeer` user confirmation (`DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND device_id = ?2 AND pairing_hash = ?3 AND status = 'PENDING'`, `changes() == 1`, verifying SPKI if valid or refusing silently if corrupt).
  - **`ConfirmationStale`:** Live record changed since displayed in UI; roll back with zero mutation and request fresh explicit user confirmation.
  - **`TargetIdentityInvalid`:** Target identity or SPKI is corrupt/inconsistent; leave unchanged, fail closed, return target-specific error, and **never silently delete an unverified identity** (see §6.6).
  - **`DatabaseError`:** Full rollback; honest error; user may retry.

### 6.5 `REVOKE_PEER` (Explicit Single-Transaction Revocation)

Requires **explicit user confirmation naming the device and a non-empty revocation reason**.

- **Inside one `IMMEDIATE` transaction (`beginTransactionNonExclusive()`):**
  - Re-read target by `public_key_fingerprint`, verify canonical `device_id`, canonical NIST P-256 SPKI + recomputed `SHA-256(public_key_spki_der)`, and exact match against the user-confirmed UI snapshot.
  - Guarded update for `ACTIVE` or legacy `PENDING` target (retaining `pairing_hash`!):
    ```sql
    UPDATE trusted_peers
       SET status = 'REVOKED',
           revoked_at_epoch_ms = ?1,
           revoked_reason = ?2,
           capabilities_json = '{}'
     WHERE public_key_fingerprint = ?3
       AND device_id = ?4
       AND pairing_hash = ?5
       AND status != 'REVOKED';
    ```
    Require **`changes() == 1`**, commit, and only then report success.
- **Outcomes & mandatory UI copy:**
  - **`PeerRevoked`:** Target updated to `REVOKED`, capabilities cleared to `'{}'`, timestamp and reason persisted (`changes() == 1`), committed. UI: *"On this phone, [device] has been revoked and blocked."*
  - **`AlreadyRevoked`:** Target is already `REVOKED` (with valid verified identity/SPKI); **preserve original `revoked_at_epoch_ms` and `revoked_reason`** unchanged. UI: *"On this phone, [device] was already revoked; the existing revocation record was preserved."*
  - **`TargetAlreadyAbsent`:** No saved target exists. **Do NOT fabricate a tombstone and do NOT claim the device was revoked.** Mandatory UI copy:
    > **`"The device was NOT revoked because no saved record exists on this phone. It may pair again."`**
    *(Any permanent denylist for absent identities is a separate future design and is NOT added here.)*
  - **`ConfirmationStale`:** Live record changed since displayed in UI; roll back with zero mutation and request fresh explicit user confirmation.
  - **`TargetIdentityInvalid`:** Target identity or SPKI is corrupt/inconsistent; leave unchanged, fail closed, return target-specific error (see §6.6).
  - **`DatabaseError`:** Full rollback; honest error; user may retry.

### 6.6 Corrupt & Unrelated Records, Targeted Recovery Limitation & Crash Behavior

- **Exact-target verification only (no full-table blocking scan):** Do **not** scan every saved peer and block an otherwise valid operation on Peer A merely because an unrelated Peer B has unreadable SPKI data. Verify **only** the exact selected target.
- **Corrupt target handling:** Leave the corrupt record unchanged, fail closed, return target-specific **`TargetIdentityInvalid`**, and preserve all unrelated valid records and all `REVOKED` tombstones.
- **Targeted recovery limitation (honest boundary):** **Never recommend clearing all application data as a shortcut.** If the database cannot safely identify the affected target (e.g., broken primary key, unreadable SPKI bytes, or corrupted row metadata), automated targeted recovery is **not** promised; dedicated manual diagnostics or targeted record-repair UX remains out of scope and tracked under `U-5`.
- **Crash & SQLite recovery behavior:**

| Crash / Failure Point | Guaranteed SQLite Outcome | User / App Behavior |
| --- | --- | --- |
| **Before transaction begins** | No database change | Uncommitted user action is **not** guaranteed to survive; user may need to retry. |
| **During transaction, before commit** | Complete transaction rolls back | Zero partial mutation; peer record unchanged; honest error / retry on next run. |
| **During commit** | SQLite WAL recovers to a complete pre-transaction **or** post-transaction state — **never** a partial mutation | App observes either the untouched prior record or the fully committed result. |
| **After successful commit** | Operation is complete and durable | Survives process death and restart; `REVOKED` tombstones persist permanently. |

- **Startup behavior:**
  - Load and validate the trusted-device store metadata before enabling connections.
  - **Do NOT automatically reconnect** simply because an `ACTIVE` record remains in `trusted_peers`.
  - Every connection requires explicit user action (and full `RECONNECT-V2` verification, §7.3).
  - This single-transaction design intentionally does **not** claim to preserve uncommitted user intent across crashes.

### 6.7 Device-Specific Asymmetric Recovery (`CA-10`)

| Situation | State on This Phone (`A`) | State on Other Phone (`B`) | Required User Guidance |
| --- | --- | --- | --- |
| **`A` forgot `B`** | `B` deleted locally | `A` may still be saved as `ACTIVE` | *"On this phone (`A`), `B` was removed. On the other phone (`B`), open Saved Devices and tap Forget `A`."* |
| **`A` cancelled post-consent & `B` committed** | `B` deleted locally (or absent) | `A` saved as `ACTIVE` | Same explicit device-specific Forget reminder; `B` rejects reconnect (`0x06(0x0004)`). |
| **`A` crashed before Cancel/Forget/Revoke committed** | Prior record still on disk (uncommitted action lost) | Unchanged | *"If the app closed before completing, open Saved Devices on this phone and repeat Cancel/Forget/Revoke."* |
| **`B` is `REVOKED` on `A`** | `REVOKED` tombstone preserved | `A` may still appear `ACTIVE` | `A` rejects reconnect; user must open `B` and Forget `A` if desired. |

---

## 7. Rendezvous, Staged `RECONNECT-V2`, Privacy & RFC 9266 Lifetime

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C Summary (`CA-02`, `CA-03`, `CA-11`, `CA-15`)

| Flow | Protocol | Carrier | Discovery Metadata | Adv / TLS Server | Disc / TLS Client | Auth-Control |
| --- | --- | --- | --- | --- | --- | --- |
| **A. QR pairing** | `LKPR-PAIR-V1` (0 app data) | Conn 1 | `"LK1:" + hex(endpoint_tag)` (36 B) | QR Issuer | QR Scanner | `0x01`–`0x05` → DB → `0x07` |
| **B. Post-pair** | `LKPR-SESSION-V1` | Fresh Conn 1b | **`"LKB1:" + hex(flow_b_rendezvous_token)` (37 B, CSPRNG!)** | Flow A Issuer | Flow A Scanner | `0x11`–`0x14` → app ops → close |
| **C. Reconnect** | `LKPR-SESSION-V1` | Fresh Conn 2 | `"LINK-Rcv-" + random_8_hex` (17 B) | User: **Ready to Receive** | User: **Connect to [device]** | `0x11`–`0x14` → app ops → close |

### 7.2 Actor Serialization, ACK Drain, `0x06` & Terminal Precedence (`CA-05`)

Unchanged from Rev 3.3.4 (all callbacks & UI actions serialized; `0x07` `SUCCESS`/3 s drain; bounded `onDisconnected` drain ≤4 frames / 8 KB; precedence `REVOKED > FORGOTTEN > CANCELLED > ABORTED (0x06) > PROTOCOL_ERROR > TIMEOUT > DISCONNECTED > FLOW_A_COMPLETE`; `0x06` in every state).

### 7.3 Staged `RECONNECT-V2` & Corrected Responder SPKI Privacy (`CA-11`, `CA-16`, `F-08` OPEN)

Exact 4-message sequence (`0x11` 32 B nonce only → `0x12` `responder_spki_der` + `responder_nonce` + `resp_chal_sig` → Initiator verifies saved peer → `0x13` `original_pairing_hash` + `initiator_spki_der` + `initiator_cap_list` + `initiator_sig` → `0x14` `responder_cap_list` + `responder_confirm_sig`) unchanged from Rev 3.3.4.

> **Corrected Responder SPKI Privacy Assessment (`CA-16` — `F-08` stays OPEN):**
> - `responder_spki_der` is **public-key material** (not a private secret), **and its SHA-256 hash IS a stable pseudonymous device identifier and the exact basis for locally derived `device_id` (`"dev_" + 64 lowercase hex`)!**
> - Therefore, an unauthenticated nearby fake Initiator connecting during Flow C *Ready to Receive* **CAN correlate repeated appearances of the same Responder across time/locations** (though it does *not* automatically reveal real-world owner identity).
> - This is a **distinct privacy risk** from disclosing Initiator identity (which `RECONNECT-V2` protects!).
> - **v1 residual-risk assessment & mandatory mitigations:** Acceptable only as an **explicitly documented residual risk** when user-initiated with:
>   1. **Mandatory Ready-to-Receive privacy warning:** *"While waiting, a nearby device that connects can recognize this phone's anonymous LINK ID — do not leave Ready to Receive open in untrusted public spaces."*
>   2. **Short `60 s` advertising window**, auto-stop on timeout/connect/cancel.
>   3. **Bounded unauthenticated incoming attempts** (e.g., max **3** failed unauthenticated attempts / 60 s → auto-stop advertising; tentative under `U-6`).
> - **Future mitigation (NOT implemented, `U-5`):** Hiding Responder's SPKI prior to client auth requires a dedicated **Schema v2 pairwise `lookup_secret`** (derived via `HKDF-SHA-256` from a fresh CSPRNG secret exchanged inside encrypted Conn 1, stored per peer, rotated/erased on Forget/Revoke, allowing an HMAC probe in `0x11`).

### 7.4 Directional Send Restriction & 5-Point Local Authorization (`F-10`, `CA-14`)

Initiator sends zero app requests/data until `0x14` verified; Responder until `0x13` verified **and** `0x14` `sendBytes` succeeded. Every incoming app op passes all 5 local checks inside the peer's serial actor.

### 7.5 Flow B Rendezvous Lifecycle & Spoofing Analysis (`CA-02`, `CA-11`, `CA-15`, `CA-16`)

- **Flow B `flow_b_rendezvous_token` comparison (`CA-15`):**
  - *Selected (Option 1 — CSPRNG 128-bit token in `0x04`, bound in `0x04`/`0x05`):* Zero new `msg_type`, **zero secret derived from `T`**, zero persistent schema column, RAM-only 30 s window, single-use.
  - *Rejected Option 2 (separate new `0x08` message after `0x07`):* Extra round trip & state machine complexity.
  - *Deferred Option 3 (persistent Schema v2 pairwise `lookup_secret`):* Overkill for Flow B alone; evaluate if Flow C Responder SPKI hiding (`CA-16`) is required.
- **Expiration & erasure (`CA-15`):** Erased from RAM immediately upon Flow B completion (`0x14` / `0x13`+`0x14` send), terminal failure (`0x06`, max 3 failed candidates), user cancel, `30 s` window expiry, or process exit (never written to SQLite or logs; never valid for Flow C).
- **Malformed/copied token (`CA-15`):** Advertisements not matching exact 37-byte `"LKB1:" + 32 lowercase hex` are ignored. A visible `"LKB1:..."` token is **NOT authentication** and does **NOT prevent DoS** — fake copier fails `0x12` with zero Initiator disclosure, is denylisted for that attempt, and Scanner checks up to **max 3 distinct candidates** within 30 s.
- **Flow C 4-digit visual hint (`CA-16`):** UX candidate sorting **ONLY** — does **NOT** authenticate the Responder!

### 7.6 RFC 9266 §4.1 Compliant Connection Lifetime (`CA-03`)

One upper-layer protocol & at most one `tls-exporter` auth-mechanism instance per TLS conn (`LKPR-PAIR-V1` Conn 1 vs. `LKPR-SESSION-V1` Conn 1b/2). Re-authentication on an open TLS conn is forbidden.

---

## 8. Preserved Storage Protections & Identity-Key Auth Policy

Task 3.3B-2 invariants preserved (zero `INSERT OR REPLACE`; immutable `REVOKED` tombstones; 32 B `pairing_hash`; `noBackupFilesDir` + WAL + backup exclusions). `AndroidKeystoreDeviceIdentityProvider.kt` line `105` uses `.setUserAuthenticationRequired(false)` (`U-7` awaiting review).

---

## 9. Retry, Cooldown, Rate-Limiting Policy & Offline QR Library

### 9.1 Proposed Rate-Limiting Policy (`CHT-10`, `CHT-13`, `CA-16`, `U-6` Tentative)

Pairing pre-verification: **3** / **60 s** per endpoint → **30 s** cooldown (`0x06(0x0008)`); **10** / **60 s** global → **15 s** cool-off; max **1** concurrent slot; **10 s** pre-proof idle timeout. Malformed `0x03`, invalid `qr_tag`, and valid `qr_tag` + invalid `scanner_full_sig` do **NOT** burn QR or zero Issuer's `qr_secret`. Flow C *Ready to Receive*: **3** failed unauthenticated attempts / **60 s** → auto-stop advertising (`CA-16`, tentative). Post-Step-5/reconnect cooldown: 3 fails → 60 s → 120 s → 240 s → 480 s → **900 s max**.

### 9.2 Offline QR Library (`U-8`)

Prefer `CameraX + zxing-core` (offline, Play-Services-free; `CAMERA` on Scan click; immutable `String` caveat `F-12`). No dependency added.

---

## 10. Comprehensive Security Test Matrix *(ALL NEW TESTS ARE FUTURE / PLANNED — NONE EXECUTED)*

### 10.1 Automated JVM, Localhost & Cross-Platform Tests (Planned)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1–5 | No persisted `PENDING`; 3-gate SAS (`CA-09`); `insertActivePeer` conflicts & rollback (no `0x07`); `forgetActivePeer` (`ACTIVE` only) | **F-02 / F-03 / CA-09 / CHT-08 / CHT-12** | JVM + Emulator |
| 6 | **Single-transaction `CANCEL_PAIRING`, `FORGET_PEER` & `REVOKE_PEER` matrix (`CA-01`, `CA-06`, `CA-19`, `CA-28`, `CA-29`):** Cancel with matching `pairing_hash` (`AttemptRowRemoved`); Cancel with mismatched `pairing_hash` (`PairingAttemptMismatch`, row untouched, no auto-reconnect); Cancel with absent target (`TargetAlreadyAbsent`); Forget with valid confirmation (`PeerForgotten`, `ACTIVE` only); Forget with absent target (`TargetAlreadyAbsent`, no false `AlreadyCompleted`); Forget preserves `REVOKED` & leaves legacy `PENDING` untouched; Revoke `ACTIVE` target (`PeerRevoked`, caps cleared, `pairing_hash` retained); Revoke already-`REVOKED` target (`AlreadyRevoked`, original timestamp & reason preserved); Revoke absent target returns `TargetAlreadyAbsent` with exact truthful UI copy (*"NOT revoked because no saved record exists on this phone. It may pair again."* — no fabricated tombstone); repeated absent-target requests | **CA-01 / CA-06 / CA-10 / CA-19 / U-5** | JVM + Emulator |
| 7 | **Cryptographic SPKI, concurrency, corruption & crash matrix:** SPKI parse failure (`TargetIdentityInvalid`); SPKI fingerprint mismatch (`TargetIdentityInvalid`); `device_id` mismatch (`TargetIdentityInvalid`); stale UI confirmation (`ConfirmationStale`, zero mutation); DB exception before commit (full rollback); process crash before commit (no change, user retries); process restart after successful commit (durable, `REVOKED` persists); concurrent Cancel / Forget / Revoke serialization; SQLite busy / competing writer handling (`beginTransactionNonExclusive()` / `IMMEDIATE`); unrelated corrupt peer does **not** block a valid operation on another peer; corrupt target fails closed & stays unchanged; `REVOKED` tombstones survive unrelated operations; **no automatic reconnect before explicit user action** | **CA-06 / CA-28 / CA-29 / U-5** | JVM + Emulator |
| 8 | **Gate-before-DB ordering (`CA-06`, `CHT-07`):** closing in-memory gate + `sessionGeneration++` + hung in-flight network op does not block atomic DB commit; DB fail stays fail-closed; irreversible send caveat | **CA-06 / CHT-07** | JVM + Emulator |
| 9–10 | All 3 valid + 11 invalid `cap_list` vectors + all transcript vectors (incl. `SCHANNEL_LABEL`, `0x07`, **`CA-15` `FLOW_B_ADV` / `0x04` v2 / `0x05` v2**, **`RECONNECT-V2` `0x12`/`R_v2`/`0x13`/`0x14`**) | **CHT-09 / CA-07 / CA-11 / CA-15** | Shared KT/.NET |
| 11 | **Flow B `flow_b_rendezvous_token` (`CA-15`):** missing/wrong-length token in `0x04` rejected (`0x06(0x0003)`); tampered token breaks `0x04`/`0x05` sigs; non-exact `LKB1:` ignored; erased on completion/failure/cancel/30 s expiry; copied `LKB1:` fails `0x12` with zero Initiator leak | **CA-15 / CA-11** | JVM |
| 12 | **Responder privacy (`CA-16`):** Ready-to-Receive displays privacy warning, auto-stops after 60 s or 3 failed unauth attempts, 4-digit hint does not authenticate | **CA-16 / F-08** | JVM |
| 13–14 | **RFC 9846 §7.5 & RFC 9266 output; TLS 1.2 reject; no 0-RTT; resumption disabled; `exporter_secret` only; RFC 9266 §4.1 lifecycle** | **CHT-11 / CA-08 / CA-03** | Shared KT/.NET / Localhost |
| 15 | **Auth-control vs. app-data separation (`CA-14`):** `0x01`–`0x07`/`0x11`–`0x14` accepted pre-auth; early app-data rejected (`0x06(0x0003)`); Conn 1 rejects all app data | **CA-14** | JVM |
| 16 | **Staged `RECONNECT-V2` privacy (`CA-11` / `F-08`):** fake candidate gets only 32 B nonce (`0x11`); bounded 3-candidate retry; denylist | **CA-11 / F-08 / CA-02** | JVM |
| 17 | **Flow A `0x07` barrier:** fast/slow; missing/invalid/wrong-role/transcript/cb/duplicate/premature `0x07` | **CHT-12** | JVM + Emulator |
| 18 | **`LKBS` + `SSLEngine` strict drain-before-retry buffers (`CA-04`, `CA-12`, `CA-21`):** full **16,384 B TLS plaintext record**; `BUFFER_OVERFLOW` w/ `position() == 0` grows empty buffer once up to `32,768` B; `position() > 0` w/ decoder space drains completely to `position() == 0` before retry; **`position() > 0` w/ decoder full pauses `unwrap()` under backpressure (NO reallocation-and-retry while undrained plaintext remains!)**; partial `LKPR` frame drains into `lkprDecoderBuf` before retry; larger provider `applicationBufferSize` triggers empty-buffer grow up to `32,768` B; provider requirement `> 32,768` B fails closed; **repeated overflow despite `position() == 0 && remaining() >= requiredAppSize` fails closed (no retry loop)**; **zero lost or duplicated plaintext**; `BUFFER_UNDERFLOW`; `CLOSED`; split/coalesced `LKPR` & chunks; dup/gap/out-of-order `seq`; EOF | **CA-04 / CA-12 / CA-21** | JVM |
| 19 | **Drain & `0x06` ordering (`CA-05`):** last `0x07` drain (`SUCCESS`/3 s); race w/ `onDisconnected`; `0x06` in every state; wrong-`peerId` ignored | **CA-05 / F-09** | JVM |
| 20–27 | Relay models (`CHT-02`/`U-10`); DoS-safe QR (`CHT-13`/`CA-09`); device-specific copy (`CA-10`); send bans (`F-10`); directional caps; stale `T` abort; missing `channel_binding`; EC/uint32 fuzz; `U-7` auth gate | **Core / Prior findings** | JVM / Localhost / Shared |

### 10.2 Mandatory Physical-Device & Runtime Parity Tests (Planned — None Executed)

`P1`–`P12` unchanged from Rev 3.3.4 (incl. `P4` Android API 31–35 vs. `conscrypt-android:2.10.0` `getApplicationBufferSize()` & parity; `P5` Win 11/Server 2022+ Schannel `cbLabel = 25` parity; `P6` Flow A → Conn 1 close → Flow B `LKB1:` CSPRNG token & Flow C `LINK-Rcv-` w/ spoofing & Ready-to-Receive warning; `P12` API 26–28 36 B/37 B BLE fallback).

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard (Option A undocumented token vs. Option B RFC 9846 + RFC 9266 TLS 1.3 vs. Option C WebRTC/Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** 3-gate **80-bit SAS** UX & `CA-09` copied-QR copy.
- **`U-4`:** Low-S ECDSA normalization policy.
- **`U-5` (Hard Blocker for pairing implementation):** Approve `insertActivePeer`, the three independent single-transaction `IMMEDIATE` (`beginTransactionNonExclusive()`) operations (**`CANCEL_PAIRING`**, **`FORGET_PEER`**, **`REVOKE_PEER`**) directly on existing Schema v1 `trusted_peers`, cryptographic canonical SPKI + `SHA-256` verification inside each transaction, honest outcome wording (incl. `PairingAttemptMismatch`, `TargetAlreadyAbsent` w/ absent-Revoke UI, `AlreadyRevoked`, `ConfirmationStale`, `TargetIdentityInvalid`), targeted corrupt-record recovery limitation (never clear all app data), optional future absent-identity denylist, **`0x04`/`0x05` v2 `flow_b_rendezvous_token` (`CA-15`)**, optional future pairwise `lookup_secret` (`CA-16`), `0x07`, actor drain/precedence, and legacy `PENDING` discard UX.
- **`U-6`:** Ratify §9.1 rate limits (incl. Flow C *Ready to Receive* 3-fail auto-stop, `CA-16`), cooldowns, valid-`qr_tag`/invalid-sig policy (`CHT-13`), residual copied-QR risk (`CA-09`), and revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Offline QR library (`CameraX + zxing-core` vs. alt), `CAMERA` timing, `String` exposure handling.
- **`U-9` (Blocker for Windows channel-binding implementation):** `.NET` `dotnet/runtime#112529` (unreleased) + Win 11 / Server 2022+ Schannel `cbLabel = 25` RFC 9266 parity + D2D migration test.
- **`U-10` (Hard Gate before data features):** E2E encrypted data channel across Nearby, LAN, and Windows/remote transports.

---

## 12. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0–Rev 3.2 | 2026-12-28–29 | Antigravity | Audit, QR-only proposal, 98 B payload, `LKPR`, removed persisted `PENDING`, `Forget`/`Revoke`, Flows A/B/C, 80-bit SAS, `U-10`. |
| Revision 3.3–3.3.2 | 2026-12-29 | Antigravity | `F-01`–`F-13`, `CHT-01`–`CHT-13` (RFC 9846 §7.5, `0x07` barrier, DoS-safe QR, Python 3.15.0 vectors). |
| Revision 3.3.3 | 2026-12-30 | Antigravity | `CA-01`–`CA-10` (6 cancel points, rendezvous, RFC 9266 §4.1 lifecycle, `LKBS`, actor drain, durable-first Forget/Revoke, Schannel `cbLabel = 25`, §3.6 TLS config, `CA-09` copy, `CA-10` recovery). |
| Revision 3.3.4 | 2026-12-30 | Antigravity | `CA-11`–`CA-14` (`RECONNECT-V2` `0x11`–`0x14`, 3-buffer `SSLEngine` model, proposed `pending_trust_ops` journal, auth-control vs. app-data separation). |
| Revision 3.3.5 | 2026-12-30 | Antigravity | `CA-15`–`CA-17` + `CA-12` plaintext-preservation clarification (CSPRNG 128-bit `flow_b_rendezvous_token`, Responder SPKI privacy correction, 4 cancel states, TX 1 / atomic TX 2, `UNIQUE(public_key_fingerprint)`). |
| Revision 3.3.6 (Task 3.3G.3.6) | 2026-12-30 | Antigravity | Applied `CA-18`–`CA-20` (overflow rule superseded by `CA-21`; outcomes & worker revalidation extended by `CA-22`/`CA-23`). |
| Revision 3.3.7 (Task 3.3G.3.7) | 2026-12-30 | Antigravity | Applied `CA-21`–`CA-23` (`CA-22` schema `CHECK` fixed by `CA-24`; Path B & `CANCEL_PAIRING` TX 2 identity tuple hardened by `CA-25`). |
| Revision 3.3.8 (Task 3.3G.3.8) | 2026-12-30 | Antigravity | Applied `CA-24`–`CA-25` (`TargetIdentityMismatch` retry-loop gap resolved by `CA-26`). |
| Revision 3.3.9 (Task 3.3G.3.9) | 2026-12-30 | Antigravity | Applied `CA-26` (durable recovery snapshot persisted across TX 1→TX 2 crashes added by `CA-27`). |
| Revision 3.3.10 (Task 3.3G.3.10) | 2026-12-30 | Antigravity | Applied `CA-27` (Path B SPKI check added by `CA-28`; orphan-journal missing-target cleanup added by `CA-29`). |
| Revision 3.3.11 (Task 3.3G.3.11) | 2026-12-30 | Antigravity | Applied `CA-28`–`CA-29` (journal-specific Path B & orphan-journal cleanup superseded in Rev 3.3.12; SPKI verification & missing-target rules preserved). |
| **Revision 3.3.12 (Task 3.3G.3.12)** | **2026-12-30** | **Antigravity** | **Final Design Simplification:** removed the proposed Schema v2 journal architecture and all dependent snapshot, TX 1/TX 2, startup recovery worker, precedence, resolution-state, Path A/Path B, and orphan-cleanup machinery. Replaced with three independent single-transaction `BEGIN IMMEDIATE` (`SQLiteDatabase.beginTransactionNonExclusive()`) operations (**`CANCEL_PAIRING`**, **`FORGET_PEER`**, **`REVOKE_PEER`**) directly on existing Schema v1 `trusted_peers` with in-transaction canonical NIST P-256 SPKI + `SHA-256` verification, exact-target checks (no full-table scan blocking unrelated valid peers), honest crash/retry limitations, and truthful UI copy (incl. absent `REVOKE_PEER` message). Preserved `TrustedDeviceStore` v1, all non-journal findings, and all open blockers (`F-08`, `U-1`, `U-5`, `U-9`, `U-10`). **Final documentation freeze — status remains `PROPOSED — NOT YET SECURITY-APPROVED`.** |

> **Final Documentation Freeze (Revision 3.3.12):** This is the final planned consolidation before independent review by ChatGPT and Claude Account 1. Do not create routine micro-revisions or reintroduce unnecessary defensive journal machinery. Any remaining unresolved security concern is tracked under the open blockers above; no implementation is authorized.
