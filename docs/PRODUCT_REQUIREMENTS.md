# Product requirements

Status of this document: **planning**. Nothing described here is implemented. See [STATUS.md](STATUS.md).

Related: [architecture](MASTER_ARCHITECTURE.md), [security](SECURITY_ARCHITECTURE.md), [pairing](PAIRING.md), [connectivity](CONNECTIVITY_ENGINE.md), [roadmap](FEATURE_ROADMAP.md).

## Vision

Project LINK is one user-consented product for connecting a person's own devices. Android-to-Android is a primary goal. Android-to-Windows and Windows-to-Android are primary goals as well. The person should be able to share files and, later, a consented view or input session, without handing private file bytes or screen contents to the backend for storage.

## Problem

Moving something from one of your devices to another is fragmented:

- Phone-to-phone sharing and phone-to-PC sharing are often different products.
- Many tools stop working, or lose the local path, when the internet is unavailable.
- Remote access is easy to over-privilege: a signed-in browser is not the same thing as permission to drive Windows or capture an Android screen.
- Users cannot always tell which device is trusted, or how to revoke it.

## Target users

- A person with two or more of their own Android devices who wants nearby file transfer without a cloud copy.
- A person with an Android phone and a Windows PC who wants local transfer at home and authenticated remote access when away.
- The same person managing trusted devices: names, permissions, and revocation.

Not the initial user: a company admin fleet, a classroom broadcast tool, or a public file-sharing network. Those need a separate product decision.

## Use cases

### Android to Android

- See a nearby owned device and pair it after confirmation on both phones.
- Send one or more files over a local path when the phones are near each other and no internet is available.
- Later, start a consented screen or media session between two Android devices.

### Android to Windows

- Pair the phone with the Windows companion.
- Send files to a user-chosen folder on the PC.
- Later, view the phone screen on the PC only after the Android consent flow, or use the phone as an input device only through a supported, disclosed control path.

### Windows to Android

- From the paired PC, request a file that the phone user approves.
- Later, request screen view or input only after the phone shows an OS or in-app consent appropriate to that capability.
- The PC cannot wake or command a phone that is powered off. A request may sit queued and apply only after the phone is on and connected again.

### File transfer and file management

MVP file transfer:

- Pick files on the sending device.
- Show the receiving device name and ask for acceptance when the receiver's policy requires it.
- Show progress, success, and failure.
- Survive an interrupted transfer well enough to retry or resume. The exact resume algorithm is **NEEDS VERIFICATION** once a transport is chosen.
- Keep file bytes on the devices. Do not upload them to the backend as the normal path.

Later file management:

- Browse a user-approved folder on the other device.
- Create, rename, or delete only inside folders the user has granted, with a visible confirmation for destructive actions.

### Remote and local device access

- **Local:** discovery and transfer should keep working when the devices share a nearby radio or local network and have no internet. This is a product requirement where the platform allows it. Which radios work on a given phone or PC is **NEEDS VERIFICATION** per device.
- **Remote:** a session across different networks requires a working internet path. If neither device can reach a signaling or relay path, remote access fails visibly.
- **Powered off or unreachable:** no live command is delivered. The UI must say the device is unavailable.

### Screen mirroring, casting, and media streaming

Future, not MVP.

- Android screen capture uses the platform consent UI. Official `MediaProjection` behavior: the system asks the user before screen capture, and an app targeting Android 14 must obtain consent for each capture session and must not reuse one consent token for another session. A media-projection foreground service is required for current target SDKs. Sources: [MediaProjectionManager](https://developer.android.com/reference/android/media/projection/MediaProjectionManager) and the [media projection guide](https://developer.android.com/media/grow/media-projection).
- Do not design silent or unrestricted capture.
- Media streaming follows the same rule: the sender starts it, the user can stop it, and the session ends on disconnect or revocation.

### Phone as mouse or keyboard

Future, not MVP.

- Any input injection must be user-enabled, disclosed, and limited to the paired session.
- Android's accessibility service is a specialized assistive tool. Official guidance says to build one only for a general-purpose assistive tool, not as the normal way to drive other apps. Source: [Create an accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service).
- Using an accessibility service as a hidden remote-control channel is out of scope. Whether any other supported Android API can do consented remote input is **NEEDS VERIFICATION** before that feature is designed.

### Clipboard and notifications

Future, not MVP.

- Clipboard sync moves only what the user has just copied, or what they explicitly send. It is not a continuous scrape of the clipboard.
- Notification mirroring shows a notification the user opted in to show on another owned device. It does not grant the other device the right to act as the user inside every app.
- Clipboard text and notification bodies are private content. They are not stored on the backend.

### Pairing, permissions, sessions, and revocation

- First contact between two devices requires an explicit pairing flow. See [PAIRING.md](PAIRING.md).
- Each device has a name the user can edit.
- The user can see trusted devices and remove one.
- Revocation takes effect on the next contact. A device that is already offline learns it is revoked when it next connects. It cannot be remotely wiped of its own keys by a command it never receives.
- Permissions are separate from pairing. Pairing means "this is my device." A permission means "this device may currently receive files," "may request my screen," and so on. Screen and input permissions are off until a later phase.
- Sessions expire. The user can end a session from either side that is still reachable.

## MVP, later releases, and out of scope

### MVP

The smallest useful product, matching roadmap phases 1–3:

- A user can create a device identity and pair two Android devices explicitly.
- The user can name devices, see the trusted list, and revoke a device.
- The two devices can discover each other nearby or on a local network without internet, on hardware where the chosen API works.
- The user can send a file and see progress, failure, and a retry.
- Private file contents are not stored on the backend.

Windows pairing and the web dashboard are important, but they are not required for the first Android-to-Android proof. They are phase 5 unless the founder pulls them forward.

### Later

- Windows companion and web dashboard.
- Remote connectivity through an internet path, with direct peer connection when possible and relay when it is not.
- Screen sharing, media streaming, and supported device control.
- Clipboard and notification features.
- Richer file management.

### Out of scope for this product stage

- Payments, subscriptions, and billing.
- Silent screen capture or silent remote control.
- Controlling a device that is powered off.
- Storing user files, screen recordings, clipboard contents, or notification text on the server.
- Custom cryptographic algorithms.
- iOS, multi-tenant enterprise administration, and public sharing with strangers.
- Claiming the product cannot be compromised.

## Functional requirements

1. The user can tell planned UI from a real connection. Until implementation exists, docs must not say a feature works.
2. Pairing requires a short-lived attempt and confirmation. A pairing attempt expires.
3. The user can revoke a trusted device.
4. Local transfer does not require internet when the devices have a working nearby or local-network path.
5. Remote transfer is offered only when an internet path is available, and the UI says which kind of path is in use: local, direct remote, or relay.
6. The user can cancel an in-progress transfer.
7. The user must consent through the Android system UI before any screen capture session.
8. Every remote operation checks both authentication (who is calling) and authorization (whether this device or user may do this).
9. Failed connections produce a visible state, not a spinner with no end.

## Non-functional requirements

- **Privacy:** collect the minimum account and device data needed to pair and signal. Do not collect file contents.
- **Security:** follow [SECURITY_ARCHITECTURE.md](SECURITY_ARCHITECTURE.md). Use reviewed protocols.
- **Reliability:** an interrupted large transfer can be retried. A 1 GB file is a local or high-bandwidth path problem, not a Bluetooth problem. See [CONNECTIVITY_ENGINE.md](CONNECTIVITY_ENGINE.md).
- **Performance:** nearby large-file transfer should use a high-bandwidth strategy. Google's Nearby Connections point-to-point strategy is documented for one-to-one high throughput. Exact megabytes per second on target phones is **NEEDS VERIFICATION**.
- **Compatibility:** behavior will differ by Android version and by Windows hardware. The product must detect unsupported radios instead of pretending they work.
- **Accessibility of our own UI:** the LINK apps themselves must be operable with platform accessibility tools. That is separate from building an accessibility service to control other apps.

## Consent and privacy

- First run explains what pairing allows and what it does not allow.
- Screen capture, notification access, and any input-control permission each have their own disclosure before the OS prompt.
- Nearby Connections, when used, can collect Play services usage analytics. Google documents that the user can control this under Settings > Google > Usage & diagnostics. Source: [Nearby Connections overview](https://developers.google.com/nearby/connections/overview). Project LINK must not hide that platform behavior.
- The privacy explanation must say that a relay, if used, forwards protected packets and must not be designed as a place that decrypts files or video for storage.
- Account deletion and device removal need a defined later design. **NEEDS VERIFICATION** against the legal privacy policy the founder chooses. No policy text is written in this task.

## Acceptance criteria

These criteria apply when the feature is built. None of them pass today because the software does not exist.

| Capability | Accepted when |
| --- | --- |
| Device identity | A new install creates a local identity, registers only the public information the API contract allows, and keeps private key material on the device. |
| Pairing | Two devices pair only after the documented confirmation steps. A replay of an expired pairing attempt fails. An unpaired device cannot open a file transfer. |
| Revocation | After revocation, the removed device cannot start a new session. An active session ends or cannot be renewed. |
| Local transfer | Two supported Android devices within range transfer a chosen file with no internet connected, or the UI clearly reports that this hardware cannot. |
| Large file | A multi-hundred-megabyte file uses a high-bandwidth path. The product does not choose Classic Bluetooth or BLE as the bulk path for a 1 GB movie. |
| Remote transfer | With internet, two paired devices on different networks either connect directly, fall back to relay, or show a specific failure. With no internet, remote mode does not pretend to work. |
| Powered off | A command issued while the target is off is not treated as delivered. |
| Screen capture | No frames are sent until the Android consent UI has been accepted for that session, and the user can stop capture. |
| Backend privacy | A test account's file bytes and screen frames are absent from backend storage and from ordinary application logs. |
| Secrets in git | The repository contains no private keys, passwords, access tokens, or filled-in `.env` secrets. |

## Open product questions

- Is an account required before the first local pairing, or can two devices pair locally and attach an account later? **NEEDS VERIFICATION** with the founder. The proposed API allows an account because remote revoke is hard without one. Local-only pairing should remain possible.
- Which Windows versions are in the first companion release? **NEEDS VERIFICATION**.
- Is the web dashboard allowed to start a file transfer, or only to view status and revoke devices, until the companion exists? Proposed: view, revoke, and session status first. Starting a transfer that touches Windows files requires the companion.
