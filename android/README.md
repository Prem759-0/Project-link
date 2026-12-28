# Project LINK — Android Nearby Connectivity Prototype (Task 3.0)

Status: **Tasks 3.3C, 3.3E, 3.3E.1, and 3.3E.2 complete (`937c0732de2ea96e3bc0ac17c3d4aa32e580372a`; 13 commits ahead of `main`, 0 behind at inspected baseline; PR #1 open and unmerged). CI runs [52341365421](https://github.com/Prem759-0/Project-link/actions/runs/52341365421) and [52341374854](https://github.com/Prem759-0/Project-link/actions/runs/52341374854) succeeded on both jobs for code commit `f94b91c`: `67/67` JVM unit tests, `3/3` API 35 AOSP emulator instrumentation tests, `0` lint errors, `34` warnings, and merged-manifest / `aapt2` APK permission checks passed. Temporary protocol is now `LINKPROTO` v2 (`sessionId` correlation; incompatible with v1 APKs). Emulator CI does NOT prove physical offline connectivity; physical-device milestone checks (including `LINKPROTO` v2 and offline/airplane-mode) remain PENDING. Permanent pairing, QR scanning, trusted reconnect, and file transfer are NOT implemented; QR pairing remains PROPOSED — NOT YET SECURITY-APPROVED.**

This module is a small proof-of-concept verifying whether two physical Android phones can:

1. Discover each other via Google Nearby Connections (`Strategy.P2P_POINT_TO_POINT`) without internet access.
2. Require explicit user confirmation on **both** devices after comparing `authenticationDigits`.
3. Exchange strictly validated `LINKPROTO` v2 `PING`/`PONG` `BYTES` payloads with `sessionId` correlation (under 1 KB, well below Nearby's 32 KB limit). **Note:** `LINKPROTO` v1 and v2 debug APKs are incompatible — install matching versions on both test phones.

It is **NOT** the production pairing system, file-transfer engine, or permanent device-trust store.

## Provisional SDK & Version Choices

- `compileSdk = 35`, `targetSdk = 35`
- **`minSdk = 26`** (**provisional prototype choice only** — NOT a final product decision; see [docs/AI_DECISION_LOG.md](../docs/AI_DECISION_LOG.md))
- Pinned versions in [`gradle/libs.versions.toml`](gradle/libs.versions.toml) (no dynamic versions).
- Gradle wrapper: **8.10.2**, committed in this repository.

## Opening & Building in Android Studio

Install Android Studio with JDK 17+ and Android SDK Platform 35 / Build Tools 35.0.0. Open the `android/` directory in Android Studio and let Gradle sync using the checked-in wrapper.

From a terminal in `android/`:

```bash
./gradlew --version
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew lintDebug
```

On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`. The wrapper downloads the pinned Gradle 8.10.2 distribution automatically. Do not regenerate or replace the wrapper as part of ordinary builds.

The hosted workflow [Android Prototype CI](../.github/workflows/android-prototype-ci.yml) runs automated Android build, unit tests, lint, merged-manifest/APK permission validation, and API 35 AOSP emulator instrumentation tests after Android code changes on `feat/android-nearby-prototype`.

## Milestone-Based Testing Policy

- **Automated CI on Android changes:** GitHub Actions runs build, JVM unit tests, lint, and API 35 AOSP emulator instrumentation tests after Android code changes.
- **Milestone-based physical testing:** Physical-device testing is performed at **planned milestone acceptance checkpoints**, not after every development task.
- **No per-task APK installs required:** The founder does **not** need to download and install a new APK after every task; APK artifacts remain available in GitHub Actions for milestone acceptance testing.
- **Next steps:** Claude Account 1 pairing security review, ChatGPT independent review, planned two-phone `LINKPROTO` v2 device acceptance testing (using matching APKs), and PR #1 final review (PR #1 remains open and unmerged). Permanent pairing, QR scanning, trusted reconnect, and file transfer are **not implemented**; QR pairing remains **PROPOSED — NOT YET SECURITY-APPROVED**.

## Permissions Requested

Aligned with Google's official Nearby Connections setup documentation (`https://developers.google.com/nearby/connections/android/get-started`):

| Android Version | Runtime Permissions Requested Just-in-Time |
| --- | --- |
| Android 13–15+ (API 33+) | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `NEARBY_WIFI_DEVICES` (`neverForLocation`) — **no location, camera, or mic** |
| Android 12 / 12L (API 31–32) | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` |
| Android 10–11 (API 29–30) | `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` (`BLUETOOTH` / `BLUETOOTH_ADMIN` are install-time) |
| Android 8.0–9 (API 26–28) | `ACCESS_COARSE_LOCATION` only (`BLUETOOTH` / `BLUETOOTH_ADMIN` are install-time) |

`ACCESS_WIFI_STATE` and `CHANGE_WIFI_STATE` are **normal (install-time) permissions** declared **without** `maxSdkVersion` so they remain granted on Android 13+ (API 33–35+); capping them at `maxSdkVersion="32"` caused `8032: MISSING_PERMISSION_ACCESS_WIFI_STATE` on real Android 13+ devices (and exposes `8033: MISSING_PERMISSION_CHANGE_WIFI_STATE`). Neither is requested in a runtime dialog. `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, and `BLUETOOTH_CONNECT` carry `minSdkVersion="31"`. `NEARBY_WIFI_DEVICES` carries `minSdkVersion="33"`. Legacy `BLUETOOTH`/`BLUETOOTH_ADMIN` remain capped at `maxSdkVersion="30"`, and location permissions remain capped at `maxSdkVersion="32"`.

### Future Android 17 (API 37) Consideration

Google's current Nearby Connections documentation also lists `android.permission.ACCESS_LOCAL_NETWORK` with `android:minSdkVersion="37"`. Because this prototype targets **SDK 35**, `ACCESS_LOCAL_NETWORK` is intentionally **not** declared yet. Re-evaluate it when bumping `targetSdk` to 37 or when adding a direct LAN/TLS transport that uses local-network sockets on Android 17+.

## Local Device Identity (Task 3.3C)

Each installation now bootstraps its own persistent P-256 (`secp256r1`) device identity via `LocalIdentityBootstrap` off the main thread (`Dispatchers.IO`):

- Private key stays non-exportable inside **Android Keystore** (`dev.projectlink.identity.device_key.v1`).
- Public metadata only (`device_id`, fingerprint, canonical SPKI DER, alias, security level, creation timestamp) is stored in `SQLiteOpenHelper` inside credential-protected `noBackupFilesDir/project_link_trust/`.
- Subsequent launches reuse the existing identity and verify consistency across `device_id`, fingerprint, SPKI DER bytes, and keystore alias.
- Fails closed without silently regenerating or overwriting on missing/invalidated keys, transient Keystore failures, database errors, or metadata mismatches.
- Home displays a **This Device** card with status, shortened `dev_…` ID, honest `KeySecurityLevel`, created vs reused state, and error notice. No private keys, full SPKI bytes, or secrets are displayed.
- Zero trusted peers are created automatically. Persistent trusted pairing and QR pairing remain **PROPOSED — NOT YET SECURITY-APPROVED** and are not implemented.

### Three Distinct Concepts (Do Not Conflate)

| Concept | Scope & Storage | Current Status |
| --- | --- | --- |
| **Temporary Nearby sessions** | Ephemeral `LINK-Temp-XXXX` name, 4-digit `authenticationDigits`, mutual in-session Accept/Reject, `LINKPROTO` v2 `PING`/`PONG` with `sessionId` correlation (v1 incompatible). Nothing saved to disk. | Hardened (Tasks 3.3E & 3.3E.1, `f94b91c`); CI runs `52341365421` & `52341374854` passed `67/67` JVM & `3/3` API 35 emulator tests. Earlier v1 build had founder-reported two-phone connection, matching digits **`7442`**, and bidirectional `PING`/`PONG`. v2 on real phones, offline/airplane-mode, and disconnect/reconnect remain **PENDING**. |
| **Persistent local device identity** | This phone's own P-256 key in Android Keystore + public metadata in `noBackupFilesDir` SQLite (`This Device` card). Does **not** trust any remote peer. | Implemented (Task 3.3C, `0290465`); verified in CI runs `52319876574`, `52341365421`, and `52341374854` (`3/3` API 35 emulator tests). **Physical-device persistence verification is PENDING.** |
| **Persistent trusted-device pairing** | Long-term trust between two devices via QR invitation, transcript signatures, `PENDING`/`ACTIVE` reconciliation, and trusted reconnect. | **NOT implemented.** Design remains **PROPOSED — NOT YET SECURITY-APPROVED**. |

## Field-Test Status & Manual Two-Phone Physical Test Procedure

### Founder-Reported Two-Phone Test (Earlier `LINKPROTO` v1 Build Only)

- **Reported passing on the earlier `LINKPROTO` v1 build:** Both physical phones connected via Nearby Connections, matched authentication digits **`7442`**, and exchanged `PING`/`PONG` in **both directions**. Temporary `PING`/`PONG` sessions do **not** create trusted-device relationships.
- **Not verified by that earlier v1 test:** `LINKPROTO` v2 physical-device operation, offline/airplane-mode-only connectivity, disconnect/reconnect cycles, persistent local device identity reuse, and persistent trusted pairing.

### Pending Physical-Device Milestone Checks (Deferred to Planned Acceptance Checkpoint)

The following physical-device checks remain **PENDING** until a planned milestone acceptance checkpoint (not yet verified on real hardware):

- Local identity creation and reuse.
- Keystore security-level reporting (`STRONGBOX`, `TEE`, `HARDWARE_BACKED_UNKNOWN` on API 26–30, or `SOFTWARE`).
- Two-phone connection and disconnection/reconnection.
- Device-to-device (D2D) backup migration behavior.
- Radio-off recovery.
- Offline / airplane-mode-only Nearby verification (internet fully disabled, only local Wi-Fi + Bluetooth radios enabled).

Persistent trusted-device pairing and QR pairing are **not implemented** and remain **PROPOSED — NOT YET SECURITY-APPROVED**.

### Manual Two-Phone Verification Checklist

1. **Offline setup:** Enable Airplane Mode on both phones, then re-enable **Wi-Fi** (disconnected from router internet) and **Bluetooth**. Confirm neither phone has internet.
2. **Discovery:** On Phone A tap **Start Advertising**. On Phone B tap **Start Discovery**. Verify Phone A's non-identifying `LINK-Temp-XXXX` name appears on Phone B.
3. **Connection request:** On Phone B tap **Connect**.
4. **Matching authentication digits:** Verify Screen C appears on **both** phones showing the exact same 4-digit authentication token and warning that the remote device name is **UNVERIFIED**.
5. **Mutual acceptance:** Tap **Accept** on Phone A only — verify Phone A waits and does **not** enter Connected. Tap **Accept** on Phone B — verify both enter Screen D (**Connected Session**).
6. **PING/PONG:** Tap **Send PING** on Phone B. Verify Phone A logs `Received PING #1 -> sent PONG` and Phone B displays `PONG #1` with RTT in ms. Reverse direction and repeat.
7. **Rejection:** Disconnect, initiate a new connection, tap **Reject** on Phone A (and separately on Phone B). Confirm neither enters Connected and both show rejection cleanly.
8. **Disconnect & reconnect:** Tap **Disconnect** on one phone, verify both leave Connected, then repeat Advertising/Discovery -> Connect -> Accept -> PING/PONG.
9. **Missing Google Play Services:** Install on a de-Googled/non-GMS device (or temporarily disable Google Play Services if safe on a test phone). Confirm Home clearly reports Play Services unavailable and disables Advertise/Discover without crashing.
10. **Permission denial:** Clear app data or revoke Nearby permissions in Android Settings. Tap Advertise/Discover, tap **Deny**, confirm the app explains which capability is unavailable and does not crash or loop endlessly.
