# Status

- **Current phase:** Phase 1 foundations & design review — Task 3.3G.3.2 (Revision 3.3.2) prepared; **PR #1 open & unmerged**
- **Current task:** Task 3.3G.3.2 — Revision 3.3.2 corrections `CHT-11`–`CHT-13` (RFC 9846 TLS 1.3 exporters, bilateral `0x07` Flow A commit barrier, invitation DoS fix; docs only; **re-review pending**)
- **Inspected repository baseline (pre-3.3G.3.2):** Branch `feat/android-nearby-prototype`, commit `8a4c283bdc4c4838ca9f11d7725316d09be00f75` (**19 commits ahead of `main`, 0 behind** at inspected baseline). **PR #1 is open and has NOT been merged.**
- **Completed:**
  - Task 3.0–3.1E Android Nearby Connections prototype (`feat/android-nearby-prototype`).
  - Real-device `8032` fix (`2814ba4`, CI run `52274896702`).
  - Task 3.3B-1/3.3B-2 identity & storage foundations (`755589f`, CI run `52297814408`).
  - Task 3.3B-D P-256/SQLite hardening + API 35 AOSP emulator CI (`d5d9ade`, CI run `52300554285`: 43/43 JVM tests, 2/2 emulator instrumentation tests, 0 lint errors, 34 warnings).
  - Task 3.3C local device identity integration (`0290465`, CI run [52319876574](https://github.com/Prem759-0/Project-link/actions/runs/52319876574): 54/54 JVM tests, 3/3 API 35 emulator instrumentation tests, 0 lint errors, 34 warnings).
  - Task 3.3D milestone-based testing policy (`5cfee56`, CI run [52334581988](https://github.com/Prem759-0/Project-link/actions/runs/52334581988): success).
  - **Task 3.3E temporary session reliability & state-machine hardening** (`4bfbdfc`, CI run [52338246501](https://github.com/Prem759-0/Project-link/actions/runs/52338246501): 63/63 JVM tests, 3/3 API 35 emulator tests, 0 lint errors, 34 warnings).
  - **Task 3.3E.1 `PING`/`PONG` v2 correlation & connection race fixes** (`f94b91c8ec9d5468c53303c1c3e3689c4257a748`, CI runs [52341365421](https://github.com/Prem759-0/Project-link/actions/runs/52341365421) and [52341374854](https://github.com/Prem759-0/Project-link/actions/runs/52341374854) — **both jobs successful**: **67/67 JVM tests**, **3/3 API 35 AOSP emulator instrumentation tests**, **0 lint errors**, **34 warnings**, merged-manifest & `aapt2` APK permission checks passed, debug APK artifact uploaded).
  - **Task 3.3E.2 documentation synchronization** (`937c0732de2ea96e3bc0ac17c3d4aa32e580372a`).
  - **Task 3.3E.3 final documentation accuracy audit** (`3d1e5790a00c18c33509de75c45a18ea9331c666`).
  - **Claude Account 1 first review** (2026-12-28), **second review** (2026-12-29), and **third independent adversarial security review** (2026-12-29, verdict **B — Approve with Changes**, findings `F-01`–`F-13`).
  - **Task 3.3G Revision 3** (`772b7fe`), **Task 3.3G.1 Revision 3.1** (`bbd6283`), **Task 3.3G.2 Revision 3.2** (`c65d0ac`).
  - **Task 3.3G.3 Revision 3.3** (`c516c29`, addressed `F-01`–`F-13`).
  - **Task 3.3G.3.1 Revision 3.3.1** (`8a4c283`, applied `CHT-01`–`CHT-10`).
  - **Task 3.3G.3.2 Revision 3.3.2** (applied `CHT-11`–`CHT-13`: **RFC 9846** July 2026 §7.5 exporter context semantics & TLS 1.2 exclusion, `conscrypt-android:2.10.0` notes, Windows Schannel `cbContextValue = 0, pbContextValue = NULL` note, re-verified `dotnet/runtime#112529` `open` / `api-approved` / milestone `Future` / unreleased; signed **`0x07 PAIR_ACTIVE_COMMIT_ACK`** Flow A commit barrier + 1-TLS-session-per-Nearby-connection lifecycle + `0x07` golden vectors; invitation DoS fix preventing malformed `0x03`, invalid `qr_tag`, or invalid `scanner_full_sig` from burning QR or zeroing Issuer's `qr_secret`; **`PROPOSED — NOT YET SECURITY-APPROVED`**).
- **Wire protocol status (`LINKPROTO` v2):** Temporary `PING`/`PONG` protocol is **`LINKPROTO` v2** with 16-character lowercase hex `sessionId` correlation, explicit protocol versioning, and strict timestamp matching. **`LINKPROTO` v1 and v2 debug APKs are incompatible** — both phones must run the same protocol version during physical testing.
- **Not implemented / NOT approved:** Permanent trusted-device pairing, QR pairing/scanning, `0x07 PAIR_ACTIVE_COMMIT_ACK`, TLS 1.3 encrypted transport, `Payload.Type.STREAM` support, `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, binary `cap_list`, trusted reconnect, directional capability enforcement, end-to-end encrypted data channels, and file transfer are **not implemented**. Revision 3.3.2 (`LKPR`) remains **`PROPOSED — NOT YET SECURITY-APPROVED`**.
- **Testing policy (founder-approved):**
  - GitHub Actions runs automated Android build, unit tests, lint, and API 35 AOSP emulator instrumentation tests after Android code changes.
  - Physical-device testing is performed at **planned milestone acceptance checkpoints** rather than after every individual development task.
  - The founder does **not** need to download and install a new APK after every task (no physical phone installation required after this docs task); APK artifacts remain available in GitHub Actions for planned milestone testing.
- **Founder-reported real two-phone test (earlier `LINKPROTO` v1 build):** Both phones connected, matched authentication digits **`7442`**, and exchanged `PING`/`PONG` in both directions. Temporary `PING`/`PONG` sessions do **not** create trusted-device relationships. *Distinct from (and NOT claiming verification of):* `LINKPROTO` v2 on real phones, offline/airplane-mode-only verification, disconnect/reconnect cycles, persistent local device identity on real phones, or persistent trusted pairing.
- **Pending physical-device milestone checks (PENDING until a planned acceptance checkpoint):**
  - Local identity creation and reuse.
  - Keystore security-level reporting (`STRONGBOX`, `TEE`, `HARDWARE_BACKED_UNKNOWN` on API 26–30, or `SOFTWARE`).
  - Two-phone connection and disconnection/reconnection (with both phones on the same `LINKPROTO` v2 APK).
  - Device-to-device (D2D) backup migration behavior.
  - Radio-off recovery.
  - Offline / airplane-mode-only Nearby verification.
  - API 26–28 BLE fallback 36-byte `"LK1:"` advertisement test (`P10`, future).
- **Blockers:**
  - Persistent trusted-device pairing, QR pairing, TLS 1.3 encrypted transport, `0x07` commit barrier, trusted reconnect, and capability enforcement remain **`PROPOSED — NOT YET SECURITY-APPROVED`**.
  - **Hard Blocker `U-1`:** Channel-binding standard (`getRawAuthenticationToken()` undocumented contract vs. Option B `TLS 1.3 encrypted transport + channel-bound app-layer device auth` via **RFC 9846** + **RFC 9266** `EXPORTER-Channel-Binding`, TLS 1.2 excluded — currently blocked on Android API 26–30 exporter spike, cross-platform Schannel/Conscrypt parity, and unreleased `.NET` `dotnet/runtime#112529`).
  - **Hard Gate `U-10`:** End-to-end encrypted data channel required before any file, screen, clipboard, or remote-control payloads across Nearby, LAN, and Windows/remote transports.
  - **`U-5`:** Approve proposed `insertActivePeer`, `forgetActivePeer`, per-peer serial actor revocation barrier, single-writer actor, **`0x07 PAIR_ACTIVE_COMMIT_ACK`**, and legacy `PENDING` discard UX.
- **Important risks:** All physical-device milestone checks above remain outstanding; `LINKPROTO` v1/v2 APKs are mutually incompatible; Nearby `getRawAuthenticationToken()` lacks documented min-length/entropy guarantees; stock Android `SSLEngines.exportKeyingMaterial` requires API 31+ (project minSdk is 26); Windows Schannel TLS 1.3 RFC 9266 parity vs. Conscrypt/OpenSSL is unverified; `.NET` `SslStream.ExportKeyingMaterial` (`dotnet/runtime#112529`) is `open` / `api-approved` / milestone `Future` and **not released**; `NearbyConnectionsAdapter.kt` is `BYTES`-only (no `STREAM`, not multiplexed TLS, not TLS-ready); Windows nearby transport and Play-Services-free fallback remain unverified; powered-off devices cannot receive live commands or instant revocation.
- **Next steps:**
  1. **Independent security re-review (Claude Account 1 & ChatGPT)** of Revision 3.3.2 (`docs/PERSISTENT_TRUSTED_PAIRING_DESIGN.md`) and `U-1`–`U-10`.
  2. Decide whether to evaluate an isolated **Option B (RFC 9846 TLS 1.3 + RFC 9266, separate Nearby+TLS Connection 1/1b/2)** parity spike before authorizing pairing implementation.
  3. Planned two-phone `LINKPROTO` v2 device acceptance testing (using matching CI APK artifacts).
  4. PR #1 final review (PR #1 remains **open and unmerged**).
- **Last updated:** 2026-12-29
