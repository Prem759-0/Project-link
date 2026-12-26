# Project LINK

Project LINK is a planned, user-consented way to connect a person's own devices: Android phones and tablets with each other, and Android devices with a Windows PC. The goal is local sharing when the devices are near each other, and authenticated remote access when an internet path exists.

This repository is in the **planning and foundation stage**. The documents in [`docs/`](docs/STATUS.md) describe intended behavior. They are not evidence that those features have been built.

**Implemented today:** this documentation set and the existing MIT [`LICENSE`](LICENSE). No Android app, Windows app, web dashboard, backend, database, or connectivity engine is implemented.

## The problem

People already move files, screens, and input between their phone and their computer, but the tools are split by platform and often assume a vendor account or a constant internet connection. Project LINK aims to be one product that:

- Treats Android-to-Android as a first-class path, not an add-on to PC support.
- Works locally when a nearby or local-network path is available, including when there is no internet.
- Uses an authenticated internet path only when the devices are apart.
- Asks for permission in the open, and lets the user revoke a device.

## Platform goals

| Platform | Planned role | Status |
| --- | --- | --- |
| Android | Native app for discovery, pairing, file transfer, and later consented screen or input features | Not started |
| Windows | Companion app for native capabilities a browser cannot perform | Not started |
| Web | Signed-in dashboard for device lists, permissions, and session status | Not started |
| Backend | Account, device identity, pairing coordination, and signaling. Not a store for private files or screen contents | Not started |

iOS is not a current product target.

## Planned capabilities

These are goals, not shipped features.

- Explicit, revocable pairing of trusted devices.
- Nearby and local-network connectivity, with an internet fallback for remote sessions.
- File transfer and basic file management between trusted devices.
- Later: screen mirroring or casting, media streaming, phone-as-input, clipboard, and notifications.
- A web dashboard for account and device management, plus a Windows companion for supported native Windows operations.

Out of the initial product: subscriptions, billing, silent remote control, and any claim that a powered-off device can receive live commands. See [product requirements](docs/PRODUCT_REQUIREMENTS.md) and the [roadmap](docs/FEATURE_ROADMAP.md).

## High-level architecture

Proposed shape only. Technology choices are candidates until the decision log marks them accepted.

```text
Android app ---- nearby / local network ---- Android app
     |                                          |
     +---- Windows companion (native) ----------+
     |                                          |
     +-------- internet, when required ---------+
                         |
              backend: identity, pairing, signaling
                         |
                   web dashboard
```

Preferred data path for file and screen contents: direct or local peer-to-peer, then an encrypted relay if a direct path is impossible. The backend should learn that a session exists. It should not need the file bytes or the screen frames. Details: [master architecture](docs/MASTER_ARCHITECTURE.md), [connectivity](docs/CONNECTIVITY_ENGINE.md), [security](docs/SECURITY_ARCHITECTURE.md).

## Repository structure

```text
Project-link/
├── README.md
├── LICENSE                  existing MIT license; preserved
├── docs/                    foundation documents
├── android/                 reserved; no app code yet
├── server/                  reserved; no service code yet
├── web/                     reserved; no dashboard code yet
├── windows/                 reserved; no companion code yet
└── tests/                   reserved; no test suite yet
```

| Document | What it is |
| --- | --- |
| [docs/PRODUCT_REQUIREMENTS.md](docs/PRODUCT_REQUIREMENTS.md) | Users, use cases, MVP, and acceptance criteria |
| [docs/MASTER_ARCHITECTURE.md](docs/MASTER_ARCHITECTURE.md) | Proposed components and technology candidates |
| [docs/SECURITY_ARCHITECTURE.md](docs/SECURITY_ARCHITECTURE.md) | Threats, trust boundaries, and security expectations |
| [docs/PAIRING.md](docs/PAIRING.md) | Proposed pairing lifecycle; protocol not chosen |
| [docs/API.md](docs/API.md) | Proposed API contract; endpoints do not exist yet |
| [docs/CONNECTIVITY_ENGINE.md](docs/CONNECTIVITY_ENGINE.md) | Nearby, local, and remote connectivity |
| [docs/FEATURE_ROADMAP.md](docs/FEATURE_ROADMAP.md) | Phased delivery and effort ranges |
| [docs/LEARNING_RESOURCES.md](docs/LEARNING_RESOURCES.md) | Official documentation used for this foundation |
| [docs/AI_DECISION_LOG.md](docs/AI_DECISION_LOG.md) | Proposals and open research; not a list of final decisions |
| [docs/STATUS.md](docs/STATUS.md) | Short current status |

## Security-first principles

- Pairing is explicit and revocable.
- Remote operations are authenticated and authorized.
- Prefer local and peer-to-peer paths. Use a secure relay only as fallback.
- Do not store or inspect private files or screen content on the backend unless a later, separate decision says a specific metadata field is required.
- Use established protocols and reviewed libraries. Do not design a custom cryptographic algorithm.
- Android screen capture and accessibility features follow platform consent rules. Accessibility is not a shortcut for silent control.
- Never commit secrets, private keys, passwords, access tokens, or real credentials.
- A device that is powered off cannot receive live commands. Queued work can run only after it reconnects.
- Security work reduces risk. It does not make the product impossible to attack.

## How contributors and AI assistants should work

- Read [docs/STATUS.md](docs/STATUS.md) and [docs/AI_DECISION_LOG.md](docs/AI_DECISION_LOG.md) before changing direction.
- One owner edits a component at a time. Do not have two tools writing the same files together.
- Inspect the repo before editing. Preserve existing work. The MIT `LICENSE` stays.
- Distinguish four labels in every design note: **confirmed platform capability**, **proposed design**, **open research question**, and **future feature**.
- If a platform claim is not checked against official documentation, mark it **NEEDS VERIFICATION**.
- Do not add feature code, dependencies, or migrations while a task is documentation-only.
- Do not create, switch, merge, push, or delete branches unless the founder has asked, and report that action.
- Do not commit or push unless the founder explicitly asks.
- Send the task report only to the destination named in that task.

Current default branch: `main`.
