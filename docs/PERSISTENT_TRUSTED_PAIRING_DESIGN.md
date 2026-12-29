# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.1, Revision 3)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT & RECONCILIATION PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3 (updated in Task 3.3G.1 with ChatGPT's independent consistency corrections)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 (second security review pending) & ChatGPT (independent review)
**Prior External Review:** Claude Account 1 completed its first adversarial security review (2026-12-28) and approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` schema/foundations & backup exclusions). **NO pairing, QR, reconnect, or reconciliation protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `772b7fef584938633be14e2f66a2daaec3a8d49e` (15 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, pairing wire protocol (`LKPR`), Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` advertising, trusted reconnect, `PENDING` → `ACTIVE` promotion/reconciliation, and any schema migration beyond `TrustedDeviceSchema` v1.

---

## 1. Existing Architecture & Implementation Boundary

Verified implementation status on `feat/android-nearby-prototype` (`3d1e5790a00c18c33509de75c45a18ea9331c666`):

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
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** | `trust/TrustedDeviceSchema.kt`, `SqliteTrustedDeviceStore.kt`, `res/xml/` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `LocalIdentityBootstrap.kt`, `PrototypeViewModel.kt`, `HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `PrototypeViewModel.kt`, `NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| Nearby `getRawAuthenticationToken()` reading/binding | **NOT IMPLEMENTED** (`NearbyConnectionsAdapter.kt` currently uses `authenticationDigits` only) | Deferred pending Section 2.1 validation |
| QR pairing protocol (`LKPR`), screens & `CAMERA` permission | **NOT APPROVED / NOT IMPLEMENTED** | Deferred |
| Trusted reconnect (`RECONNECT`) & `PENDING` → `ACTIVE` reconciliation | **NOT APPROVED / NOT IMPLEMENTED** | Deferred |
| File transfer, backend, accounts, Windows companion | **Not implemented** | `server/`, `web/`, `windows/` contain `.gitkeep` only |

---

## 2. Nearby Connection Binding (`getRawAuthenticationToken()`)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

Revision 2's optional `raw_auth_token_or_empty` approach is **removed**. A silent empty-token fallback would allow a three-device relay attack to bridge two separate Nearby connections without breaking the transcript hash.

### 2.1 Mandatory Fail-Closed Requirements

1. **Mandatory value:** Both first-time QR pairing and trusted reconnect (when using Nearby Connections) **require** a valid `raw_auth_token` obtained locally from `ConnectionInfo.getRawAuthenticationToken()` for the active connection.
2. **Never transmitted, logged, or persisted:** The raw token must never be placed in a wire message, written to logs/crash reports, or stored in SQLite/preferences.
3. **Fail closed:** If `getRawAuthenticationToken()` returns `null`, is empty, or fails validation, the device must **abort the pairing/reconnect attempt immediately** with an explicit error. **Never** fall back silently to an empty byte array or to `authenticationDigits`.
4. **Bound into canonical transcripts:** Included via `LP(raw_auth_token)` in `E`, `T`, and `R` (Sections 3 and 5).
5. **No unverified API guarantees:** Google's public Nearby Connections API documentation describes `getRawAuthenticationToken()` as intended for **headless / programmatic authentication**. A guaranteed **minimum byte length, entropy formula, or uniqueness property is NOT established** by the documented contract currently cited.
6. **Minimum length UNRESOLVED (blocker `U-1`):** Revision 3 intentionally **does not invent a minimum byte length**. **No implementation may rely on an invented token length.** Minimum acceptable length and contract guarantees remain **UNRESOLVED** until verified against the official contract and supported devices.
7. **Mandatory alternative if contract cannot be established:** If a reliable documented channel-binding guarantee cannot be established across supported Android and Google Play Services versions, **silent optional binding is strictly prohibited** — an **alternative approved channel-binding mechanism is mandatory** (for example, TLS 1.3 mTLS with RFC 8446 / RFC 9266 exporter binding, or an approved secondary out-of-band confirmation mechanism). Tracked as blocker **`U-1`**.

### 2.2 Mandatory Physical-Device Verification Plan (`PENDING` — Not Yet Run)

1. **Same-connection equality:** On two physical phones connected via Nearby `P2P_POINT_TO_POINT`, compare the local `SHA-256(raw_auth_token)` (do not log raw bytes) on both endpoints; values **must** match identically.
2. **Preliminary independent-connection distinctness test:** Disconnect and establish ≥10 independent fresh connections across the same pair and across different pairs to check whether tokens vary across independent connections. **Note:** Ten distinct test connections are a **preliminary physical smoke test — NOT a proof of cryptographic uniqueness or entropy.**
3. **Missing/unusable token handling:** Verify via automated/mocked adapter test (and fault injection where practical) that `null`, empty, or malformed token results fail closed cleanly with zero silent fallback.
4. **Android & Play Services matrix:** Test across supported API spans (API 26–30, API 31–32, API 33–35) across differing Google Play Services versions and OEM builds.
5. **Three-device relay test:** Run a controlled relay test where Device M bridges two separate Nearby connections (`A ↔ M` and `M ↔ B`). Confirm `raw_auth_token(A↔M) != raw_auth_token(M↔B)` and that pairing fails closed when `M` forwards pairing messages unchanged.

---

## 3. Formal Binary Protocol & Cryptographic Specification

**`PROPOSED — NOT YET SECURITY-APPROVED`**

This specification is written to be independently implementable byte-for-byte in **Kotlin** and future **C#/.NET** with zero ambiguity. It is distinct from and does not replace the temporary `LINKPROTO|2` `PING`/`PONG` protocol.

### 3.1 Encoding Primitives

| Primitive | Exact Binary Representation |
| --- | --- |
| `uint8` | 1 unsigned byte |
| `uint16_be` | 2 unsigned bytes, big-endian (network byte order) |
| `uint32_be` | 4 unsigned bytes, big-endian |
| `LP(x)` | `uint32_be(byte_length(x)) \|\| x` (length in raw bytes, never characters) |
| Empty field | `LP(empty)` = `0x00 0x00 0x00 0x00` (4 zero bytes, 0 payload bytes). **Every empty optional field must still be serialized explicitly as `LP(empty)`** — never omitted. |
| ASCII constant | Strict 7-bit US-ASCII, exact case shown, no null terminator, no BOM, no trailing whitespace |
| `unverified_display_label` | Valid UTF-8 scalar values only, sanitized per `SafeDisplayLabel.sanitize()` (control & bidi stripped, whitespace collapsed, ≤40 Unicode code points, **and** hard-capped ≤120 UTF-8 bytes). **Never** included in any hash, signature, or HMAC input. |
| `nonce` | 32 raw bytes from platform CSPRNG (`SecureRandom` / `RandomNumberGenerator`), freshly generated per connection attempt, never reused |
| `spki_der` | Canonical DER-encoded X.509 `SubjectPublicKeyInfo` for NIST P-256 (`secp256r1`, OID `1.2.840.10045.3.1.7`), uncompressed point format (exact length **91 bytes**). |
| `spki_sha256` | `SHA-256(spki_der)` — exact **32 raw bytes** |
| `device_id` | Derived **locally only** as ASCII `"dev_"` + 64 lowercase hex chars of `spki_sha256`. **Never** transmitted as an authoritative credential. |

### 3.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

Every pairing, reconnect, and reconciliation wire message uses this fixed 11-byte header followed by positional `body` fields:

```text
frame =
    magic            (4 bytes, ASCII "LKPR")
    || version       (2 bytes, uint16_be = 0x0001)   // Pairing wire protocol v1 (defined in Design Rev 3)
    || msg_type      (1 byte,  uint8)
    || body_length   (4 bytes, uint32_be)
    || body          (exact body_length bytes)
```

> **Version note:** `version = 0x0001` is the **first** wire version of the pairing protocol (`LKPR`), which has never been shipped. Do not confuse it with **Design Revision 3** or with the temporary `LINKPROTO` v2 `PING`/`PONG` protocol.

**Frame size ceiling:** `11 + body_length <= 2,048 bytes` (max `body_length = 2,037 bytes`). All valid messages in Sections 4 and 5 are under 400 bytes complete.

### 3.3 Strict Receiver Parsing & Rejection Rules

Every receiver (Kotlin or C#/.NET) **must** reject the frame and abort the current pairing/reconnect session (without altering existing `ACTIVE` or `REVOKED` records) on **any** of:

1. `received_bytes.size < 11` or `received_bytes.size > 2,048`.
2. `magic != "LKPR"` (4 exact ASCII bytes).
3. `version != 0x0001` (no silent downgrade or fallback to any other version).
4. `msg_type` not in the registered table (Section 3.5) or not valid for the current protocol state and local role.
5. `body_length > 2,037` or `11 + body_length != received_bytes.size` (rejects both truncated frames and trailing bytes after `body`).
6. Any missing field, truncated `LP(x)`, or unconsumed trailing bytes inside `body` after parsing the exact ordered field list for `msg_type`.
7. Any fixed-length field with the wrong length (`invitation_id != 16 B`, `endpoint_tag != 16 B`, `nonce != 32 B`, `spki_sha256 != 32 B`, `pairing_hash != 32 B`, `qr_tag != 32 B`, `reason_code != 2 B`).
8. Duplicate fields: positional binary framing forbids named maps, so duplicate fields cannot exist inside one frame; **duplicate or out-of-order messages** — receiving the same `msg_type` more than once from the peer in the same session, or violating the exact state-machine sequence — **must** abort the session immediately (zero exceptions for any `msg_type`).
9. Invalid UTF-8 in `unverified_display_label`, or label exceeding 120 UTF-8 bytes.
10. Invalid `local_trust_state` string in `RECONCILE_TRUST_STATE` or unapproved/non-canonical `confirmed_capabilities_json` in `RECONCILE_ACTIVE_ACK`.

### 3.4 Cryptographic Primitives & Strict Verification Rules

- **Hash:** `SHA-256` (FIPS 180-4), 32-byte raw digest.
- **MAC:** `HMAC-SHA-256` (RFC 2104), 32-byte raw tag, verified **exclusively in constant time** (`MessageDigest.isEqual` on JVM/Android; `CryptographicOperations.FixedTimeEquals` on .NET).
- **Signature algorithm:** `ECDSA` over **NIST P-256 (`secp256r1`)** with `SHA-256` (`SHA256withECDSA` in Java/Android JCA; `ECDsa.VerifyData(data, sig, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)` in .NET).
- **SPKI validation (all peers, every session):**
  - Exact NIST P-256 curve parameter equivalence (`ECFieldFp`, prime `p`, `a`, `b`, generator `G`, order `n`, cofactor `h = 1`).
  - Reject `POINT_INFINITY`, out-of-range coordinates, off-curve points, compressed points (if non-canonical), explicit curve encodings, RSA, P-384, P-521, Ed25519, and any non-canonical re-encoding.
  - Note: Matches the existing verified `IdentityFingerprint.validateP256SpkiDer()` foundation.
- **Signature encoding:** Strict ASN.1 DER `SEQUENCE { r INTEGER, s INTEGER }` (minimal positive big-endian integers, no BER indefinite lengths, no trailing bytes, no raw IEEE P1363 `r||s`).
- **Low-S malleability note:** Android Keystore `SHA256withECDSA` does not guarantee low-S normalization. Implementations **must** validate strict DER encoding and **must never** rely on raw signature byte uniqueness as a replay cache key (replay protection comes from fresh nonces, single-use `invitation_id`, `raw_auth_token`, and transcript hashes). Whether to require low-S normalization (requiring issuer-side normalization before sending) is tracked in **`U-4`**.
- **Self-pairing prevention:** Reject if `issuer_spki_sha256 == scanner_spki_sha256` (or `initiator_spki_sha256 == responder_spki_sha256`) using constant-time comparison.

### 3.5 Domain Constants, Roles, Modes & Registered `msg_type` Table

**ASCII Mode Values:**
- `"QR_FIRST_PAIR"` — first-time QR pairing (Section 4)
- `"RECONNECT"` — trusted reconnect and optional reconciliation (Section 5)

**Role Values (ALWAYS derived from local `connectionInfo.isIncomingConnection`, NEVER from peer input):**

| Mode | Local `isIncomingConnection` | Local Role String | Expected Peer Role |
| --- | --- | --- | --- |
| `QR_FIRST_PAIR` | `true` | `"ISSUER"` | `"SCANNER"` |
| `QR_FIRST_PAIR` | `false` | `"SCANNER"` | `"ISSUER"` |
| `RECONNECT` | `true` | `"RESPONDER"` | `"INITIATOR"` |
| `RECONNECT` | `false` | `"INITIATOR"` | `"RESPONDER"` |

If the locally derived role does not match the user's initiated UI role (e.g., QR issuer somehow placed an outgoing connection, or scanner accepted an incoming connection), **abort immediately**.

**Registered `msg_type` Values (`uint8` — each permitted at most ONCE per peer per session):**

| Code | Name | Direction | Mode | Valid State Position |
| --- | --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | `QR_FIRST_PAIR` | Stage 1 (first message) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | `QR_FIRST_PAIR` | Stage 1 (after `0x01`) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | `QR_FIRST_PAIR` | Stage 2 (after Step 3) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | `QR_FIRST_PAIR` | Stage 2 (after Step 5) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | `QR_FIRST_PAIR` | Step 8 (after local `PENDING` commit) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal) | Either | Any state (terminates session) |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | `RECONNECT` | Phase 1 (first message) |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | `RECONNECT` | Phase 1 (after `0x11`) |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | `RECONNECT` | Phase 1 (after `0x12`) |
| `0x14` | `RECONCILE_TRUST_STATE` | Both directions (once each) | `RECONNECT` | Phase 2 (mandatory after `0x13`) |
| `0x15` | `RECONCILE_ACTIVE_ACK` | Both directions (once each) | `RECONNECT` | Phase 3 (mandatory after both `0x14` when neither side cancelled/expired/revoked) |
| `0x16` | `RECONCILE_CANCEL_PAIRING` | Both directions (terminal) | `RECONNECT` | Phase 2/3 (after `0x13`, authenticated post-consent cancel) |

**`PAIR_ABORT` Reason Codes (`uint16_be`):**
`0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_FAILED`, `0x0005` `INVITATION_INVALID_OR_EXPIRED`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `PEER_REVOKED`, `0x0009` `STATE_CONFLICT`, `0x000A` `STORAGE_ERROR`, `0x000B` `RATE_LIMITED`.

---

## 4. Two-Stage First-Time QR Pairing Specification

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No short-code or SAS fallback is permitted for first-time trusted pairing.*

### 4.1 QR Invitation Payload (98 Bytes Exact)

| Order | Field | Size (bytes) | Encoding | Purpose |
| ---: | --- | ---: | --- | --- |
| 1 | `version` | `2` | `uint16_be` (`0x0001`) | Exact pairing wire protocol version |
| 2 | `invitation_id` | `16` | CSPRNG raw bytes | Unique single-use invitation identifier |
| 3 | `issuer_spki_sha256` | `32` | SHA-256 raw bytes | Full hash of Issuer's canonical P-256 SPKI DER |
| 4 | `qr_secret` | `32` | CSPRNG raw bytes | One-time bearer secret (never sent plaintext, logged, or persisted) |
| 5 | `endpoint_tag` | `16` | CSPRNG raw bytes | Binds QR to Issuer's Nearby advertising endpoint metadata |

- **Base payload (without `endpoint_tag`):** `2 + 16 + 32 + 32 = 82 bytes`.
- **Complete payload (with `endpoint_tag`):** `82 + 16 = 98 bytes`.
- **Text encoding (when URI/text-encoded):** **Base64URL without padding** (RFC 4648 §5; 98 bytes → **131 characters**, no `=` padding).
- **Advertising binding:** Issuer advertises `endpoint_tag` (never `qr_secret`). Scanner filters discovered endpoints by exact `endpoint_tag` match before calling `requestConnection()`. `endpoint_tag` is an observable selection hint — **never** a secret authentication factor.
- **Expiry:** Monotonic local clock on Issuer (`SystemClock.elapsedRealtime()`), provisional **120 seconds (2 minutes)**.
- **Single-use & concurrency:** Maximum **one active invitation** per Issuer at a time; atomic in-memory state transition `UNUSED → IN_USE` when accepting the first valid `PAIR_INIT`. Any second concurrent scanner is rejected with `PAIR_ABORT(0x0005)` (if not rate-limited). An invitation is permanently consumed (`CONSUMED`) once pairing succeeds or expires/is cancelled.

### 4.2 Bearer Threat Model & Best-Effort Secret Handling

- **QR is a bearer invitation:** Anyone who sees, photographs, or copies the displayed QR obtains `qr_secret` and `endpoint_tag`. **The QR secret alone MUST NOT authenticate an unknown scanner.** Mutual verification of **both** full public-key fingerprints on **both** screens plus separate explicit consent is mandatory.
- **Best-effort memory zeroing:** After HMAC verification (pass **or** fail), both devices overwrite mutable `ByteArray` / `byte[]` copies of `qr_secret` with zeros (`Arrays.fill(secret, 0)`) and drop references **before** displaying the consent screen. **Important limitation:** Managed runtimes (ART/JVM, .NET GC) can copy or move objects during GC/compaction, so zeroing is **best-effort**, **not** a guarantee of physical memory erasure. **Never** convert `qr_secret` into an immutable `String` (except momentarily during QR decode/encode before immediate conversion to mutable bytes).

### 4.3 Canonical Transcripts `E`, `T`, and `qr_tag`

```text
E = SHA-256(
    LP("PROJECTLINK-PAIR-V1-EARLY")
    || LP(uint16_be(0x0001))               // 2 bytes: version
    || LP("QR_FIRST_PAIR")                 // ASCII mode
    || LP(invitation_id)                   // 16 bytes
    || LP(endpoint_tag)                    // 16 bytes
    || LP(raw_auth_token)                  // mandatory non-empty bytes (min len UNRESOLVED: U-1)
    || LP(issuer_spki_sha256)              // 32 bytes (pinned in QR)
    || LP(issuer_nonce)                    // 32 bytes CSPRNG
    || LP(scanner_nonce)                   // 32 bytes CSPRNG
)

T = SHA-256(
    LP("PROJECTLINK-PAIR-V1-FULL")
    || LP(uint16_be(0x0001))               // 2 bytes: version
    || LP("QR_FIRST_PAIR")                 // ASCII mode
    || LP(invitation_id)                   // 16 bytes
    || LP(endpoint_tag)                    // 16 bytes
    || LP(raw_auth_token)                  // mandatory non-empty bytes (min len UNRESOLVED: U-1)
    || LP(issuer_spki_sha256)              // 32 bytes
    || LP(scanner_spki_sha256)             // 32 bytes
    || LP(issuer_nonce)                    // 32 bytes CSPRNG
    || LP(scanner_nonce)                   // 32 bytes CSPRNG
    || LP(E)                               // 32 bytes (binds Stage 1 to Stage 2)
)

early_issuer_sig_input =
    LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER") || LP("STAGE:EARLY") || LP(E)

scanner_full_sig_input =
    LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:SCANNER") || LP("STAGE:FULL") || LP(T)

issuer_full_sig_input =
    LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:ISSUER") || LP("STAGE:FULL") || LP(T)

qr_tag_input =
    LP("PROJECTLINK-PAIR-V1-QR-TAG") || LP("ROLE:SCANNER") || LP(T)

qr_tag = HMAC-SHA-256(key = qr_secret, msg = qr_tag_input)   // 32 bytes
```

> **Open review note (`U-2`):** Whether to use direct `HMAC-SHA-256(qr_secret, qr_tag_input)` (above) or derive a dedicated MAC subkey via `HKDF-SHA-256` (RFC 5869) is flagged for Claude/ChatGPT review.

### 4.4 Exact Message-by-Message Ordering & Ordered Field Lists

**Stage 0 — Connection & Mandatory Binding (both phones):**
Both phones verify `isIncomingConnection` matches their role (`ISSUER` = `true`, `SCANNER` = `false`) and retrieve mandatory non-empty `raw_auth_token`. Any failure aborts immediately without transmitting any pairing message.

**Message 1 — `PAIR_INIT` (`msg_type = 0x01`, `SCANNER → ISSUER`):**
1. `LP(invitation_id)` — exact 16 bytes
2. `LP(scanner_nonce)` — exact 32 bytes (CSPRNG)
- *Identity disclosed:* **None.** Scanner does **not** reveal its public key, device ID, or label.
- *Issuer checks:* Active invitation exists, not expired, matches `invitation_id`, state `UNUSED` → atomically locks `IN_USE`. Generates fresh 32-byte `issuer_nonce`. Computes `E` and `issuer_early_sig`.

**Message 2 — `PAIR_ISSUER_HELLO` (`msg_type = 0x02`, `ISSUER → SCANNER`):**
1. `LP(issuer_spki_der)` — exact 91 bytes (canonical P-256 SPKI DER)
2. `LP(issuer_nonce)` — exact 32 bytes (CSPRNG)
3. `LP(issuer_early_sig)` — strict DER ECDSA signature over `early_issuer_sig_input`
4. `LP(issuer_display_label)` — UTF-8 sanitized label (≤120 bytes; `LP(empty)` if omitted)
- *Identity disclosed:* Issuer's public key (which Scanner already expects via QR's `issuer_spki_sha256`).

**Step 3 — Scanner Early Verification (local, before revealing Scanner identity):**
1. Validate `issuer_spki_der` is canonical NIST P-256 with valid curve point.
2. Compute `issuer_spki_sha256 = SHA-256(issuer_spki_der)` and verify constant-time equality with QR's `issuer_spki_sha256`.
3. Compute `E` and strictly verify `issuer_early_sig` against `issuer_spki_der`.
4. **If any check fails:** Send `PAIR_ABORT(0x0004)`, best-effort zero `qr_secret`, and abort **without** disclosing `scanner_spki_der` or `qr_tag`.

**Message 4 — `PAIR_SCANNER_PROOF` (`msg_type = 0x03`, `SCANNER → ISSUER`):**
1. `LP(scanner_spki_der)` — exact 91 bytes (canonical P-256 SPKI DER)
2. `LP(scanner_full_sig)` — strict DER ECDSA signature over `scanner_full_sig_input`
3. `LP(qr_tag)` — exact 32 bytes (`HMAC-SHA-256`)
4. `LP(scanner_display_label)` — UTF-8 sanitized label (≤120 bytes; `LP(empty)` if omitted)
- *Identity disclosed:* Scanner's public key (disclosed **only** after Issuer proved possession of the QR-pinned key bound to `raw_auth_token` and both fresh nonces).

**Step 5 — Issuer Full Verification (local):**
1. Re-check invitation is `IN_USE` and not expired (abort `0x0005` if expired).
2. Validate `scanner_spki_der` is canonical NIST P-256 with valid curve point; verify `scanner_spki_sha256 != issuer_spki_sha256`.
3. Query local DB by `scanner_spki_sha256`: if **`REVOKED`**, send `PAIR_ABORT(0x0008)` and abort immediately (never touch tombstone); if **`ACTIVE`**, send `PAIR_ABORT(0x0009)` and abort (never overwrite `ACTIVE`).
4. Compute `T`. Verify `qr_tag` using constant-time equality.
5. **Best-effort zero `qr_secret` immediately** (pass **or** fail).
6. Strictly verify `scanner_full_sig` against `scanner_spki_der`.
7. If any check failed, increment retry counter (Section 9), send `PAIR_ABORT(0x0004)`, and abort.

**Message 6 — `PAIR_ISSUER_PROOF` (`msg_type = 0x04`, `ISSUER → SCANNER`):**
1. `LP(issuer_full_sig)` — strict DER ECDSA signature over `issuer_full_sig_input`

**Step 7 — Scanner Full Verification (local):**
1. Verify `scanner_spki_sha256 != issuer_spki_sha256`.
2. Check local DB by `issuer_spki_sha256`: if **`REVOKED`**, send `PAIR_ABORT(0x0008)` and abort; if **`ACTIVE`**, send `PAIR_ABORT(0x0009)` and abort.
3. Strictly verify `issuer_full_sig` against `issuer_spki_der`.
4. **Best-effort zero `qr_secret` immediately** (pass **or** fail).

**Step 8 — Mutual Identity Confirmation & Explicit Consent (both phones):**
- **Display requirement:** Both phones display **both** full 64-character lowercase hex SHA-256 fingerprints (`This Device` and `Other Device`) formatted as 16 four-character groups (`XXXX XXXX XXXX XXXX ...`, **full 256 bits — no truncation**), alongside a clear warning that peer display labels are unverified.
- *Shortened fingerprint rule:* Revision 3 **does not permit a truncated fingerprint** as the sole confirmation value. Any future shortened visual fingerprint requires an explicit cryptographic derivation, collision-resistance calculation, and separate security review (`U-3`).
- Trust **cannot** proceed if either user cannot confirm both fingerprints match or taps Cancel.
- Once local user taps **Trust This Device**: see **Section 6** for the exact `PENDING` persistence and `PAIR_CONSENT` rules. **Activation boundary:** Even after both phones exchange valid `PAIR_CONSENT` on the initial connection, **effective session capabilities remain empty (`{}`)** — the connection transitions to a fresh `RECONNECT` handshake executing mandatory `0x11 → 0x12 → 0x13 → 0x14 → 0x15` (Sections 5 & 6) before any capability becomes usable.

**Message 8a — `PAIR_CONSENT` (`msg_type = 0x05`, both directions independently after local user tap):**
1. `LP(consent_sig)` — strict DER ECDSA signature over:
   `LP("PROJECTLINK-PAIR-V1-CONSENT") || LP("ROLE:<ISSUER|SCANNER>") || LP(T)`

**Message `PAIR_ABORT` (`msg_type = 0x06`, terminal in either mode):**
1. `LP(uint16_be(reason_code))` — exact 2 bytes
2. `LP(abort_sig)` — either `LP(empty)` (when sent before peer key verification completes) **or** strict DER ECDSA signature over:
   `LP("PROJECTLINK-PAIR-V1-ABORT") || LP("ROLE:<local_role>") || LP(context_hash) || LP(uint16_be(reason_code))`
   where `context_hash` is `T` (in `QR_FIRST_PAIR`), `R` (in `RECONNECT`), or `E` (during early Stage 1 before `T` exists).
- *Unauthenticated abort rule:* An unsigned `PAIR_ABORT` terminates only the current in-memory connection attempt — it **never** modifies, deletes, or revokes persisted database rows.

---

## 5. Trusted Reconnect Protocol (`RECONNECT` Mode)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

Completely independent from QR pairing. Uses **NO** QR invitation, **NO** `invitation_id`, **NO** `endpoint_tag`, and **NO** `qr_secret`.

### 5.1 Preconditions & Invariants

1. User selects an existing saved peer (`ACTIVE`, or `PENDING` strictly for reconciliation per Section 6).
2. Both devices already store the peer's canonical P-256 `spki_der` and derived `device_id`.
3. Locally derived role comes strictly from `connectionInfo.isIncomingConnection` (`false` → `"INITIATOR"`, `true` → `"RESPONDER"`).
4. Mandatory non-empty `raw_auth_token` from the current connection (same fail-closed requirement as Section 2.1; `U-1`).
5. Fresh 32-byte CSPRNG `initiator_nonce` and `responder_nonce` on every connection.
6. **Unknown peers** are rejected immediately (cannot become trusted via `RECONNECT`).
7. **`REVOKED` peers** are rejected immediately (`PAIR_ABORT(0x0008)`); tombstone is never deleted or modified.
8. **`PENDING` peers** receive **zero capabilities** until reconciliation (Section 6) completes with bilateral `ACTIVE` confirmation.
9. **Failed reconnects** never erase, downgrade, or overwrite an existing `ACTIVE` record.
10. **Stale signatures** from any earlier connection fail because `R` binds fresh `initiator_nonce`, `responder_nonce`, and `raw_auth_token`.

### 5.2 Canonical Reconnect Transcript Hash `R`

```text
R = SHA-256(
    LP("PROJECTLINK-RECONNECT-V1-FULL")
    || LP(uint16_be(0x0001))               // 2 bytes: version
    || LP("RECONNECT")                     // ASCII mode
    || LP(raw_auth_token)                  // mandatory non-empty bytes (min len UNRESOLVED: U-1)
    || LP(initiator_spki_sha256)           // 32 bytes (stored expected key)
    || LP(responder_spki_sha256)           // 32 bytes (stored expected key)
    || LP(initiator_nonce)                 // 32 bytes CSPRNG
    || LP(responder_nonce)                 // 32 bytes CSPRNG
)

responder_reconnect_sig_input =
    LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:RESPONDER") || LP("MODE:RECONNECT") || LP(R)

initiator_reconnect_sig_input =
    LP("PROJECTLINK-PAIR-V1-SIG") || LP("ROLE:INITIATOR") || LP("MODE:RECONNECT") || LP(R)
```

### 5.3 Ordered Reconnect Messages

**Message 1 — `RECONNECT_INIT` (`msg_type = 0x11`, `INITIATOR → RESPONDER`):**
1. `LP(initiator_spki_sha256)` — exact 32 bytes
2. `LP(responder_spki_sha256)` — exact 32 bytes
3. `LP(initiator_nonce)` — exact 32 bytes (CSPRNG)
- *Responder checks:* `responder_spki_sha256` equals local fingerprint; `initiator_spki_sha256 != responder_spki_sha256`; lookup `initiator_spki_sha256` in local DB → reject unknown (`0x0004`), reject `REVOKED` (`0x0008`), allow `ACTIVE` (or `PENDING` strictly for reconciliation). Generate fresh 32-byte `responder_nonce`. Compute `R` and `responder_reconnect_sig`.

**Message 2 — `RECONNECT_RESPONDER_PROOF` (`msg_type = 0x12`, `RESPONDER → INITIATOR`):**
1. `LP(responder_nonce)` — exact 32 bytes (CSPRNG)
2. `LP(responder_reconnect_sig)` — strict DER ECDSA signature over `responder_reconnect_sig_input`
- *Initiator checks:* Compute `R` using the **locally stored** `responder_spki_der` (never a peer-supplied key!). Strictly verify `responder_reconnect_sig`. Confirm peer is still `ACTIVE` (or `PENDING` for reconciliation) and not `REVOKED`.

**Message 3 — `RECONNECT_INITIATOR_PROOF` (`msg_type = 0x13`, `INITIATOR → RESPONDER`):**
1. `LP(initiator_reconnect_sig)` — strict DER ECDSA signature over `initiator_reconnect_sig_input`
- *Responder checks:* Strictly verify `initiator_reconnect_sig` using the **locally stored** `initiator_spki_der`. Re-verify peer is not `REVOKED`.

**Exact mandatory `RECONNECT` sequence (NO shortcut for `ACTIVE`/`ACTIVE`):**
```text
0x11 RECONNECT_INIT
  -> 0x12 RECONNECT_RESPONDER_PROOF
  -> 0x13 RECONNECT_INITIATOR_PROOF
  -> 0x14 RECONCILE_TRUST_STATE (both directions, once each)
  -> 0x15 RECONCILE_ACTIVE_ACK  (both directions, once each)  [OR terminal 0x16 / 0x06]
```

**Mandatory post-proof step (ALL trusted reconnects, including `ACTIVE`/`ACTIVE`):**
- An `ACTIVE` row alone **MUST NOT** bypass bilateral confirmation.
- **Every** trusted reconnect **must** complete Phase 2 (`0x14 RECONCILE_TRUST_STATE` in both directions) and Phase 3 (`0x15 RECONCILE_ACTIVE_ACK` in both directions) bound to the fresh `R` and matching `original_pairing_hash` (`T`) — see **Section 6.2** and **Section 6.6** — before **any** effective capability becomes usable for the current session.
- If **either** side is `PENDING`, `PENDING_EXPIRED`, `cancellation-pending`, or `REVOKED`, Phase 3 (`0x15`) is NOT reached (except when a valid non-expired `PENDING` peer cleanly promotes to `ACTIVE` in Phase 2 first) and effective capabilities remain **`{}`**.

---

## 6. `PENDING`, Consent, Bilateral Confirmation & Effective Capabilities

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *Do NOT assume two independent SQLite databases can commit atomically.*

### 6.1 Distinct State Separation

| State | Location | Meaning | Effective Session Capabilities |
| --- | --- | --- | --- |
| Local user consent | RAM | Local user tapped **Trust This Device** | **NONE (`{}`)** |
| Peer consent received | RAM | Verified `PAIR_CONSENT` arrived for current `T` | **NONE (`{}`)** |
| Persisted `PENDING` | SQLite (`status = 'PENDING'`) | Local consent persisted with `pairing_hash = T` (before transmitting `PAIR_CONSENT`) | **NONE (`{}`)** |
| `PENDING_EXPIRED` | Derived locally (durable form blocked on `U-5`) | `PENDING` past TTL or clock rollback detected | **NONE (`{}`)** |
| `cancellation-pending` | Logical state (durable form blocked on `U-5`) | Local user cancelled after sending `PAIR_CONSENT`; awaiting `0x16` delivery or explicit Revoke | **NONE (`{}`)** |
| Local `ACTIVE` | SQLite (`status = 'ACTIVE'`) | Promoted after valid peer confirmation + non-expired check (retains `T`) | **NONE (`{}`) until Phase 2+3 succeed on THIS session** |
| Bilateral `ACTIVE` (current session) | Verified in RAM via `0x14` + `0x15` bound to fresh `R` | Both peers proved key + matching `T` + `ACTIVE` + agreed caps **on this connection** | Intersection grant (max `{"ping_pong":true}`) |
| `REVOKED` | SQLite tombstone (`status = 'REVOKED'`) | Permanent local revocation of `spki_sha256` | **NONE (`{}`) — always wins** |

> **Schema blocker (`U-5`, no migration performed in Task 3.3G.1):** Current `TrustedDeviceSchema` v1 supports `PENDING | ACTIVE | REVOKED`, `created_at_epoch_ms`, `pairing_hash` (32 B), and zero caps for `PENDING`/`REVOKED`. It has **no** `last_known_epoch_ms`, `pending_expires_at`, `consent_transmitted`, or `cancellation_pending` columns, and blocks deleting `ACTIVE` rows directly. Therefore, durable cross-reboot clock-rollback protection and durable post-consent cancellation tracking remain **explicit blockers (`U-5`)** pending an approved `TrustedDeviceSchema` v2 migration.

### 6.2 Mandatory Ordering & Exact Reconciliation Messages (No Duplicate `msg_type`)

1. **Peer consent before local consent:** If `0x05 PAIR_CONSENT` arrives before the local user taps **Trust This Device**, hold it **in memory only** — do **not** insert `PENDING`, persist anything, or activate capabilities. Discard on cancel/disconnect.
2. **Persist `PENDING` BEFORE sending `0x05 PAIR_CONSENT`:** After local user taps **Trust This Device**, commit `PENDING` (`pairing_hash = T`, `capabilities_json = '{}'`, conflict-safe — never `INSERT OR REPLACE`) **first**. Only after commit succeeds may the device transmit signed `0x05 PAIR_CONSENT`.
3. **Consent alone never activates capabilities:** Receiving `0x05 PAIR_CONSENT` alone **never** grants effective capabilities.
4. **No activation from old `READY` / cached messages:** Every message is bound to the current fresh `R` and accepted at most once per peer per session.

**Phase 2 — Initial Trust-State Exchange: `RECONCILE_TRUST_STATE` (`msg_type = 0x14`, both directions, once each, mandatory after `0x13`):**
1. `LP(original_pairing_hash)` — exact 32 bytes (`T`)
2. `LP(local_trust_state)` — ASCII: `"PENDING"` | `"PENDING_EXPIRED"` | `"ACTIVE"` | `"REVOKED"`
3. `LP(reconcile_state_sig)` — strict DER ECDSA over:
   ```text
   LP("PROJECTLINK-RECONCILE-V1-STATE")
   || LP("ROLE:<INITIATOR|RESPONDER>")
   || LP(R)
   || LP(original_pairing_hash)
   || LP(local_trust_state)
   ```

*(Pre-check before constructing `0x14`: if local status is `PENDING`, run the expiry & clock-rollback check in Section 6.5 first so expired records report `"PENDING_EXPIRED"`, never `"PENDING"`. If local status is `cancellation-pending`, do **not** send `0x14("ACTIVE")` — send `0x16 RECONCILE_CANCEL_PAIRING` instead! If local status is `REVOKED`, send `0x06 PAIR_ABORT(0x0008)` / `0x14(..., "REVOKED")` and terminate immediately.)*

**Phase 2 Transition Matrix (ALL combinations, matching `original_pairing_hash == T` required):**

| Local State | Verified Peer `0x14` State | Precondition Check | Local DB Transition | Next Protocol Message | Effective Session Caps |
| --- | --- | --- | --- | --- | --- |
| `ACTIVE` | `ACTIVE` | Both not `REVOKED`, `T` matches | None (remains `ACTIVE`) | Send `0x15 RECONCILE_ACTIVE_ACK` | `{}` until peer `0x15` verified |
| `ACTIVE` | `PENDING` | `T` matches; peer claims non-expired | None (remains `ACTIVE`) | Wait for peer promotion & `0x15`, send `0x15` only if peer valid (if peer fails/expires → no caps) | `{}` until peer `0x15` verified |
| `PENDING` | `ACTIVE` | **Local `PENDING` NOT expired & no clock rollback**; `T` matches | Promote local `PENDING → ACTIVE` (retain `T`, DB cap max `{"ping_pong":true}`) | Send `0x15 RECONCILE_ACTIVE_ACK` | `{}` until peer `0x15` verified |
| `PENDING` | `PENDING` | **Local `PENDING` NOT expired & no clock rollback**; `T` matches | Promote local `PENDING → ACTIVE` (retain `T`, DB cap max `{"ping_pong":true}`) | Send `0x15 RECONCILE_ACTIVE_ACK` | `{}` until peer `0x15` verified |
| `PENDING` | `PENDING_EXPIRED` | `T` matches | **Do NOT promote** (remains `PENDING`, 0 caps) | Send `0x06 PAIR_ABORT(0x0005)` | `{}` |
| `PENDING_EXPIRED` | Any | Local expired or clock rollback | **Do NOT promote** (0 caps; never delete silently) | Already sent `PENDING_EXPIRED`; send `0x06 PAIR_ABORT(0x0005)` | `{}` |
| `ACTIVE` | `PENDING_EXPIRED` | `T` matches | Keep local DB row unchanged (do NOT silently erase `ACTIVE`) | Send `0x06 PAIR_ABORT(0x0005)`; prompt user to re-pair or revoke | `{}` |
| Any | `REVOKED` | Peer tombstone signaled | **Do NOT promote or reactivate**; preserve local tombstone if any | Send `0x06 PAIR_ABORT(0x0008)` & terminate; warn user | `{}` |
| `REVOKED` | Any | Local tombstone always wins | Unchanged (`REVOKED`, 0 caps) | Send `0x06 PAIR_ABORT(0x0008)` & terminate | `{}` |
| Any | Any with `T_peer != T_local` | Mismatch | Unchanged (never overwrite `pairing_hash`) | Send `0x06 PAIR_ABORT(0x0009)` & terminate | `{}` |

*(If a crash occurs right between local DB commit `PENDING → ACTIVE` and sending `0x15`, the next fresh `RECONNECT` cleanly enters `ACTIVE` / `PENDING` above. Note: in `ACTIVE` / `PENDING`, the `ACTIVE` device sends its own `0x15` only after verifying `0x14` + `T` match, and enables effective capabilities **strictly** after receiving and verifying the peer's fresh `0x15`!)*

**Phase 3 — Final Bilateral `ACTIVE` Acknowledgement: `RECONCILE_ACTIVE_ACK` (`msg_type = 0x15`, both directions, once each):**
1. `LP(original_pairing_hash)` — exact 32 bytes (`T`)
2. `LP(confirmed_capabilities_json)` — canonical ASCII (`'{"ping_pong":true}'` or `'{}'`)
3. `LP(active_ack_sig)` — strict DER ECDSA over:
   ```text
   LP("PROJECTLINK-RECONCILE-V1-ACK")
   || LP("ROLE:<INITIATOR|RESPONDER>")
   || LP(R)
   || LP(original_pairing_hash)
   || LP(confirmed_capabilities_json)
   ```

**Phase 3 Precondition & Result:**
- Sender emits `0x15` **only** when local status is `ACTIVE` (not `REVOKED`, not `PENDING`, not `PENDING_EXPIRED`, not `cancellation-pending`) and `0x14` matched `T`.
- Receiver verifies `0x15` strictly against stored peer key, fresh `R`, matching `T`, and canonical `confirmed_capabilities_json`.
- **Only after** both sides have sent **and** verified `0x15` on **this** session do effective session capabilities become enabled (Section 6.6).

### 6.3 Interruption Recovery Table (Every Stage)

| Drop / Crash Point | Phone A State | Phone B State | Safe Recovery Behavior |
| --- | --- | --- | --- |
| Before `0x05 PAIR_CONSENT` sent (Steps 0–7) | Nothing persisted | Nothing persisted | Safe; start fresh QR pairing. |
| After A persisted `PENDING`, before A transmitted `0x05` | `PENDING` (0 caps) | Nothing persisted | Safe to remove A's `PENDING` explicitly (consent never left A). |
| After A sent `0x05`, before B received/persisted | `PENDING` (0 caps) | Nothing persisted | Do NOT silently delete A's `PENDING`; retry fresh QR pairing or cancel/expire safely (Sections 6.4–6.5). |
| Both persisted `PENDING` & exchanged `0x05`, drop before `0x14` | `PENDING` (0 caps) | `PENDING` (0 caps) | Fresh `RECONNECT` + `0x14` + `0x15` resolves safely if neither expired. |
| A promoted `ACTIVE`, B still `PENDING` (drop before B's `0x15`) | `ACTIVE` (effective caps `{}`) | `PENDING` (0 caps) | Fresh `RECONNECT` + `0x14` + `0x15` converges B (if non-expired) and enables caps bilaterally. |
| Both `ACTIVE`, drop during `0x14` or `0x15` | `ACTIVE` (effective caps `{}`) | `ACTIVE` (effective caps `{}`) | Effective caps stay `{}` until a fresh `RECONNECT` completes `0x14` + `0x15`. |
| One side revoked while peer is offline | `REVOKED` tombstone | Locally `ACTIVE` (effective caps `{}` when offline) | Next contact fails closed at `REVOKED` side (`0x06(0x0008)`). |

### 6.4 Cancellation Before & After `PAIR_CONSENT` Transmission

- **Before `0x05 PAIR_CONSENT` transmission:** Nothing left the device. Best-effort zero `qr_secret`, send `0x06 PAIR_ABORT(0x0001)`, leave no persisted row.
- **After `0x05 PAIR_CONSENT` transmission (authenticated `0x16 RECONCILE_CANCEL_PAIRING`):**
  - **Sender-side state:** Do **NOT** silently delete local `PENDING`. Mark logical state as **`cancellation-pending`** (zero effective capabilities; refuse to send `0x15` for `T`). **Does NOT automatically write `REVOKED`** — permanent `REVOKED` occurs **only** if the user explicitly selects **Revoke**. (Durable persistence of `cancellation-pending` requires approved schema v2 — blocker **`U-5`**.)
  - **Exact cancellation message (`msg_type = 0x16`, terminal inside a fresh `RECONNECT` session after `0x13`):**
    1. `LP(original_pairing_hash)` — exact 32 bytes (`T`)
    2. `LP(cancel_sig)` — strict DER ECDSA over:
       ```text
       LP("PROJECTLINK-RECONCILE-V1-CANCEL")
       || LP("ROLE:<INITIATOR|RESPONDER>")
       || LP(R)
       || LP(original_pairing_hash)
       ```
  - **Receiver-side transition (after verifying `cancel_sig`, fresh `R`, and matching `T`):**
    - If receiver is **`PENDING`**: delete **only** that matching `PENDING` row (never touch `REVOKED` tombstones), set effective caps to **`{}`**, and terminate cleanly.
    - If receiver is **`ACTIVE`** (due to an earlier asymmetric commit): keep effective caps at **`{}`** and terminate cleanly. **Do NOT silently turn into `REVOKED`**; prompt the user to explicitly confirm removal or Revoke (**note blocker `U-5`:** current `TrustedDeviceSchema` v1 blocks removing an `ACTIVE` row without writing a `REVOKED` tombstone!).
    - If receiver is **`REVOKED`**: keep tombstone unchanged; terminate cleanly.
  - **If `0x16` is lost:** Sender remains `cancellation-pending` (zero caps, refuses `0x15`), so receiver can **never** complete bilateral `0x15` confirmation. Sender retries `0x16` on the next fresh `RECONNECT`.
  - **Stale consent protection:** Old `0x05 PAIR_CONSENT` can never reactivate a cancelled relationship because activation requires fresh `0x14` + `0x15` bound to a new `R`.
  - **New QR pairing allowed afterward?** **Yes** — because ordinary cancellation does **not** create a `REVOKED` tombstone, both devices may start a brand-new QR pairing (new `invitation_id`, `qr_secret`, `endpoint_tag`, and `T`).

### 6.5 `PENDING` Expiration Enforcement & Clock-Rollback Policy

- **Provisional TTL:** **24 hours (`86,400,000 ms`)** from `created_at_epoch_ms` (exact value tracked in `U-5`).
- **Pre-promotion enforcement:** Section 6.2 Phase 2 **requires** checking expiry **before** any `PENDING → ACTIVE` transition.
- **How expiry is determined:**
  - Expired if `now_epoch_ms >= created_at_epoch_ms + PENDING_TTL_MS`.
  - Within the same device boot/process, also track a `SystemClock.elapsedRealtime()` monotonic deadline so runtime wall-clock edits cannot extend an active pairing/reconciliation window.
- **Clock rollback handling (`now_epoch_ms < created_at_epoch_ms` or `now_epoch_ms < last_known_epoch_ms`):**
  - Fail closed: classify the `PENDING` row as **`PENDING_EXPIRED`** rather than extending its lifetime. Never delete it silently and never overwrite any `REVOKED` tombstone.
- **How peer learns of expiry:** Local device sends `0x14 RECONCILE_TRUST_STATE(T, "PENDING_EXPIRED")` bound to fresh `R`; peer aborts with `0x06(0x0005)` and keeps effective capabilities at **`{}`**.
- **Why late consent / old messages cannot resurrect expired trust:** Late `0x05` cannot skip Phase 2 expiry checks, and old `0x14`/`0x15` frames fail fresh `R` verification.
- **Durable guarantee blocker (`U-5`):** Because `TrustedDeviceSchema` v1 lacks `last_known_epoch_ms` and `pending_expires_at`, **durable cross-reboot rollback detection cannot be guaranteed on schema v1 alone** and remains explicitly blocked on `U-5`.

### 6.6 Effective Session Capabilities (Separated from Stored State)

| Layer | Where Held | What It Means |
| --- | --- | --- |
| **Stored capability grant** | SQLite `trusted_peers.capabilities_json` | Maximum persisted grant (`'{}'` for `PENDING`/`REVOKED`; max `'{"ping_pong":true}'` for `ACTIVE` today). |
| **Local trust status** | SQLite `trusted_peers.status` (+ derived logical states) | `PENDING`, `ACTIVE`, or `REVOKED` (plus logical `PENDING_EXPIRED` / `cancellation-pending` pending `U-5`). |
| **Effective session capabilities** | **In-memory only for active connection (initialized to `{}` on every connect)** | Permissions actually usable right now on this connection. |

- **A database row marked `ACTIVE` MUST NEVER automatically imply the current session may perform operations.**
- **Enable rule (ALL required on the current connection):** valid mandatory `raw_auth_token` + fresh `0x11`–`0x13` authenticated + local `status == ACTIVE` (not `REVOKED`, `PENDING`, `PENDING_EXPIRED`, or `cancellation-pending`) + matching `original_pairing_hash` + both peers sent and verified fresh `0x14 RECONCILE_TRUST_STATE("ACTIVE")` and `0x15 RECONCILE_ACTIVE_ACK` on **this** session.
  - Formula: `effective_caps = local_stored_grant ∩ peer_confirmed_caps ∩ app_allowed_scope`.
- **Disable rule (ANY immediately resets effective capabilities to `{}`):** disconnect, timeout, local revocation, `0x06 PAIR_ABORT`, `0x16 RECONCILE_CANCEL_PAIRING`, expired `PENDING`, or any verification/state error.

---

## 7. Revocation & Database Protections (Preserved Foundations)

All already-approved Task 3.3B-2 rules remain unchanged:

1. **`INSERT OR REPLACE` is strictly prohibited** across all SQL statements (`CONFLICT_IGNORE` + explicit transaction checks).
2. **Never overwrite `ACTIVE` records** through ordinary pairing.
3. **Never overwrite or delete `REVOKED` tombstones** through ordinary pairing or Forget/rename operations.
4. **Retain `pairing_hash` (32 bytes)** across `PENDING`, `ACTIVE`, and `REVOKED`.
5. **`PENDING` and `REVOKED` carry zero capabilities (`'{}'`).**
6. **Only approved capability scopes (`{"ping_pong":true}` currently)** may be granted to `ACTIVE` peers.
7. **Local vs. remote revocation (offline peer):** Local revocation takes effect **immediately** (terminates active sessions, writes tombstone, drops capabilities). If the revoked peer is offline or powered off, it **cannot** receive notice immediately; it stays locally `ACTIVE` until its next connection attempt, which the revoking device rejects unconditionally. Reinstalling the app creates a new keypair/identity (a tombstone blocks only the old `spki_sha256`, never the physical phone).

---

## 8. Device Identity Key Authentication Policy

*(Design decision awaiting final review — **no key-generation code modified in Task 3.3G**.)*

### 8.1 Current Verified Implementation

Inspected directly in `android/app/src/main/java/dev/projectlink/prototype/identity/AndroidKeystoreDeviceIdentityProvider.kt`:

- P-256 (`secp256r1`), `PURPOSE_SIGN | PURPOSE_VERIFY`, digest `SHA-256`.
- **`.setUserAuthenticationRequired(false)`** — **no** biometric or lock-screen prompt is currently required to sign.
- Attempts StrongBox on API 28+ when `FEATURE_STRONGBOX_KEYSTORE` exists, falling back to TEE/Keystore on `StrongBoxUnavailableException`.

### 8.2 Analysis & Proposed Architectural Direction

- **Background / routine reconnect requirement:** Automatic or background trusted reconnects (`RECONNECT` proofs) cannot block on a biometric prompt while the screen is off or locked.
- **Consequence of `setUserAuthenticationRequired(true)` on the identity key:** Every routine signature would stall on OS authentication; additionally, on Android, enrolling/changing biometrics or lock-screen credentials triggers `KeyPermanentlyInvalidatedException`, forcing full identity loss and re-pairing across all trusted devices!
- **Migration & Windows/.NET interoperability:** Windows CNG/TPM Platform Crypto Provider keys used by a background companion service likewise distinguish machine/identity authentication from interactive user consent (`UserConsent`). Keeping routine identity auth separate from high-risk user consent aligns both platforms.
- **Proposed policy (`U-7` — awaiting final review):**
  1. Keep the long-lived non-exportable device identity key (`setUserAuthenticationRequired(false)`) strictly for **device identity authentication and trusted reconnection**.
  2. **Identity-key possession MUST NOT automatically authorize sensitive operations** (e.g., screen capture, remote input, high-risk file access, or device-reset/revocation actions).
  3. High-risk / sensitive capabilities must enforce **separate explicit authorization** — e.g., Android's per-session `MediaProjection` prompt, local user-presence confirmation, or **separate** `setUserAuthenticationRequired(true)` keys dedicated solely to high-risk actions.

---

## 9. Retry, Expiration, DoS Mitigation & Camera/QR Assessment

### 9.1 Proposed Retry & Cooldown Policy (Review of Claude's Proposal)

Proposed baseline: **3 failed attempts → 60-second initial cooldown → exponential backoff capped at 15 minutes** (`60s → 120s → 240s → 480s → 900s` max). **No permanent device lockout.**

- **What counts as a failure:** Invalid `qr_tag` (HMAC mismatch), invalid signature, invalid/mismatched `spki_der`, malformed/oversized/out-of-order frame, or wrong `invitation_id`.
- **What does NOT count as a failure:** Normal local user **Cancel**, clean radio drop before `PAIR_SCANNER_PROOF`, or `TOKEN_UNAVAILABLE` environment error.
- **Scope separation (critical against DoS!):**
  - **Per-invitation counter:** Tracks failures against the current `invitation_id`. A nearby attacker who repeatedly hits an exposed QR with bad guesses can trigger cooldown **only** on that invitation — the legitimate user can **cancel and generate a fresh QR invitation** immediately to reset the invitation scope without permanent lockout!
  - **Per-peer counter (for `RECONNECT`):** Tracks failures per stored `spki_sha256` (capped at 15 minutes, never permanently locked out; resets on successful authenticated `RECONNECT`).
- **Attacker DoS caveat:** On Nearby Connections, an attacker within radio range can still spam connection attempts regardless of app-level counters. Bounding concurrent invitations to 1, rejecting invalid frames immediately, and keeping zero permanent lockout prevents persistent denial of service. Exact numbers remain tracked in `U-6`.

### 9.2 Camera & QR Library Assessment (Deferred — Zero Dependency Added)

| Option | Play Services Required? | Offline? | Notes |
| --- | --- | --- | --- |
| **CameraX + ZXing (`zxing-core`)** | No | Yes | Full control, Apache-2.0, works on de-Googled phones, zero telemetry; slightly more camera integration code. |
| **Play Services Code Scanner** | Yes | Usually (cached module) | Tiny APK, no `CAMERA` permission needed on modern GMS — **fails on de-Googled phones**, inconsistent with offline-first portability goal. |
| **ML Kit Barcode (bundled)** | No | Yes | Larger APK footprint, proprietary Play license terms. |

**Recommendation (`U-8`):** Prefer **offline, Play-Services-free** scanning (e.g., CameraX + `zxing-core`) and request `CAMERA` permission **only** when the user taps **Scan QR**. No dependency or permission is added until approved.

---

## 10. Comprehensive Security Test Matrix

### 10.1 Automated JVM & API 35 Emulator Tests (Future Implementation Gate)

| # | Scenario | Expected Result | Layer |
| ---: | --- | --- | --- |
| 1 | Missing / `null` / empty `raw_auth_token` | Abort `0x0007`; zero fallback to empty token | JVM |
| 2 | QR replay / reused `invitation_id` | Rejected (`0x0005`); invitation consumed once | JVM |
| 3 | Copied QR used by unknown scanner | Unknown scanner still requires both fingerprints + explicit consent | JVM |
| 4 | Wrong identity / substituted `issuer_spki_der` | Scanner aborts at Step 3; **never** discloses `scanner_spki_der` or `qr_tag` | JVM |
| 5 | Early issuer-proof signature failure | Scanner aborts at Step 3; zero Scanner identity disclosed | JVM |
| 6 | Invalid signatures & malformed/non-canonical SPKI | Rejected (`0x0004`); retry counter incremented | JVM |
| 7 | Duplicate, replayed, and out-of-order `LKPR` frames | Rejected (`0x0003`); active state untouched | JVM |
| 8 | Protocol downgrade (`version != 0x0001`) | Rejected (`0x0003`); no fallback | JVM |
| 9 | Invitation expiration (>120 s monotonic clock) | Rejected (`0x0005`); `qr_secret` zeroed | JVM |
| 10 | Concurrent pairing attempts (2 scanners) | Second scanner rejected while first is `IN_USE` | JVM |
| 11 | Device restart simulated after every stage | Matches Section 6.3 recovery table; zero premature activation | JVM + Emulator |
| 12 | Consent arriving in both orders (peer first / local first) | Peer-first held in RAM only; local persists `PENDING` before sending | JVM |
| 13 | Asymmetric `PENDING` / `ACTIVE` states | Converges only via fresh `RECONNECT` + `0x14` + bilateral `0x15 RECONCILE_ACTIVE_ACK` | JVM + Emulator |
| 14 | Old `0x14` / `0x15` / `READY` replay | Rejected because `R` binds fresh nonces & `raw_auth_token`; duplicate `msg_type` aborts | JVM |
| 15 | Revocation during pairing or reconnect | `REVOKED` wins unconditionally; tombstone preserved | JVM + Emulator |
| 16 | Stale `ACTIVE` record vs. revoked peer | Fails closed; revoked side refuses capabilities | JVM + Emulator |
| 17 | SQLite conflict / duplicate insert attempts | Conflict-safe; zero `INSERT OR REPLACE`; no `ACTIVE`/`REVOKED` overwrite | Emulator (partially done in 3.3B-D) |
| 18 | Cancellation before vs. after `0x05 PAIR_CONSENT` sent | Before: nothing persisted; After: `cancellation-pending`, `0x16` sent on reconnect (never auto-`REVOKED`); lost `0x16` keeps caps `{}` | JVM |
| 19 | Expired `PENDING` state (>24 h or clock rollback) | Reports `PENDING_EXPIRED` in `0x14`; cannot promote via late consent or stale reconcile; zero caps | JVM + Emulator |
| 20 | Oversized (>2,048 B), truncated, trailing-byte, and random fuzz inputs | Rejected cleanly with zero crashes or partial state changes | JVM |
| 21 | Retry backoff (3 fails → 60s → 120s → ... → 900s cap) | No permanent lockout; fresh QR resets invitation counter | JVM |
| 22 | `RECONNECT` with unknown peer / wrong nonce / stale sig | Rejected; existing `ACTIVE` rows untouched | JVM |

### 10.2 Mandatory Physical-Phone Tests (Cannot Be Proven by JVM/Emulator)

| # | Scenario | Expected Result |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality | `SHA-256(token)` identical on both phones |
| P2 | Preliminary independent-connection `raw_auth_token` test | ≥10 fresh connections observed (**smoke test only — not a proof of uniqueness/entropy**) |
| P3 | Three-device relay attack (`A ↔ M ↔ B`) | `A↔M` and `M↔B` tokens differ; relayed pairing fails closed |
| P4 | Cross-OS / cross-Play-Services matrix (API 26–35) | Verify token behavior, min length, and fail-closed errors |
| P5 | Both full 64-hex fingerprint confirmation screens | Unmistakable side-by-side comparison readable on small phones |
| P6 | Offline / airplane-mode-only Nearby pairing & reconnect | Works with Wi-Fi + Bluetooth radios on and zero internet |
| P7 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Honest `KeySecurityLevel` reporting on physical hardware |
| P8 | Real Android D2D backup migration | Trust DB, WAL/SHM sidecars, and identity metadata do **not** migrate |
| P9 | Real camera QR scan (good/low light, rotated/glare) | Clean offline scan; `CAMERA` requested only on tap |

---

## 11. Unresolved Decisions (Must Be Resolved Before Implementation)

- **`U-1` (Blocker):** `getRawAuthenticationToken()` documented contract (currently describes headless authentication without establishing min length or entropy) and cross-version reliability (Section 2). **No implementation may invent a token length**; if a reliable documented guarantee cannot be established, an **alternative approved channel-binding mechanism is mandatory** (no silent empty fallback).
- **`U-2`:** Confirm direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256`-derived subkey (Section 4.3).
- **`U-3`:** Confirm **full 64-hex SHA-256 fingerprint display** UX (no truncated fallback permitted without formal derivation/review; Section 4.4 Step 8).
- **`U-4`:** Confirm **low-S ECDSA signature policy** (strict DER only vs. requiring low-S normalization given Android Keystore behavior; Section 3.4).
- **`U-5` (Blocker):** Approve exact `PENDING` TTL (provisional 24 h), post-consent cancel UX (`0x16` vs. explicit Revoke), and **`TrustedDeviceSchema` v2 migration** for durable `last_known_epoch_ms` (cross-reboot clock rollback), `pending_expires_at`, `consent_transmitted`, and `cancellation_pending` / removing `ACTIVE` on cancel (Section 6).
- **`U-6`:** Ratify retry/cooldown numbers (3 fails, 60s → 15 min cap) and revoked-peer temporary-session policy (Section 9.1).
- **`U-7`:** Ratify **device identity key authentication policy** (`setUserAuthenticationRequired(false)` for routine identity/reconnect + separate auth/keys for high-risk capabilities; Section 8).
- **`U-8`:** Select offline QR scanning library (`CameraX + zxing-core` vs. alternative) and `CAMERA` permission timing (Section 9.2).
- **`U-9`:** Future Windows/LAN **TLS 1.3 mTLS (RFC 8446)** wrapper and physical **D2D backup migration** test.

---

## 12. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0 (Task 3.3A) | 2026-12-28 | Antigravity | Initial codebase audit and pairing design. |
| Revision 1 (Task 3.3A Rev 1) | 2026-12-28 | Antigravity | Replaced short-code/SAS with QR-only pairing, added `PENDING`/`ACTIVE` model, strict tombstones, `SQLiteOpenHelper` + backup rules. |
| Revision 2 (Task 3.3B) | 2026-12-28 | Antigravity | Incorporated Claude's second-review findings (`uint16_be` version, 82 B + 16 B = 98 B payload, `endpoint_tag`, reconciliation outline, no `INSERT OR REPLACE`, backup rules); flagged sequencing unresolved. |
| Revision 2 note (Task 3.3C) | 2026-12-28 | Antigravity | Recorded Task 3.3C local identity bootstrap & founder v1 two-phone test (`7442`, bidirectional `PING`/`PONG`). |
| Revision 2 notes (Tasks 3.3E–3.3E.3) | 2026-12-28 | Antigravity | Recorded session-hardening, `LINKPROTO` v2 (`sessionId` correlation), and separated automated CI from pending offline/v2 physical tests. |
| **Revision 3 (Task 3.3G)** | **2026-12-29** | **Antigravity** | **Incorporated Claude Account 1's first adversarial review & ChatGPT's independent assessment:** removed optional empty `raw_auth_token` fallback (mandatory fail-closed + 5-point physical test plan + min len `U-1`); formalized full `LKPR` binary framing (11-byte header, max 2,048 B, exact ordered fields, strict rejection rules, Kotlin/.NET parity); specified complete two-stage QR pairing (`E`, `T`, `qr_tag`, staged identity disclosure); clarified bearer QR model & best-effort memory zeroing; required full 64-hex fingerprint confirmation; added complete independent `RECONNECT` protocol (`R`); expanded `PENDING`/consent/bilateral reconciliation design; documented `setUserAuthenticationRequired(false)` identity-key auth policy; refined retry/cooldown DoS scoping & QR library assessment; added 22 automated + 9 physical-phone test matrix; tracked `U-1`–`U-9`. |
| **Revision 3.1 (Task 3.3G.1)** | **2026-12-29** | **Antigravity** | **Resolved ChatGPT's 6 consistency findings:** (1) split `RECONCILE_STATE` into non-repeating `0x14 RECONCILE_TRUST_STATE` + `0x15 RECONCILE_ACTIVE_ACK` + `0x16 RECONCILE_CANCEL_PAIRING`; (2) removed optional shortcut so **every** trusted reconnect verifies bilateral `0x14`+`0x15`; (3) added explicit pre-promotion `PENDING` expiry & clock-rollback (`PENDING_EXPIRED`) rules with durable schema blocker `U-5`; (4) specified authenticated `0x16` post-consent cancellation without auto-creating `REVOKED`; (5) tightened `getRawAuthenticationToken()` docs honesty (headless-auth description, no proven min length/entropy, 10 connections = smoke test only, blocker `U-1`); (6) separated stored capability grant, local trust status, and effective current-session capabilities (Section 6.6). **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`.** |
