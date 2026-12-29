# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G, Revision 3)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT & RECONCILIATION PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3 (incorporates Claude Account 1's first adversarial security review dated 2026-12-28 and ChatGPT's independent technical assessment)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` schema/foundations & backup exclusions). **NO pairing, QR, reconnect, or reconciliation protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `3d1e5790a00c18c33509de75c45a18ea9331c666` (14 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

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
5. **No unverified API guarantees:** Google's public Nearby Connections API reference describes `getRawAuthenticationToken()` as a raw token intended for programmatic authentication, **without** promising a specific minimum byte length, entropy formula, or cross-version uniqueness contract.
6. **Minimum length UNRESOLVED:** Revision 3 intentionally **does not invent a minimum byte length** (see `U-1`). Minimum acceptable length and validation rules remain **UNRESOLVED** until measured against real devices and confirmed against the official API contract.
7. **Fallback architecture requirement (if API proves unreliable):** If physical-device or cross-version testing shows `getRawAuthenticationToken()` is absent, mismatched, or unreliable on supported Android/Play Services combinations, **silent optional binding is still prohibited**. Instead, the protocol must halt implementation until an alternative verified channel-binding mechanism is designed and approved (for example, TLS 1.3 mTLS with RFC 8446 / RFC 9266 exporter binding, or an explicit secondary out-of-band confirmation step) — tracked as `U-1`.

### 2.2 Mandatory Physical-Device Verification Plan (`PENDING` — Not Yet Run)

1. **Same-connection equality:** On two physical phones connected via Nearby `P2P_POINT_TO_POINT`, compare the local `SHA-256(raw_auth_token)` (do not log raw bytes) on both endpoints; values **must** match identically.
2. **Independent-connection distinctness:** Disconnect and establish ≥10 independent fresh connections across the same pair and across different pairs; verify whether tokens differ across every independent connection.
3. **Missing/unusable token handling:** Verify via automated/mocked adapter test (and fault injection where practical) that `null`, empty, or malformed token results fail closed cleanly with zero silent fallback.
4. **Android & Play Services matrix:** Test across at least the project's supported span — e.g., Android 8–11 (API 26–30), Android 12–12L (API 31–32), and Android 13–15 (API 33–35) — across differing Google Play Services versions and OEM builds.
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
8. Duplicate fields: positional binary framing forbids named maps, so duplicate fields cannot exist inside one frame; **duplicate or out-of-order messages** (receiving the same `msg_type` twice or violating the exact message sequence) **must** abort the session immediately.
9. Invalid UTF-8 in `unverified_display_label`, or label exceeding 120 UTF-8 bytes.
10. Invalid `local_trust_state` string in `RECONCILE_STATE`.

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

**Registered `msg_type` Values (`uint8`):**

| Code | Name | Direction | Mode |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | `QR_FIRST_PAIR` |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | `QR_FIRST_PAIR` |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | `QR_FIRST_PAIR` |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | `QR_FIRST_PAIR` |
| `0x05` | `PAIR_CONSENT` | Both directions | `QR_FIRST_PAIR` |
| `0x06` | `PAIR_ABORT` | Both directions (terminal) | Either |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | `RECONNECT` |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | `RECONNECT` |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | `RECONNECT` |
| `0x14` | `RECONCILE_STATE` | Both directions (post-proof only) | `RECONNECT` |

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
- Once local user taps **Trust This Device**: see **Section 6** for the exact `PENDING` persistence and `PAIR_CONSENT` rules. **Activation boundary:** Even after both phones exchange valid `PAIR_CONSENT` on the initial connection, **zero capabilities are active yet** — the connection transitions to a fresh `RECONNECT` + bilateral `RECONCILE_STATE` handshake (Section 5 & Section 6.2) before any capability becomes usable.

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

**Post-proof behavior:**
- If **both** sides hold `ACTIVE` (and neither is reconciling `PENDING`): approved session capabilities (`ping_pong` only in prototype) may be enabled **only after** re-checking local `status == ACTIVE` and not `REVOKED` (and optionally exchanging `RECONCILE_STATE` if either side tracks uncommitted activation per Section 6).
- If **either** side holds `PENDING`: zero capabilities until **Section 6** bilateral reconciliation succeeds.

---

## 6. `PENDING`, Consent & Bilateral Reconciliation

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *Do NOT assume two independent SQLite databases can commit atomically.*

### 6.1 Distinct State Separation

| State | Location | Meaning | Capabilities |
| --- | --- | --- | --- |
| Local user consent (in-memory) | RAM | Local user tapped **Trust This Device** | **NONE** |
| Peer consent received (in-memory) | RAM | Verified `PAIR_CONSENT` arrived for current `T` | **NONE** |
| Persisted `PENDING` | SQLite (`trusted_peers.status = 'PENDING'`) | Local consent persisted with `pairing_hash = T` (before transmitting `PAIR_CONSENT`) | **NONE (`{}`)** |
| Local `ACTIVE` | SQLite (`trusted_peers.status = 'ACTIVE'`) | Promoted after valid peer consent + fresh bilateral reconciliation | **`{}` until fresh session confirms peer `ACTIVE`!** |
| Peer `ACTIVE` (fresh session proof) | Verified via fresh `RECONNECT` + `RECONCILE_STATE` | Peer proved possession of key + matching `T` + `ACTIVE` on **this** connection | Approved scope (`{"ping_pong":true}` only) |
| `REVOKED` | SQLite tombstone (`trusted_peers.status = 'REVOKED'`) | Permanent local revocation of `spki_sha256` | **NONE (`{}`) — always wins** |

> **Schema note (no migration performed in Task 3.3G):** Current `TrustedDeviceSchema` v1 supports `PENDING | ACTIVE | REVOKED` and enforces `pairing_hash` (32 B) + zero caps for `PENDING`/`REVOKED`. Persisting extra reconciliation metadata (e.g., `pending_expires_at`, `consent_transmitted`, or an explicit `PREPARED` state) will require a separately approved schema migration (`U-5`).

### 6.2 Mandatory Ordering & Anti-Asymmetry Rules

1. **Peer consent before local consent:** If `PAIR_CONSENT` arrives before the local user taps **Trust This Device**, hold it **in memory only** — do **not** insert `PENDING`, do **not** persist anything, and do **not** activate capabilities. If the user cancels or disconnects, discard it.
2. **Persist `PENDING` BEFORE sending `PAIR_CONSENT`:** After local user taps **Trust This Device**, atomically insert `PENDING` (storing `pairing_hash = T`, `capabilities_json = '{}'`, conflict-safe — never `INSERT OR REPLACE`) **first**. Only after the SQLite transaction commits successfully may the device transmit signed `PAIR_CONSENT`.
3. **Consent alone never activates capabilities:** Receiving a valid `PAIR_CONSENT` alone **never** promotes directly to usable capabilities.
4. **No activation from old `READY` / cached messages:** Any cached message or message from a previous connection is rejected.
5. **Fresh authenticated reconciliation message (`RECONCILE_STATE`, `msg_type = 0x14`):** Sent **only** inside a freshly verified `RECONNECT` session (bound to fresh `R`), binding original `pairing_hash` (`T`), both identities, fresh nonces, roles, and local trust state:
   ```text
   Fields:
     1. LP(original_pairing_hash)   // exact 32-byte T stored from first-time pairing
     2. LP(local_trust_state)       // ASCII: "PENDING" | "ACTIVE" | "REVOKED"
     3. LP(reconcile_sig)           // strict DER ECDSA over:
        LP("PROJECTLINK-RECONCILE-V1-STATE")
        || LP("ROLE:<INITIATOR|RESPONDER>")
        || LP(R)
        || LP(original_pairing_hash)
        || LP(local_trust_state)
   ```
   *(If `local_trust_state == "REVOKED"`, the sender immediately aborts and keeps its tombstone; `REVOKED` always wins.)*
6. **Asymmetric DB resolution:**
   - **Both `PENDING` (matching `T`):** Neither activates solely from old messages. Both verify the other's fresh `RECONCILE_STATE(T, "PENDING")` bound to `R`, promote local `PENDING → ACTIVE` (retaining `pairing_hash = T`, DB cap max `{"ping_pong":true}`), and exchange fresh signed `RECONCILE_STATE(T, "ACTIVE")` bound to `R`. Session capabilities become usable **only** after verifying the peer's fresh `RECONCILE_STATE(T, "ACTIVE")`. If a crash occurs between the local DB commit and sending `RECONCILE_STATE(T, "ACTIVE")`, the next fresh `RECONNECT` enters the `A is ACTIVE, B is PENDING` branch below cleanly.
   - **A is `ACTIVE`, B is `PENDING` (matching `T`):** On fresh `RECONNECT`, A sends fresh `RECONCILE_STATE(T, "ACTIVE")`, B sends fresh `RECONCILE_STATE(T, "PENDING")`. B verifies A's fresh signed `ACTIVE` bound to `R` and matching `T`, promotes B's `PENDING → ACTIVE`, and sends fresh `RECONCILE_STATE(T, "ACTIVE")`. A verifies B's fresh `ACTIVE`. **Only now** are session capabilities enabled on both sides.
   - **Lost reverse message again:** Whichever side did not receive the peer's fresh `ACTIVE` keeps capabilities disabled for that session and retries reconciliation on the next fresh `RECONNECT` (never falsely assuming the peer activated!).
   - **`original_pairing_hash` mismatch:** Reject immediately with `PAIR_ABORT(0x0009)` — **never** silently replace `pairing_hash` or promote.
7. **`REVOKED` always wins:** Any local `REVOKED` tombstone immediately blocks `PAIR_CONSENT`, `RECONNECT`, and `RECONCILE_STATE`. A stale `PENDING`, `CONSENT`, or `ACTIVE` message can never resurrect a revoked identity.

### 6.3 Interruption Recovery Table (Every Stage)

| Drop / Crash Point | Phone A State | Phone B State | Safe Recovery Behavior |
| --- | --- | --- | --- |
| Before `PAIR_CONSENT` sent (Steps 0–7) | Nothing persisted | Nothing persisted | Safe; start fresh QR pairing. |
| After A persisted `PENDING`, before A transmitted `PAIR_CONSENT` | `PENDING` (0 caps) | Nothing persisted | Safe to delete A's `PENDING` row explicitly (consent never left A). |
| After A sent `PAIR_CONSENT`, before B received/persisted | `PENDING` (0 caps) | Nothing persisted | **Do NOT silently delete A's `PENDING` without explicit user action.** Peer B never consented; retry fresh QR pairing **or** let A cancel/expire `PENDING` (Section 6.5). |
| Both persisted `PENDING` and exchanged `PAIR_CONSENT`, drop before `RECONCILE` | `PENDING` (0 caps) | `PENDING` (0 caps) | Fresh `RECONNECT` + bilateral `RECONCILE_STATE(T, ...)` resolves safely. |
| A promoted `ACTIVE`, B still `PENDING` (reverse `ACTIVE` lost) | `ACTIVE` (caps disabled until fresh bilateral proof) | `PENDING` (0 caps) | Fresh `RECONNECT` + `RECONCILE_STATE` converges B to `ACTIVE` and enables caps bilaterally. |
| One side revoked while the other is offline | `REVOKED` tombstone | Still `ACTIVE` locally | Next contact fails closed at `REVOKED` side; see Section 7. |

### 6.4 Cancellation Before vs. After Consent Transmission

- **Cancellation before `PAIR_CONSENT` transmission:** Nothing has left the device. Best-effort zero `qr_secret`, send `PAIR_ABORT(0x0001)`, remove any local uncommitted state.
- **Cancellation after `PAIR_CONSENT` transmission:** **Do NOT silently delete the `PENDING` row.** The peer may already have received consent and persisted `PENDING` or `ACTIVE`. Therefore:
  - If the user cancels after consent was transmitted, either **(a)** keep the peer blocked at `PENDING` (zero capabilities) and mark local state for explicit user **Revoke** (creating a tombstone so the peer cannot later finish reconciliation with the old pairing!), or **(b)** complete a fresh `RECONNECT` where the canceling side explicitly sends a signed `PAIR_ABORT(0x0001)` bound to `R`. Exact post-consent cancel UX is tracked in `U-5`.

### 6.5 `PENDING` Expiry Policy

- Provisional **`PENDING` TTL: 24 hours** from `PENDING` creation (exact duration tracked in `U-5`).
- After expiry: a `PENDING` record **cannot** be promoted by a late `PAIR_CONSENT`, expired QR invitation, or stale `RECONCILE_STATE`. It remains at **zero capabilities**.
- The user may either explicitly **Remove expired `PENDING`** (which is safe only when the user accepts starting a brand-new QR pairing if the peer still held `PENDING`/`ACTIVE` — warning shown!) or **Revoke** it to install a tombstone.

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
| 13 | Asymmetric `PENDING` / `ACTIVE` states | Converges only via fresh `RECONNECT` + bilateral `RECONCILE_STATE(T, ACTIVE)` | JVM + Emulator |
| 14 | Old `RECONCILE_STATE` / `READY` replay | Rejected because `R` binds fresh nonces & `raw_auth_token` | JVM |
| 15 | Revocation during pairing or reconnect | `REVOKED` wins unconditionally; tombstone preserved | JVM + Emulator |
| 16 | Stale `ACTIVE` record vs. revoked peer | Fails closed; revoked side refuses capabilities | JVM + Emulator |
| 17 | SQLite conflict / duplicate insert attempts | Conflict-safe; zero `INSERT OR REPLACE`; no `ACTIVE`/`REVOKED` overwrite | Emulator (partially done in 3.3B-D) |
| 18 | Cancellation before vs. after `PAIR_CONSENT` sent | Before: nothing persisted; After: `PENDING` retained safely until resolved/revoked | JVM |
| 19 | Expired `PENDING` state (>24 h) | Cannot promote via late consent or stale reconcile; zero capabilities | JVM + Emulator |
| 20 | Oversized (>2,048 B), truncated, trailing-byte, and random fuzz inputs | Rejected cleanly with zero crashes or partial state changes | JVM |
| 21 | Retry backoff (3 fails → 60s → 120s → ... → 900s cap) | No permanent lockout; fresh QR resets invitation counter | JVM |
| 22 | `RECONNECT` with unknown peer / wrong nonce / stale sig | Rejected; existing `ACTIVE` rows untouched | JVM |

### 10.2 Mandatory Physical-Phone Tests (Cannot Be Proven by JVM/Emulator)

| # | Scenario | Expected Result |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality | `SHA-256(token)` identical on both phones |
| P2 | Independent-connection `raw_auth_token` distinctness | ≥10 fresh connections produce distinct tokens |
| P3 | Three-device relay attack (`A ↔ M ↔ B`) | `A↔M` and `M↔B` tokens differ; relayed pairing fails closed |
| P4 | Cross-OS / cross-Play-Services matrix (API 26–35) | Verify token behavior, min length, and fail-closed errors |
| P5 | Both full 64-hex fingerprint confirmation screens | Unmistakable side-by-side comparison readable on small phones |
| P6 | Offline / airplane-mode-only Nearby pairing & reconnect | Works with Wi-Fi + Bluetooth radios on and zero internet |
| P7 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Honest `KeySecurityLevel` reporting on physical hardware |
| P8 | Real Android D2D backup migration | Trust DB, WAL/SHM sidecars, and identity metadata do **not** migrate |
| P9 | Real camera QR scan (good/low light, rotated/glare) | Clean offline scan; `CAMERA` requested only on tap |

---

## 11. Unresolved Decisions (Must Be Resolved Before Implementation)

- **`U-1` (Blocker):** `getRawAuthenticationToken()` **minimum acceptable byte length** and cross-version contract verification (Section 2). If unreliable across supported devices, define and approve an alternative channel-binding mechanism — **no silent empty fallback**.
- **`U-2`:** Confirm direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256`-derived subkey (Section 4.3).
- **`U-3`:** Confirm **full 64-hex SHA-256 fingerprint display** UX (or formally derive/review any shortened display check value; Section 4.4 Step 8).
- **`U-4`:** Confirm **low-S ECDSA signature policy** (strict DER only vs. requiring low-S normalization given Android Keystore behavior; Section 3.4).
- **`U-5`:** Approve exact `PENDING` TTL (provisional 24 h), post-consent cancel UX, and whether `TrustedDeviceSchema` v2 adds explicit `pending_expires_at` / `consent_transmitted` / `PREPARED` columns (Section 6).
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
| **Revision 3 (Task 3.3G)** | **2026-12-29** | **Antigravity** | **Incorporated Claude Account 1's first adversarial review & ChatGPT's independent assessment:** removed optional empty `raw_auth_token` fallback (mandatory fail-closed + 5-point physical test plan + min len `U-1`); formalized full `LKPR` binary framing (11-byte header, max 2,048 B, exact ordered fields, strict rejection rules, Kotlin/.NET parity); specified complete two-stage QR pairing (`E`, `T`, `qr_tag`, staged identity disclosure); clarified bearer QR model & best-effort memory zeroing; required full 64-hex fingerprint confirmation; added complete independent `RECONNECT` protocol (`R`); expanded `PENDING`/consent/bilateral `RECONCILE_STATE` design with interruption recovery table, pre/post-consent cancellation, and `PENDING` expiry; documented `setUserAuthenticationRequired(false)` identity-key auth policy; refined retry/cooldown DoS scoping & QR library assessment; added 22 automated + 9 physical-phone test matrix; tracked `U-1`–`U-9`. **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`.** |
