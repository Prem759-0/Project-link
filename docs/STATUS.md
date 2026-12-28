# Status

- **Current phase:** Phase 1 foundations — Android runtime verification (Task 3.3B-D)
- **Current task:** Task 3.3B-D — full P-256 parameter validation, bidirectional SQLite revocation constraints, and Android instrumentation tests (Keystore + SQLiteOpenHelper) on an Android API 35 emulator in CI
- **Completed:** Task 3.0–3.1E Android Nearby Connections prototype (`feat/android-nearby-prototype`), real-device `8032` fix (`2814ba4`, CI run `52274896702`), Task 3.3B-1 (`DeviceIdentityProvider`) and Task 3.3B-2 (`TrustedDeviceStore` + backup exclusions) implemented and hardened at commit `755589f` (CI run `52297814408`: 41/41 JVM unit tests passed, 0 lint errors, 28 warnings).
- **In progress:** Android runtime / instrumentation validation for real Android Keystore and `SQLiteOpenHelper` behavior (Task 3.3B-D).
- **Blockers:** Persistent pairing protocol and QR pairing screens remain **PROPOSED — NOT YET SECURITY-APPROVED** and are blocked from implementation pending ChatGPT/Claude approval.
- **Important risks:** Physical-device validation of Keystore StrongBox/TEE/`HARDWARE_BACKED_UNKNOWN` and Android device-to-device (D2D) backup migration remain outstanding; Nearby `getRawAuthenticationToken()` contract is undocumented across Play Services versions; Windows nearby transport and Play-Services-free fallback remain unverified; powered-off devices cannot receive live commands or instant revocation.
- **Next task:** Review Task 3.3B-D emulator instrumentation CI results, complete physical-device verification of Keystore/SQLite/D2D migration, and wait for ChatGPT/Claude sign-off before approving any QR pairing protocol implementation.
- **Last updated:** 2026-12-28
