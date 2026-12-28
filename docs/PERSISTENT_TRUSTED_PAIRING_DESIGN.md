# Project LINK — Persistent Trusted-Device Pairing Design (Task 3.3A, Revision 2)

**Status:** **PROPOSED — NOT YET SECURITY-APPROVED. PAIRING PROTOCOL NOT IMPLEMENTED.**
**Revision:** Revision 2 (incorporates Claude's second independent security review, Sections 6 & 7)
**Author:** Antigravity (architecture documentation & Task 3.3B-1/3.3B-2 foundation owner)
**External Security Reviewer:** Claude (approved **only** Task 3.3B-1 identity & Task 3.3B-2 storage/backup foundations; **QR pairing protocol remains NOT approved**)
**Final Decision Authority:** ChatGPT (CTO / architecture lead)
**Repository Baseline:** Branch `feat/android-nearby-prototype`, commit `2814ba41a95dbf952ddcbb1334add22e18036441`, CI run [52274896702](https://github.com/Prem759-0/Project-link/actions/runs/52274896702)

Related: [PAIRING.md](PAIRING.md), [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md), [MASTER_ARCHITECTURE.md](MASTER_ARCHITECTURE.md), [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md), [API.md](API.md), [AI_DECISION_LOG.md](AI_DECISION_LOG.md), [STATUS.md](STATUS.md).

> **Approval boundary:**
> - **Approved to implement in Task 3.3B:** `DeviceIdentityProvider` (Task 3.3B-1), `TrustedDeviceStore` schema/foundations (Task 3.3B-2), and Android backup exclusions.
> - **NOT approved / NOT implemented:** QR invitation generation/scanning, `CAMERA` permission, pairing wire messages, pairing transcript signatures, Nearby `endpoint_tag` advertising, and `PENDING` → `ACTIVE` promotion/reconciliation. Every pairing protocol description below remains **`PROPOSED — NOT YET SECURITY-APPROVED`**.

---

## 1. Existing Architecture & Implementation Boundary

Verified implementation status on `feat/android-nearby-prototype` (Revision 2 design baseline `2814ba4`; implementation rows synchronized through Task 3.3E.1 `f94b91c`):

| Capability | Status | Evidence |
| --- | --- | --- |
| Nearby Connections (`P2P_POINT_TO_POINT`) transport | **Implementation + automated CI verified** (`52341365421` & `52341374854`; emulator tests do **not** prove physical offline connectivity). Earlier founder-reported two-phone **`LINKPROTO` v1** test passed basic connect/digits `7442`/bidirectional `PING`/`PONG`. **Offline / airplane-mode physical verification: PENDING.** | `NearbyConnectionsAdapter.kt` |
| Ephemeral non-identifying names (`LINK-Temp-XXXX`) | **Verified (code + unit test)** | `TemporaryDeviceName` in `PingPongProtocol.kt` |
| 4-digit Nearby prompt (`authenticationDigits`) & mutual Accept/Reject | **Verified (code + earlier `LINKPROTO` v1 two-phone test; v2 physical check PENDING)** | `NearbyConnectionsAdapter.kt`, `PrototypeViewModel.kt` |
| Strict `LINKPROTO\|2\|PING/PONG` framing with 16-hex `sessionId` correlation (≤1,024 B; v1 rejected as incompatible) | **Verified (code + CI `52341365421` & `52341374854`: 67/67 JVM; real-device v2 check PENDING)** | `PingPongProtocol.kt`, `PingPongProtocolTest.kt` |
| Normal Wi-Fi permissions (no `maxSdkVersion="32"` on `ACCESS_WIFI_STATE` / `CHANGE_WIFI_STATE`) | **Verified (CI `52274896702` + `aapt2` + earlier `LINKPROTO` v1 two-phone retest)** | `AndroidManifest.xml` |
| Version-aware runtime permissions (API 26–35; no location on 33+) | **Verified (code + 6 unit tests)** | `NearbyPermissionHelper.kt` |
| Transport abstraction (`LocalTransport`) | **Verified (code)** | `LocalTransport.kt` |
| Task 3.3B-1: `DeviceIdentityProvider` (Keystore P-256) | **Verified (JVM + API 35 emulator CI `52300554285`)** | `identity/` package |
| Task 3.3B-2: `TrustedDeviceStore` (`SQLiteOpenHelper` under `noBackupFilesDir`) + backup rules | **Verified (JVM + API 35 emulator CI `52300554285`)** | `trust/` package, `res/xml/` |
| Task 3.3C: Local device identity bootstrap & Home "This Device" card | **Verified (CI `52319876574`, `52341365421`, `52341374854`; real-device persistence PENDING)** | `LocalIdentityBootstrap.kt`, `PrototypeViewModel.kt`, `HomeScreen.kt` |
| Tasks 3.3E & 3.3E.1: Temporary session state-machine hardening, atomic `PING` reservation & outgoing-request race guard | **Verified (CI `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator)** | `PrototypeViewModel.kt`, `NearbyConnectionsAdapter.kt`, `PrototypeViewModelTest.kt` |
| QR pairing protocol / screens / `CAMERA` permission | **NOT APPROVED / NOT IMPLEMENTED** | Deferred |
| `PENDING` → `ACTIVE` promotion & reconciliation | **NOT APPROVED / NOT IMPLEMENTED** | Deferred |
| File transfer, backend, accounts, Windows companion | **Not implemented** | `server/`, `web/`, `windows/` contain `.gitkeep` only |

---

## 2. Claude Second-Review Findings & Revision 2 Disposition

| # | Finding (Claude Second Review) | Revision 2 Update | Status |
| --- | --- | --- | --- |
| R2-1 | `protocol_version` encoding must be explicit | Defined as **2-byte unsigned big-endian integer** (`uint16_be`, value `1`). | **Updated (`PROPOSED`)** |
| R2-2 | Payload size accounting with endpoint tag | Corrected base payload size to **82 bytes** (`2 + 16 + 32 + 32`) **before** adding the 16-byte `endpoint_tag`; complete payload size is **98 bytes** (`2 + 16 + 32 + 32 + 16`), encoded as **Base64URL without padding** (131 chars) when represented as text. | **Updated (`PROPOSED`)** |
| R2-3 | Advertising/discovery endpoint binding | Added 16-byte `endpoint_tag` bound into both the Nearby advertising/discovery endpoint info and the canonical transcript hash. | **Updated (`PROPOSED`)** |
| R2-4 | Nearby `getRawAuthenticationToken()` | Included as transcript binding field **with explicit undocumented-contract limitation** (defense-in-depth only; not a guaranteed public contract). | **Updated (`PROPOSED` / open verification)** |
| R2-5 | Strict role enforcement | Initiator/responder role derived strictly from local `connectionInfo.isIncomingConnection` (`ISSUER` must be incoming/responder; `SCANNER` must be outgoing/initiator). | **Updated (`PROPOSED`)** |
| R2-6 | Initial issuer-only proof vs. full mutual proof | Documented explicitly; marked sequencing/proof consistency **UNRESOLVED** where full formal proof is pending further review rather than inventing an ad-hoc justification. | **UNRESOLVED (needs review)** |
| R2-7 | `PENDING`/`ACTIVE` reconciliation & `pairing_hash` | Defined reconciliation state machine (`PENDING` → `ACTIVE`), retained `pairing_hash` after `ACTIVE`, specified signed consent/abort/reconciliation messages, and scanner fingerprint confirmation. | **Updated (`PROPOSED`, NOT implemented)** |
| R2-8 | Overwrite safety (`INSERT OR REPLACE`) | **Prohibited `INSERT OR REPLACE`.** Conflict-safe inserts only; never overwrite `ACTIVE` or `REVOKED` records via new pairing. | **Implemented in 3.3B-2** |
| R2-9 | Immediate `qr_secret` disposal | Specified immediate zeroing/disposal of `qr_secret` right after HMAC verification (before waiting for user confirmation). | **Updated (`PROPOSED`)** |
| R2-10 | Backup & D2D protection | Explicit `dataExtractionRules` (`cloud-backup` + `device-transfer`), legacy `fullBackupContent`, device-protected domain exclusions, `no_backup/` DB placement, and mandatory real D2D migration test. | **Implemented in 3.3B-2** |

---

## 3. Revised QR-Only First-Time Pairing Proposal

**`PROPOSED — NOT YET SECURITY-APPROVED`** — *Do NOT implement until separately approved.*

> **No short-code or SAS fallback:** If neither device can scan a QR code, first-time trusted pairing is unavailable (temporary PING/PONG sessions remain available).

### 3.1 Physical Security Assumption

Anyone who sees, photographs, or scans the displayed QR obtains the 98-byte invitation including the 32-byte `qr_secret` and 16-byte `endpoint_tag`. Users must shield the QR from bystanders/cameras and cancel immediately if exposed.

### 3.2 QR Invitation Payload (Complete Size: 98 Bytes)

Base payload (**82 bytes**, prior to adding `endpoint_tag`):

| Field | Size (bytes) | Encoding | Purpose |
| --- | ---: | --- | --- |
| `protocol_version` | `2` | **`uint16` big-endian** (value `0x0001`) | Exact version pin; reject mismatch |
| `invitation_id` | `16` | CSPRNG raw bytes | Unique single-use invitation identifier |
| `issuer_spki_sha256` | `32` | SHA-256 raw bytes | Full hash of issuer's DER P-256 `SubjectPublicKeyInfo` |
| `qr_secret` | `32` | CSPRNG raw bytes | Single-use one-time secret (**never sent plaintext, never logged, never persisted**) |

Plus endpoint-binding tag (**16 bytes**):

| Field | Size (bytes) | Encoding | Purpose |
| --- | ---: | --- | --- |
| `endpoint_tag` | `16` | CSPRNG raw bytes | Binds the QR invitation to the issuer's Nearby advertising/discovery endpoint info |

- **Base payload (before `endpoint_tag`):** `2 + 16 + 32 + 32 = 82 bytes`
- **Complete QR payload (with `endpoint_tag`):** `82 + 16 = 98 bytes`
- **Text representation (when serialized as text/URI):** **Base64URL without padding** (RFC 4648 §5; 98 bytes → 131 characters, no `=` padding).
- **Expiry:** Monotonic local timer on issuer (`SystemClock.elapsedRealtime()`), provisional **120 seconds (2 minutes)**. Single successful use; one active invitation per device; atomic `UNUSED` → `IN_USE` lock.

### 3.3 Advertising & Discovery Endpoint-Info Binding (`PROPOSED — NOT YET SECURITY-APPROVED`)

- Phone A embeds the 16-byte `endpoint_tag` (or its exact documented encoding — never `qr_secret`!) inside the Nearby Connections advertising endpoint metadata (`endpointName` or future service info).
- Phone B filters discovered endpoints to match the `endpoint_tag` read from Phone A's QR code before calling `requestConnection()`.
- **Why:** Prevents an attacker on the same radio from racing a spoofed Nearby advertisement with a similar display name to hijack the scanner's connection attempt.
- `endpoint_tag` is **not** a secret authentication factor on its own (Nearby broadcasts are observable nearby); it is a **binding/selection hint** included inside the signed transcript hash below.

### 3.4 Strict Role Derivation

Roles are derived strictly from the local Nearby callback `connectionInfo.isIncomingConnection` — **never** from a peer-supplied role field:

- `isIncomingConnection == true` → local role **`RESPONDER` / `ISSUER`** (must be the phone displaying the QR).
- `isIncomingConnection == false` → local role **`INITIATOR` / `SCANNER`** (must be the phone that scanned the QR).
- Role mismatch (e.g., QR issuer somehow initiated outgoing connection, or scanner received incoming connection) → **abort immediately**.

### 3.5 Transcript & Messages (`PROPOSED — NOT YET SECURITY-APPROVED`)

All pairing frames use canonical length-prefixed binary encoding (`LP(x) = uint32_be(len(x)) || x`), **max frame size 2,048 bytes (2 KB)**. No delimiter strings (`|`, `,`) or ambiguous JSON inside signed/HMAC inputs.

**Canonical transcript hash:**
```text
pairing_hash = SHA-256(
    LP("PROJECTLINK-QR-PAIR-V2")
    || LP(uint16_be(protocol_version))      // 2 bytes
    || LP("QR_FIRST_PAIR")
    || LP(invitation_id)                    // 16 bytes
    || LP(endpoint_tag)                     // 16 bytes
    || LP(raw_auth_token_or_empty)          // Nearby getRawAuthenticationToken() if available & verified (see 3.6)
    || LP(issuer_spki_sha256)               // 32 bytes
    || LP(scanner_spki_sha256)              // 32 bytes
    || LP(issuer_nonce)                     // 32 bytes CSPRNG
    || LP(scanner_nonce)                    // 32 bytes CSPRNG
)
```

> **UNRESOLVED — Initial Issuer-Only Proof vs. Full Mutual Transcript Proof:**
> Phone B learns `issuer_spki_sha256` from the QR *before* `PAIR_HELLO`, while Phone A learns `scanner_spki_sha256` only *after* `PAIR_HELLO`. Therefore:
> - An **initial issuer-only proof** (if sent early to confirm Phone A controls the QR-pinned key before Phone B reveals its identity/HMAC) can bind only `(protocol_version, invitation_id, endpoint_tag, issuer_spki_sha256, issuer_nonce, scanner_nonce)` — **not** `scanner_spki_sha256`.
> - The **full mutual transcript proof** (`pairing_hash` above) binds **both** identities, **both** nonces, `invitation_id`, `endpoint_tag`, and (if enabled) `raw_auth_token`.
> - **Status: UNRESOLVED.** Whether to use (a) a two-stage sequence (early issuer-only proof → scanner `PAIR_HELLO` + `HMAC` → full mutual transcript signatures), or (b) a single mutual `PAIR_HELLO` exchange followed immediately by full mutual transcript signatures + HMAC, must be formally resolved by Claude/ChatGPT before implementation. Do **not** guess or implement an unreviewed sequence.

**Message types (illustrative only — NOT approved for code):**
- `PAIR_HELLO`: `protocol_version` (`uint16_be`), `invitation_id`, `nonce` (32 B), `spki_der` (P-256), sanitized optional `unverified_display_label` (≤40 chars). Never contains `qr_secret`, `role`, or trusted `device_id`.
- `PAIR_PROOF`: ASN.1 DER `SHA256withECDSA` signature over `LP("ROLE:<ISSUER|SCANNER>") || LP("SIG") || pairing_hash`; scanner also attaches 32-byte domain-separated `HMAC-SHA-256` tag proving possession of `qr_secret` (verified in constant time via `MessageDigest.isEqual`).
- **Immediate `qr_secret` disposal:** Immediately after Phone A verifies the HMAC tag (pass **or** fail), **both** Phone A and Phone B overwrite `qr_secret` byte arrays (`Arrays.fill(secret, 0)`) and drop references **before** displaying the user confirmation screen. `qr_secret` is never persisted, logged, or kept alive during user wait time.
- **Scanner fingerprint confirmation:** Phone B independently validates Phone A's `spki_der` is valid P-256 (`secp256r1`) and compares `SHA-256(issuer_spki_der)` to the QR's `issuer_spki_sha256` in constant time (`MessageDigest.isEqual`) — independent of HMAC verification.
- `PAIR_CONSENT`: Signed message over `LP("ROLE:<ISSUER|SCANNER>") || LP("CONSENT") || pairing_hash` sent only after the local user explicitly taps **Trust This Device**.
- `PAIR_ABORT`: Signed (if keys exchanged) or plain terminal abort over `LP("ROLE:<ISSUER|SCANNER>") || LP("ABORT") || pairing_hash || LP(reason_code)` canceling the attempt cleanly.
- `PAIR_RECONCILE`: Signed message over `LP("ROLE:<ISSUER|SCANNER>") || LP("RECONCILE") || pairing_hash || LP(local_status)` used to resolve `PENDING` state across reconnects or post-consent drop (`PROPOSED — NOT approved`).

### 3.6 Nearby `getRawAuthenticationToken()` Binding & Undocumented-Contract Limitation

Including `raw_auth_token` from `ConnectionInfo.getRawAuthenticationToken()` in `pairing_hash` is **proposed as optional defense-in-depth** to tie the application-level transcript to Nearby's underlying UKEY2 link. **However, Google's public API contract does NOT guarantee:**
- exact byte length across Play Services versions,
- minimum entropy or key-derivation formula, or
- identical byte-for-byte delivery across OS/Play-Services versions.

Therefore, `raw_auth_token` must **never** be treated as the sole security anchor (the QR's `issuer_spki_sha256` + 32-byte `qr_secret` + ECDSA signatures provide the core security), and any cross-version mismatch must fail closed cleanly rather than falling back silently.

### 3.7 Camera & QR Usability

Either phone may display the QR so the phone with a usable camera scans. Request `CAMERA` permission **only** on tapping **Scan QR**. No QR library or camera permission is added in Task 3.3B.

---

## 4. Temporary Session vs. First-Time Trust vs. Trusted Reconnect

| Mode | Auth Mechanism | Persistent Trust? | Permissions |
| --- | --- | --- | --- |
| **Temporary session** *(existing prototype)* | Nearby `authenticationDigits` + mutual Accept/Reject | None | None (ephemeral PING/PONG only) |
| **First-time trust** *(`PROPOSED`)* | QR 98 B payload + `endpoint_tag` + P-256 ECDSA + HMAC + mutual consent + reconciliation | Only after `PENDING` → `ACTIVE` | Minimal default only (`ping_pong`) |
| **Trusted reconnect** *(`PROPOSED`)* | Mutual ECDSA proof against stored `ACTIVE` SPKI (no QR) | Verifies existing `ACTIVE` non-revoked row | Only granted `ACTIVE` capabilities (`ping_pong`) |

Temporary sessions never auto-upgrade to trusted. Failed verification never silently downgrades an `ACTIVE` peer into keeping prior permissions.

---

## 5. Identity & Reinstall Rules (Implemented Foundation: Task 3.3B-1)

- **Key algorithm:** NIST P-256 (`secp256r1`), ECDSA with `SHA256withECDSA`, stored non-exportably in **Android Keystore** (`dev.projectlink.identity.device_key.v1`).
- **Public-key export:** DER-encoded X.509 `SubjectPublicKeyInfo` (`spki_der`).
- **Fingerprint:** `SHA-256(spki_der)` as 64 lowercase hex characters (full 256 bits).
- **Derived `device_id`:** **`dev_` + all 64 lowercase hex fingerprint characters** (68 chars total). Never trust a peer-supplied `device_id`.
- **Key security level (honest reporting):**
  - API 31+: `KeyInfo.getSecurityLevel()` → `STRONGBOX`, `TEE`, `SOFTWARE`, or `UNKNOWN`.
  - API 26–30: `KeyInfo.isInsideSecureHardware()` → **`HARDWARE_BACKED_UNKNOWN`** when `true` (does **not** claim to prove TEE vs. StrongBox), `SOFTWARE` when `false`, `UNKNOWN` on error.
  - StrongBox attempted optionally when `FEATURE_STRONGBOX_KEYSTORE` exists, catching `StrongBoxUnavailableException` to fall back cleanly without deleting any existing key.
- **No silent regeneration:** Missing key when a DB identity record exists, `KeyPermanentlyInvalidatedException`, transient Keystore errors, or unrecoverable errors return explicit `IdentityStatus` errors. Only a normal first install (no DB identity record) or an explicit user-initiated reset flow may create a new identity keypair.
- **Reinstall:** Produces a new keypair and new `device_id`; peers treat it as a **new, untrusted identity**. LINK never claims it can prove a new key is the same physical phone.

---

## 6. `PENDING` / `ACTIVE` Reconciliation State Machine (`PROPOSED — NOT IMPLEMENTED`)

> Two independent SQLite databases cannot commit atomically. **Task 3.3B-2 creates the schema/storage ONLY and intentionally omits `PENDING` → `ACTIVE` promotion/reconciliation.**

```text
QR_PROOF_AND_HMAC_OK (qr_secret already zeroed!)
   │
   ├── User taps Cancel / timeout / disconnect ──► send PAIR_ABORT (nothing persisted)
   │
   └── User taps "Trust This Device"
           │
           ▼
       Insert row: status = PENDING, capabilities = {}, pairing_hash = <32B hash>
       Send signed PAIR_CONSENT
           │
           ├── Receive valid peer PAIR_CONSENT ──► send signed PAIR_RECONCILE(pairing_hash, local=READY)
           │       │
           │       ├── Receive matching peer PAIR_RECONCILE(pairing_hash, peer=READY|ACTIVE)
           │       │       └── Promote PENDING -> ACTIVE (retain pairing_hash!; grant {"ping_pong":true} only)
           │       │
           │       └── Disconnect / timeout before peer RECONCILE
           │               └── Stay PENDING (ZERO permissions). On next reconnect, exchange signed PAIR_RECONCILE
           │                   bound to retained pairing_hash (never auto-trust!).
           │
           └── Receive PAIR_ABORT / DB error / mismatch ──► keep ZERO permissions; abort safely.
```

---

## 7. Revocation & Overwrite Rules (Storage Enforced in Task 3.3B-2)

1. **`INSERT OR REPLACE` is strictly prohibited** across all SQL statements. Use `CONFLICT_IGNORE` / explicit conflict checks inside transactions.
2. **Never overwrite an `ACTIVE` record** via a new pairing insert.
3. **Never replace or delete a `REVOKED` tombstone** via ordinary pairing or Forget operations.
4. **Retain `pairing_hash`** after activation (`ACTIVE`) and revocation (`REVOKED`) for future audit/reconciliation.
5. **Capabilities invariant:** `PENDING` → empty (`{}`); `REVOKED` → empty (`{}`); `ACTIVE` → subset of approved scope (`{"ping_pong":true}` only in prototype).
6. **Ordinary Forget vs. Revoke:** Renaming/clearing a display label never deletes a `REVOKED` tombstone or alters `status`.
7. **Reinstall honesty:** A tombstone blocks only the old `spki_sha256` key, not a physical phone presenting a new key.

---

## 8. Android Keystore & Storage Model (`SQLiteOpenHelper` — Task 3.3B-2)

- **Database path:** `File(context.noBackupFilesDir, "project_link_trust/project_link_trust.db")` (inside `no_backup/` — excluded structurally from Auto Backup, **plus** explicit XML rules below).
- **WAL mode:** Explicitly enabled; sidecar files (`project_link_trust.db-wal`, `project_link_trust.db-shm`) live in the same `no_backup/project_link_trust/` directory.
- **No SQLCipher** in this metadata-only prototype (only public keys, fingerprints, local names, timestamps, pairing hashes, capabilities, and revocation tombstones are stored; no private keys or `qr_secret`).
- **Tables:**
  - `local_device_identity` (1 row; metadata only, zero private keys)
  - `trusted_peers` (`public_key_fingerprint` PK, `device_id` UNIQUE, `public_key_spki_der`, `display_label`, `platform`, `pairing_protocol_version`, `pairing_hash`, `status`, `created_at_epoch_ms`, `last_seen_at_epoch_ms`, `revoked_at_epoch_ms`, `revoked_reason`, `capabilities_json`)

---

## 9. Android Backup Exclusions (Implemented in Task 3.3B-2)

- `android:allowBackup="false"` retained.
- **Android 12+ (`@xml/data_extraction_rules`):** Excludes `database`, `file`, `sharedpref`, `root` (`no_backup`), and device-protected domains (`device_database`, `device_file`, `device_sharedpref`, `device_root` `no_backup`), plus explicit `.db`, `-wal`, `-shm` entries, under **both** `<cloud-backup>` (with `disableIfNoEncryptionCapabilities="true"`) and `<device-transfer>`.
- **Android 11 and earlier (`@xml/backup_rules`):** Equivalent `<full-backup-content>` exclusions.
- **Device-protected storage:** Sensitive identity and trust metadata are **never** stored in device-protected storage (`createDeviceProtectedStorageContext()`).
- **Mandatory real-device check (not yet run):** Perform an actual Android **device-to-device (D2D) migration** test between two phones to confirm the trust database, WAL/SHM sidecars, and identity metadata do not migrate.

---

## 10. Threat Model, Compromised OS Limits & Interoperability

- Same core mitigations as Revision 1: 2 KB frame cap, canonical length-prefixed framing, version pin, single active pairing op, bounded retries/cooldown, sanitized untrusted labels (max 40 chars, bidi/control stripped), no trust downgrade.
- **Compromised / rooted OS:** Out of guarantee — privileged attackers can invoke Keystore keys in place, read/edit SQLite metadata, capture camera frames, and spoof UI.
- **Cross-platform baseline:** NIST P-256 (`secp256r1`), DER X.509 `SubjectPublicKeyInfo`, ASN.1 DER ECDSA (`SHA256withECDSA` ↔ `.NET` `Rfc3279DerSequence`), full `SHA-256(spki_der)` fingerprint (`dev_<64 lowercase hex>`). Future Windows/LAN transport will use **TLS 1.3 mTLS (RFC 8446)**.

---

## 11. Required Adversarial & Verification Tests

- **Identity (3.3B-1):** P-256 config, SPKI DER format, stable fingerprint/`dev_<64 hex>`, sign/verify, non-exportable private key, existing identity reuse, missing-key-with-DB-record error (no regen), invalidated-key error (no regen), transient Keystore error (no regen), StrongBox fallback.
- **Storage (3.3B-2):** Schema creation/migration, `PENDING`/`ACTIVE`/`REVOKED` representation, `pairing_hash` retention, duplicate fingerprint conflict rejection, `ACTIVE` & `REVOKED` overwrite prevention, zero `INSERT OR REPLACE` anywhere, safe display-label sanitization, tombstone retention, zero permissions for `PENDING`/`REVOKED`, capability restriction to `ping_pong` only.
- **Backup:** XML validity, manifest attributes (`dataExtractionRules`, `fullBackupContent`, `allowBackup="false"`), `noBackupFilesDir` DB path, WAL/SHM sidecar paths.
- **Hardware-only (deferred):** Real Android Keystore StrongBox/TEE behavior, real SQLite WAL/SHM behavior on device, real D2D migration test.
- **Pairing protocol tests (deferred until protocol approved):** QR 98 B Base64URL, `endpoint_tag` binding, role checks, `qr_secret` immediate disposal, HMAC constant-time, `PAIR_RECONCILE` drops.

---

## 12. Remaining Unresolved Decisions (Pairing Protocol Only)

- **U-1:** Final resolution of **initial issuer-only proof vs. full mutual transcript proof** sequencing (Section 3.5).
- **U-2:** Exact HMAC construction (single-pass vs 2-step derived key) and whether issuer returns an HMAC ack.
- **U-3:** Exact `PAIR_RECONCILE` message semantics & timeout recovery UX.
- **U-4:** Verification of Nearby `getRawAuthenticationToken()` cross-version API contract (optional defense-in-depth).
- **U-5:** Exact retry/cooldown numbers, revoked-peer temp-session policy, QR library choice (`CAMERA` + ZXing vs CameraX).
- **U-6:** Future Windows/LAN TLS 1.3 mTLS wrapper and `setUserAuthenticationRequired` policy for file transfer / screen share.

---

## 13. Change History

| Revision | Date | Author | Summary |
| --- | --- | --- | --- |
| Draft 0 (Task 3.3A) | 2026-12-28 | Antigravity | Initial codebase audit and pairing design. |
| Revision 1 (Task 3.3A Rev 1) | 2026-12-28 | Antigravity | Replaced short-code/SAS with QR-only pairing, added `PENDING`/`ACTIVE` model, strict tombstones, `SQLiteOpenHelper` + backup rules. |
| **Revision 2 (Task 3.3B)** | **2026-12-28** | **Antigravity** | **Incorporated Claude's second-review findings:** `uint16_be` version; **82 B** base + **16 B `endpoint_tag`** = **98 B** complete payload (Base64URL no padding); `endpoint_tag` in advertising/discovery & transcript hash; `getRawAuthenticationToken()` binding with undocumented-contract caveat; strict `isIncomingConnection` role checks; `PENDING`/`ACTIVE` reconciliation state machine retaining `pairing_hash`; prohibited `INSERT OR REPLACE` & overwrite of `ACTIVE`/`REVOKED`; signed consent/abort/reconciliation messages; scanner fingerprint confirmation; immediate `qr_secret` disposal after HMAC verification; flagged initial issuer-only proof vs. full mutual proof honestly as **UNRESOLVED**. Marked pairing protocol **`PROPOSED — NOT YET SECURITY-APPROVED`**; started only approved Tasks **3.3B-1** and **3.3B-2**. |
| Revision 2 note (Task 3.3C) | 2026-12-28 | Antigravity | Integrated local-only device identity bootstrap (`LocalIdentityBootstrap`) and Home **This Device** card; recorded founder-reported real two-phone test (connected, matched digits **`7442`**, bidirectional `PING`/`PONG`), explicitly distinct from offline/airplane-mode verification, disconnect/reconnect verification, and persistent trusted pairing. Pairing protocol itself remains unchanged and **`PROPOSED — NOT YET SECURITY-APPROVED`**. |
| Revision 2 note (Tasks 3.3E / 3.3E.1 / 3.3E.2) | 2026-12-28 | Antigravity | Hardened temporary-session state machine and bumped temporary `PING`/`PONG` wire protocol to `LINKPROTO` v2 with 16-hex `sessionId` correlation (`f94b91c`; CI runs `52341365421` & `52341374854`: 67/67 JVM, 3/3 API 35 emulator, 0 lint errors, 34 warnings). Updated Section 1 implementation table factually; PR #1 remains open & unmerged. Proposed persistent pairing protocol and unresolved items `U-1`–`U-6` remain unchanged and **`PROPOSED — NOT YET SECURITY-APPROVED`**. |
