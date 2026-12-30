# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3.11, Revision 3.3.11)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE, JOURNAL & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3.11 (addresses ChatGPT independent review findings `CA-28`–`CA-29` on Revision 3.3.10; preserves `CA-01`–`CA-27`, `CHT-01`–`CHT-13`, and `F-01`–`F-13`)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. Reviews produced `CA-01`–`CA-10` (Rev 3.3.3), `CA-11`–`CA-14` (Rev 3.3.4), `CA-15`–`CA-17` (Rev 3.3.5), `CA-18`–`CA-20` (Rev 3.3.6), `CA-21`–`CA-23` (Rev 3.3.7), `CA-24`–`CA-25` (Rev 3.3.8), `CA-26` (Rev 3.3.9), `CA-27` (Rev 3.3.10), and `CA-28`–`CA-29` (Rev 3.3.11). **NO pairing, QR, reconnect, TLS, Forget, journal, migration, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `00838d681c78e03395310957d685579669d4879c` (28 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol (incl. `0x04` v2 `flow_b_rendezvous_token`, `0x07`, and `RECONNECT-V2` `0x11`–`0x14`), `LKBS` chunk adapter, TLS 1.3 transport / `SSLEngine` framing, `Payload.Type.STREAM`, Nearby `getRawAuthenticationToken()`, `LK1:` / `LKB1:` rendezvous advertising, `insertActivePeer`, `forgetActivePeer`, attempt-scoped cancel cleanup, proposed schema v2 `pending_trust_ops` journal, durable-first Forget/Revoke barrier, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.
> - **Open blockers & gates preserved:** **`F-08`** (open pending `CA-11`/`CA-16` approval), **`U-1`** (hard blocker), **`U-5`** (hard blocker for pairing implementation until commit, cancellation, journal/migration, storage, and revocation contracts are approved), **`U-9`** (blocker for Windows channel-binding implementation), and **`U-10`** (hard gate before file, screen, clipboard, or remote-control payloads).

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`00838d681c78e03395310957d685579669d4879c`):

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
| `getRawAuthenticationToken()`, `Payload.Type.STREAM`, `LKBS`, `insertActivePeer`, `forgetActivePeer`, `pending_trust_ops`, QR pairing (`LKPR`), `0x04` v2 token, `0x07`, `RECONNECT-V2` (`0x11`–`0x14`), TLS 1.3 transport, binary `cap_list`, E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-9`, `U-10`) |

---

## 2. Review Finding Resolution Matrices

### 2.1 Revision 3.3.11 Review Corrections (`CA-28`–`CA-29`, New)

| ID | Severity | Finding (Review of Rev 3.3.10) | Revision 3.3.11 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-28** | **Medium** | Path B Keep & Allow Reconnect (§6.4) validated database-column equality (`public_key_fingerprint`, `device_id`, `status`, `pairing_hash`) without parsing and cryptographically recomputing `SHA-256(trusted_peers.public_key_spki_der)` | Updated Path B to a strict 10-step `BEGIN IMMEDIATE` transaction that parses/validates canonical P-256 SPKI and verifies `lower(hex(SHA-256(public_key_spki_der))) == public_key_fingerprint` **before** refreshing `observed_pairing_hash` or deleting the `RESOLUTION_REQUIRED` marker. Any SPKI/digest/identity failure leaves `trusted_peers` untouched, retains the journal marker, atomically transitions to `IDENTITY_RESOLUTION_REQUIRED` (`changes() == 1`, rollback on failure), blocks Flow B/Flow C/caps, and withdraws Keep & Allow Reconnect. | §6.2, §6.4, §10.1, §11 / **Design completed — needs review (`U-5` Hard Blocker)** |
| **CA-29** | **Medium** | §6.3 TX 1 returned `TargetAlreadyAbsent` when `trusted_peers` had no row, leaving unclear whether an **existing** `IDENTITY_RESOLUTION_REQUIRED` journal row should be cleared — risking a permanent orphaned block | Split missing-target handling cleanly into **Case A** (fresh Forget/Revoke with no journal row → check conflicts, return `TargetAlreadyAbsent` without inserting journal or tombstone) and **Case B** (existing `IDENTITY_RESOLUTION_REQUIRED` journal row → check fingerprint, canonical `device_id`, and recomputed SPKI digest across candidate rows; if no matching/conflicting/unverifiable record exists, delete **only** the exact guarded journal row with `changes() == 1` and commit before reporting `TargetAlreadyAbsent`; if any conflict exists, retain `IDENTITY_RESOLUTION_REQUIRED` and return `TargetIdentityConflict`). | §6.2–§6.4, §10.1, §11 / **Design completed — needs review (`U-5` Hard Blocker)** |

### 2.2 Revision 3.3.10 Review Corrections (`CA-27`, Preserved)

| ID | Severity | Finding (Review of Rev 3.3.9) | Revision 3.3.10 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-27** | **Medium** | Rev 3.3.9 required Forget/Revoke recovery TX 2 to validate the `"user-confirmed target snapshot"`, but proposed Schema v2 `pending_trust_ops` had no durable columns to persist that snapshot across a crash between TX 1 and TX 2 | Added 5 structured durable snapshot columns (`recovery_snapshot_version`, `recovery_target_device_id`, `recovery_target_status`, `recovery_target_pairing_hash`, `recovery_target_spki_sha256`) with strict NULL-safe `CHECK` constraints (preserving canonical `device_id` and `CANCEL_PAIRING` `pairing_hash`). TX 1 recomputes `SHA-256(public_key_spki_der)`, verifies the displayed UI snapshot, and persists the snapshot atomically. TX 2 and startup recovery validate the snapshot + recomputed SPKI digest before any destructive op; missing/malformed/changed targets never mutate `trusted_peers` and atomically return to `IDENTITY_RESOLUTION_REQUIRED` (clearing snapshot). *(Extended by **`CA-29`** for missing-target orphan-journal cleanup.)* | §6.2–§6.4, §10.1, §11 / **Design completed — needs review (`U-5` Hard Blocker)** |

### 2.3 Revision 3.3.9 Review Corrections (`CA-26`, Preserved / Extended)

| ID | Severity | Finding (Review of Rev 3.3.8) | Revision 3.3.9 / 3.3.10 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-26** | **Medium** | `TargetIdentityMismatch` retained the journal row in `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS`, causing the Authoritative Startup Recovery Worker to repeatedly re-select and retry a non-retryable mismatch indefinitely | Selected dedicated **`state = 'IDENTITY_RESOLUTION_REQUIRED'`** (`resolution_code = NULL`, `observed_pairing_hash = NULL`). *(Extended by **`CA-27`** in Rev 3.3.10 with durable 5-column user-confirmed recovery snapshots so Forget/Revoke startup recovery never acts on an unconfirmed or changed target.)* | §6.2–§6.4, §10.1, §11 / **Extended by `CA-27` — needs review (`U-5` Hard Blocker)** |

### 2.4 Revision 3.3.8 Review Corrections (`CA-24`–`CA-25`, Preserved / Extended)

| ID | Severity | Finding (Review of Rev 3.3.7) | Revision 3.3.8 / 3.3.9 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-24** | **Medium** | Proposed `pending_trust_ops` `CHECK` constraint used `resolution_code IN ('DifferentPairingHashExists')` without `IS NOT NULL`; under SQLite NULL semantics, `RESOLUTION_REQUIRED` + `NULL` `resolution_code` evaluated to `NULL` and would be accepted | Updated constraint to explicitly require **`resolution_code IS NOT NULL AND resolution_code = 'DifferentPairingHashExists'`** (with `op_type = 'CANCEL_PAIRING'`, `observed_pairing_hash IS NOT NULL`, `length(observed_pairing_hash) = 32`) when `state = 'RESOLUTION_REQUIRED'`, and `resolution_code IS NULL` / `observed_pairing_hash IS NULL` otherwise (including the new `'IDENTITY_RESOLUTION_REQUIRED'` state added by `CA-26`). Audited **every** proposed `CHECK` / `NOT NULL` constraint in `pending_trust_ops`. | §6.2, §10.1, §11 / **Design completed — needs review (`U-5` Hard Blocker)** |
| **CA-25** | **Medium** | Path B Keep & Allow Reconnect did not explicitly compare `trusted_peers.device_id` against `pending_trust_ops.device_id`, and normal `CANCEL_PAIRING` TX 2 left unexpected `device_id` on an `ACTIVE` row unspecified | Required Path B's single `BEGIN IMMEDIATE` transaction to validate the **complete identity tuple** across both journal and `trusted_peers`. Added fail-closed **`ResolutionIdentityMismatch`** (Path B) and **`TargetIdentityMismatch`** (normal `CANCEL_PAIRING` TX 2). *(Extended by **`CA-26`** in Rev 3.3.9 to transition durably to `state = 'IDENTITY_RESOLUTION_REQUIRED'` so startup recovery never retries indefinitely.)* | §6.3–§6.4, §10.1, §11 / **Extended by `CA-26` — needs review (`U-5` Hard Blocker)** |

### 2.5 Revision 3.3.7 Review Corrections (`CA-21`–`CA-23`, Preserved / Extended)

| ID | Severity | Finding (Review of Rev 3.3.6) | Revision 3.3.7 / 3.3.8 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-21** | **Medium** | Conflicting `SSLEngine` `BUFFER_OVERFLOW` rules (§3.4 prohibited `unwrap()` while plaintext remained yet also described reallocating with preserved plaintext and retrying) | Selected **strict drain-before-retry** as the single unambiguous policy: preserve all produced plaintext, drain into `lkprDecoderBuf`, pause `unwrap()` if decoder is full, require `appScratchBuf.position() == 0` before any retry, clear/compact only when empty, and grow an **empty** buffer at most once per overflow up to `32,768` B if `requiredAppSize` does not fit. Removed the preserved-plaintext reallocation-and-retry exception. | §3.4, §10.1 / **Design completed — needs prototype validation** |
| **CA-22** | **Medium** | `DifferentPairingHashExists` deleted the `pending_trust_ops` journal row, so the blocking safety gate would not survive process restart | Extended proposed Schema v2 `pending_trust_ops` with **`state = 'RESOLUTION_REQUIRED'`**, constrained **`resolution_code`**, and **`observed_pairing_hash`** (32 B snapshot). *(Extended by **`CA-24`** `IS NOT NULL` `CHECK` fix and **`CA-25`** complete identity tuple validation in Rev 3.3.8.)* | §6.2–§6.4, §10.1 / **Extended by `CA-24`/`CA-25` — needs review (`U-5` Hard Blocker)** |
| **CA-23** | **Medium** | TX 2 revalidation handled `expectedOpType < persisted.op_type` but left the reverse mismatch (`expectedOpType > persisted.op_type`) and startup-worker contract underspecified | Specified bidirectional TX 2 worker revalidation: Normal/Retry Workers fail closed with **`ExpectedOperationNotPersisted(expectedOpType, persistedOpType)`** when `expectedOpType > persisted.op_type` (zero mutation, zero journal delete, journal retained), and fail closed with **`ResolutionRequired`** when `state = 'RESOLUTION_REQUIRED'`. Defined a separate **Authoritative Startup Recovery Worker** (no stale `expectedOpType`, `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` only). | §6.3, §10.1, §11 / **Design completed — needs review (`U-5` Hard Blocker)** |

### 2.6 Revision 3.3.6 Review Corrections (`CA-18`–`CA-20`, Preserved / Extended)

| ID | Severity | Finding (Review of Rev 3.3.5) | Revision 3.3.6 / 3.3.7 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-18** | **Medium** | `BUFFER_OVERFLOW` check `newBuf.remaining() > 0` did not guarantee capacity for the next complete TLS plaintext record | *(Superseded by **`CA-21`** in Rev 3.3.7.)* Replaced preserved-plaintext reallocation-and-retry exception with **strict drain-before-retry** (`position() == 0` required before retry; empty-buffer growth up to `32,768` B; max 1 reallocation per overflow; fail closed if `> 32,768` B or repeated overflow despite sufficient capacity). | §3.4, §10.1 / **Superseded by `CA-21` — needs prototype validation** |
| **CA-19** | **Medium** | Generic `CANCEL_COMPLETED` UI said `"[device] was removed"` even when a different-hash `ACTIVE` row remained or row was already absent | Split into **6 distinct terminal outcomes** (`AttemptRowRemoved`, `TargetAlreadyAbsent`, `DifferentPairingHashExists`, `TargetIsRevoked`, `TargetIsLegacyPending`, `DatabaseError`). *(Extended by **`CA-22`** in Rev 3.3.7 so `DifferentPairingHashExists` persists as `RESOLUTION_REQUIRED` across restarts.)* | §6.3–§6.5, §10.1 / **Extended by `CA-22` — needs review (`U-5` Hard Blocker)** |
| **CA-20** | **Medium** | Queued TX 2 worker holding stale in-memory `op_type` (e.g., `FORGET_PEER`) could execute after TX 1 upgraded the peer's journal row to `REVOKE_PEER` | Selected **Option B (Transaction-time journal revalidation inside TX 2's `BEGIN IMMEDIATE`)** with `WHERE op_id = ?1 AND op_type = ?2`. *(Extended by **`CA-23`** in Rev 3.3.7 with reverse-mismatch `ExpectedOperationNotPersisted` and separate Authoritative Startup Recovery Worker.)* | §6.2–§6.3, §10.1 / **Extended by `CA-23` — needs review (`U-5` Hard Blocker)** |

### 2.7 Revision 3.3.5 Review Corrections (`CA-15`–`CA-17` + `CA-12` Clarification, Preserved)

| ID | Severity | Finding (Review of Rev 3.3.4) | Revision 3.3.5 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-15** | **Medium** | `LKB1:` + `hex(rendezvous_tag_b)` used `HMAC-SHA-256(T, ...)` without a valid secret key and lacked complete derivation rules | Replaced `HMAC-SHA-256(T, ...)` with **CSPRNG 128-bit one-time `flow_b_rendezvous_token`** generated by Flow A's Issuer after Step 5, delivered in encrypted **`0x04 PAIR_ISSUER_PROOF`**, and bound into both **`issuer_full_sig_input_v2`** and **`consent_sig_input_v2`** (no new `msg_type`; no secret derived from `T`; RAM-only 30 s single-use). Compared alternatives, specified missing/malformed/copy handling, and embedded Python 3.15.0 golden vectors. | §4.5–§4.6, §5.2, §7.5, §10.1 / **Design completed — needs review** |
| **CA-16** | **Medium** | Rev 3.3.4 said disclosing `responder_spki_der` in `0x12` revealed `"not any peer ID"` — misleading because its SHA-256 **is** the pseudonymous device ID | Corrected terminology explicitly: `responder_spki_der` is public-key material whose SHA-256 is a **stable pseudonymous device identifier** (`device_id`), allowing nearby correlation of *Ready to Receive* appearances (without automatically revealing real-world identity). Evaluated v1 residual risk + mandatory **Ready-to-Receive privacy warning**, 60 s window, bounded attempts (3 failed/60 s → auto-stop), and deferred Schema v2 pairwise `lookup_secret` alternative. | §7.3, §7.5, §11 / **Documented residual risk — needs review (`F-08` stays OPEN)** |
| **CA-17** | **Medium** | Cancellation lifecycle conflated actor receipt with durable `pending_trust_ops` intent acceptance; separate transaction boundaries & per-peer dedup unspecified | Split into **4 explicit states** (`CANCEL_REQUESTED_UI` → `CANCEL_PENDING_PERSISTENCE` → `CANCEL_DURABLY_ACCEPTED` → `CANCEL_COMPLETED`) with honest UI copy at each stage. Specified **exact TX 1 (intent INSERT/upgrade) and atomic TX 2 (target-row op + journal delete)** for `CANCEL_PAIRING`, `FORGET_PEER`, and `REVOKE_PEER`, added **`UNIQUE (public_key_fingerprint)`** with precedence `REVOKE_PEER > FORGET_PEER > CANCEL_PAIRING`, missing/`REVOKED`/duplicate handling, and complete crash/restart matrix. | §6.2–§6.5, §10.1 / **Design completed — needs review & migration approval (`U-5` Hard Blocker)** |
| **CA-12 (clarification)** | **Medium** | `BUFFER_OVERFLOW` grow-once did not explicitly state how already-produced plaintext in `appScratchBuf` is preserved | Explicitly mandated draining/copying `[0, appScratchBuf.position())` before replacing `appScratchBuf` (never discard buffered plaintext!) per Oracle `SSLEngine` guidance, keeping all existing ceilings & fail-closed checks. | §3.4, §10.1 / **Design completed — needs prototype validation** |

### 2.8 Revision 3.3.4 Review Corrections (`CA-11`–`CA-14`, Preserved)

| ID | Severity | Finding (Review of Rev 3.3.3) | Revision 3.3.4 / 3.3.5 Disposition | Section / Status |
| --- | --- | --- | --- | --- |
| **CA-11** | **Medium** | `0x11` leaked static IDs / `pairing_hash` to fake Nearby candidates (`F-08`) | Staged Responder-first `RECONNECT-V2` (`0x11` 32 B nonce only → `0x12` Responder proof → Initiator verifies → `0x13` → `0x14`). Responder SPKI privacy wording corrected in Rev 3.3.5 (`CA-16`). | §7.3, §7.5 / **Needs review (`F-08` stays OPEN)** |
| **CA-12** | **Medium** | 4,096 B max decrypted `LKPR` buffer too small for 16,384 B TLS plaintext record | 3-buffer model (`netInBuf` / `appScratchBuf` cap 32,768 B / `lkprDecoderBuf` 4,096 B) + status handling + Rev 3.3.5 plaintext-preservation rule. | §3.4 / **Needs review & prototype validation** |
| **CA-13** | **Medium** | In-memory fail-closed gate does not survive process death | Proposed Schema v2 `pending_trust_ops` journal; TX 1 / TX 2 & UI states tightened in Rev 3.3.5 (`CA-17`). | §6.2–§6.5 / **Needs review (`U-5` Hard Blocker)** |
| **CA-14** | **Low/Medium** | Contradictory `"Zero application-level LKPR messages"` wording in §3.6 | Explicit auth-control (`0x01`–`0x07`, `0x11`–`0x14`) vs. prohibited pre-auth app-data separation. | §3.6, §4.5, §7.4 / **Needs review** |

### 2.9 Earlier Audit Matrices (`CA-01`–`CA-10`, `CHT-01`–`CHT-13`, `F-01`–`F-13`, Preserved)

| Matrix | Summary of Preserved Dispositions | Open / Blocked Items |
| --- | --- | --- |
| **`CA-01`–`CA-10`** | `CA-01`: 6 cancel points + attempt-scoped cleanup (`CA-13`/`CA-17`). `CA-02`: Flows A/B/C rendezvous (`CA-15`). `CA-03`: RFC 9266 §4.1 `LKPR-PAIR-V1`/`LKPR-SESSION-V1`. `CA-04`: `LKBS` adapter (`CA-12`). `CA-05`: actor drain & precedence. `CA-06`: durable-first Forget/Revoke (`CA-13`/`CA-17`). `CA-07`: Schannel `cbLabel = 25`. `CA-08`: §3.6 TLS config (`CA-14`). `CA-09`: copied-QR residual DoS copy. `CA-10`: device-specific recovery prompts. | `U-1`, `U-5`, `U-6`, `U-9` |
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
- **Step 9:** `COMMITTING_A` (`insertActivePeer`, backed by `pending_trust_ops` journal on cancel, §6.4) → `0x07` → `AWAIT_PEER_COMMIT_ACK` → `FLOW_A_COMPLETE` → drain `0x07` → `close_notify` → `EOF_CLOSE` → disconnect Conn 1 → enter Flow B (§7.5).

---

## 6. Storage Contracts, Cancellation States & Exact Journal Transactions (`CA-13`, `CA-17`)

**`PROPOSED — NOT YET IMPLEMENTED`** *(`U-5` **HARD BLOCKER**! Existing schema v1 has `local_device_identity` and `trusted_peers` only; **`pending_trust_ops` is a proposed Schema v2 migration — NOT implemented!**)*

### 6.1 `insertActivePeer` (`CHT-08`)

Single-writer off-main-thread executor (`BEGIN IMMEDIATE`; note existing `SqliteTrustedDeviceStore.kt` uses `db.beginTransaction()` inside `synchronized(writeLock)`). Validate canonical P-256 SPKI, derive `fp` and `device_id = "dev_" + fp` locally, require 32 B `pairing_hash`, local-only `capabilities_json` (`'{}'` or `'{"ping_pong":true}'`). Check both `public_key_fingerprint` and `device_id`; mismatch → roll back + `DatabaseError`; existing `ACTIVE`/`REVOKED`/`PENDING` → typed conflict; else `INSERT OR IGNORE ... 'ACTIVE'`, require `changes() == 1`. Zero `INSERT OR REPLACE`.

### 6.2 Proposed Durable Journal (`pending_trust_ops` — Schema v2 Proposal, `CA-13`, `CA-17`, `CA-22`, `CA-24`, `CA-26`, `CA-27`, `CA-28`, `CA-29`)

```sql
-- PROPOSED SCHEMA v2 ONLY — NOT IMPLEMENTED, NO MIGRATION CREATED (`U-5`)
-- UNIQUE(public_key_fingerprint) guarantees at most ONE pending journal / resolution row per peer!
CREATE TABLE pending_trust_ops (
    op_id                        TEXT PRIMARY KEY NOT NULL,
    op_type                      TEXT NOT NULL CHECK (op_type IN ('CANCEL_PAIRING', 'FORGET_PEER', 'REVOKE_PEER')),
    public_key_fingerprint       TEXT NOT NULL UNIQUE CHECK (length(public_key_fingerprint) = 64 AND public_key_fingerprint NOT GLOB '*[^0-9a-f]*'),
    device_id                    TEXT NOT NULL CHECK (device_id = 'dev_' || public_key_fingerprint), -- canonical; NEVER overwritten with inconsistent stored device_id!
    pairing_hash                 BLOB,              -- exact 32 B required for CANCEL_PAIRING attempt; NULL allowed for FORGET/REVOKE
    revoked_reason               TEXT,              -- required for REVOKE_PEER
    requested_at_epoch_ms        INTEGER NOT NULL CHECK (requested_at_epoch_ms >= 0),
    state                        TEXT NOT NULL CHECK (state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS', 'RESOLUTION_REQUIRED', 'IDENTITY_RESOLUTION_REQUIRED')),
    resolution_code              TEXT,              -- non-NULL iff state = 'RESOLUTION_REQUIRED' (`CA-22`, `CA-24`)
    observed_pairing_hash        BLOB,              -- exact 32 B snapshot of conflicting ACTIVE row iff RESOLUTION_REQUIRED (`CA-22`)
    -- Durable user-confirmed recovery snapshot (`CA-27`); required iff op_type IN ('FORGET_PEER','REVOKE_PEER') AND state IN ('PENDING_CLEANUP','CLEANUP_IN_PROGRESS')
    recovery_snapshot_version    INTEGER,           -- value 1 when present; NULL otherwise
    recovery_target_device_id    TEXT,              -- exact stored trusted_peers.device_id confirmed by user (may differ from canonical device_id!)
    recovery_target_status       TEXT,              -- exact stored trusted_peers.status confirmed by user ('PENDING'|'ACTIVE'|'REVOKED')
    recovery_target_pairing_hash BLOB,              -- exact 32 B stored trusted_peers.pairing_hash confirmed by user
    recovery_target_spki_sha256  BLOB,              -- exact 32 B SHA-256 recomputed from stored trusted_peers.public_key_spki_der
    CHECK (op_type != 'CANCEL_PAIRING' OR (pairing_hash IS NOT NULL AND length(pairing_hash) = 32)),
    CHECK (op_type != 'REVOKE_PEER' OR revoked_reason IS NOT NULL),
    CHECK ((state = 'RESOLUTION_REQUIRED'
            AND op_type = 'CANCEL_PAIRING'
            AND resolution_code IS NOT NULL
            AND resolution_code = 'DifferentPairingHashExists')
           OR (state != 'RESOLUTION_REQUIRED'
               AND resolution_code IS NULL)),
    CHECK ((state = 'RESOLUTION_REQUIRED' AND observed_pairing_hash IS NOT NULL AND length(observed_pairing_hash) = 32)
           OR (state != 'RESOLUTION_REQUIRED' AND observed_pairing_hash IS NULL)),
    CHECK ((op_type IN ('FORGET_PEER', 'REVOKE_PEER')
            AND state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS')
            AND recovery_snapshot_version IS NOT NULL AND recovery_snapshot_version = 1
            AND recovery_target_device_id IS NOT NULL AND length(recovery_target_device_id) > 0
            AND recovery_target_status IS NOT NULL AND recovery_target_status IN ('PENDING', 'ACTIVE', 'REVOKED')
            AND recovery_target_pairing_hash IS NOT NULL AND length(recovery_target_pairing_hash) = 32
            AND recovery_target_spki_sha256 IS NOT NULL AND length(recovery_target_spki_sha256) = 32
            AND lower(hex(recovery_target_spki_sha256)) = public_key_fingerprint)
           OR (NOT (op_type IN ('FORGET_PEER', 'REVOKE_PEER')
                    AND state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS'))
               AND recovery_snapshot_version IS NULL
               AND recovery_target_device_id IS NULL
               AND recovery_target_status IS NULL
               AND recovery_target_pairing_hash IS NULL
               AND recovery_target_spki_sha256 IS NULL))
);
```
- **Why 5 structured durable recovery snapshot columns (`CA-27`):**
  - Captures the exact `trusted_peers` security-relevant target record confirmed by the user (`recovery_target_device_id`, `recovery_target_status`, `recovery_target_pairing_hash`, `recovery_target_spki_sha256`) plus explicit `recovery_snapshot_version = 1` — surviving crashes between TX 1 and TX 2 without relying on in-memory UI state.
  - **No column overloading:** `pending_trust_ops.device_id` remains the canonical `'dev_' || public_key_fingerprint`; `pending_trust_ops.pairing_hash` remains strictly the original `CANCEL_PAIRING` attempt hash.
  - **Clearable ONLY on explicit transitions:** The 5 `recovery_*` columns may be cleared strictly by (1) atomic journal deletion at valid terminal TX 2 completion, or (2) atomic transition back to `state = 'IDENTITY_RESOLUTION_REQUIRED'` when validation fails / target changes.
  - **Honest cryptographic boundary (`CA-27`, `CA-28`):** Neither `TrustedDeviceSchema.kt` (`trusted_peers`) nor proposed `pending_trust_ops` enforces a SQL cryptographic link between `public_key_spki_der` and `public_key_fingerprint`. SQL `CHECK` enforces lengths, non-NULLness, enum values, and hex equivalence `lower(hex(recovery_target_spki_sha256)) = public_key_fingerprint` **only**. Application code MUST parse/validate the canonical P-256 SPKI and recompute `SHA-256(trusted_peers.public_key_spki_der)` in **TX 1, TX 2, startup recovery, AND Path B Keep & Allow Reconnect (`CA-28`)** — and in `CA-29` conflict checks where applicable.
  - **Orphan-journal clearing (`CA-29`):** An existing `IDENTITY_RESOLUTION_REQUIRED` row whose target record is genuinely absent (no matching row by fingerprint, canonical `device_id`, or recomputed SPKI digest) is cleared atomically by its exact guarded `DELETE` (`changes() == 1`) during explicit Forget/Revoke recovery (§6.3 / §6.4); it is **never** cleared while any conflicting or unverifiable record remains.
- **Why dedicated `IDENTITY_RESOLUTION_REQUIRED` instead of overloading `RESOLUTION_REQUIRED` (`CA-26`):**
  - **Structural separation:** `RESOLUTION_REQUIRED` handles `DifferentPairingHashExists` (valid identity tuple; Path A Forget or Path B Keep & Allow Reconnect allowed). `IDENTITY_RESOLUTION_REQUIRED` handles `TargetIdentityMismatch` / `ResolutionIdentityMismatch` / snapshot-validation failures (**NO** Keep & Allow Reconnect; explicit Forget or Revoke only).
  - **Zero `CA-24` weakening:** Keeps `resolution_code IS NOT NULL AND resolution_code = 'DifferentPairingHashExists'` and 32 B `observed_pairing_hash IS NOT NULL` strictly intact for `RESOLUTION_REQUIRED`, while `IDENTITY_RESOLUTION_REQUIRED` enforces `resolution_code IS NULL`, `observed_pairing_hash IS NULL`, and all 5 `recovery_*` columns `NULL`.
  - **Applicable across `op_type`:** Any TX 2 (`CANCEL_PAIRING`, `FORGET_PEER`, or `REVOKE_PEER`) hitting an unsafe identity or snapshot mismatch can transition atomically to `IDENTITY_RESOLUTION_REQUIRED` without violating `CHECK` constraints or re-entering a startup retry loop.
  - **SQL-level Path B guard:** Path B requires `state = 'RESOLUTION_REQUIRED' AND resolution_code = 'DifferentPairingHashExists'`, making it structurally impossible for an `IDENTITY_RESOLUTION_REQUIRED` row to match Path B's deletion query.
- **SQLite `CHECK` NULL-semantics audit (`CA-24`, re-verified with `CA-26` and `CA-27`):** SQLite treats a `CHECK` expression evaluating to `NULL` as **passing** (only `FALSE` / `0` rejects). Every constraint in `pending_trust_ops` was audited:
  - `op_id`, `op_type`, `public_key_fingerprint`, `device_id`, `requested_at_epoch_ms`, and `state` carry explicit `NOT NULL`, so their column `CHECK` predicates cannot evaluate to `NULL`.
  - `pairing_hash` (for `CANCEL_PAIRING`), `revoked_reason` (for `REVOKE_PEER`), `observed_pairing_hash` (for `RESOLUTION_REQUIRED`), and **all 5 `recovery_*` columns** (for retryable `FORGET_PEER`/`REVOKE_PEER`) carry explicit `IS NOT NULL` guards before any equality, `IN`, `length`, or `hex` comparison. *(Non-NULL empty-string checks on `revoked_reason` and `typeof(...)` storage-class checks for `BLOB`/`INTEGER` remain application-layer checks or optional future hardening — not claimed enforced by SQL above.)*
  - **`resolution_code` (`CA-24` fix):** Explicitly requires `resolution_code IS NOT NULL AND resolution_code = 'DifferentPairingHashExists'` when `state = 'RESOLUTION_REQUIRED'`, and `resolution_code IS NULL` + `observed_pairing_hash IS NULL` for **all** other states (`PENDING_CLEANUP`, `CLEANUP_IN_PROGRESS`, `IDENTITY_RESOLUTION_REQUIRED`). Allowed `op_type` values remain unchanged.
- **Single-row precedence per peer (`CA-17`, `CA-22`, `CA-26`, `CA-27`):** `REVOKE_PEER` > `FORGET_PEER` > `CANCEL_PAIRING`.
  - Same `op_type` requested again while `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` → idempotent reuse/retry of existing row (never duplicates; does **not** overwrite a valid snapshot with an unverified one!).
  - Same/lower `CANCEL_PAIRING` requested while `state IN ('RESOLUTION_REQUIRED', 'IDENTITY_RESOLUTION_REQUIRED')` → keep existing blocked row untouched (do **not** silently clear, downgrade, or overwrite).
  - Higher-precedence op (`FORGET_PEER` or `REVOKE_PEER`) arrives while lower-precedence row exists (including **`RESOLUTION_REQUIRED`** or **`IDENTITY_RESOLUTION_REQUIRED`** `CANCEL_PAIRING`, or **`IDENTITY_RESOLUTION_REQUIRED`** `FORGET_PEER` upgraded to `REVOKE_PEER`) → TX 1 **must first verify the `trusted_peers` SPKI digest and match the user-displayed UI snapshot** (`CA-27`), then atomically upgrade in-place inside `BEGIN IMMEDIATE`, setting `state = 'PENDING_CLEANUP'`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, and persisting all 5 verified `recovery_*` columns.
  - Explicit user-confirmed retry of the *same* `FORGET_PEER` or `REVOKE_PEER` while `state = 'IDENTITY_RESOLUTION_REQUIRED'` → TX 1 verifies SPKI digest + displayed UI snapshot, then transitions `state = 'PENDING_CLEANUP'` with the fresh 5-column snapshot **only after fresh explicit user confirmation** (never automatically on startup!).
  - Lower-precedence op arrives while `REVOKE_PEER` row exists → reject (`OperationBlocked`).
- **Startup recovery gate (runs BEFORE any Nearby/Flow B/Flow C! `CA-22`, `CA-23`, `CA-26`, `CA-27`):**
  - **Step 1 — Blocking check (ALL rows):** `SELECT * FROM pending_trust_ops ORDER BY requested_at_epoch_ms ASC`. Any row found **immediately fails closed** for that peer (zero caps; Nearby, Flow B, and Flow C blocked).
  - **Step 2 — Retryable cleanup dispatch ONLY:** `SELECT op_id FROM pending_trust_ops WHERE state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS') ORDER BY requested_at_epoch_ms ASC` → dispatch the separate **Authoritative Startup Recovery Worker** (§6.3). For `FORGET_PEER`/`REVOKE_PEER`, the worker **may execute destructively ONLY when all 5 durable `recovery_*` snapshot columns are present, valid, and match the live `trusted_peers` row including recomputed `SHA-256(public_key_spki_der)`** — otherwise it MUST NOT delete/revoke and MUST transition back to `IDENTITY_RESOLUTION_REQUIRED` clearing the snapshot!
  - **Step 3 — Non-retrying durable blocked states (NEVER auto-retried!):**
    - **`state = 'RESOLUTION_REQUIRED'`:** surface persistent blocking UI requiring explicit user decision (**Path A: Forget** or **Path B: Keep & Allow Reconnect**, §6.4). Do **NOT** auto-retry `CANCEL_PAIRING` or delete the marker.
    - **`state = 'IDENTITY_RESOLUTION_REQUIRED'`:** surface persistent blocking UI explaining that this phone's saved identity record is inconsistent and requiring explicit user decision (**Forget inconsistent saved device** or **Revoke inconsistent saved device**, §6.4). **Do NOT auto-retry, do NOT silently repair, do NOT offer Keep & Allow Reconnect, and keep Nearby/Flow B/Flow C and all peer capabilities blocked across repeated restarts.**

### 6.3 Exact Separate Transaction Boundaries, Bidirectional TX 2 Revalidation & Startup Worker (`CA-06`, `CA-13`, `CA-17`, `CA-19`, `CA-20`, `CA-22`, `CA-23`, `CA-25`, `CA-26`, `CA-27`, `CA-29`)

> **Atomicity rule (explicit!):** **TX 1** (intent INSERT/upgrade) and **TX 2** (revalidation + target-row operation + journal DELETE or `RESOLUTION_REQUIRED` transition) are **TWO SEPARATE SQLite transactions** — **never** claim atomicity across TX 1 and TX 2. **Inside TX 2 itself**, revalidation, the `trusted_peers` change, **and** `DELETE FROM pending_trust_ops WHERE op_id = ?1 AND op_type = ?2` (or durable `UPDATE ... SET state = 'RESOLUTION_REQUIRED'`) execute in **one single atomic `BEGIN IMMEDIATE` transaction** (all commit or all roll back!). **Durable completion is reported ONLY after TX 2 commits.**

**Preventing stale or mismatched execution (`CA-20`, `CA-23`):**
- *Option A (strict end-to-end TX 1→TX 2 actor serialization):* Rejected as the sole guard because crashes, retries, and startup recovery break in-memory queue assumptions.
- **Option B — Bidirectional transaction-time journal revalidation inside TX 2's `BEGIN IMMEDIATE` (SELECTED; paired with single-writer DB executor):**
  Two distinct worker entry points exist:
  1. **Normal / Retry Operation Worker (`expectedOpType` supplied by caller):** Re-reads `SELECT op_id, op_type, state, public_key_fingerprint, device_id, pairing_hash, revoked_reason, resolution_code, observed_pairing_hash, recovery_snapshot_version, recovery_target_device_id, recovery_target_status, recovery_target_pairing_hash, recovery_target_spki_sha256 FROM pending_trust_ops WHERE op_id = ?1 LIMIT 1` and evaluates strictly:

| Persisted Journal State vs. Worker `expectedOpType` | Required TX 2 Outcome (`CA-20`, `CA-23`) | `trusted_peers` / Journal Effect |
| --- | --- | --- |
| **No row for `op_id`** | **`AlreadyCompleted`** | Zero mutation, zero delete. |
| **`state = 'RESOLUTION_REQUIRED'`** | **`ResolutionRequired(resolution_code)`** | **Fail closed.** Zero mutation, zero delete (resolved only via explicit Path A / Path B §6.4 or TX 1 upgrade to `FORGET_PEER`/`REVOKE_PEER`). |
| **`state = 'IDENTITY_RESOLUTION_REQUIRED'`** | **`IdentityResolutionRequired`** | **Fail closed (`CA-26`).** Zero mutation, zero delete, **no automatic retry** (resolved only via explicit user-confirmed Forget or Revoke §6.4; **NO** Keep & Allow Reconnect). |
| **`expectedOpType < persisted.op_type`** (stale lower-priority worker, e.g., queued `FORGET_PEER` sees `REVOKE_PEER`) | **`SupersededByHigherPriorityOp(persisted.op_type)`** | **Fail closed.** Zero mutation, **zero delete**; higher-priority persisted op remains intact for its worker / startup recovery. |
| **`expectedOpType > persisted.op_type`** (reverse mismatch, e.g., `REVOKE_PEER` worker sees `FORGET_PEER` or `CANCEL_PAIRING`) | **`ExpectedOperationNotPersisted(expectedOpType, persisted.op_type)`** | **Fail closed.** Zero mutation, **zero delete**, journal row retained! Caller must **never** run the weaker persisted op or delete the journal row under the stronger expectation — must re-run/verify TX 1 or surface error. |
| **`expectedOpType == persisted.op_type`** AND `state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS')` | Execute persisted `op_type` (table below) | Target mutation + `DELETE FROM pending_trust_ops WHERE op_id = ?1 AND op_type = ?2` (require `changes() == 1`), **except** `DifferentPairingHashExists` (`RESOLUTION_REQUIRED`, `CA-22`) and `TargetIdentityMismatch` (`IDENTITY_RESOLUTION_REQUIRED`, `CA-26`), which **retain** the row durably. |

  2. **Authoritative Startup Recovery Worker (`CA-23`, `CA-26`, `CA-27`, NO caller `expectedOpType`):**
     - Selects **strictly** `SELECT op_id FROM pending_trust_ops WHERE state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS') ORDER BY requested_at_epoch_ms ASC` (**never** selects or auto-retries `state = 'RESOLUTION_REQUIRED'` or `state = 'IDENTITY_RESOLUTION_REQUIRED'`).
     - Still opens TX 2 `BEGIN IMMEDIATE`, re-reads the complete row (incl. all 5 `recovery_*` snapshot columns) by `op_id`, re-checks `state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS')` (if row disappeared → `AlreadyCompleted`; if `RESOLUTION_REQUIRED` → `ResolutionRequired`; if `IDENTITY_RESOLUTION_REQUIRED` → `IdentityResolutionRequired`; all zero mutation/delete).
     - **Durable snapshot gate (`CA-27`):** For `FORGET_PEER` and `REVOKE_PEER`, startup recovery **may execute destructively ONLY when all 5 durable `recovery_*` columns are present, valid (`version == 1`, valid enum/lengths, `lower(hex(recovery_target_spki_sha256)) == public_key_fingerprint`), and match the live `trusted_peers` row including recomputed `SHA-256(public_key_spki_der)`.** It must **never** reconstruct confirmation from current DB values alone. If the snapshot is absent, malformed, or inconsistent, TX 2 MUST leave `trusted_peers` untouched and atomically transition to `state = 'IDENTITY_RESOLUTION_REQUIRED'` clearing the snapshot (`changes() == 1`; rollback on failure) for explicit user resolution.

**TX 1 — Intent INSERT / Precedence Upgrade, Durable Snapshot Capture & Missing-Target Handling (`BEGIN IMMEDIATE`, `CA-27`, `CA-29`):**
1. **For `FORGET_PEER` / `REVOKE_PEER` (incl. recovery from `IDENTITY_RESOLUTION_REQUIRED`):**
   - Display current saved record (and any identity discrepancy) to the user and obtain explicit confirmation for the named operation (Forget or Revoke).
   - Inside `BEGIN IMMEDIATE`, re-read any existing `pending_trust_ops` row (`op_id`, `op_type`, `public_key_fingerprint`, `device_id`, `state`), verifying `journal.device_id == 'dev_' || journal.public_key_fingerprint` if present. Then re-read `trusted_peers` by `public_key_fingerprint`.
   - **If `trusted_peers` has NO row for `public_key_fingerprint` (`CA-29` — split Case A vs. Case B!):**
     - First check for any identity conflict: (i) `SELECT ... FROM trusted_peers WHERE device_id = ?1` using canonical `'dev_' || public_key_fingerprint`, **and** (ii) recompute `SHA-256(public_key_spki_der)` across candidate/stored `trusted_peers` rows where applicable *(note: bounded local peer table; if any row's SPKI cannot be parsed/verified or hashes to `public_key_fingerprint`, treat as conflict!)*.
     - **If ANY conflicting or unverifiable row exists:** **fail closed** → do **NOT** clear or delete any journal row, do **NOT** mutate `trusted_peers`, retain `state = 'IDENTITY_RESOLUTION_REQUIRED'` if present, and return **`TargetIdentityConflict`** (manual recovery required; never auto-clear an ambiguous conflict!).
     - **Case A — Fresh request (NO existing journal row) and NO conflict:** return **`TargetAlreadyAbsent`** immediately without inserting any journal row, creating a tombstone, or claiming a saved record was deleted.
     - **Case B — Existing `IDENTITY_RESOLUTION_REQUIRED` journal row and NO conflict:** execute the guarded terminal cleanup inside this `BEGIN IMMEDIATE` transaction:
       ```sql
       DELETE FROM pending_trust_ops
        WHERE op_id = ?1
          AND op_type = ?2
          AND public_key_fingerprint = ?3
          AND device_id = ?4
          AND state = 'IDENTITY_RESOLUTION_REQUIRED';
       ```
       Require **`changes() == 1`** (else roll back completely and return `DatabaseError`). **`COMMIT` before reporting `TargetAlreadyAbsent`.** Do **NOT** create a tombstone or claim a saved record was deleted. *(If no row exists on a repeated tap after commit, return **`AlreadyCompleted`** idempotently.)*
     - *(Existing `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` row with no target row falls through to TX 2 `TargetAlreadyAbsent`; existing `RESOLUTION_REQUIRED` row with missing target escalates to `IDENTITY_RESOLUTION_REQUIRED` per `CA-25`/`CA-26` or clears only via explicit Forget/Revoke Case B once verified conflict-free.)*
   - **If `trusted_peers` row exists:** parse/validate canonical P-256 `public_key_spki_der` and recompute `computed_fp = SHA-256(trusted_peers.public_key_spki_der)` in application code. If `public_key_spki_der` is invalid/unverifiable or `lower(hex(computed_fp)) != public_key_fingerprint` → **roll back, remain blocked (`IDENTITY_RESOLUTION_REQUIRED` if already in journal), and require manual recovery.**
   - Compare live security-relevant fields (`device_id`, `status`, `pairing_hash`, `computed_fp`) against the **UI-displayed record snapshot** confirmed by the user. If any field changed since displayed → **roll back without inserting/upgrading the journal, and request fresh explicit user confirmation.**
   - Persist `op_type`, `revoked_reason` (for `REVOKE_PEER`), `state = 'PENDING_CLEANUP'`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, AND all 5 verified `recovery_*` columns (`recovery_snapshot_version = 1`, `recovery_target_device_id`, `recovery_target_status`, `recovery_target_pairing_hash`, `recovery_target_spki_sha256 = computed_fp`) in **this same TX 1 transaction**! *(Never commit a retryable `FORGET_PEER`/`REVOKE_PEER` row without its complete verified snapshot.)*
   - Check existing `pending_trust_ops` row: absent → `INSERT`; lower precedence (incl. `RESOLUTION_REQUIRED`/`IDENTITY_RESOLUTION_REQUIRED`) → `UPDATE` (`changes() == 1`); same `op_type` in `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` → reuse idempotently (do **not** overwrite existing valid snapshot); same `op_type` in `IDENTITY_RESOLUTION_REQUIRED` on explicit fresh user retry → `UPDATE` to `PENDING_CLEANUP` with fresh verified snapshot (`changes() == 1`); higher precedence → roll back & return `OperationBlocked`. `COMMIT`.
2. **For `CANCEL_PAIRING`:**
   - Absent → `INSERT` (`state = 'PENDING_CLEANUP'`, `pairing_hash = <32 B attempt hash>`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, all 5 `recovery_*` = `NULL`). Same `op_type` → reuse/preserve existing state. Higher precedence → roll back & return `OperationBlocked`. `COMMIT`.

**TX 2 — Atomic Revalidated Execution + Journal Removal / Durable Marker (`BEGIN IMMEDIATE`, one per persisted `op_type`):**

| Persisted `op_type` | Precondition Check on `trusted_peers` & Durable Snapshot | Action Inside TX 2 (Atomic with Journal Update / `DELETE ... WHERE op_id = ?1 AND op_type = ?2`) | Missing / Non-Matching / Malformed / `REVOKED` Result |
| --- | --- | --- | --- |
| **`CANCEL_PAIRING`** | Query by `public_key_fingerprint`; validate `journal.device_id == 'dev_' || journal.public_key_fingerprint` and (if row found) `trusted_peers.device_id == journal.device_id` **FIRST** (`CA-25`, `CA-26`) | If exact `public_key_fingerprint`, `device_id`, `pairing_hash`, AND `status = 'ACTIVE'` match → `DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND device_id = ?2 AND pairing_hash = ?3 AND status = 'ACTIVE'` (require `changes() == 1`) + delete journal row → **`AttemptRowRemoved`**. | **Identity mismatch (unexpected `device_id` on any found row incl. `ACTIVE`, or broken `dev_` invariant, `CA-25`, `CA-26`):** leave `trusted_peers` **untouched**, **do NOT delete journal row**, run `UPDATE pending_trust_ops SET state = 'IDENTITY_RESOLUTION_REQUIRED', resolution_code = NULL, observed_pairing_hash = NULL, recovery_snapshot_version = NULL, recovery_target_device_id = NULL, recovery_target_status = NULL, recovery_target_pairing_hash = NULL, recovery_target_spki_sha256 = NULL WHERE op_id = ?1 AND op_type = 'CANCEL_PAIRING' AND state IN ('PENDING_CLEANUP', 'CLEANUP_IN_PROGRESS')` (**`changes() == 1`**, else roll back!) → **`TargetIdentityMismatch`**. **Missing:** delete journal row → **`TargetAlreadyAbsent`**. **Matching identity + different `pairing_hash` (`ACTIVE`, `CA-22`):** leave `trusted_peers` untouched, retain journal via `UPDATE ... SET state = 'RESOLUTION_REQUIRED', resolution_code = 'DifferentPairingHashExists', observed_pairing_hash = ?1` (`changes() == 1`) → **`DifferentPairingHashExists`**. **`REVOKED`:** preserve tombstone, delete journal row → **`TargetIsRevoked`**. **`PENDING`:** leave row untouched, delete journal row → **`TargetIsLegacyPending`**. |
| **`FORGET_PEER`** | Validate all 5 durable `recovery_*` snapshot columns (`version == 1`, non-NULL, valid enum/lengths, `lower(hex(spki_sha256)) == public_key_fingerprint`), `journal.device_id == 'dev_' || public_key_fingerprint`; read `trusted_peers` by `public_key_fingerprint`; recompute **`SHA-256(public_key_spki_der)`**; verify live `device_id`, `status`, `pairing_hash`, and recomputed SPKI digest **all match** the durable snapshot (`CA-27`) | If matched and `status = 'ACTIVE'` → `DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND device_id = ?2 AND pairing_hash = ?3 AND status = 'ACTIVE'` (`changes() == 1`) + atomically delete journal row (clearing snapshot, `changes() == 1`). | **Missing target:** do **NOT** fabricate deletion; atomically delete journal row → **`TargetAlreadyAbsent`**. **Snapshot absent/malformed, SPKI verification fails, or target changed since TX 1 (`CA-27`):** leave `trusted_peers` **untouched**, **do NOT delete journal row**, atomically run `UPDATE ... SET state = 'IDENTITY_RESOLUTION_REQUIRED', resolution_code = NULL, observed_pairing_hash = NULL, recovery_snapshot_version = NULL, recovery_target_device_id = NULL, recovery_target_status = NULL, recovery_target_pairing_hash = NULL, recovery_target_spki_sha256 = NULL WHERE op_id = ?1 AND op_type = 'FORGET_PEER'` (**`changes() == 1`**, else roll back!) → **`TargetIdentityMismatch` / `RecoverySnapshotInvalid`**. **Matched `REVOKED` or legacy `PENDING`:** refuse delete (preserve tombstone/legacy), delete journal row → `OperationBlocked` (`TargetIsRevoked` / `TargetIsLegacyPending`). |
| **`REVOKE_PEER`** | Same durable 5-column snapshot validation, canonical `journal.device_id` check, `trusted_peers` lookup, and recomputed **`SHA-256(public_key_spki_der)`** match (`CA-27`) | If matched and `status != 'REVOKED'` (`ACTIVE`/`PENDING`) → `UPDATE trusted_peers SET status = 'REVOKED', revoked_at_epoch_ms = ?1, revoked_reason = ?2, capabilities_json = '{}' WHERE public_key_fingerprint = ?3 AND device_id = ?4 AND pairing_hash = ?5 AND status != 'REVOKED'` (`changes() == 1`) + atomically delete journal row (clearing snapshot, `changes() == 1`). | **Missing target:** do **NOT** fabricate a tombstone; atomically delete journal row → **`TargetAlreadyAbsent`**. **Snapshot absent/malformed, SPKI verification fails, or target changed since TX 1 (`CA-27`):** leave `trusted_peers` **untouched**, **do NOT delete journal row**, atomically transition to `state = 'IDENTITY_RESOLUTION_REQUIRED'` clearing all 5 `recovery_*` columns (**`changes() == 1`**, else roll back!) → **`TargetIdentityMismatch` / `RecoverySnapshotInvalid`**. **Matched already `REVOKED` (idempotent):** preserve existing `revoked_at_epoch_ms` & `revoked_reason`, clear `capabilities_json` if non-empty, delete journal row (`changes() == 1`) → **`ConflictRevokedExists`**. |

- **Legacy `PENDING` cleanup** (`deletePendingPeer`): explicit user confirmation (`DELETE FROM trusted_peers WHERE public_key_fingerprint = ?1 AND status = 'PENDING'`).
- **Durable-first ordering (`CA-06`):** Close in-memory gate → `sessionGeneration++` → clear caps → reject new/stale ops → **TX 1 + TX 2 immediately (WITHOUT waiting indefinitely for in-flight work!)** → only *after* TX 2 commits, cancel/await remaining cancellable in-flight work (5 s bound) & disconnect transport. *(Irreversible OS/network side effects already dispatched cannot be undone.)*

### 6.4 Distinct Cancellation States, Terminal Outcomes, Durable Resolution & Crash Matrix (`CA-01`, `CA-13`, `CA-17`, `CA-19`, `CA-22`, `CA-24`, `CA-25`, `CA-26`, `CA-27`, `CA-28`, `CA-29`)

**4 explicit cancellation lifecycle states (NEVER show terminal success before TX 2 commits!):**
1. **`CANCEL_REQUESTED_UI`:** User tapped Cancel; enqueued to actor, **not yet persisted**. UI: *"Cancelling pairing… do not close app yet."*
2. **`CANCEL_PENDING_PERSISTENCE`:** Actor received Cancel, closed in-memory gate (`sessionGeneration++`, cleared caps, suppressed unsent `0x07`), **TX 1 not yet committed**. UI: *"Saving cancellation… do not close app yet."*
3. **`CANCEL_DURABLY_ACCEPTED`:** **TX 1 committed** (`pending_trust_ops` row on disk). Crash-safe from here onward! UI: *"Removing saved pairing…"* (still **NOT** completed!).
4. **`CANCEL_RESOLVED` (reflects exact TX 2 terminal DB outcome — `CA-19`, `CA-22`!):**

| # | TX 2 Terminal Outcome (`CA-19`, `CA-22`) | `trusted_peers` / Journal Effect | Exact User-Visible Message & Reconnect Gate |
| ---: | --- | --- | --- |
| 1 | **`AttemptRowRemoved`** | Matching attempt row deleted (`changes() == 1`); journal deleted | *"On this phone, pairing was cancelled and [device] was removed."* (+ peer reminder if point 4/5: *"On the other phone, [this device] may still be saved — open the other phone and tap Forget [this device]."*). |
| 2 | **`TargetAlreadyAbsent`** | None (no row existed); journal deleted | *"On this phone, pairing was cancelled. No saved record for [device] existed (already absent)."* *(Never claim removed by this operation!)* |
| 3 | **`DifferentPairingHashExists`** | **`trusted_peers` untouched** (`ACTIVE` row preserved); **journal RETAINED** with `state = 'RESOLUTION_REQUIRED'`, `resolution_code = 'DifferentPairingHashExists'` (`IS NOT NULL`, `CA-24`), `observed_pairing_hash = <32 B snapshot>` (`CA-22`!) | **Durable block — survives restart! DO NOT say "removed" and do NOT auto-retry cancel!** Keep Nearby/Flow B/Flow C **blocked** until explicit Path A or Path B (validating complete identity tuple, `CA-25`): *"On this phone, the previous cancellation did not match the current saved record for [device], so the current record was NOT removed. Choose Forget [device] on this phone, or explicitly confirm Keep & Allow Reconnect."* |
| 4 | **`TargetIsRevoked`** | **Untouched** (`REVOKED` tombstone, reason & timestamp preserved); journal deleted | *"On this phone, [device] is revoked. The revocation record was preserved."* |
| 5 | **`TargetIsLegacyPending`** | **Untouched** (never deleted accidentally); journal deleted | *"On this phone, an older incomplete record for [device] was left unchanged. You can remove it manually in Saved Devices."* |
| 6 | **`DatabaseError`** | Rolled back; journal row remains intact | Peer stays **fail-closed & blocked**: *"On this phone, cleanup could not be saved yet. [device] stays blocked until you tap Retry Cleanup on this phone."* |
| 7 | **`TargetIdentityMismatch` / `ResolutionIdentityMismatch`** (`CA-25`, `CA-26`, `CA-28`) | **`trusted_peers` untouched**; **journal row RETAINED** and atomically updated to **`state = 'IDENTITY_RESOLUTION_REQUIRED'`** (`resolution_code = NULL`, `observed_pairing_hash = NULL`, `changes() == 1`; full rollback on failure) | **Durable non-retrying block — survives restarts with ZERO auto-retry!** Keep Nearby, Flow B, Flow C, and all peer capabilities **blocked**; **NO** Keep & Allow Reconnect option; never claim removed/cancelled: *"On this phone, the saved identity record for [device] is inconsistent with the pending operation. Reconnect is blocked — choose Forget [device] or Revoke [device] on this phone."* |
| 8 | **`TargetIdentityConflict`** (`CA-29`) | **`trusted_peers` untouched**; **existing `IDENTITY_RESOLUTION_REQUIRED` journal row RETAINED** (not cleared) | **Manual recovery required — survives restarts!** Displayed when target lookup by fingerprint is empty but a conflicting/unverifiable row exists by canonical `device_id` or SPKI digest: *"A conflicting or unverifiable saved record still exists for [device]. The pending block was kept and no record was changed. Manual recovery is required."* |

**Exact durable resolution paths for `state = 'RESOLUTION_REQUIRED'` (`CA-22`, `CA-24`, `CA-25` — explicit user action only):**
- **Path A — Forget `[device]`:**
  1. **TX 1 (`BEGIN IMMEDIATE`):** Upgrade the peer's `RESOLUTION_REQUIRED` `CANCEL_PAIRING` journal row in-place to `op_type = 'FORGET_PEER'`, `state = 'PENDING_CLEANUP'`, `resolution_code = NULL`, `observed_pairing_hash = NULL`. `COMMIT`.
  2. **TX 2 (`BEGIN IMMEDIATE`):** Run normal `FORGET_PEER` TX 2 (deletes `ACTIVE` row if present + deletes journal row atomically). If the app crashes between TX 1 and TX 2, the Authoritative Startup Recovery Worker automatically finishes `FORGET_PEER`.
- **Path B — Keep & Allow Reconnect (`CA-25` complete identity tuple + `CA-28` cryptographic SPKI verification):**
  - Single atomic **`BEGIN IMMEDIATE`** transaction — **strict 10-step check** (never trust stored DB column equality alone, since `TrustedDeviceSchema.kt` has no SQL constraint binding `public_key_spki_der` to `public_key_fingerprint`):
    1. Re-read the exact `pending_trust_ops` journal row by `op_id`.
    2. Validate journal identity & state: `op_type = 'CANCEL_PAIRING'`, `state = 'RESOLUTION_REQUIRED'`, `resolution_code = 'DifferentPairingHashExists'` (`IS NOT NULL`), valid 32 B `observed_pairing_hash` (`IS NOT NULL` and `length = 32`), `public_key_fingerprint`, and canonical `journal.device_id == 'dev_' || journal.public_key_fingerprint`.
    3. Re-read the `trusted_peers` row by `public_key_fingerprint`.
    4. Validate `trusted_peers.device_id == journal.device_id` (exact canonical ID match).
    5. Validate `trusted_peers.status = 'ACTIVE'`.
    6. Parse and validate `trusted_peers.public_key_spki_der` as canonical NIST P-256 SPKI DER (§4.4; reject compressed/infinity/off-curve/RSA/P-384/Ed25519/malformed DER).
    7. Recompute **`computed_fp = SHA-256(trusted_peers.public_key_spki_der)`** in application code.
    8. Require **`lower(hex(computed_fp)) == public_key_fingerprint`** (matching both `trusted_peers` and `pending_trust_ops`).
    9. Validate exact `trusted_peers.pairing_hash == observed_pairing_hash` (32 B byte-for-byte match). *(Checking SPKI steps 6–8 **before** step 9 ensures a corrupted SPKI never triggers a `ResolutionTargetChanged` snapshot refresh!)*
    10. **Only if ALL checks succeed:** `DELETE FROM pending_trust_ops WHERE op_id = ?1 AND op_type = 'CANCEL_PAIRING' AND state = 'RESOLUTION_REQUIRED' AND resolution_code = 'DifferentPairingHashExists' AND public_key_fingerprint = ?2 AND device_id = ?3` (require **`changes() == 1`**), `COMMIT`, and unblock Flow C.
  - **SPKI parse failure, digest mismatch, broken `dev_` invariant, missing target, or identity mismatch (steps 2–4 or 6–8 fail):** do **NOT** mutate `trusted_peers`, do **NOT** delete the journal marker, and atomically run:
    `UPDATE pending_trust_ops SET state = 'IDENTITY_RESOLUTION_REQUIRED', resolution_code = NULL, observed_pairing_hash = NULL, recovery_snapshot_version = NULL, recovery_target_device_id = NULL, recovery_target_status = NULL, recovery_target_pairing_hash = NULL, recovery_target_spki_sha256 = NULL WHERE op_id = ?1 AND op_type = 'CANCEL_PAIRING' AND state = 'RESOLUTION_REQUIRED'` (**require `changes() == 1`**, else roll back completely!). Return **`ResolutionIdentityMismatch`** (fail closed). Do **NOT** permit Flow B, Flow C, or peer capabilities; Keep & Allow Reconnect is permanently withdrawn until explicitly resolved via Forget or Revoke below.
  - **Checks 1–8 pass (`ACTIVE` + valid matching SPKI), but step 9 `pairing_hash != observed_pairing_hash`:** do **NOT** clear the marker! Update `observed_pairing_hash` only to the new 32 B snapshot inside the transaction (keeping `state = 'RESOLUTION_REQUIRED'`), `COMMIT`, and return **`ResolutionTargetChanged`** forcing a fresh explicit user confirmation.
  - **Matching identity + `REVOKED` or `PENDING` (step 5 fails):** do **NOT** silently clear or allow reconnect; keep the marker blocked and return the matching status for explicit user review.
  - **Repeated Path B tap after commit:** returns `AlreadyCompleted` (zero mutation).

**Exact explicit recovery paths for `state = 'IDENTITY_RESOLUTION_REQUIRED'` (`CA-26`, `CA-27` — NO Keep & Allow Reconnect!):**
- **Recovery Path A — Forget the inconsistent saved device:**
  1. Display the current saved record (canonical fingerprint, stored `device_id`, `status`, and discrepancy) and require explicit user confirmation naming the affected saved device.
  2. **TX 1 (`BEGIN IMMEDIATE`):** Follow §6.3 TX 1 — re-read `trusted_peers`, recompute `SHA-256(public_key_spki_der)`, verify match against displayed UI snapshot, and atomically persist `op_type = 'FORGET_PEER'`, `state = 'PENDING_CLEANUP'`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, AND all 5 verified `recovery_*` snapshot columns (`changes() == 1`; reject `OperationBlocked` if already `REVOKE_PEER`; idempotent if already `FORGET_PEER` in `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS`). If stale or SPKI check fails, abort without upgrading and request fresh confirmation / manual recovery.
  3. **TX 2 (`BEGIN IMMEDIATE`):** Validate all 5 durable snapshot columns, canonical `journal.device_id`, and live `trusted_peers` row including recomputed `SHA-256(public_key_spki_der)`.
     - Exact match + `ACTIVE` → delete only that row (`changes() == 1`) + delete journal row clearing snapshot (`changes() == 1`). UI: *"On this phone, [device] was removed."*
     - Target changed / snapshot invalid / SPKI fails → leave `trusted_peers` untouched, atomically return to `IDENTITY_RESOLUTION_REQUIRED` clearing all 5 `recovery_*` columns (`changes() == 1`), require renewed confirmation.
     - Missing target (`CA-29` Case B): verify no conflict by canonical `device_id` or recomputed SPKI digest across candidate rows; if conflict-free, delete only that exact guarded journal row (`changes() == 1`) & commit → `TargetAlreadyAbsent` (no tombstone, never claim a record was deleted!). UI: *"No saved record for [device] existed; the pending recovery marker was cleared."* If any conflict/unverifiable row exists, retain `IDENTITY_RESOLUTION_REQUIRED` and return `TargetIdentityConflict`.
     - Matched `REVOKED` / legacy `PENDING` → preserve tombstone / legacy row, delete journal row → `OperationBlocked` (`TargetIsRevoked` / `TargetIsLegacyPending`).
- **Recovery Path B — Revoke the inconsistent saved device:**
  1. Display the current saved record and discrepancy, and require explicit user confirmation naming the affected saved device and revocation reason.
  2. **TX 1 (`BEGIN IMMEDIATE`):** Follow §6.3 TX 1 — re-read `trusted_peers`, recompute `SHA-256(public_key_spki_der)`, verify match against displayed UI snapshot, and atomically persist `op_type = 'REVOKE_PEER'`, `revoked_reason = ?reason`, `state = 'PENDING_CLEANUP'`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, AND all 5 verified `recovery_*` snapshot columns (`changes() == 1`; idempotent if already `REVOKE_PEER` in `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS`). If stale or SPKI check fails, abort and request fresh confirmation / manual recovery.
  3. **TX 2 (`BEGIN IMMEDIATE`):** Validate all 5 durable snapshot columns, canonical `journal.device_id`, and live `trusted_peers` row including recomputed `SHA-256(public_key_spki_der)`.
     - Exact match + `ACTIVE`/`PENDING` → write `status = 'REVOKED'`, `revoked_at_epoch_ms`, `revoked_reason`, `capabilities_json = '{}'` (`changes() == 1`) + delete journal row clearing snapshot (`changes() == 1`). UI: *"On this phone, [device] has been revoked and blocked."*
     - Exact match + already `REVOKED` (idempotent) → preserve existing `revoked_at_epoch_ms` & `revoked_reason`, clear `capabilities_json` if non-empty, delete journal row (`changes() == 1`) → `ConflictRevokedExists`. UI: *"On this phone, [device] was already revoked; the existing revocation record was preserved."*
     - Target changed / snapshot invalid / SPKI fails → leave `trusted_peers` untouched, atomically return to `IDENTITY_RESOLUTION_REQUIRED` clearing all 5 `recovery_*` columns (`changes() == 1`), remain blocked, require manual / renewed recovery.
     - Missing target (`CA-29` Case B): verify no conflict by canonical `device_id` or recomputed SPKI digest across candidate rows; if conflict-free, delete only that exact guarded journal row (`changes() == 1`) & commit → `TargetAlreadyAbsent` (no tombstone fabricated!). UI: *"No saved record for [device] existed; the pending recovery marker was cleared."* If any conflict/unverifiable row exists, retain `IDENTITY_RESOLUTION_REQUIRED` and return `TargetIdentityConflict`.
- **Forbidden while `IDENTITY_RESOLUTION_REQUIRED`:** **NO** Keep & Allow Reconnect path, **NO** automatic retry, **NO** silent identity repair, **NO** Flow B/Flow C/capabilities. *(A separate identity-repair flow may be proposed only later if it cryptographically verifies stored public-key material against `public_key_fingerprint` and safely re-establishes the exact `device_id`.)*

| Crash Boundary | Persisted State on Disk | Behavior on Next Startup (`CA-17`, `CA-22`, `CA-23`, `CA-26`) |
| --- | --- | --- |
| After UI tap, before actor accepts (State 1) | `ACTIVE` row (if already committed), **no journal row** | Unavoidable crash limitation: peer appears `ACTIVE`; **no** false cancel claim; user must tap Forget/Revoke again. |
| After actor accepts, before TX 1 commits (State 2) | `ACTIVE` row (if already committed), **no journal row** | Same unavoidable limitation (in-memory gate lost on process death); user must tap Forget/Revoke again. |
| After TX 1 commits, before TX 2 starts (State 3) | `ACTIVE` row + `pending_trust_ops` (`PENDING_CLEANUP`) | Startup gate fails closed, blocks Flow B/C, **Authoritative Startup Recovery Worker** executes TX 2. |
| During TX 2 (uncommitted) | SQLite rolls back TX 2 → `ACTIVE` row + `pending_trust_ops` remain | Same fail-closed startup recovery executing TX 2. |
| Immediately after `DifferentPairingHashExists` commits (`CA-22`) | Different-hash `ACTIVE` row + `pending_trust_ops` (`RESOLUTION_REQUIRED`, `DifferentPairingHashExists`, `observed_pairing_hash`) | Startup gate keeps Nearby/Flow B/Flow C **blocked**, does **NOT** auto-retry cancel, re-displays blocking Path A / Path B prompt. |
| After Path A Forget TX 1 commits, before TX 2 commits (`CA-22`) | `ACTIVE` row + `pending_trust_ops` (`FORGET_PEER`, `PENDING_CLEANUP`, `resolution_code = NULL`) | Startup gate fails closed and **Authoritative Startup Recovery Worker** finishes `FORGET_PEER`. |
| During Path B Keep transaction (uncommitted) (`CA-22`) | Different-hash `ACTIVE` row + `pending_trust_ops` (`RESOLUTION_REQUIRED`) | Rolled back; stays blocked with Path A / Path B prompt. |
| During `IDENTITY_RESOLUTION_REQUIRED` transition (DB fail / `changes() != 1`) (`CA-26`) | Full TX 2 rollback; prior row remains | Fail closed; no successful cancel reported; error surfaced for recovery. |
| Immediately after `TargetIdentityMismatch` / `ResolutionIdentityMismatch` commits (incl. Path B SPKI failure, `CA-25`, `CA-26`, `CA-28`) | Unchanged `trusted_peers` row + `pending_trust_ops` (`IDENTITY_RESOLUTION_REQUIRED`, `resolution_code = NULL`, `observed_pairing_hash = NULL`, `recovery_*` `NULL`) | **Zero automatic retry across repeated restarts!** Nearby/Flow B/Flow C/caps stay **blocked**; shows Forget / Revoke recovery prompt only (NO Keep & Allow Reconnect). |
| After `CA-29` Case B orphan cleanup DB fail (uncommitted) | Prior `IDENTITY_RESOLUTION_REQUIRED` journal row retained | Full rollback; peer stays blocked; repeated recovery tap retries safely (idempotent). |
| After `CA-29` Case B conflict-free `TargetAlreadyAbsent` commits | No matching/conflicting `trusted_peers` row; **journal row deleted** | Resolved cleanly without tombstone or false delete claim; repeated tap returns `AlreadyCompleted`. |
| After `CA-29` `TargetIdentityConflict` | Conflicting/unverifiable `trusted_peers` row untouched + **`IDENTITY_RESOLUTION_REQUIRED` retained** | Stays blocked indefinitely; manual recovery required; zero auto-clear or mutation. |
| Before Forget/Revoke TX 1 commits (incl. stale UI / failed SPKI check, `CA-26`, `CA-27`) | Unchanged `trusted_peers` row + `IDENTITY_RESOLUTION_REQUIRED` row (`recovery_*` all `NULL`) | Stays durably blocked with Forget / Revoke prompt; zero retryable op or snapshot persisted. |
| After Forget/Revoke TX 1 commits, before TX 2 starts (`CA-26`, `CA-27`) | `pending_trust_ops` (`FORGET_PEER`/`REVOKE_PEER`, `PENDING_CLEANUP`, **complete 5-column `recovery_*` snapshot**) | Authoritative Startup Recovery Worker reads durable snapshot, re-checks `SHA-256(public_key_spki_der)` & live fields inside TX 2; completes Forget/Revoke iff matched, else returns to `IDENTITY_RESOLUTION_REQUIRED` clearing snapshot. |
| During TX 2, after snapshot validation, before target mutation (`CA-27`) | Uncommitted TX 2 → SQLite rolls back; row + 5-column snapshot remain intact | Same safe startup recovery re-validating durable snapshot inside TX 2. |
| During TX 2, after target mutation, before journal deletion (`CA-27`) | Uncommitted TX 2 → SQLite rolls back **both** target mutation and journal row! | Atomic TX 2 guarantees neither commits without the other; startup recovery re-validates durable snapshot cleanly. |
| Missing/malformed snapshot encountered at startup (`CA-27`) | Unchanged `trusted_peers` row; worker transitions journal to `IDENTITY_RESOLUTION_REQUIRED` (`recovery_*` cleared) | Never deletes/revokes or reconstructs confirmation from live DB values; stays blocked for explicit user resolution. |
| After Path B Keep commits (`CA-22`, `CA-25`) | Different-hash `ACTIVE` row, **no journal row** | Flow C allowed again; repeated Path B tap returns `AlreadyCompleted`. |
| After TX 2 commits, before user confirmation (State 4) | Target change committed, **no journal row** | Durable cancel/Forget/Revoke **survived restart**; Flow C rejects (`0x06(0x0004)`). |

### 6.5 Device-Specific Asymmetric Recovery (`CA-10`, `CA-13`, `CA-17`)

All 4 rows from Rev 3.3.4 preserved (`A forgot B`, `A cancelled pt 4/5 & B committed`, `A crashed w/ pending_trust_ops row`, `B is REVOKED on A`) with explicit `"On this phone (A)..."` / `"On the other phone (B)..."` wording.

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
| 6 | **Cancel, durable resolution, identity-tuple, SPKI & orphan-journal matrix (`CA-01`, `CA-17`, `CA-19`, `CA-22`, `CA-25`, `CA-26`, `CA-27`, `CA-28`, `CA-29`):** all 6 points + `Cancel` vs. `0x07` race + no false success UI before TX 2 commits + no Flow C after `AttemptRowRemoved`; **distinct outcomes:** `AttemptRowRemoved`, `DifferentPairingHashExists` (`RESOLUTION_REQUIRED`), `TargetAlreadyAbsent`, `TargetIsRevoked`, `TargetIsLegacyPending`, `DatabaseError`, `TargetIdentityConflict`; **durable `IDENTITY_RESOLUTION_REQUIRED` (`CA-26`):** `TargetIdentityMismatch` atomic transition, DB rollback, crash/restart no auto-retry, Flow C blocked across repeated restarts, NO Keep & Allow Reconnect; **recovery snapshot (`CA-27`):** TX 1 stores 5-column snapshot, stale UI aborts, SPKI failure blocks, crash post-TX 1 + startup Forget/Revoke finish, target change post-TX 1 rejected, missing/malformed snapshot rejected, snapshot cleared at terminal commit, TX 2 rollback, idempotent retries, NO unconfirmed delete/revoke; **Path B SPKI verification (`CA-22`, `CA-25`, `CA-28`):** matching SPKI digest permits Path B iff all checks pass; SPKI digest mismatch blocks Path B; invalid SPKI encoding blocks Path B; changed SPKI bytes after UI display detected inside TX; marker remains durable (`IDENTITY_RESOLUTION_REQUIRED`) after SPKI failure; no Flow C while unresolved; repeated Keep returns `AlreadyCompleted`; `ResolutionTargetChanged` only after SPKI passes; **orphan-journal recovery (`CA-29`):** fresh Forget / Revoke w/ no target row (`TargetAlreadyAbsent`, no journal/tombstone); existing `IDENTITY_RESOLUTION_REQUIRED` w/ no target row & no conflict by fp/`device_id`/SPKI deletes guarded journal row (`changes() == 1`, commits before reporting); conflicting row despite empty fp lookup (`TargetIdentityConflict`, journal retained); SPKI fingerprint conflict (`TargetIdentityConflict`); exact `op_id`+`op_type` predicate; DB failure preserves prior durable state; repeated recovery taps idempotent; no unrelated peer or tombstone deleted | **CA-01 / CA-10 / CA-17 / CA-19 / CA-22 / CA-25 / CA-26 / CA-27 / CA-28 / CA-29** | JVM + Emulator |
| 7 | **Journal schema NULL-semantics, snapshot constraints, crash, precedence & bidirectional worker matrix (`CA-13`, `CA-17`, `CA-20`, `CA-23`, `CA-24`, `CA-26`, `CA-27`):** **SQLite `CHECK` NULL-semantics tests (`CA-24`, `CA-26`, `CA-27`, PLANNED):** `RESOLUTION_REQUIRED` + `NULL`/unsupported `resolution_code` or `NULL`/31/33 B `observed_pairing_hash` rejected; non-`RESOLUTION_REQUIRED` + non-`NULL` `resolution_code`/`observed_pairing_hash` rejected; retryable `FORGET_PEER`/`REVOKE_PEER` missing any of the 5 `recovery_*` columns, wrong `version`, invalid `status`, wrong 31/33 B hash/digest, or mismatched `lower(hex(recovery_target_spki_sha256)) != public_key_fingerprint` rejected; `CANCEL_PAIRING`/`RESOLUTION_REQUIRED`/`IDENTITY_RESOLUTION_REQUIRED` + non-`NULL` `recovery_*` rejected; valid `RESOLUTION_REQUIRED`, `IDENTITY_RESOLUTION_REQUIRED`, `CANCEL_PAIRING`, and snapshot-bearing `FORGET_PEER`/`REVOKE_PEER` rows accepted; **all 16 crash/block boundaries**; precedence upgrades (`CANCEL→FORGET/REVOKE`, `FORGET→REVOKE`); lower-priority rejected; duplicate same-op; **stale lower-priority worker (`SupersededByHigherPriorityOp`)**; **reverse mismatch (`ExpectedOperationNotPersisted`)**; `ResolutionRequired`/`IdentityResolutionRequired`; **Authoritative Startup Recovery Worker** selects **only** `PENDING_CLEANUP`/`CLEANUP_IN_PROGRESS` and refuses destructive Forget/Revoke without valid matching snapshot | **CA-13 / CA-17 / CA-20 / CA-23 / CA-24 / CA-26 / CA-27 / U-5** | JVM + Emulator |
| 8 | **Durable-first Forget/Revoke (`CA-06`):** hung in-flight op doesn't block DB; DB fail stays fail-closed; repeated calls; irreversible send caveat | **CA-06 / CHT-07** | JVM + Emulator |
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
- **`U-5` (Hard Blocker for pairing implementation):** Approve `insertActivePeer`, durable-first `forgetActivePeer`/`revokePeer`, attempt-scoped cancel cleanup & **`CA-19` distinct terminal outcomes (incl. `TargetIdentityMismatch`/`ResolutionIdentityMismatch`/`TargetIdentityConflict` `CA-25`–`CA-29`)**, **proposed Schema v2 `pending_trust_ops` journal (`UNIQUE(public_key_fingerprint)`, `CA-24` explicit `IS NOT NULL` `resolution_code` `CHECK`, `RESOLUTION_REQUIRED` + Path A/Path B w/ 10-step canonical SPKI SHA-256 verification `CA-22`/`CA-25`/`CA-28`, dedicated non-retrying `IDENTITY_RESOLUTION_REQUIRED` + explicit Forget/Revoke recovery only `CA-26`, 5-column durable user-confirmed recovery snapshot w/ SPKI SHA-256 verification `CA-27`, `CA-29` Case A vs. Case B orphan-journal guarded cleanup, TX 1/TX 2, `CA-20`/`CA-23` bidirectional TX 2 revalidation incl. `ExpectedOperationNotPersisted`/`IdentityResolutionRequired` & separate Authoritative Startup Recovery Worker)**, **`0x04`/`0x05` v2 `flow_b_rendezvous_token` (`CA-15`)**, optional future pairwise `lookup_secret` (`CA-16`), `0x07`, actor drain/precedence, and legacy `PENDING` discard UX.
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
| **Revision 3.3.11 (Task 3.3G.3.11)** | **2026-12-30** | **Antigravity** | **Applied `CA-28`–`CA-29`:** added strict 10-step Path B `BEGIN IMMEDIATE` validation parsing canonical P-256 `trusted_peers.public_key_spki_der` and verifying `lower(hex(SHA-256(public_key_spki_der))) == public_key_fingerprint` **before** `ResolutionTargetChanged` snapshot refresh or marker deletion, escalating atomically to `IDENTITY_RESOLUTION_REQUIRED` (`changes() == 1`, rollback on failure) on any SPKI/digest/identity failure (`CA-28`); split missing-target recovery into **Case A** (fresh request, no journal/tombstone created) and **Case B** (existing `IDENTITY_RESOLUTION_REQUIRED` row, conflict checks by fingerprint, canonical `device_id`, and recomputed SPKI digest; guarded `DELETE` `changes() == 1` only when conflict-free, else `TargetIdentityConflict` retaining block) (`CA-29`). Expanded crash matrix to 19 boundaries; preserved `CA-20`–`CA-27`. **Status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `F-08`, `U-1`, `U-5`, `U-9`, and `U-10` remain open.** |
