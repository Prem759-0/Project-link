# Project LINK — Android Nearby Connectivity Prototype (Task 3.0)

Status: **Tasks 3.3C, 3.3E, 3.3E.1, Revision 3.3.12 design consolidation (`a70f813`), and temporary-session disconnect error-banner cleanup (`6c8c68a`, `8f788cf`) complete on `feat/android-nearby-prototype` (32 commits ahead of `origin/main`, 0 behind; PR #1 open and unmerged). CI runs [52830843634](https://github.com/Prem759-0/Project-link/actions/runs/52830843634) (`push`) and [52830851400](https://github.com/Prem759-0/Project-link/actions/runs/52830851400) (`pull_request`) succeeded on both jobs for `8f788cf`: `72/72` JVM unit tests, `3/3` API 35 AOSP emulator instrumentation tests, `0` lint errors, `34` warnings, and merged-manifest / `aapt2` APK permission checks passed. Current codebase implements `LINKPROTO` v2 (`sessionId` correlation; incompatible with v1 APKs). Emulator CI does NOT prove physical offline connectivity; `LINKPROTO` v2 physical-device verification and milestone checks remain PENDING. Permanent pairing, QR scanning, TLS/data-channel security, trusted reconnect, and file transfer are NOT implemented; Revision 3.3.12 remains PROPOSED — NOT YET SECURITY-APPROVED (`U-1`, `U-5`, `U-10` remain open blockers).**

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
- **Next steps:** Independent review by ChatGPT & Claude Account 1 of consolidated Revision 3.3.12 (`docs/PERSISTENT_TRUSTED_PAIRING_DESIGN.md`), planned two-phone physical-device acceptance testing using matching `LINKPROTO` v2 CI APKs from `8f788cf` (or newer), and PR #1 final review (PR #1 remains open and unmerged). Permanent pairing, QR scanning, TLS/data-channel security, trusted reconnect, and file transfer are **not implemented**; Revision 3.3.12 remains **PROPOSED — NOT YET SECURITY-APPROVED**.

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
| **Temporary Nearby sessions** | Ephemeral `LINK-Temp-XXXX` name, 4-digit `authenticationDigits`, mutual in-session Accept/Reject, `LINKPROTO` v2 `PING`/`PONG` with `sessionId` correlation (v1 incompatible). Transient active-session payload errors are cleared on `Disconnected` (`6c8c68a`, `8f788cf`) while remaining recorded in `sessionLog`; unrelated important errors are preserved. Nothing saved to disk. | Hardened (Tasks 3.3E, 3.3E.1, `6c8c68a`, `8f788cf`); CI runs `52830843634` & `52830851400` passed `72/72` JVM & `3/3` API 35 emulator tests. Earlier v1 build had founder-reported two-phone connection, matching digits **`7442`**, and bidirectional `PING`/`PONG`. Later founder-supplied screenshots showed repeated `PONG`s through `#17` and a payload failure/disconnect during `PING #18` (exact APK SHA / `LINKPROTO` version unconfirmed). `LINKPROTO` v2 physical verification, offline/airplane-mode, and post-fix disconnect/reconnect remain **PENDING**. |
| **Persistent local device identity** | This phone's own P-256 key in Android Keystore + public metadata in `noBackupFilesDir` SQLite (`This Device` card). Does **not** trust any remote peer. | Implemented (Task 3.3C, `0290465`); verified in CI runs `52319876574`, `52830843634`, and `52830851400` (`3/3` API 35 emulator tests). Founder-supplied screenshots reportedly showed `TEE` identity reuse on two phones; **full physical-device persistence verification remains PENDING.** |
| **Persistent trusted-device pairing** | Long-term trust between two devices via QR invitation, transcript signatures, atomic single-transaction Cancel/Forget/Revoke (Rev 3.3.12), and trusted reconnect. | **NOT implemented.** Design remains **PROPOSED — NOT YET SECURITY-APPROVED** (`U-1`, `U-5`, `U-10` open). |

## Field-Test Status & Manual Two-Phone Physical Test Procedure

### Founder-Reported Physical-Device Evidence (Distinct from Automated CI)

- **Earlier `LINKPROTO` v1 two-phone test (prior to `f94b91c`):** Both physical phones connected via Nearby Connections, matched authentication digits **`7442`**, and exchanged `PING`/`PONG` in **both directions**. Temporary `PING`/`PONG` sessions do **not** create trusted-device relationships.
- **Later three founder-supplied real-device screenshots (Task 3.3C `0290465` or newer; exact APK SHA / `LINKPROTO` version NOT independently established):** Reportedly showed both phones reusing existing local identities (`TEE` security level), Play Services and Nearby permissions available, an established temporary session, repeated `PONG` responses through `PONG #17`, and a payload failure/disconnection while `PING #18` was in flight, leaving a stale red `"Payload transfer failure"` banner on Home. That stale banner was subsequently fixed in `6c8c68a` + `8f788cf` (preserving the failure entry in `sessionLog` and preserving unrelated important errors), verified in automated JVM CI (`72/72`).
- **Not established / NOT claimed:** Independent physical-device verification, **`LINKPROTO` v2 physical-device operation** (because the screenshots' exact APK SHA / wire version is unconfirmed), offline/airplane-mode-only operation, rejection on each device, post-fix disconnect/reconnect reliability, full local-identity persistence acceptance, radio-off recovery, or persistent trusted pairing.

### Pending Physical-Device Milestone Checks (Deferred to Planned Acceptance Checkpoint)

The following physical-device checks remain **PENDING** until explicitly completed at a planned milestone acceptance checkpoint:

- Offline / airplane-mode-only operation (internet fully disabled, only local Wi-Fi + Bluetooth radios enabled).
- Rejection on each device.
- Disconnect/reconnect reliability **after the `8f788cf` stale-banner fix**.
- Physical-device local identity persistence (incl. D2D backup migration and non-TEE hardware reporting).
- Radio-off recovery.
- `LINKPROTO` v2 two-phone verification (both phones explicitly confirmed on the same v2 CI APK artifact).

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
