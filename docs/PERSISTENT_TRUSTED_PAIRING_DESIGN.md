# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.2, Revision 3.2)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.2 (incorporates Claude Account 1's second adversarial review dated 2026-12-29 and ChatGPT's independent assessment)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 (third security review pending) & ChatGPT (independent review)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). **NO pairing, QR, reconnect, Forget, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `bbd6283bd4b93078b27d165992063809726861ff` (16 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol, Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` advertising, in-memory pairing consent flow, `forgetActivePeer`, trusted reconnect, directional capability enforcement, and end-to-end encrypted data channels.

---

## 1. Existing Architecture & Implementation Boundary

Verified implementation status on `feat/android-nearby-prototype` (`bbd6283bd4b93078b27d165992063809726861ff`):

| Capability | Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator tests do **not** prove physical offline connectivity). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed basic connect/digits `7442`/bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `NearbyConnectionsAdapter.kt`, `PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing with 16-hex `sessionId` correlation (≤1,024 B; v1 rejected as incompatible) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256, `setUserAuthenticationRequired(false)`) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/AndroidKeystoreDeviceIdentityProvider.kt` |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(Schema v1 supports `PENDING \| ACTIVE \| REVOKED`; new flow will NOT write `PENDING`)* | `trust/TrustedDeviceSchema.kt`, `SqliteTrustedDeviceStore.kt`, `res/xml/` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `LocalIdentityBootstrap.kt`, `PrototypeViewModel.kt`, `HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `PrototypeViewModel.kt`, `NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| Nearby `getRawAuthenticationToken()` reading/binding | **NOT IMPLEMENTED** (`NearbyConnectionsAdapter.kt` currently uses `authenticationDigits` only) | Blocked on **`U-1`** |
| QR pairing (`LKPR`), `forgetActivePeer`, `RECONNECT`, directional caps & E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred |
| File transfer, backend, accounts, Windows companion | **Not implemented** | `server/`, `web/`, `windows/` contain `.gitkeep` only |

---

## 2. Channel Binding (`getRawAuthenticationToken()`) & End-to-End Security

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 2.1 Mandatory Fail-Closed Channel Binding (Hard Blocker `U-1`)

1. **Mandatory value:** Both QR pairing and trusted reconnect over Nearby Connections **require** a valid `raw_auth_token` from `ConnectionInfo.getRawAuthenticationToken()` for the active connection.
2. **Never transmitted, logged, or persisted:** Never send raw token bytes on the wire, log them, or store them in SQLite/preferences.
3. **Fail closed:** Abort immediately on `null`, empty, or invalid token. **Never** fall back silently to empty bytes or `authenticationDigits`.
4. **No unverified API guarantees:** Google's public API reference describes `getRawAuthenticationToken()` as intended for **headless / programmatic authentication**. It does **not** establish a guaranteed minimum byte length, entropy formula, or uniqueness property.
5. **No invented length & no prototype shortcut:** **No implementation may rely on an invented minimum byte length**, and an unverified raw token must **not** be accepted as "good enough" merely because the prototype capability is `ping_pong`.
6. **Mandatory alternative if contract cannot be established:** If a reliable documented channel-binding guarantee cannot be established across supported Android and Google Play Services versions, **silent optional binding is strictly prohibited** — an **alternative independently reviewed channel-binding mechanism is mandatory**. Tracked as hard blocker **`U-1`**.

### 2.2 Mandatory Physical-Device Verification Plan (`PENDING` — Not Yet Run)

1. **Same-connection equality:** Compare local `SHA-256(raw_auth_token)` on both phones for the same Nearby connection; values must match identically.
2. **Preliminary distinctness smoke test:** Observe ≥10 fresh independent connections across same/different pairs. **Ten distinct test connections are a preliminary physical smoke test — NOT a proof of cryptographic uniqueness or entropy.**
3. **Missing/unusable token handling:** Confirm `null`, empty, or malformed token results fail closed with zero silent fallback.
4. **Android & Play Services matrix:** Test across API 26–30, API 31–32, and API 33–35 across differing Play Services versions and OEM builds.
5. **Three-device relay test:** Bridge two separate Nearby connections (`A ↔ M` and `M ↔ B`). Confirm `raw_auth_token(A↔M) != raw_auth_token(M↔B)` and relayed pairing fails closed.

### 2.3 End-to-End Payload Confidentiality (New Unresolved Decision `U-10`)

**Authenticated signatures (`ECDSA`) do NOT provide end-to-end payload confidentiality** against a relay or attacker that terminates two separate transport connections. Before implementing future file transfer, screen sharing, clipboard, or remote-control payloads across Nearby, LAN, or remote/Windows transports, Project LINK must adopt an established, interoperable end-to-end encrypted data channel (e.g., TLS 1.3 mTLS, DTLS 1.3, or WebRTC DTLS-SRTP) — **never** a custom cryptographic channel. Tracked separately as **`U-10`**.

---

## 3. Formal Binary Protocol & Cryptographic Specification

**`PROPOSED — NOT YET SECURITY-APPROVED`**

Designed for byte-for-byte identical implementation in **Kotlin** and future **C#/.NET**. Distinct from the temporary `LINKPROTO|2` `PING`/`PONG` protocol.

### 3.1 Encoding Primitives & Safe Integer Handling

| Primitive | Exact Binary Representation |
| --- | --- |
| `uint8` | 1 unsigned byte |
| `uint16_be` | 2 unsigned bytes, big-endian (network byte order) |
| `uint32_be` | 4 unsigned bytes, big-endian |
| `LP(x)` | `uint32_be(byte_length(x)) \|\| x` (length in raw bytes, never characters) |
| Empty field | `LP(empty)` = `0x00 0x00 0x00 0x00` (explicit 4 zero bytes; never omitted) |
| ASCII constant | Strict 7-bit US-ASCII, exact case, no null terminator, no BOM, no trailing whitespace |
| `unverified_display_label` | Valid UTF-8 scalar values, sanitized (`SafeDisplayLabel.sanitize`: control/bidi stripped, whitespace collapsed, ≤40 code points, ≤120 UTF-8 bytes). Never hashed/signed. |
| `nonce` | 32 raw bytes from CSPRNG (`SecureRandom` / `RandomNumberGenerator`), fresh per attempt/handshake |
| `spki_der` | Canonical DER-encoded X.509 `SubjectPublicKeyInfo` for NIST P-256 (`secp256r1`, OID `1.2.840.10045.3.1.7`), **uncompressed point only** (exact **91 bytes**) |
| `spki_sha256` | `SHA-256(spki_der)` — exact **32 raw bytes** |
| `device_id` | Locally derived only: ASCII `"dev_"` + 64 lowercase hex chars of `spki_sha256` |

**Safe unsigned 32-bit length handling (mandatory in Kotlin & C#/.NET):**
- Read every `body_length` and `LP(x)` length prefix as an **unsigned 32-bit value widened to 64-bit** (`toULong()`/`and 0xFFFF_FFFFL` in Kotlin; `BinaryPrimitives.ReadUInt32BigEndian` in C#).
- Bounds-check `length <= maxAllowed && length <= remainingBytes` **before** converting to signed `Int` / `int` or allocating any buffer. Prevents negative-length overflow, integer wraparound, and OOM allocation attacks.

### 3.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

```text
frame =
    magic         (4 bytes, ASCII "LKPR")
    || version    (2 bytes, uint16_be = 0x0001)   // Pairing wire protocol v1 (Design Rev 3.2)
    || msg_type   (1 byte,  uint8)
    || body_len   (4 bytes, uint32_be)
    || body       (exact body_len bytes)
```

Header is **11 bytes** fixed; `11 + body_len <= 2,048` (max `body_len = 2,037`). All valid frames in Sections 4 and 5 are under 400 bytes complete.

### 3.3 Strict Receiver Parsing Rules

Reject and abort the current attempt/session (without altering any `ACTIVE` or `REVOKED` DB row) on any of:
1. `received_bytes.size < 11` or `> 2,048`.
2. `magic != "LKPR"` or `version != 0x0001` (no downgrade).
3. Unregistered `msg_type` or `msg_type` invalid for current role/state.
4. `body_len` > `2,037` or `11 + body_len != received_bytes.size` (rejects truncation and trailing bytes).
5. Truncated field, missing field, trailing bytes inside `body`, or wrong fixed byte-length (`invitation_id != 16 B`, `endpoint_tag != 16 B`, `nonce != 32 B`, `spki_sha256 != 32 B`, `pairing_hash != 32 B`, `qr_tag != 32 B`, `reason_code != 2 B`).
6. Duplicate or out-of-order `msg_type` from the peer on the same connection (each `msg_type` permitted **at most once per peer per connection**).
7. Invalid UTF-8 or >120 UTF-8 bytes in `unverified_display_label`.
8. Non-canonical or unapproved `granted_capabilities_json`.

### 3.4 Cryptographic Primitives, SPKI Rules & Shared Test Vectors

- **Hash:** `SHA-256` (FIPS 180-4), 32 bytes raw.
- **MAC:** `HMAC-SHA-256` (RFC 2104), 32 bytes raw, verified **exclusively in constant time** (`MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`).
- **Signature:** `ECDSA` over **NIST P-256 (`secp256r1`)** with `SHA-256` (`SHA256withECDSA` ↔ `.NET` `DSASignatureFormat.Rfc3279DerSequence`).
- **Strict SPKI validation (every peer, every session):**
  - Exact NIST P-256 parameter equivalence (`ECFieldFp`, `p`, `a`, `b`, `G`, `n`, `h = 1`).
  - **Reject compressed EC points unconditionally** (only uncompressed `0x04 || X || Y` in canonical 91-byte SPKI DER).
  - Reject `POINT_INFINITY`, off-curve points, explicit curve params, RSA, P-384, P-521, Ed25519, and non-canonical re-encodings.
- **Signature encoding:** Strict ASN.1 DER `SEQUENCE { r INTEGER, s INTEGER }` (minimal positive integers, no BER, no trailing bytes, no raw IEEE P1363). Low-S policy remains open (`U-4`); never use raw signature bytes as replay cache keys.
- **Self-pairing rejection:** Reject if `issuer_spki_sha256 == scanner_spki_sha256` (constant time).
- **Cross-platform test vectors (mandatory before implementation):** Shared **valid and invalid** test vectors exercised identically by both Kotlin (Android) and future C#/.NET (Windows) suites covering `LP(x)`, safe `uint32_be` decoding, `E`, `T`, `qr_tag`, `sas_80bit`, `R`, canonical SPKI (including compressed-point rejection), DER signatures, and malformed/truncated/trailing-byte frames.

### 3.5 Domain Constants, Roles, Modes & Registered `msg_type` Table

**Roles (ALWAYS derived from local `connectionInfo.isIncomingConnection`, NEVER from peer input):**
- `QR_FIRST_PAIR`: `true` → `"ISSUER"`, `false` → `"SCANNER"`.
- `RECONNECT` (including immediate same-connection post-consent handshake): `true` → `"RESPONDER"`, `false` → `"INITIATOR"`.

**Registered `msg_type` Values (`uint8` — each permitted at most ONCE per peer per connection):**

| Code | Name | Direction | Phase |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | Initial QR pairing (Stage 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | Initial QR pairing (Stage 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | Initial QR pairing (Stage 2) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | Initial QR pairing (Stage 2) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | Initial QR pairing (Step 8) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (never mutates DB) |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | Post-consent confirm (B) or later reconnect (C) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | Post-consent confirm (B) or later reconnect (C) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | Post-consent confirm (B) or later reconnect (C) |

> **Why `0x14`, `0x15`, and `0x16` from Revision 3.1 were removed:** New pairings no longer persist `PENDING` rows (eliminating reconciliation messages), and adding an extra `0x15` acknowledgement cannot create atomic delivery or simultaneous knowledge between two independent phones. Binding `original_pairing_hash` (`T`) and each signer's directional capability grant directly into `0x12` and `0x13` is simpler, has fewer failure points, and is strictly safe under message loss (Section 6.4).

**Generic `PAIR_ABORT` (`msg_type = 0x06`, unsigned terminal notice):**
- Ordered field: `1. LP(uint16_be(reason_code))` (exact 2 bytes).
- **Assessment of removing `abort_sig`:** Because `PAIR_ABORT` is purely terminal and **never** creates, modifies, deletes, or revokes any database record, signing it provides **no trust-state authority** while adding unnecessary signing complexity. Unsigned terminal abort is cleaner and safe.
- **Reason codes (`uint16_be`) — generic over the wire to prevent DB-state oracle leaks:**
  - `0x0001` `USER_CANCELLED`
  - `0x0002` `TIMEOUT`
  - `0x0003` `PROTOCOL_ERROR`
  - `0x0004` `AUTH_OR_POLICY_REJECTED` *(generic external code used for **unknown, existing `ACTIVE`, `REVOKED`, legacy `PENDING`, invalid signature, and invalid HMAC** — never disclose local DB status to a remote peer!)*
  - `0x0005` `INVITATION_UNAVAILABLE`
  - `0x0006` `ROLE_MISMATCH`
  - `0x0007` `TOKEN_UNAVAILABLE`
  - `0x0008` `RATE_LIMITED`

---

## 4. In-Memory Two-Stage QR Pairing & Post-Consent Flow

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row is written in this new flow.*

### 4.1 QR Payload (98 Bytes) & Exact `endpoint_tag` Wire Encoding

| Order | Field | Size (bytes) | Encoding |
| ---: | --- | ---: | --- |
| 1 | `version` | `2` | `uint16_be` (`0x0001`) |
| 2 | `invitation_id` | `16` | CSPRNG raw bytes |
| 3 | `issuer_spki_sha256` | `32` | SHA-256 raw bytes |
| 4 | `qr_secret` | `32` | CSPRNG raw bytes (bearer secret; never sent/logged/persisted) |
| 5 | `endpoint_tag` | `16` | CSPRNG raw bytes (selection hint; observable nearby) |

- Base payload: `82` bytes; complete payload: **`98` bytes** → **Base64URL without padding** (`131` exact chars).
- **Exact `endpoint_tag` encoding in Nearby endpoint metadata:** Fixed 36-byte pure 7-bit ASCII string:
  `"LK1:" || lowercase_hex(endpoint_tag)` (exact length `4 + 32 = 36` ASCII bytes, e.g., `"LK1:0123456789abcdef0123456789abcdef"`). Compare by exact byte equality — **never** rely on display-name normalization, Unicode collation, whitespace trimming, or case-insensitive matching.
- **Invitation lifecycle & monotonic timeouts (`SystemClock.elapsedRealtime()`):**
  - QR display expiry: **120 seconds** (2 minutes), single active invitation per Issuer (`UNUSED → IN_USE → CONSUMED`).
  - Per-message handshake timeout: **30 seconds** monotonic per awaited frame.
  - User-consent timeout: **60 seconds** monotonic from displaying the confirmation screen.
  - **Every terminal pairing failure, timeout, cancel, or disconnect permanently consumes the current invitation (`CONSUMED`)** — another attempt requires generating a brand-new QR code!

### 4.2 Canonical Transcripts `E`, `T`, `qr_tag`, and Proposed 80-bit SAS

```text
E = SHA-256(
    LP("PROJECTLINK-PAIR-V1-EARLY")
    || LP(uint16_be(0x0001))
    || LP("QR_FIRST_PAIR")
    || LP(invitation_id)                   // 16 bytes
    || LP(endpoint_tag)                    // 16 bytes
    || LP(raw_auth_token)                  // mandatory non-empty bytes (blocker U-1)
    || LP(issuer_spki_sha256)              // 32 bytes
    || LP(issuer_nonce)                    // 32 bytes CSPRNG
    || LP(scanner_nonce)                   // 32 bytes CSPRNG
)

T = SHA-256(
    LP("PROJECTLINK-PAIR-V1-FULL")
    || LP(uint16_be(0x0001))
    || LP("QR_FIRST_PAIR")
    || LP(invitation_id)                   // 16 bytes
    || LP(endpoint_tag)                    // 16 bytes
    || LP(raw_auth_token)                  // mandatory non-empty bytes (blocker U-1)
    || LP(issuer_spki_sha256)              // 32 bytes
    || LP(scanner_spki_sha256)             // 32 bytes
    || LP(issuer_nonce)                    // 32 bytes CSPRNG
    || LP(scanner_nonce)                   // 32 bytes CSPRNG
    || LP(E)                               // 32 bytes (chains Stage 1 to Stage 2)
)

early_issuer_sig_input = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER")  || LP("STAGE:EARLY") || LP(E)
scanner_full_sig_input = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:SCANNER") || LP("STAGE:FULL")  || LP(T)
issuer_full_sig_input  = LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER")  || LP("STAGE:FULL")  || LP(T)
qr_tag_input           = LP("PROJECTLINK-PAIR-V1-QR-TAG") || LP("ROLE:SCANNER") || LP(T)
qr_tag                 = HMAC-SHA-256(key = qr_secret, msg = qr_tag_input)   // 32 bytes

// Proposed 80-bit session comparison code (UNRESOLVED: U-3)
sas_digest             = SHA-256(LP("PROJECTLINK-PAIR-V1-SAS") || LP(T))
sas_80bit              = sas_digest[0..9]   // first 10 bytes = 80 bits -> 20 hex chars (5x4 groups)
```

*(Open note `U-2`: direct `HMAC-SHA-256` vs. `HKDF-SHA-256` subkey remains under review.)*

### 4.3 Exact Message-by-Message Pairing Flow (In-Memory Attempt)

- **Stage 0 (both phones):** Verify `isIncomingConnection` role matches UI action; obtain mandatory `raw_auth_token` (fail closed `0x0007` if missing/empty).
- **Scanner early local check (BEFORE sending `0x01`!):** Look up QR's pinned `issuer_spki_sha256` in local DB. If **`REVOKED`**, **`ACTIVE`**, or **legacy `PENDING`**, abort locally **without** connecting or disclosing any Scanner data (show clear local message to user; see Section 5.4).
- **Message 1 — `0x01 PAIR_INIT` (`SCANNER → ISSUER`):** `LP(invitation_id)` (16 B) `||` `LP(scanner_nonce)` (32 B). *(Discloses zero Scanner identity.)*
  - Issuer locks invitation `UNUSED → IN_USE` (or rejects with `0x06(0x0005)`), generates `issuer_nonce`, computes `E` and `issuer_early_sig`.
- **Message 2 — `0x02 PAIR_ISSUER_HELLO` (`ISSUER → SCANNER`):** `LP(issuer_spki_der)` (91 B) `||` `LP(issuer_nonce)` (32 B) `||` `LP(issuer_early_sig)` `||` `LP(issuer_display_label)`.
- **Step 3 — Scanner early verification:** Validate canonical uncompressed P-256 `issuer_spki_der`; verify `SHA-256(issuer_spki_der) == qr.issuer_spki_sha256` (constant time); compute `E`; verify `issuer_early_sig`. On failure: send `0x06(0x0004)`, **best-effort zero `qr_secret`**, consume invitation state, abort **without** disclosing `scanner_spki_der` or `qr_tag`.
- **Message 4 — `0x03 PAIR_SCANNER_PROOF` (`SCANNER → ISSUER`):**
  1. Compute `T`, `scanner_full_sig`, and `qr_tag`.
  2. **Scanner best-effort zeros its mutable `qr_secret` buffer immediately after computing `qr_tag`** (before waiting for Issuer or user!). *(Best-effort only — managed GC runtimes cannot guarantee physical memory erasure; avoid immutable `String` copies of `qr_secret`.)*
  3. Send: `LP(scanner_spki_der)` (91 B) `||` `LP(scanner_full_sig)` `||` `LP(qr_tag)` (32 B) `||` `LP(scanner_display_label)`.
- **Step 5 — Issuer full verification:**
  1. Check invitation `IN_USE` and within monotonic 120 s expiry.
  2. Validate canonical uncompressed P-256 `scanner_spki_der`; reject self-pairing.
  3. Compute `T`; verify `qr_tag` (constant time); **best-effort zero `qr_secret` immediately** (pass **or** fail); verify `scanner_full_sig`. *(Issuer authenticates Scanner's key + QR proof BEFORE checking sensitive local peer DB state!)*
  4. Check local DB for `scanner_spki_sha256`: if **`REVOKED`**, **`ACTIVE`**, or **legacy `PENDING`**, send generic `0x06(0x0004)`, consume invitation, show clear **local-only** explanation, abort.
- **Message 6 — `0x04 PAIR_ISSUER_PROOF` (`ISSUER → SCANNER`):** `LP(issuer_full_sig)`.
- **Step 7 — Scanner full verification:** Verify `scanner_spki_sha256 != issuer_spki_sha256` and verify `issuer_full_sig`.
- **Step 8 — Identity comparison & directional consent (60 s monotonic timeout):**
  - Display clearly labeled sides: **"Phone showing QR"** and **"Phone scanning QR"**.
  - Show proposed **80-bit session comparison code** (`20` hex chars in `5×4` groups from `sas_80bit`, **PROPOSED / UNRESOLVED `U-3`**) — **does NOT replace** cryptographic fingerprint verification; full 64-hex SHA-256 fingerprints remain accessible in **Device Details**.
  - Each user independently reviews and approves **the local capability grant** (what the *other* phone may do on *this* phone).
- **Message 8a — `0x05 PAIR_CONSENT` (both directions independently, once each):**
  1. `LP(granted_capabilities_json)` — canonical ASCII (e.g., `'{"ping_pong":true}'` or `'{}'`).
  2. `LP(consent_sig)` — strict DER ECDSA over:
     ```text
     LP("PROJECTLINK-PAIR-V1-CONSENT")
     || LP(uint16_be(0x0001))
     || LP("ROLE:<ISSUER|SCANNER>")
     || LP(T)
     || LP(granted_capabilities_json)
     ```
  - **Directional independence:** Phone A's `granted_capabilities_json` authorizes what Phone B may do **on Phone A**. Phone B's separately authorizes what Phone A may do **on Phone B**. Never treat the two grants as interchangeable. Sensitive capabilities retain separate authorization and user-presence requirements.
- **Step 9 — Atomic In-Memory Guard & Direct `ACTIVE` Commit (NO `PENDING` Written!):**
  Under a single mutex/actor lock (`stateLock`), a device writes its local **`ACTIVE`** row (storing `pairing_hash = T`, `capabilities_json = local_granted_caps`, conflict-safe insert — **never `INSERT OR REPLACE`**) **if and only if ALL 5 hold simultaneously**:
  1. Attempt state is still live (NOT cancelled, NOT timed out, NOT disconnected, NOT aborted).
  2. Local user explicitly tapped **Approve**.
  3. Peer's `0x05 PAIR_CONSENT` signature has been strictly verified against `T`, peer role, and peer's canonical `granted_capabilities_json`.
  4. Local DB contains **no** conflicting `ACTIVE`, `REVOKED`, or legacy `PENDING` row for `peer_spki_sha256`.
  5. Database insert succeeds atomically.
  - **Consent alone activates zero capabilities:** Effective session capabilities remain **`{}`** until Phase B (Section 6.1) succeeds!

### 4.4 Asymmetric Consent, Process Death & Race Handling

| Failure / Race Scenario | Required Safe Behavior |
| --- | --- |
| **A writes `ACTIVE`; B never receives A's `0x05` (writes nothing)** | Zero session capabilities enabled. B rejects reconnect with generic `0x06(0x0004)`. A never silently assumes mutual trust. Safe recovery: user runs explicit **`Forget`** on A (`forgetActivePeer`) and starts a new QR pairing. `REVOKED` tombstones preserved. |
| **DB insert fails after both consented** | Attempt fails cleanly, zero capabilities enabled, nothing persisted, invitation consumed; send `0x06(0x0003)`. |
| **App process death before receiving peer `0x05`** | All in-memory state (`qr_secret`, nonces, local consent) vanishes cleanly; zero DB row created; start fresh QR. |
| **App process death after sending `0x05`** | Sender has no `ACTIVE` row; peer may have written one-sided `ACTIVE` (handled by row 1 above: zero caps until fresh handshake, safe Forget + re-pair). |
| **Message loss / timeout (30 s msg / 60 s consent)** | Attempt aborted, invitation `CONSUMED`, zero DB row written, zero caps enabled. |
| **Peer `0x05` arrives before local consent** | Held strictly **in memory only**; if local user cancels/times out/disconnects, discarded with zero DB write. |
| **User Cancel races with incoming peer `0x05`** | Serialized under `stateLock`: whichever acquires `stateLock` first wins cleanly; if Cancel ran first, attempt is marked `TERMINATED` and the arriving `0x05` is discarded (zero `ACTIVE` write). If commit already completed before Cancel fired, Cancel triggers explicit UI prompt offering `Forget` or `Revoke`. |

---

## 5. `Forget`, `Revoke`, Legacy `PENDING` & Existing-Identity Handling

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 5.1 `Forget` (`forgetActivePeer` — Future Approved Storage Operation)
- Explicit user action removing an **ordinary `ACTIVE`** peer row locally.
- **Transactional order:** Clear in-memory effective capabilities & terminate active session **before** deleting the DB row.
- **Refuses `REVOKED` tombstones** (must never delete or overwrite a tombstone).
- Does **not** create a `REVOKED` tombstone; does **not** touch the other device's DB.
- A stale `ACTIVE` record on the other device cannot establish a usable session because the forgetting device rejects unknown identities with generic `0x06(0x0004)`.
- Allows a fresh QR pairing afterward. *(Note: schema/store API addition tracked under `U-5`; NOT implemented.)*

### 5.2 `Revoke`
- Explicit user action writing or preserving the **`REVOKED` tombstone** (retaining `pairing_hash`).
- Clears effective capabilities & terminates active sessions immediately.
- Ordinary `Forget`, QR pairing, and reconnect **never** delete or overwrite this tombstone.
- Same `spki_sha256` remains permanently blocked locally. (Offline peer cannot receive live notice; rejected on next contact. Reinstalling yields a new keypair/identity.)

### 5.3 Legacy `PENDING` Rows (Schema v1 Compatibility)
Although the new flow **never** creates `PENDING` rows, existing `TrustedDeviceSchema` v1 supports `PENDING`:
- Treated strictly as **untrusted**, **zero capabilities**, **ineligible for reconnect**, and **not automatically promotable**.
- Requires **explicit user confirmation** to discard an unfinished legacy `PENDING` record (`deletePendingPeer`).
- Never create or overwrite a new pairing record while a conflicting legacy `PENDING` row exists.

### 5.4 Existing Identity Matrix During QR Pairing

| Local DB State for Peer | Local User Message | Remote Wire Response | Allowed Next Action |
| --- | --- | --- | --- |
| Existing `ACTIVE` | "Already saved — Forget first to re-pair" | Generic `0x06(0x0004)` | Never overwrite; explicit `Forget` first |
| Existing `REVOKED` | "Blocked (revoked)" | Generic `0x06(0x0004)` | Reject; tombstone stays permanent |
| Legacy `PENDING` | "Unfinished legacy pairing — discard first" | Generic `0x06(0x0004)` | Explicit discard, then fresh QR |
| Unknown | Normal pairing flow | Continue Stage 1/2 | First-time pairing |

---

## 6. Three Distinct Flows & Trusted Reconnect (`RECONNECT`)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 6.1 Distinguishing Flows A, B, and C

| Flow | Underlying Transport Connection | `raw_auth_token` | Roles (`isIncomingConnection`) | Messages |
| --- | --- | --- | --- | --- |
| **A. Initial QR pairing** | Initial Nearby connection | Connection 1 token | `ISSUER` (`true`) / `SCANNER` (`false`) | `0x01 → 0x02 → 0x03 → 0x04 → 0x05 (both)` |
| **B. Immediate post-consent confirmation** | **SAME** underlying Nearby connection (fresh **application-level** challenge-response — NOT a new radio connection!) | **Same** Connection 1 token | Consistent: `RESPONDER` (`true`, was `ISSUER`) / `INITIATOR` (`false`, was `SCANNER`) | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |
| **C. Later trusted reconnect** | **NEW** Nearby connection after disconnect | **New** Connection 2 token | From **new** connection's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |

*(Because Flow A uses `0x01`–`0x05` and Flow B uses `0x11`–`0x13`, running Flow B on the same Nearby connection never repeats any `msg_type`!)*

### 6.2 Canonical Reconnect Transcript Hash `R` (Includes Original `pairing_hash` `T`!)

```text
R = SHA-256(
    LP("PROJECTLINK-RECONNECT-V1-FULL")
    || LP(uint16_be(0x0001))
    || LP("RECONNECT")
    || LP(raw_auth_token)                  // mandatory non-empty bytes (blocker U-1)
    || LP(original_pairing_hash)           // 32 bytes: original T stored in ACTIVE row
    || LP(initiator_spki_sha256)           // 32 bytes (stored expected key)
    || LP(responder_spki_sha256)           // 32 bytes (stored expected key)
    || LP(initiator_nonce)                 // 32 bytes CSPRNG (fresh every B or C)
    || LP(responder_nonce)                 // 32 bytes CSPRNG (fresh every B or C)
)

responder_sig_input =
    LP("PROJECTLINK-RECONNECT-V1-SIG") || LP(uint16_be(0x0001)) || LP("ROLE:RESPONDER")
    || LP(R) || LP(responder_granted_caps_json)

initiator_sig_input =
    LP("PROJECTLINK-RECONNECT-V1-SIG") || LP(uint16_be(0x0001)) || LP("ROLE:INITIATOR")
    || LP(R) || LP(initiator_granted_caps_json)
```

### 6.3 Exact Ordered Reconnect Messages (Flows B & C)

- **Pre-check (both devices, BEFORE signing):** Confirm local DB row for peer is **`ACTIVE`**, NOT `REVOKED`, NOT legacy `PENDING`, has the expected stored `spki_der`, and matches `original_pairing_hash` (`T`).
- **Message 1 — `0x11 RECONNECT_INIT` (`INITIATOR → RESPONDER`):**
  `LP(original_pairing_hash)` (32 B) `||` `LP(initiator_spki_sha256)` (32 B) `||` `LP(responder_spki_sha256)` (32 B) `||` `LP(initiator_nonce)` (32 B).
  - Responder checks own fingerprint, peer is `ACTIVE` (not unknown/`REVOKED`/legacy `PENDING`), and `original_pairing_hash == stored T`; otherwise sends generic `0x06(0x0004)` and aborts.
- **Message 2 — `0x12 RECONNECT_RESPONDER_PROOF` (`RESPONDER → INITIATOR`):**
  `LP(responder_nonce)` (32 B) `||` `LP(responder_granted_caps_json)` `||` `LP(responder_sig)`.
  - Initiator computes `R` using **locally stored** keys and `T`, strictly verifies `responder_sig`, and confirms local row is still `ACTIVE` and not `REVOKED`.
- **Message 3 — `0x13 RECONNECT_INITIATOR_PROOF` (`INITIATOR → RESPONDER`):**
  `LP(initiator_granted_caps_json)` `||` `LP(initiator_sig)`.
  - Responder strictly verifies `initiator_sig` using **locally stored** key and re-checks local row is `ACTIVE` and not `REVOKED`.
- **Failure safety:** No failed reconnect ever overwrites, deletes, or downgrades an existing `ACTIVE` or `REVOKED` record.

### 6.4 Why Removing `0x15` Is Safe Under Message Loss & Per-Device Permission Check

No extra acknowledgement solves the Two Generals' Problem. Instead, **every incoming operation is authorized locally (server-side)** — **never** via a global `both_ready` or `both_acknowledged` Boolean:

1. **If `0x13` is lost:** Responder never verifies `0x13`, keeps effective permissions for Initiator at **`{}`**, and rejects/drops any request from Initiator. Even though Initiator already verified `0x12`, **zero unauthorized actions occur on Responder**.
2. **Every incoming operation MUST satisfy ALL 5 local checks:**
   1. Local trust row for that peer is **`ACTIVE`** (not `REVOKED`, not legacy `PENDING`).
   2. Peer's fresh signature (`0x12` or `0x13`) was verified on the **current** session against stored key and matching `T`.
   3. The requested operation is covered by **this device's local grant** for that peer (`capabilities_json` on *this* device).
   4. The app's own security policy permits the operation.
   5. Any required user-presence or action-specific authorization has been satisfied.
3. **Immediate clearing:** Reset effective permissions for that peer to **`{}`** on disconnect, timeout, abort, `Forget`, `Revoke`, or any verification failure.

---

## 7. Preserved Storage Protections & Identity-Key Auth Policy

- **Preserved Task 3.3B-2 invariants:** Zero `INSERT OR REPLACE` (`CONFLICT_IGNORE` + transactions); never overwrite `ACTIVE`; never delete/overwrite `REVOKED` tombstones; retain 32-byte `pairing_hash`; `PENDING` & `REVOKED` carry `'{}'`; DB under `noBackupFilesDir` with WAL + `dataExtractionRules` + `fullBackupContent`.
- **Identity-key authentication policy (`U-7`, awaiting review; NO code modified):** Verified `AndroidKeystoreBackend.kt` line 106 uses `.setUserAuthenticationRequired(false)`. Proposed direction keeps the long-lived P-256 identity key usable for routine device auth/reconnect without biometric prompts (avoiding `KeyPermanentlyInvalidatedException` identity loss), while **requiring separate explicit authorization / user-presence / user-auth-bound keys for sensitive capabilities** (screen capture, high-risk file access, device reset/revocation). Aligns with Windows CNG/TPM companion usage.

---

## 8. Retry, Cooldown, DoS & Offline QR Library Assessment

- **Retry policy (`U-6`):** 3 failed attempts → 60 s initial cooldown → exponential backoff capped at 15 min (`60s → 120s → 240s → 480s → 900s`), **no permanent lockout**.
  - Failure = bad `qr_tag`, bad signature, invalid/mismatched SPKI, malformed/oversized/out-of-order frame, wrong `invitation_id`. Benign cancel/radio drop/`TOKEN_UNAVAILABLE` do **not** count.
  - Per-invitation counter (fresh QR resets scope — prevents persistent QR DoS lockout) vs. per-peer counter for `RECONNECT` (resets on valid authenticated reconnect).
- **QR library (`U-8`, deferred, no dependency added):** Prefer offline Play-Services-free **`CameraX + zxing-core`**; request `CAMERA` permission **only** on tapping **Scan QR**.

---

## 9. Security Test Matrix (Automated vs. Physical-Device)

### 9.1 Automated JVM & API 35 Emulator Tests (Future Implementation Gate)

| # | Scenario | Expected Result | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes during QR pairing | Zero `PENDING` rows ever written; state stays in RAM until `ACTIVE` | JVM + Emulator |
| 2 | Both consent orders (peer-first / local-first) | Peer-first held in RAM only; zero write until both consent + `T` verified | JVM |
| 3 | One-sided `ACTIVE` (A writes `ACTIVE`; B drops `0x05`) | Zero caps enabled; B rejects reconnect (`0x06(0x0004)`); `Forget` + new QR recovers | JVM + Emulator |
| 4 | Crash before receiving peer `0x05` / after sending `0x05` | RAM cleared; zero partial `PENDING`; no silent mutual trust | JVM |
| 5 | DB insertion failure after mutual consent | Error handled; zero caps; invitation `CONSUMED` | JVM + Emulator |
| 6 | Explicit `Forget` of `ACTIVE` (`forgetActivePeer`) | Clears caps, closes session, deletes `ACTIVE` row only; refuses `REVOKED` | Emulator |
| 7 | `Revoke` remains permanent | Tombstone preserved; `Forget`, new QR, and `RECONNECT` all blocked | Emulator |
| 8 | Legacy `PENDING` cleanup | Untrusted, 0 caps, blocks reconnect/overwrite until explicit discard | Emulator |
| 9 | New QR after `Forget` vs. blocked after `Revoke` | Succeeds after `Forget`; blocked with generic `0x06(0x0004)` after `Revoke` | Emulator |
| 10 | Pairing conflict with existing `ACTIVE` | Never overwrites; local prompt requires `Forget` first | Emulator |
| 11 | Stale or mismatched `original_pairing_hash` (`T`) | Reconnect aborted (`0x06(0x0004)`); existing `ACTIVE` untouched | JVM |
| 12 | Directional capability authorization | A→B grant never implies B→A grant; server enforces all 5 checks per op | JVM |
| 13 | Same-connection post-consent handshake (Flow B) | Fresh nonces, same `raw_auth_token`, zero repeated `msg_type` | JVM |
| 14 | Future transport reconnect (Flow C) | New `raw_auth_token`, fresh nonces, `T` bound in `R` | JVM |
| 15 | Lost final proof (`0x13`) | Responder caps stay `{}`; zero unauthorized requests served | JVM |
| 16 | Invitation consumed after any failure/timeout/disconnect | Second attempt rejected (`0x06(0x0005)`); requires fresh QR | JVM |
| 17 | Generic external error codes | Unknown / `ACTIVE` / `REVOKED` / legacy `PENDING` all return `0x06(0x0004)` | JVM |
| 18 | 80-bit SAS derivation & comparison | Deterministic 20 hex chars matching `SHA-256(LP("PROJECTLINK-PAIR-V1-SAS")\|\|LP(T))[0..9]` | JVM (shared KT/.NET vectors) |
| 19 | Missing/`null`/empty `raw_auth_token` | Fail closed `0x06(0x0007)`; zero empty fallback | JVM |
| 20 | Compressed EC point / safe `uint32_be` overflow / fuzz | Rejected cleanly before signed-int conversion or allocation | JVM (shared KT/.NET vectors) |
| 21 | Sensitive action authorization separation | Valid `RECONNECT` identity proof alone cannot invoke high-risk action | JVM |
| 22 | Cancel vs. incoming `0x05` race under `stateLock` | Serialized cleanly; zero unintended `ACTIVE` write | JVM |

### 9.2 Mandatory Physical-Phone Tests (Not Proven by JVM/Emulator)

| # | Scenario | Expected Result |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality | `SHA-256(token)` identical on both phones |
| P2 | Preliminary independent-connection token smoke test | ≥10 fresh connections observed (**smoke test only — NOT proof of uniqueness/entropy**) |
| P3 | Three-device relay attack (`A ↔ M ↔ B`) | `A↔M` and `M↔B` tokens differ; relayed pairing fails closed |
| P4 | API 26–35 + Play Services matrix | Verify token contract/reliability and fail-closed errors |
| P5 | 80-bit SAS + Device Details full 64-hex comparison UI | Clear "Phone showing QR" / "Phone scanning QR" labels readable on small phones |
| P6 | Offline / airplane-mode-only Nearby pairing & reconnect | Works with Wi-Fi + Bluetooth radios on and zero internet |
| P7 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Honest `KeySecurityLevel` reporting on physical hardware |
| P8 | Real Android D2D backup migration | Trust DB, WAL/SHM sidecars, and identity metadata do **not** migrate |
| P9 | Real camera QR scan + `CAMERA` prompt timing | Offline scan works; permission requested only on tap |

---

## 10. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** `getRawAuthenticationToken()` documented contract (currently describes headless auth without proving min length or entropy) and cross-version reliability (Section 2.1). **No invented token length and no prototype `ping_pong` exception.** Alternative reviewed channel binding is mandatory if contract cannot be established.
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey (Section 4.2).
- **`U-3`:** Review proposed **80-bit SAS** (`20` hex chars, `5×4` groups) derivation and UI assumptions ("Phone showing QR" / "Phone scanning QR"; full 64-hex in Device Details; Section 4.2 & 4.3 Step 8).
- **`U-4`:** Low-S ECDSA normalization policy given Android Keystore `SHA256withECDSA` behavior (Section 3.4).
- **`U-5`:** Storage API & legacy cleanup decisions following removal of new persisted `PENDING`: approve `forgetActivePeer` (`ACTIVE`-only delete), legacy `PENDING` explicit discard UX, and ensure ordinary `Forget` never touches `REVOKED` tombstones (Section 5).
- **`U-6`:** Retry/cooldown tuning (3 fails, 60 s → 15 min cap) and revoked-peer temporary-session policy (Section 8).
- **`U-7`:** Ratify device identity key authentication policy (`setUserAuthenticationRequired(false)` for routine auth/reconnect + separate auth/keys for high-risk capabilities; Section 7).
- **`U-8`:** Select offline Play-Services-free QR library (`CameraX + zxing-core` vs. alternative) & `CAMERA` timing (Section 8).
- **`U-9`:** Future Windows/LAN TLS 1.3 mTLS compatibility & physical D2D migration test.
- **`U-10` (New):** **End-to-end encrypted data channel** providing payload confidentiality/integrity for future file, screen, clipboard, and control data across Nearby, LAN, and future Windows/remote transports (authenticated signatures alone do NOT protect payloads against a terminating relay; Section 2.3).

---

## 11. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0 (Task 3.3A) | 2026-12-28 | Antigravity | Initial codebase audit and pairing design. |
| Revision 1 (Task 3.3A Rev 1) | 2026-12-28 | Antigravity | QR-only pairing proposal, `PENDING`/`ACTIVE` model, strict tombstones, backup rules. |
| Revision 2 (Task 3.3B) | 2026-12-28 | Antigravity | `uint16_be` version, 82 B + 16 B = 98 B QR payload, `endpoint_tag`, no `INSERT OR REPLACE`, backup rules. |
| Revision 2 notes (Tasks 3.3C–3.3E.3) | 2026-12-28 | Antigravity | Local identity bootstrap, v1 two-phone test (`7442`), `LINKPROTO` v2, automated CI vs. pending offline/v2 checks. |
| Revision 3 (Task 3.3G) | 2026-12-29 | Antigravity | Formalized `LKPR` binary framing, mandatory `raw_auth_token` (`U-1`), two-stage QR pairing (`E`, `T`, `qr_tag`), `RECONNECT` (`R`), key-auth policy (`U-7`), retry/DoS scoping. |
| Revision 3.1 (Task 3.3G.1) | 2026-12-29 | Antigravity | Split `RECONCILE_STATE` into `0x14`/`0x15`/`0x16`, mandatory bilateral verify, expiry/clock-rollback, effective caps separation. |
| **Revision 3.2 (Task 3.3G.2)** | **2026-12-29** | **Antigravity** | **Incorporated Claude Account 1's second adversarial review (2026-12-29) & ChatGPT's independent assessment:** removed persisted `PENDING` from new pairing flow (in-memory attempt, atomic `stateLock`, direct conflict-safe `ACTIVE` write after mutual consent + `T`); handled one-sided `ACTIVE` / crashes / cancel-vs-consent races; defined `Forget` (`forgetActivePeer`), `Revoke`, and legacy `PENDING` distinctly; generic remote error `0x06(0x0004)` (no DB-state oracle); bound directional capability grants + version + `T` into `PAIR_CONSENT`; bound original `T` + directional grants directly into `RECONNECT` (`R`, `0x12`, `0x13`); removed `0x14`/`0x15`/`0x16` & unsigned terminal `PAIR_ABORT`; clarified Flows A/B (same connection) / C (new connection) & 5-point server-side capability check; proposed 80-bit SAS (`U-3`); immediate Scanner `qr_secret` zeroing; invitation consumed on every failure; 30 s / 60 s monotonic timeouts; compressed-point rejection; safe `uint32_be` handling; shared KT/.NET vectors; exact `"LK1:"` + 32-hex `endpoint_tag` encoding; updated `U-5`; added **`U-10`** (E2E data channel); kept **`U-1`** hard blocker. **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`.** |
