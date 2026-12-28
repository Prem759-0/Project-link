# Status

- **Current phase:** Phase 1 foundations — local device identity integration (Task 3.3C)
- **Current task:** Task 3.3C — integrate Android Keystore P-256 identity provider and `SQLiteOpenHelper` metadata storage into app startup (`LocalIdentityBootstrap` + Home "This Device" card) with fail-closed semantics
- **Completed:** Task 3.0–3.1E Android Nearby Connections prototype (`feat/android-nearby-prototype`), real-device `8032` fix (`2814ba4`, CI run `52274896702`), Task 3.3B-1/3.3B-2 identity & storage foundations (`755589f`, CI run `52297814408`), and Task 3.3B-D P-256/SQLite hardening + API 35 AOSP emulator CI (`d5d9ade`, CI run `52300554285`: 43/43 JVM tests, 2/2 emulator instrumentation tests, 0 lint errors, 34 warnings).
- **Founder-reported real two-phone test:** Both phones connected, matched authentication digits **`7442`**, and exchanged `PING`/`PONG` in both directions. *Distinct from (and NOT claiming verification of):* offline/airplane-mode-only verification, disconnect/reconnect cycles, or persistent trusted pairing.
- **In progress:** Task 3.3C CI verification (JVM tests, API 35 emulator instrumentation tests, lint, merged-manifest check, debug APK).
- **Blockers:** Persistent pairing protocol and QR pairing screens remain **PROPOSED — NOT YET SECURITY-APPROVED** and are blocked from implementation pending ChatGPT/Claude approval.
- **Important risks:** Physical-device validation of Keystore StrongBox/TEE/`HARDWARE_BACKED_UNKNOWN` (API 26–30), "This Device" UI on real phones, and Android device-to-device (D2D) backup migration remain outstanding; Nearby `getRawAuthenticationToken()` contract is undocumented across Play Services versions; Windows nearby transport and Play-Services-free fallback remain unverified; powered-off devices cannot receive live commands or instant revocation.
- **Next task:** Verify Task 3.3C CI results, test the debug APK on two physical phones (including "This Device" identity reuse across relaunch and offline/reconnect Nearby checks), and await ChatGPT/Claude sign-off before any QR pairing protocol implementation.
- **Last updated:** 2026-12-28
