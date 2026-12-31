# Feature roadmap

Status: **planning**. Dates below are effort ranges for a small team learning the stack while building it. They are not a promise. The whole product will not be production-ready in one month.

Payments, subscriptions, and billing stay out of the MVP. They can be discussed only after the connectivity product works.

Related: [requirements](PRODUCT_REQUIREMENTS.md), [status](STATUS.md), [decisions](AI_DECISION_LOG.md).

## Phase 0 — Foundation and architecture

- **Depends on:** nothing.
- **Deliverables:** this document set, reserved folders, decision log. No feature code.
- **Acceptance:** the files exist, existing `LICENSE` is intact, no secrets were added, and proposals are labeled as proposals.
- **Risks:** treating this folder as done software. The status file exists to prevent that.
- **Effort:** days, not a release. Phase 0 foundation docs exist; current work is Phase 1 foundations & design review (see [status](STATUS.md)).

## Phase 1 — Minimal secure device identity and pairing

- **Depends on:** Phase 0 review, plus an accepted pairing protocol from the security reviewer. Do not start by coding a QR screen and calling it secure.
- **Deliverables:** two Android installs can create device keys, complete the reviewed pairing flow in person, show a trusted list, and revoke a device. Public identity can be registered if the account decision says so.
- **Acceptance:** expired and replayed pairing attempts fail. Private keys are not in the repository or the database. A device that was not confirmed does not appear as trusted.
- **Risks:** protocol delay. Play-services assumptions. Account-versus-local disagreement in [PRODUCT_REQUIREMENTS.md](PRODUCT_REQUIREMENTS.md).
- **Effort:** about 3–6 weeks after the protocol is chosen, longer if keystore and account work start from zero.

## Phase 2 — Basic local discovery and connectivity

- **Depends on:** Phase 1 trust records. A hardware matrix for the Android versions the founder actually has.
- **Deliverables:** paired Android devices discover each other nearby or on a LAN with internet off, and open an authenticated local channel. Unsupported phones get a clear error.
- **Acceptance:** on a supported pair, discovery and a small authenticated ping work in airplane mode plus local Wi-Fi or the nearby radio, with no route to the internet. On an unsupported pair, the app says so.
- **Risks:** Nearby Connections is unavailable without Google Play services. Wi-Fi Direct behavior differs by Android version. Windows is not part of this phase's acceptance.
- **Effort:** about 4–8 weeks, including device testing. Add several more weeks if a second transport is required for phones without Play services.

## Phase 3 — Reliable file transfer

- **Depends on:** Phase 2 channel.
- **Deliverables:** send a file Android-to-Android with progress, cancel, failure, and a documented retry or resume behavior. Hashes checked. No backend byte storage.
- **Acceptance:** a large file (hundreds of MB, and a 1 GB test on hardware that has the space) completes on the high-bandwidth path or fails cleanly. A mid-transfer radio drop does not produce a silently truncated "success." Bluetooth is not the selected bulk path.
- **Risks:** resume bugs, storage permissions on newer Android versions, thermal throttling. Permission details are **NEEDS VERIFICATION** at implementation time.
- **Effort:** about 4–8 weeks after phase 2 is stable.

Phases 1–3 are the MVP. A realistic MVP is on the order of a few months of focused work, not a single month, for people who are also learning the platform APIs.

## Phase 4 — Remote connectivity

- **Depends on:** MVP pairing and a local transfer that already proves the file format. Also depends on a signaling host and a STUN/TURN choice.
- **Deliverables:** two paired devices on different networks connect through signaling, prefer a direct path, and fall back to relay. The UI names the path. Powered-off behavior matches the product rule.
- **Acceptance:** with internet, a file moves without being stored on the API server. With TURN blocked and NAT traversal impossible, the user sees `remote_failed`. With the peer off, the command is not marked delivered.
- **Risks:** NAT edge cases, relay cost, native WebRTC library maturity, battery use.
- **Effort:** about 1–3 months after the MVP, depending on the native WebRTC evaluation. This range can slip if the library evaluation fails and a different remote transport is chosen.

## Phase 5 — Web dashboard and Windows companion

- **Depends on:** a stable device and revocation API. Remote connectivity can still be in progress, but the API shapes for devices and revoke should be accepted first.
- **Deliverables:** a signed-in dashboard to list devices and revoke them. A Windows companion that can pair and transfer files with an Android device using the transports that survived hardware tests.
- **Acceptance:** the browser cannot perform a privileged Windows file operation without the companion. The companion uses the same pairing and revocation rules. Android-to-Android still works.
- **Risks:** Windows nearby interoperability is unproven. Building the dashboard before the companion can create a false sense that the PC product exists.
- **Effort:** about 1–3 months for a minimal companion and dashboard, in parallel only if two people own different folders. One person should expect the upper end.

## Phase 6 — Screen sharing, media streaming, and supported device control

- **Depends on:** phase 4 path that can carry a stream, plus a legal and platform review of capture and input.
- **Deliverables:** consented Android screen view on another owned device. Media send. Device control only if a supported API exists that is not a misuse of an accessibility service.
- **Acceptance:** no frames before the system consent for that session. Local stop ends capture. Accessibility is not shipped as a hidden input driver. If no acceptable input API exists, input control is dropped rather than forced through.
- **Risks:** Android 14 per-session consent and foreground-service rules. Store policy. High battery use. The accessibility documentation explicitly frames that API as an assistive tool.
- **Effort:** about 2–4 months after remote connectivity is reliable, and this phase may end with screen view only.

## Phase 7 — Security hardening, beta, and release preparation

- **Depends on:** the features the founder actually wants in the beta, not on every later idea.
- **Deliverables:** MASVS and ASVS checks mapped to the built features, dependency review, secret scan, installer signing, privacy text, and a beta on real devices.
- **Acceptance:** revoked-device tests, expired-pairing tests, and log review pass. A written residual risk list exists. No claim of perfect security is added to the store listing.
- **Risks:** fixing phase 1 protocol mistakes late. Budget time here instead of compressing it.
- **Effort:** about 1–2 months of hardening on top of a feature-complete beta candidate, plus ongoing patch time after release.

## Suggested order if the team is small

1. Finish phase 0 review.
2. Let the security reviewer settle pairing before Android UI work goes far.
3. Prove Android-to-Android local file transfer.
4. Only then spend months on remote, Windows, and screen sharing.

Windows and the dashboard matter. They are later because the unproven piece is the phone radio stack, and Android-to-Android is a first-class goal that can be tested without waiting for the PC.

## Explicitly later than the MVP

- Clipboard and notification sync.
- Multi-file folder sync as a product, beyond a single transfer.
- Account recovery beyond "make a new device key and re-pair."
- Subscriptions and billing.
- iOS.
