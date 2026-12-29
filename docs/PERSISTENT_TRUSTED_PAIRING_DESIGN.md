# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3G.3, Revision 3.3)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING, RECONNECT, TLS, STORAGE-WRITE & CAPABILITY PROTOCOLS NOT IMPLEMENTED.**
**Revision:** Revision 3.3 (addresses all findings `F-01`–`F-13` from the third independent adversarial security review dated 2026-12-29)
**Author:** Antigravity (architecture documentation & foundation owner)
**Security Reviewers (next gate):** Claude Account 1 & ChatGPT (independent re-review required before any implementation)
**Prior External Review:** Claude Account 1 approved **only** Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` v1 schema/foundations & backup exclusions). Third review verdict on Revision 3.2: **B — Approve with Changes**. **NO pairing, QR, reconnect, TLS, Forget, or capability-enforcement protocol is approved.**
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `c65d0ac7f2d5b2ee439abe7713015a51d0969dd2` (17 commits ahead of `main`, 0 behind; PR #1 open and unmerged)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval & Implementation Boundary**
> - **Implemented & CI-verified foundations only:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` v1 schema/storage & backup exclusions (Task 3.3B-2), P-256/SQLite runtime hardening + API 35 emulator CI (Task 3.3B-D), local-only identity bootstrap & Home "This Device" card (Task 3.3C), temporary session hardening & `LINKPROTO` v2 correlation (Tasks 3.3E / 3.3E.1).
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, `LKPR` wire protocol, TLS 1.3 mTLS / `SSLEngine` framing, Nearby `getRawAuthenticationToken()` reading/binding, `endpoint_tag` advertising, `insertActivePeer`, `forgetActivePeer`, in-memory pairing consent flow, trusted reconnect, binary capability codec, directional capability enforcement, and end-to-end encrypted data channels.

---

## 1. Existing Architecture & Verified Repository Facts

Inspected directly on `feat/android-nearby-prototype` (`c65d0ac7f2d5b2ee439abe7713015a51d0969dd2`):

| Capability | Verified Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator CI does **not** prove physical offline connectivity). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed connect / digits `7442` / bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `NearbyConnectionsAdapter.kt`, `PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing with 16-hex `sessionId` correlation (≤1,024 B; v1 rejected) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256, `setUserAuthenticationRequired(false)`) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/AndroidKeystoreDeviceIdentityProvider.kt` (line 106) |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` v1 under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** *(Exposes `insertPendingPeer`, `revokePeer`, `deletePendingPeer`, `renameDisplayLabel`, `forgetDisplayLabel`, `updateLastSeen` — **`insertActivePeer` and `forgetActivePeer` do NOT exist yet**)* | `trust/TrustedDeviceStore.kt`, `SqliteTrustedDeviceStore.kt`, `TrustedDeviceSchema.kt` |
| Existing `CapabilityCodec.decodeStrict()` | **Verified (permits `.trim()` / `removeSurrounding("\"")` / duplicate-key leniency — NOT canonical for cross-platform signing)** | `trust/TrustedDeviceModels.kt` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `LocalIdentityBootstrap.kt`, `PrototypeViewModel.kt`, `HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `PrototypeViewModel.kt`, `NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| `getRawAuthenticationToken()`, `insertActivePeer`, `forgetActivePeer`, QR pairing (`LKPR`), TLS 1.3 mTLS, binary capability codec, `RECONNECT` & E2E data channel | **NOT APPROVED / NOT IMPLEMENTED** | Deferred (`U-1`, `U-5`, `U-10`) |

---

## 2. Third Security Review Finding Resolution Matrix (`F-01`–`F-13`)

| ID | Severity | Finding (Third Review, 2026-12-29) | Revision 3.3 Disposition | Status |
| --- | --- | --- | --- | --- |
| **F-01** | **Critical** | `getRawAuthenticationToken()` lacks documented min length, entropy, and uniqueness guarantees (`U-1`) | Preserved `U-1` as **HARD BLOCKER**; added full 3-way architecture comparison (Option A Nearby token vs. Option B TLS 1.3 mTLS + RFC 9266 exporter vs. Option C WebRTC DTLS-SRTP/Noise) with Android Keystore, Conscrypt, .NET `SslStream`, Nearby 32 KB/`STREAM`, and QR-bootstrap trade-offs (§3). | **Open — Hard Blocker (`U-1`)** |
| **F-02** | **High** | 80-bit SAS displayed without explicit user match-confirmation gate (`U-3`) | Added mandatory 3-gate state machine before `0x05 PAIR_CONSENT` (crypto valid → explicit "Codes Match on Both Phones" → explicit local capability approval); documented copied-QR and relay limits honestly (§5.3 Step 8). | **Specified (needs review)** |
| **F-03** | **High** | Missing `insertActivePeer` / `forgetActivePeer` contracts, `stateLock` vs. disk I/O gap, Forget vs. in-flight race, and directional storage ambiguity (`U-5`) | Specified exact proposed method signatures, typed conflict variants, SQL predicates, single-writer off-main-thread execution, `COMMITTING`/`COMMITTED`/`TERMINATED` latch, session-generation fencing before `DELETE`, and clarified only the *local* grant is stored in schema v1 (§6). | **Specified (needs review)** |
| **F-04** | **High** | Non-canonical JSON capability encoding risks Kotlin / C#/.NET signature divergence (confirmed in `CapabilityCodec.decodeStrict()`) | Replaced JSON inside signed wire messages with strict **binary canonical capability encoding** (`uint16_be(count) \|\| LP(cap_key)...`, ascending ASCII, zero duplicates, explicit limits, positive/negative vectors); distinguished key possession vs. human tap on compromised OS (§4.1 & §4.4). | **Specified (needs review)** |
| **F-05** | **High** | Flow A → Flow B transition race (`0x05` vs. `0x11` out-of-order abort) | Added deterministic transition barrier: `COMMITTING_A` state buffering at most 1 `0x11`, explicit Flow C recovery fallback (never auto-`Forget`), and no app requests until required proof verified (§7.2). | **Specified (needs review)** |
| **F-06** | **High** | Lack of end-to-end payload confidentiality against terminating relays (`U-10`) | Preserved `U-10` as **hard gate before any data feature**; separated auth, confidentiality, integrity, and app authorization; analyzed TLS 1.3 mTLS and WebRTC DTLS-SRTP/DataChannel + relay-interception test design (§3.3). | **Open — Hard Gate (`U-10`)** |
| **F-07** | **Medium** | Observable `endpoint_tag` enables zero-camera QR-burn DoS | Separated unauthenticated pre-`0x03` connection noise (rate-limited, does **not** burn QR) from authenticated failure (invalid `qr_tag` / sig, consumes QR permanently) (§5.1 & §9). | **Specified (needs review)** |
| **F-08** | **Medium** | `0x11 RECONNECT_INIT` discloses static peer IDs & `pairing_hash` before Responder proves key | Explicitly documented confidentiality limit; **required** an outer authenticated encrypted channel (`U-10` / TLS 1.3) before reusing `RECONNECT` on LAN or remote transports (§7.3). | **Specified (needs review)** |
| **F-09** | **Medium** | Unsigned `PAIR_ABORT` (`0x06`) must be scoped to active `peerId` | Required strict `event.peerId == activeAttempt.peerId` check before honoring `0x06`; unrelated/stale endpoint aborts logged and ignored (§4.5). | **Specified (needs review)** |
| **F-10** | **Medium** | Responder must not send application requests before verifying `0x13` | Explicitly prohibited Responder from sending any app request until `0x13` is verified (and Initiator until `0x12` verified & `0x13` send succeeded) (§7.4). | **Specified (needs review)** |
| **F-11** | **Low** | 36-byte `"LK1:"` + 32-hex `endpoint_tag` needs API 26–28 BLE advertisement length check | Added explicit API 26–28 physical advertisement truncation test (`P10`) (§5.1 & §10.2). | **Specified (test pending)** |
| **F-12** | **Low** | QR decoder libraries (e.g., ZXing) produce immutable `String` copies of `qr_secret` | Documented explicitly under best-effort zeroing and `U-8` library evaluation (§5.2 & §9.2). | **Documented** |
| **F-13** | **Low** | Key possession vs. human tap caveat; consistent generic external error on DB insert fail | Unified DB insert failure wire code to generic `0x06(0x0004)` (no local DB hint); explicitly documented TCB limit of `PAIR_CONSENT` signature (§4.5 & §5.3). | **Specified (needs review)** |

---

## 3. Channel Binding (`U-1`), TLS 1.3 Comparison & End-to-End Encryption (`U-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *`U-1` remains a hard blocker; `U-10` remains a hard gate before file/screen/clipboard/control features.*

### 3.1 Three-Way Secure Channel Architecture Comparison

| Criterion | Option A: Nearby `getRawAuthenticationToken()` + `LKPR` | **Option B (Recommended to Evaluate): TLS 1.3 mTLS (RFC 8446) + RFC 9266 Exporter** | Option C: WebRTC DTLS-SRTP/DataChannel or Noise Protocol (`XX`/`IK`) |
| --- | --- | --- | --- |
| **Standard / Review maturity** | Bespoke `LKPR` protocol over undocumented Play Services token contract | Industry-standard RFC 8446 (TLS 1.3) + RFC 9266 (`tls-exporter`, label `"EXPORTER-Channel-Binding"`) | **WebRTC:** IETF standard (DTLS 1.2/1.3 + SRTP + SCTP DataChannel). **Noise:** formally studied framework (requires choosing exact cipher suite & library). |
| **Channel binding (`U-1`)** | **BLOCKED:** Google docs describe `getRawAuthenticationToken()` for headless auth without min length, entropy, or uniqueness guarantees. | **Native:** RFC 9266 `tls-exporter` is cryptographically bound to the TLS 1.3 session transcript (defeats 3-device relay *even if* outer Nearby links are terminated separately!). | **WebRTC:** DTLS fingerprint pinned via authenticated signaling. **Noise:** handshake hash `h` acts as native channel binding. |
| **E2E confidentiality (`U-10`)** | **NONE** beyond outer Nearby link (relay terminating `A↔M` and `M↔B` sees all plaintext!). | **Full E2E AEAD** (`TLS_AES_128_GCM_SHA256` / `TLS_AES_256_GCM_SHA384` / `TLS_CHACHA20_POLY1305_SHA256`) — relay sees only ciphertext! | **Full E2E AEAD** (DTLS-SRTP/SCTP or Noise ChaCha20-Poly1305/AES-GCM). |
| **Android Keystore P-256 integration** | Direct (`Signature.getInstance("SHA256withECDSA")`). | **Hurdle verified:** BoringSSL/Conscrypt `CertificateVerify` may struggle with opaque hardware `AndroidKeyStore` proxy keys (needs prototype test). **Clean workaround:** use ephemeral TLS 1.3 cert + post-handshake P-256 `AndroidKeyStore` signature over RFC 9266 `EXPORTER-Channel-Binding` (32 B)! | **WebRTC:** uses own ephemeral cert + P-256 signature binding. **Noise:** requires software ephemeral DH (P-256 or X25519) + Keystore P-256 static signature. |
| **Android TLS API & Conscrypt** | No TLS dependency. | Stock Android lacks a stable public Java API for TLS exporters (hidden `com.android.org.conscrypt` is restricted). Bundling `org.conscrypt:conscrypt-android` provides public `Conscrypt.exportKeyingMaterial(...)` (adds native binary size + dependency review). | **WebRTC:** large native binary (`~15–30 MB`) and overkill for local Nearby file/control. **Noise:** no single first-party Android/Windows stdlib. |
| **C#/.NET Windows interoperability** | Custom binary parser & signer (`Rfc3279DerSequence`). | **Strong:** `.NET` `SslStream` supports TLS 1.3 mTLS + P-256 natively (Schannel/OpenSSL). **Caveat:** verify `ExportKeyingMaterial` availability on exact target .NET runtime version (legacy builds throw `PlatformNotSupportedException`). | **WebRTC:** separate native/third-party library needed. **Noise:** third-party .NET package required. |
| **Nearby Connections transport fit** | Uses `Payload.Type.BYTES` (≤32 KB). | Works over `Payload.Type.BYTES` (framing ≤16 KB TLS records via `SSLEngine` ByteBuffer) **or** `Payload.Type.STREAM` (continuous duplex streams; cancellation/backpressure needs physical test). | **WebRTC:** designed for UDP/ICE over IP, not Nearby `BYTES`. **Noise:** fits `BYTES` directly (tiny frames). |
| **Initial QR trust bootstrap** | QR pins `issuer_spki_sha256`, `qr_secret`, `endpoint_tag`. | Same 98-byte QR! Run TLS 1.3 first (unpinned ephemeral or self-signed P-256 cert), extract `EXPORTER-Channel-Binding` (32 B), then run `LKPR` QR auth bound to exporter (replaces `raw_auth_token` completely!). | Same QR; Noise `XX` or WebRTC binds `h`/DTLS fingerprint to QR `qr_secret` + P-256 keys. |
| **Certificate pinning** | N/A | Pin exact P-256 `spki_sha256` from QR (first-pair) or stored `ACTIVE` DB row (reconnect) — **never** rely on public WebPKI CAs for device-to-device links! | Pin DTLS cert fingerprint or Noise static key. |
| **Migration cost & risk** | Low code change, **unacceptable unverified security risk (`U-1` & `U-10`)**. | Moderate (bundle Conscrypt + `SSLEngine` adapter over `LocalTransport` + verify .NET exporter runtime). **Unifies `U-1`, `U-10`, Nearby, LAN, and Windows!** | **High** (WebRTC too heavy locally; Noise lacks first-party cross-platform stdlib). |

**Recommended Technical Direction (NOT yet approved for implementation):**
- **Evaluate Option B (TLS 1.3 mTLS + RFC 9266 `EXPORTER-Channel-Binding` via bundled Conscrypt on Android / `SslStream` on Windows) as the primary local/Nearby/LAN standard**, because it **solves both `U-1` and `U-10` with a single reviewed IETF standard** without inventing a custom encrypted channel. Keep **Option A** blocked until `U-1` is proven or discarded. Reserve **WebRTC DTLS-SRTP/DataChannel (Option C)** strictly for **remote NAT-traversed internet connections** (Phase 4+).

### 3.2 Mandatory Physical Verification Before Closing `U-1`
- If **Option A** is still considered: same-connection `SHA-256(raw_auth_token)` equality, ≥10 independent connections (**smoke test only — NOT proof of uniqueness/entropy**), `null`/empty fail-closed check, API 26–35 + Play Services matrix, and **three-device relay test** (`A ↔ M ↔ B`).
- If **Option B** is selected: verify `org.conscrypt` + `SSLEngine` over `Payload.Type.BYTES`/`STREAM`, verify `AndroidKeyStore` signing delegation vs. ephemeral-cert + Keystore-signature binding, verify .NET `SslStream` TLS 1.3 exporter runtime support, and execute the **relay-interception test** below.

### 3.3 Separation of Security Properties & E2E Relay-Interception Test (`U-10`)

Do **not** conflate transport encryption (Nearby radio link or Wi-Fi WPA2) with end-to-end encryption:

| Property | Provided By | NOT Provided By |
| --- | --- | --- |
| **Device authentication** | P-256 `ECDSA` signatures pinned to QR / stored `ACTIVE` SPKI | Nearby `authenticationDigits` or display names |
| **Channel confidentiality** | TLS 1.3 AEAD (or WebRTC DTLS-SRTP for remote) | Plain `ECDSA` signatures or `HMAC` tags |
| **Message integrity** | TLS 1.3 AEAD / DTLS-SRTP (plus transcript signatures at handshake) | Unauthenticated `BYTES` payloads |
| **Application authorization** | Local 5-point server-side check against local `ACTIVE` DB grant + user presence | Remote signatures or global `both_ready` Booleans |

**Relay-interception test design (required before any file/screen/clipboard/control feature):**
Place Device M between Phone A and Phone B (`A ↔ M` and `M ↔ B` as two separately encrypted outer transport links). Forward all application frames via M. Verify:
1. Under **Option B (TLS 1.3 + RFC 9266)**: M cannot decrypt/read/modify any application payload, **and** cannot complete the TLS handshake (pinned keys / exporter mismatch aborts immediately).
2. Under **Option A (without E2E TLS)**: confirms M **can** inspect plaintext payloads if signatures alone are used — demonstrating why `U-10` is mandatory before data features.

---

## 4. Formal Binary Protocol & Canonical Capability Encoding

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 4.1 Encoding Primitives, Safe Integers & Binary Capability List (`F-04`)

| Primitive | Exact Binary Representation |
| --- | --- |
| `uint8` / `uint16_be` / `uint32_be` | Unsigned 1 / 2 / 4 bytes, big-endian (network byte order) |
| `LP(x)` | `uint32_be(byte_length(x)) \|\| x` (empty = `0x00 0x00 0x00 0x00`, never omitted) |
| ASCII constant | Strict 7-bit US-ASCII, exact case, no null, no BOM, no trailing whitespace |
| `unverified_display_label` | Valid UTF-8 scalar values, sanitized (`SafeDisplayLabel.sanitize`: ≤40 code points, ≤120 UTF-8 bytes). Never hashed/signed. |
| `nonce` | 32 raw bytes from CSPRNG, fresh per attempt/handshake |
| `spki_der` | Canonical DER X.509 `SubjectPublicKeyInfo`, NIST P-256 (`secp256r1`, OID `1.2.840.10045.3.1.7`), **uncompressed point only** (exact **91 bytes**) |
| `spki_sha256` | `SHA-256(spki_der)` (exact **32 raw bytes**) |
| `device_id` | Locally derived only: `"dev_"` + 64 lowercase hex chars of `spki_sha256` |

**Strict Binary Canonical Capability Encoding (`cap_list`, replaces free-form JSON inside signed wire messages!):**
```text
cap_list =
    uint16_be(count)           // 0 <= count <= MAX_CAP_COUNT (16)
    || LP(cap_key_1)           // strict 7-bit ASCII [a-z0-9_], 1 <= len <= MAX_CAP_KEY_LEN (32)
    || LP(cap_key_2)           // strictly ascending unsigned ASCII byte order: cap_key_i < cap_key_(i+1)
    || ...                     // NO duplicates permitted
    || LP(cap_key_count)
```
- **Example encodings:**
  - Empty grant (`{}`): `0x00 0x00` (2 bytes).
  - `{"ping_pong":true}`: `0x00 0x01 0x00 0x00 0x00 0x09 "ping_pong"` (15 bytes).
- **Rejection rules (both Kotlin & C#/.NET):**
  - Reject `count > 16`.
  - Reject empty key, key length > 32, or any byte outside `[a-z0-9_]`.
  - Reject unsorted keys (`cap_key[i] >= cap_key[i+1]` — catches both wrong order **and** duplicates!).
  - Reject any unknown or currently unapproved capability key (today **only** `"ping_pong"` is approved).
  - Note: Existing `CapabilityCodec.decodeStrict()` in `TrustedDeviceModels.kt` is **lenient JSON** (allows `.trim()`, `removeSurrounding("\"")`, and duplicate keys) and must **NOT** be used as a wire/signing canonicalizer! Convert between `cap_list` (wire/signed bytes) and SQLite's canonical `capabilities_json` strictly after validation.
- **Safe unsigned 32-bit length handling:** Read every `body_len` and `LP(x)` length prefix as unsigned 32-bit widened to 64-bit (`and 0xFFFF_FFFFL` in Kotlin; `BinaryPrimitives.ReadUInt32BigEndian` in C#). Bounds-check `length <= maxAllowed && length <= remainingBytes` **before** casting to signed `Int`/`int` or allocating buffers.

### 4.2 Canonical Frame Envelope (Max Complete Frame Size: 2,048 Bytes)

```text
frame =
    magic       (4 bytes, ASCII "LKPR")
    || version  (2 bytes, uint16_be = 0x0001)   // Pairing wire protocol v1 (Design Rev 3.3)
    || msg_type (1 byte,  uint8)
    || body_len (4 bytes, uint32_be)
    || body     (exact body_len bytes)
```

Header = **11 bytes**; `11 + body_len <= 2,048` (`body_len <= 2,037`). All valid frames are < 400 bytes.

### 4.3 Strict Receiver Parsing Rules

Reject and abort (without modifying any `ACTIVE` or `REVOKED` DB row) on any of:
1. `received_bytes.size < 11` or `> 2,048`.
2. `magic != "LKPR"` or `version != 0x0001` (no downgrade).
3. Unregistered `msg_type`, or `msg_type` invalid for current role/state (except Flow A → B bounded `0x11` buffer in §7.2).
4. `body_len > 2,037` or `11 + body_len != received_bytes.size`.
5. Truncated/missing/trailing field bytes or wrong fixed length (`invitation_id != 16 B`, `endpoint_tag != 16 B`, `nonce != 32 B`, `spki_sha256 != 32 B`, `pairing_hash != 32 B`, `qr_tag != 32 B`, `reason_code != 2 B`).
6. Duplicate `msg_type` from the same peer on the same connection (each permitted **at most once per peer per connection**).
7. Invalid UTF-8 or >120 UTF-8 bytes in `unverified_display_label`.
8. Invalid `cap_list` (unsorted, duplicate, >16 items, >32 B key, bad chars, unknown/unapproved key).

### 4.4 Cryptographic Primitives, Test Vectors & TCB Honesty

- `SHA-256` (FIPS 180-4), `HMAC-SHA-256` (RFC 2104, constant-time compare via `MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`), `ECDSA` NIST P-256 (`secp256r1`) + `SHA-256` (`SHA256withECDSA` ↔ `.NET` `Rfc3279DerSequence`).
- **SPKI:** Exact NIST P-256 parameter equivalence (`ECFieldFp`, `p`, `a`, `b`, `G`, `n`, `h=1`). **Reject compressed EC points unconditionally**; reject `POINT_INFINITY`, off-curve, explicit params, RSA, P-384, P-521, Ed25519, non-canonical DER.
- **Signatures:** Strict ASN.1 DER `SEQUENCE { r, s }` (no BER, no trailing bytes, no P1363). Low-S policy open (`U-4`); never use raw signature bytes as replay keys.
- **Self-pairing rejection:** Reject if `issuer_spki_sha256 == scanner_spki_sha256` (constant time).
- **TCB caveat (`F-04` / `F-13`):** A valid `0x05 PAIR_CONSENT` signature proves **possession of the peer's device identity key** — **NOT** cryptographically that a human physically tapped **Approve** on a compromised or rooted peer OS.
- **Shared Kotlin & C#/.NET test vectors (mandatory before implementation):**
  - *Valid:* `LP(x)`, `cap_list` empty (`0x00 0x00`), `cap_list` `["ping_pong"]`, multi-key sorted ASCII (test-only parser vector), `E`, `T`, `qr_tag`, `sas_80bit`, `R`, canonical 91-byte SPKI, DER sigs.
  - *Invalid:* `uint32_be` `0x80000000` / `0xFFFFFFFF`, truncated/trailing bytes, compressed EC point, P-384/RSA SPKI, `cap_list` with `count=17`, 33-byte key, uppercase/space key, unsorted keys, duplicate keys, unknown capability key, invalid UTF-8, legacy `LINKPROTO|1` frame.

### 4.5 Registered `msg_type` Table & Peer-ID-Scoped Unsigned `PAIR_ABORT` (`F-09` / `F-13`)

**Roles (ALWAYS derived from local `connectionInfo.isIncomingConnection`, NEVER from peer input):**
- `QR_FIRST_PAIR`: `true` → `"ISSUER"`, `false` → `"SCANNER"`.
- `RECONNECT` (Flows B & C): `true` → `"RESPONDER"`, `false` → `"INITIATOR"`.

| Code | Name | Direction | Phase |
| --- | --- | --- | --- |
| `0x01` | `PAIR_INIT` | `SCANNER → ISSUER` | Initial QR pairing (Stage 1) |
| `0x02` | `PAIR_ISSUER_HELLO` | `ISSUER → SCANNER` | Initial QR pairing (Stage 1) |
| `0x03` | `PAIR_SCANNER_PROOF` | `SCANNER → ISSUER` | Initial QR pairing (Stage 2) |
| `0x04` | `PAIR_ISSUER_PROOF` | `ISSUER → SCANNER` | Initial QR pairing (Stage 2) |
| `0x05` | `PAIR_CONSENT` | Both directions (once each) | Initial QR pairing (Step 8) |
| `0x06` | `PAIR_ABORT` | Both directions (terminal, unsigned) | Any state (never mutates DB) |
| `0x11` | `RECONNECT_INIT` | `INITIATOR → RESPONDER` | Flow B or Flow C |
| `0x12` | `RECONNECT_RESPONDER_PROOF` | `RESPONDER → INITIATOR` | Flow B or Flow C |
| `0x13` | `RECONNECT_INITIATOR_PROOF` | `INITIATOR → RESPONDER` | Flow B or Flow C |

**`PAIR_ABORT` (`msg_type = 0x06`, unsigned terminal notice):**
- Field: `1. LP(uint16_be(reason_code))` (exact 2 bytes). Never mutates DB rows.
- **Peer-ID scoping (`F-09`):** Receiver **must** verify `event.peerId == activeAttempt.peerId` before honoring `0x06`. Any `0x06` from an unrelated, old, or non-active endpoint ID is logged and ignored so it cannot kill an active pairing session.
- **Generic reason codes (`F-13`):** `0x0001` `USER_CANCELLED`, `0x0002` `TIMEOUT`, `0x0003` `PROTOCOL_ERROR`, `0x0004` `AUTH_OR_POLICY_REJECTED` *(unified generic code for unknown, existing `ACTIVE`, `REVOKED`, legacy `PENDING`, invalid sig, invalid HMAC, **and DB insert failure** — zero local DB-state oracle!)*, `0x0005` `INVITATION_UNAVAILABLE`, `0x0006` `ROLE_MISMATCH`, `0x0007` `TOKEN_UNAVAILABLE`, `0x0008` `RATE_LIMITED`.

---

## 5. In-Memory Two-Stage QR Pairing (`F-02`, `F-07`, `F-11`, `F-12`)

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *No persisted `PENDING` row is written in this flow.*

### 5.1 QR Payload (98 Bytes), `endpoint_tag` & DoS-Safe Consumption (`F-07`, `F-11`)

- **Payload:** `version (2 B, uint16_be 0x0001) || invitation_id (16 B) || issuer_spki_sha256 (32 B) || qr_secret (32 B) || endpoint_tag (16 B)` = `82` B base + `16` B `endpoint_tag` = **`98` bytes** → **Base64URL without padding** (`131` chars).
- **`endpoint_tag` in Nearby metadata (`F-11`):** Fixed 36-byte pure 7-bit ASCII string `"LK1:" || lowercase_hex(endpoint_tag)`. Exact byte comparison only (no Unicode normalization/collation). **Pending physical check (`P10`):** verify 36-byte `endpointName` is never truncated/rejected on API 26–28 BLE fallback!
- **Monotonic timeouts (`SystemClock.elapsedRealtime()`):** QR display expiry `120 s`; per-message timeout `30 s`; user-consent timeout `60 s`.
- **DoS-safe invitation consumption (`F-07`):**
  - **Pre-proof noise (does NOT permanently consume the QR):** Unauthenticated connection connect/disconnect before `0x03`, or `0x01 PAIR_INIT` with wrong `invitation_id` / malformed frame. Release `IN_USE → UNUSED` and apply per-endpoint / global connection rate limiting (Section 9.1) so a nearby attacker seeing `"LK1:..."` cannot continuously burn every QR the user displays!
  - **Terminal consumption (`→ CONSUMED`, requires fresh QR):** (a) Pairing completed (both consented / DB committed), (b) **authenticated** proof failure (invalid `qr_tag` or invalid `scanner_full_sig` in `0x03`), (c) user explicitly cancels, (d) post-proof failure/timeout/disconnect, or (e) 120 s monotonic expiry reached.

### 5.2 Canonical Transcripts `E`, `T`, `qr_tag`, `sas_80bit` & Secret Handling (`F-12`)

```text
channel_binding = <mandatory raw_auth_token under Option A (BLOCKED: U-1),
                   OR 32-byte RFC 9266 "EXPORTER-Channel-Binding" under Option B>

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
- **Best-effort memory zeroing (`F-12`):** Scanner zeros mutable `qr_secret` bytes immediately after computing `qr_tag` (before sending `0x03`); Issuer zeros immediately after checking `qr_tag` (pass or fail). Note honestly that managed GC runtimes (ART/JVM, .NET GC) and QR decoder libraries (e.g., ZXing returning immutable `java.lang.String`) can leave transient heap copies beyond caller zeroing.

### 5.3 Ordered Message Flow & Mandatory 3-Gate SAS Confirmation (`F-02`)

- **Stage 0:** Verify `isIncomingConnection` role; obtain mandatory `channel_binding` (fail closed `0x06(0x0007)` if unavailable).
- **Scanner early local DB check (before `0x01`):** Check QR's `issuer_spki_sha256`; abort locally on `REVOKED`, `ACTIVE`, or legacy `PENDING` (zero Scanner data disclosed).
- **`0x01 PAIR_INIT` (`SCANNER → ISSUER`):** `LP(invitation_id) || LP(scanner_nonce)`. *(Zero Scanner identity disclosed.)* Issuer checks `UNUSED` + not expired, locks `IN_USE`, generates `issuer_nonce`, computes `E` & `issuer_early_sig`.
- **`0x02 PAIR_ISSUER_HELLO` (`ISSUER → SCANNER`):** `LP(issuer_spki_der) || LP(issuer_nonce) || LP(issuer_early_sig) || LP(issuer_display_label)`.
- **Step 3 (Scanner local):** Validate canonical uncompressed P-256 `issuer_spki_der`, verify `SHA-256(issuer_spki_der) == qr.issuer_spki_sha256` (constant time), compute `E`, verify `issuer_early_sig`. Failure aborts without disclosing Scanner identity or `qr_tag`.
- **`0x03 PAIR_SCANNER_PROOF` (`SCANNER → ISSUER`):** Compute `T`, `scanner_full_sig`, `qr_tag`; **best-effort zero `qr_secret`**; send `LP(scanner_spki_der) || LP(scanner_full_sig) || LP(qr_tag) || LP(scanner_display_label)`.
- **Step 5 (Issuer local):** Authenticate Scanner's key + `qr_tag` (constant time) + `scanner_full_sig`, **best-effort zero `qr_secret`** (pass/fail), reject self-pairing. On failure → consume QR, increment retry counter, send `0x06(0x0004)`. Then check local DB: on `REVOKED` / `ACTIVE` / legacy `PENDING`, send generic `0x06(0x0004)` + show clear **local-only** message + consume QR.
- **`0x04 PAIR_ISSUER_PROOF` (`ISSUER → SCANNER`):** `LP(issuer_full_sig)`.
- **Step 7 (Scanner local):** Reject self-pairing; verify `issuer_full_sig`.
- **Step 8 — Mandatory 3-Gate Confirmation (`F-02`, 60 s monotonic timeout):**
  `0x05 PAIR_CONSENT` **MUST remain disabled and untransmittable** until **all 3 gates** are sequentially satisfied on the local device:
  1. **Gate 1 (Cryptographic pairing valid):** Steps 3–7 completed with valid signatures, `qr_tag`, and `channel_binding`.
  2. **Gate 2 (Explicit SAS match confirmation):** UI labels **"Phone showing QR"** and **"Phone scanning QR"**, displays `sas_80bit` (`20` hex chars, `5×4` groups; full 64-hex SHA-256 fingerprints accessible in Device Details), and requires the user to **explicitly confirm** (separate tap/checkbox, e.g., **"Both phones show this exact code"**) that both physical devices match!
     - *Honest limitations:* Against a **copied QR**, attacker `C` and victim `A` show the exact same `sas_80bit` — SAS protects **only** if the victim checks both physical phones and rejects because `B` does not show that code. Against a **3-device relay**, SAS detects the relay **only** if `channel_binding` differs per link (guaranteed under Option B TLS 1.3; **NOT** proven under Option A `U-1`!).
  3. **Gate 3 (Explicit local capability approval):** User independently reviews and approves the directional local capability grant (`cap_list`: what the *peer* may do on *this* device).
- **`0x05 PAIR_CONSENT` (both directions independently, once each):**
  `LP(granted_cap_list) || LP(consent_sig)`
  where `consent_sig` signs:
  `LP("PROJECTLINK-PAIR-V1-CONSENT") || LP(uint16_be(0x0001)) || LP("ROLE:<ISSUER|SCANNER>") || LP(T) || LP(granted_cap_list)`
  *(Uses strict binary `cap_list`, §4.1! Remember `F-04`/`F-13`: `consent_sig` proves key possession, not physical human tap on a compromised OS.)*
- **Step 9 — Commit `ACTIVE` directly (NO `PENDING` row!):** See §6.1 & §7.2.

---

## 6. Proposed Storage Contracts, Concurrency & `Forget` / `Revoke` (`F-03`, `U-5`)

**`PROPOSED — NOT YET IMPLEMENTED`** *(Current `TrustedDeviceStore.kt` does NOT have `insertActivePeer` or `forgetActivePeer`; `deletePendingPeer` currently blocks deleting `ACTIVE` or `REVOKED`.)*

### 6.1 `insertActivePeer` (Proposed Atomic Contract)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun insertActivePeer(request: NewActivePeerRequest): TrustStoreWriteResult
```
- **Inputs (`NewActivePeerRequest`):** `publicKeySpkiDer` (validated canonical uncompressed P-256), `displayLabel` (sanitized), `platform`, `pairingProtocolVersion`, `pairingHash` (exact 32 B `T`), `localCapabilities` (set approved by **this** device's user — **never** peer-supplied!), `createdAtEpochMs`. `deviceId` derived locally (`dev_<64 lowercase hex>`).
- **Typed conflict results (`TrustStoreWriteResult`):** `Success`, `ConflictActiveExists`, `ConflictRevokedExists`, `ConflictLegacyPendingExists`, `ValidationError`, `DatabaseError`.
- **Atomic SQLite execution:** Single-writer **off-main-thread** executor (`Dispatchers.IO` + DB `writeLock`), `BEGIN IMMEDIATE` transaction, query existing `status` by `public_key_fingerprint`:
  - Existing `ACTIVE` → return `ConflictActiveExists` (never overwrite!).
  - Existing `REVOKED` → return `ConflictRevokedExists` (never overwrite/delete tombstone!).
  - Existing `PENDING` → return `ConflictLegacyPendingExists` (never overwrite legacy row!).
  - None → `insertWithOnConflict(..., CONFLICT_IGNORE)` with `status = 'ACTIVE'`, `capabilities_json = canonicalJson(localCapabilities)` (only `'{}'` or `'{"ping_pong":true}'`), `pairing_hash = T`; verify `rowId != -1L` (re-check raced status if `-1L`); commit.
- **Directional storage honesty (Schema v1):** `trusted_peers.capabilities_json` persists **ONLY the local grant** (what the *peer* may do on *this* device). The **peer's** directional grant (what *this* device may request of the *peer*) is kept **in memory only** from verified `0x05`/`0x12`/`0x13` (no new schema column added in v1).

### 6.2 `forgetActivePeer` (Proposed Atomic Contract)

```kotlin
// PROPOSED ONLY — do NOT add until security-approved.
fun forgetActivePeer(fingerprintHex: String): TrustStoreWriteResult
```
- **Mandatory execution order (closes in-flight Forget race!):**
  1. Synchronously under `sessionLock`: increment peer's `sessionGeneration` counter, clear in-memory effective capabilities to `emptySet()`, mark session `FORGETTING`, and initiate transport disconnect (any in-flight incoming request checks `sessionGeneration` and is rejected immediately before executing!).
  2. On single-writer DB executor (`BEGIN IMMEDIATE`): check existing row; refuse `REVOKED` (`OperationBlocked("Cannot forget a REVOKED tombstone.")`) and refuse legacy `PENDING` (`OperationBlocked`); execute exact predicate:
     `DELETE FROM trusted_peers WHERE public_key_fingerprint = ? AND status = 'ACTIVE'`
  3. Verify `deletedRows == 1` before committing; otherwise roll back and return `NotFound` / `DatabaseError`.
- Does **not** create a `REVOKED` tombstone; does **not** touch the remote device's DB; allows a brand-new QR pairing later.

### 6.3 `revokePeer` & Legacy `PENDING` Cleanup

- **`revokePeer` (DB method exists in `TrustedDeviceStore.kt`; proposed `sessionGeneration` fencing wrapper is NOT implemented yet):** Synchronously bumps `sessionGeneration` + clears caps + closes session **before** transitioning `ACTIVE`/`PENDING → REVOKED` (clearing `capabilities_json` to `'{}'`, retaining `pairing_hash`, preserving immutable tombstone).
- **Legacy `PENDING` rows (schema v1 compatibility):** Untrusted, zero caps, ineligible for reconnect, not auto-promotable. Requires explicit user confirmation to call existing `deletePendingPeer` (`DELETE ... WHERE public_key_fingerprint = ? AND status = 'PENDING'`).

### 6.4 Attempt Latch & Cancel-vs-Commit Serialization (`F-03`)

To avoid holding an in-memory lock across disk I/O on the UI thread (ANR) **and** eliminate the Cancel-vs-Commit race:
- Run all pairing attempt transitions on a dedicated **single-threaded off-main-thread state actor** (with states: `ACTIVE_ATTEMPT → COMMITTING → COMMITTED | TERMINATED`).
- When both local Gate 3 approval and verified peer `0x05` are present, transition atomically to `COMMITTING` and invoke `insertActivePeer` off the main thread.
- If user **Cancel** arrives during `ACTIVE_ATTEMPT` → transition to `TERMINATED`, discard any late `0x05`, zero DB writes.
- If user **Cancel** arrives during `COMMITTING` → mark `cancelRequested = true`; once `insertActivePeer` finishes: if DB failed → `TERMINATED`; if DB succeeded → surface explicit UI prompt offering **`Forget`** or **`Revoke`** (never silently discard a committed row!).

### 6.5 Asymmetric Recovery Procedure (A Forgets B, B Still `ACTIVE`)

1. A runs `forgetActivePeer(B)`. Next reconnect from B fails at A with generic `0x06(0x0004)`.
2. If A shows QR & B scans: B sees existing `ACTIVE` for A locally **before `0x01`**, shows *"Already saved — Tap Forget first to re-pair"*.
3. If B shows QR & A scans: after `0x03`, B sees existing `ACTIVE` for A, sends generic `0x06(0x0004)`, and shows the same local prompt on B.
4. User taps **Forget** on B (`forgetActivePeer`). Both now hold `Unknown` for each other → fresh QR pairing succeeds cleanly. *(No endless loop, no silent remote DB mutation, `REVOKED` tombstones untouched.)*

---

## 7. Flows A / B / C, Transition Barrier & Directional Enforcement (`F-05`, `F-08`, `F-10`)

**`PROPOSED — NOT YET SECURITY-APPROVED`**

### 7.1 Flows A, B, and C

| Flow | Underlying Transport | `channel_binding` | Roles (`isIncomingConnection`) | Messages |
| --- | --- | --- | --- | --- |
| **A. Initial QR pairing** | Connection 1 | Conn 1 binding | `ISSUER` (`true`) / `SCANNER` (`false`) | `0x01 → 0x02 → 0x03 → 0x04 → 0x05 (both)` |
| **B. Immediate post-consent confirmation** | **SAME** Connection 1 (fresh app-level handshake) | **Same** Conn 1 binding | Consistent: `RESPONDER` (`true`) / `INITIATOR` (`false`) | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |
| **C. Later trusted reconnect** | **NEW** Connection 2 after disconnect | **New** Conn 2 binding | From Conn 2's `isIncomingConnection` | `0x11 → 0x12 → 0x13` (fresh 32 B nonces!) |

### 7.2 Deterministic Flow A → Flow B Transition Barrier (`F-05`)

To prevent `SCANNER` (`INITIATOR`) from crashing a valid pairing when it commits `ACTIVE` and emits `0x11` before `ISSUER` (`RESPONDER`) finishes its own SQLite `ACTIVE` commit:
1. After `ISSUER` transmits `0x05` and enters `COMMITTING_A` (awaiting `0x05_scanner` or finishing its own `insertActivePeer`), `ISSUER` may **buffer at most ONE incoming `0x11 RECONNECT_INIT`** (bounded ≤2,048 bytes, 30 s monotonic timer) until its own `ACTIVE` commit completes.
2. Any duplicate `0x11`, premature `0x12`/`0x13`, or oversized frame during `COMMITTING_A` aborts immediately (`0x06(0x0003)`).
3. If `COMMITTING_A` succeeds → process the buffered `0x11` normally as Flow B! If `COMMITTING_A` fails/cancels → discard buffer and send generic `0x06(0x0004)`.
4. **Recovery if Flow B times out or drops:** Do **NOT** auto-`Forget`. Disconnect cleanly; user retries via **Flow C** (which succeeds cleanly if both committed `ACTIVE`, or hits generic `0x06(0x0004)` if one-sided → explicit `Forget` + new QR).

### 7.3 Canonical Reconnect Transcript `R` & Identity Disclosure Limit (`F-08`)

```text
R = SHA-256(
    LP("PROJECTLINK-RECONNECT-V1-FULL") || LP(uint16_be(0x0001)) || LP("RECONNECT")
    || LP(channel_binding)                 // mandatory non-empty (Option A BLOCKED: U-1; Option B RFC 9266)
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
  - **Confidentiality limit (`F-08`):** Static `original_pairing_hash`, `initiator_spki_sha256`, and `responder_spki_sha256` are sent *before* Responder proves key possession. **Over untrusted LAN or remote transports, `RECONNECT` MUST run strictly inside an authenticated encrypted outer channel (`U-10` / TLS 1.3)** so passive/active listeners cannot track devices!
- **`0x12 RECONNECT_RESPONDER_PROOF` (`RESPONDER → INITIATOR`):** `LP(responder_nonce) || LP(responder_cap_list) || LP(responder_sig)`.
- **`0x13 RECONNECT_INITIATOR_PROOF` (`INITIATOR → RESPONDER`):** `LP(initiator_cap_list) || LP(initiator_sig)`.
- Pre-check both sides BEFORE signing: local DB row is `ACTIVE` (not `REVOKED`, not legacy `PENDING`), stored key matches, `T` matches. Failed reconnect never modifies/erases/downgrades any existing row.

### 7.4 Directional Send Restriction & 5-Point Local Authorization (`F-10`)

- **Send prohibition before proof verification (`F-10`):**
  - **Responder** MUST NOT transmit any application-level request until it has received and strictly verified `0x13`.
  - **Initiator** MUST NOT transmit any application-level request until it has verified `0x12` AND confirmed its `0x13` send succeeded.
- **Lost `0x13` outcome:** Responder keeps Initiator's effective permissions at `{}` and serves zero requests. Responder is forbidden from sending app requests until it verifies `0x13`, so neither side executes an unintended half-open action.
- **Every incoming application operation MUST pass all 5 local checks (checked under current `sessionGeneration`):**
  1. Local DB row is `ACTIVE` (not `REVOKED`, not legacy `PENDING`).
  2. Peer's fresh signature (`0x12` or `0x13`) was verified on this session against stored key and matching `T`.
  3. Requested operation is in **this device's local grant** (`capabilities_json` on *this* device).
  4. App security policy permits the operation.
  5. Required user-presence / action-specific authorization has been satisfied.
- Clear effective permissions immediately on disconnect, timeout, abort, `Forget`, `Revoke`, or verification failure. **Never** use a global `both_ready` Boolean.

---

## 8. Preserved Storage Protections & Identity-Key Auth Policy

- **Task 3.3B-2 invariants preserved:** Zero `INSERT OR REPLACE`; no `ACTIVE` overwrite; immutable `REVOKED` tombstones; retained 32-byte `pairing_hash`; `PENDING`/`REVOKED` carry `'{}'`; DB in `noBackupFilesDir` with WAL + `dataExtractionRules` + `fullBackupContent`.
- **Identity-key auth policy (`U-7`, awaiting review; NO code modified):** Verified `AndroidKeystoreBackend.kt` line 106 uses `.setUserAuthenticationRequired(false)`. Proposed direction retains `false` for routine device auth/reconnect (avoiding `KeyPermanentlyInvalidatedException` identity loss), while requiring separate explicit authorization / user-presence / auth-bound keys for sensitive capabilities (screen capture, high-risk file access, device reset/revocation).

---

## 9. Retry, Cooldown, DoS & Offline QR Library Assessment

- **Retry policy (`U-6`):** 3 **authenticated** failures → 60 s initial cooldown → exponential backoff capped at 15 min (`60s → 120s → 240s → 480s → 900s`), **no permanent lockout**.
  - **Pre-`0x03` unauthenticated noise (`F-07`):** Separate short per-endpoint/global connection rate limit; does **not** increment the authenticated failure counter or permanently consume the displayed QR!
  - **Authenticated failure:** Invalid `qr_tag`, invalid sig, malformed `0x03`, SPKI/self-pair failure → consumes QR and increments cooldown.
- **QR library (`U-8`, deferred, no dependency added):** Prefer offline Play-Services-free `CameraX + zxing-core`; request `CAMERA` only on Scan click; explicitly account for immutable `java.lang.String` heap exposure of decoded QR payloads (`F-12`).

---

## 10. Comprehensive Security Test Matrix

### 10.1 Automated JVM & API 35 Emulator Tests (Future Implementation Gate)

| # | Scenario | Finding | Layer |
| ---: | --- | --- | --- |
| 1 | No persisted `PENDING` writes; peer-first `0x05` held in RAM only | Rev 3.2 | JVM + Emulator |
| 2 | Explicit 3-gate SAS confirmation blocks `0x05` until match + caps approved | **F-02** | JVM |
| 3 | `insertActivePeer` conflicts (`ACTIVE`, `REVOKED`, legacy `PENDING`, bad caps, bad `device_id`) | **F-03** | Emulator |
| 4 | DB rollback on `insertActivePeer` failure + generic `0x06(0x0004)` | **F-03 / F-13** | Emulator |
| 5 | `forgetActivePeer` deletes `ACTIVE` only, refuses `REVOKED`/legacy `PENDING` | **F-03** | Emulator |
| 6 | `Forget` vs. in-flight request blocked by `sessionGeneration` fence | **F-03** | JVM + Emulator |
| 7 | Cancel vs. incoming `0x05` / `COMMITTING` serialized by single-writer actor | **F-03** | JVM |
| 8 | Binary `cap_list` canonicalization (valid + unsorted, duplicate, >16, >32 B, bad ASCII, unknown) | **F-04** | Shared KT/.NET |
| 9 | Flow A → B both commit orderings + buffered `0x11` + delayed `0x05` + Flow C fallback | **F-05** | JVM |
| 10 | TLS 1.3 mTLS relay-interception test (Option B) & plaintext-exposure baseline (Option A) | **F-06 / U-10** | JVM / Localhost |
| 11 | Unauthenticated `0x01` spam & pre-`0x03` drops rate-limited without burning QR | **F-07** | JVM |
| 12 | Authenticated invalid `qr_tag` in `0x03` permanently consumes QR | **F-07** | JVM |
| 13 | Stray `0x06 PAIR_ABORT` from wrong `peerId` ignored | **F-09** | JVM |
| 14 | Responder attempts app request before verifying `0x13` (blocked) & lost `0x13` | **F-10** | JVM |
| 15 | Directional capability grant independence (A→B ≠ B→A) + 5-point server check | Rev 3.2 | JVM |
| 16 | One-sided `ACTIVE` recovery (`Forget` + fresh QR, no endless loop) | Rev 3.2 | Emulator |
| 17 | Stale/mismatched `T` in `RECONNECT` aborted (`0x06(0x0004)`); `ACTIVE` untouched | Rev 3.2 | JVM |
| 18 | Missing/`null`/empty `channel_binding` fails closed (`0x06(0x0007)`) | **F-01** | JVM |
| 19 | Compressed EC point, safe `uint32_be` overflow (`0x80000000`), truncated/trailing fuzz | **F-04** | Shared KT/.NET |
| 20 | `RECONNECT` confidentiality gate (no unencrypted LAN/remote reuse) | **F-08** | JVM |
| 21 | Android ↔ .NET shared valid/invalid test vectors (SPKI, DER sig, `cap_list`, `E`, `T`, `R`, `sas_80bit`) | **F-04** | Shared KT/.NET |
| 22 | Sensitive action requires separate auth/user-presence beyond identity proof | `U-7` | JVM |

### 10.2 Mandatory Physical-Phone Tests (Not Proven by JVM/Emulator)

| # | Scenario | Finding |
| ---: | --- | --- |
| P1 | Same-connection `getRawAuthenticationToken()` equality (if Option A tested) | **F-01 / U-1** |
| P2 | ≥10 independent connections token smoke test (**NOT proof of uniqueness/entropy**) | **F-01 / U-1** |
| P3 | Three-device relay test (`A ↔ M ↔ B`) across Option A vs. Option B (TLS 1.3) | **F-01 / F-06** |
| P4 | API 26–35 + Play Services matrix (token contract & Conscrypt `AndroidKeyStore` TLS 1.3) | **F-01 / U-1** |
| P5 | 80-bit SAS explicit confirmation UI + Device Details full 64-hex comparison | **F-02 / U-3** |
| P6 | Offline / airplane-mode-only Nearby pairing & reconnect | Core |
| P7 | Real Android Keystore `STRONGBOX` / `TEE` / `HARDWARE_BACKED_UNKNOWN` | Core |
| P8 | Real Android D2D backup migration (DB, WAL/SHM, identity do not migrate) | `U-9` |
| P9 | Real camera QR scan + `CAMERA` timing + ZXing `String` assessment | **F-12 / U-8** |
| P10 | API 26–28 BLE fallback check for 36-byte `"LK1:"` `endpoint_tag` advertisement | **F-11** |

---

## 11. Unresolved Decisions (`U-1`–`U-10`)

- **`U-1` (Hard Blocker):** Channel-binding standard selection — Option A (`getRawAuthenticationToken()`, undocumented min length/entropy/uniqueness) vs. **Option B (recommended to evaluate: TLS 1.3 mTLS RFC 8446 + RFC 9266 `EXPORTER-Channel-Binding` via bundled Conscrypt)** vs. Option C (WebRTC DTLS-SRTP for remote / Noise).
- **`U-2`:** Direct `HMAC-SHA-256(qr_secret, qr_tag_input)` vs. `HKDF-SHA-256` derived subkey.
- **`U-3`:** Review 3-gate **80-bit SAS** UX & explicit "Both phones show this exact code" confirmation.
- **`U-4`:** Low-S ECDSA normalization policy (Android Keystore `SHA256withECDSA` does not promise low-S).
- **`U-5`:** Approve proposed `insertActivePeer`, `forgetActivePeer`, `sessionGeneration` fencing, single-writer actor, and legacy `PENDING` discard UX (schema v1 stores local grant only).
- **`U-6`:** Ratify authenticated retry/cooldown numbers (3 fails, 60 s → 15 min) + pre-`0x03` unauthenticated rate limit + revoked-peer temp-session policy.
- **`U-7`:** Ratify device identity key auth policy (`setUserAuthenticationRequired(false)` + separate auth/keys for high-risk actions).
- **`U-8`:** Select offline QR library (`CameraX + zxing-core` vs. alternative), `CAMERA` timing, and `String` exposure handling.
- **`U-9`:** Future Windows/LAN TLS 1.3 mTLS `.NET` `SslStream` exporter runtime check & physical D2D migration test.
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
| **Revision 3.3 (Task 3.3G.3)** | **2026-12-29** | **Antigravity** | **Addressed all findings `F-01`–`F-13` from the third independent security review:** 3-way channel-binding comparison evaluating TLS 1.3 mTLS + RFC 9266 exporter (Conscrypt / .NET `SslStream` / Nearby `BYTES`/`STREAM`) vs. Option A vs. Option C (`F-01`, `F-06`); mandatory 3-gate SAS match confirmation (`F-02`); exact proposed `insertActivePeer` / `forgetActivePeer` contracts, single-writer actor, `sessionGeneration` fencing & local-only grant honesty (`F-03`); strict binary canonical `cap_list` replacing JSON in signed wire messages + TCB caveat (`F-04`); `COMMITTING_A` transition barrier & Flow C fallback (`F-05`); DoS-safe unauthenticated vs. authenticated invitation consumption (`F-07`); `0x11` outer-encryption rule (`F-08`); peer-ID-scoped `0x06` (`F-09`); Responder send ban before `0x13` (`F-10`); API 26–28 36-byte ad test (`F-11`); ZXing `String` caveat (`F-12`); unified `0x06(0x0004)` on DB fail (`F-13`). Updated test matrix (22 automated + 10 physical). **Overall status remains `PROPOSED — NOT YET SECURITY-APPROVED`; `U-1` and `U-10` remain hard blockers/gates.** |
