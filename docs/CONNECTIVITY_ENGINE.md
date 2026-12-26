# Connectivity engine

Status: **proposed design** plus **confirmed platform limits** from the official pages cited below. No engine is implemented.

Related: [architecture](MASTER_ARCHITECTURE.md), [pairing](PAIRING.md), [requirements](PRODUCT_REQUIREMENTS.md).

## What the engine has to do

Pick a path between two paired devices, move bytes or media on that path, and say which path is in use. It also has to fail visibly when the path cannot exist.

Hard limits, which are product rules and platform facts:

- Bluetooth is not a suitable way to transfer a 1 GB movie efficiently. Android's Bluetooth overview describes Classic Bluetooth as the higher-power Bluetooth option for connections and data, and BLE for low-power devices. Neither is the bulk path this product should choose for a movie-sized file. Source: [Bluetooth overview](https://developer.android.com/develop/connectivity/bluetooth).
- Nearby methods work only when the devices are physically close enough for the radio and the OS supports that API. Google's Nearby Connections strategies document an approximate range of about 100 m for those strategies. Real range depends on the phones, the radios, and the room. Source: [strategies](https://developers.google.com/nearby/connections/strategies).
- Remote access between distant networks needs an internet path. Signaling and, when direct NAT traversal fails, a relay, both need connectivity the devices can actually reach.
- If a device is powered off, it cannot receive remote commands. Queued work can be applied only after it is on and connected again.
- The same feature will not behave identically on every Android version or every Windows PC. The engine must report "unsupported on this device" instead of hanging.

## Nearby discovery

Candidate on Android: Google Nearby Connections.

Confirmed from the official overview:

- Discovery and data transfer can run without an internet connection.
- The API uses Bluetooth, BLE, and Wi-Fi together, and Google describes the resulting connection as high-bandwidth, low-latency, and encrypted.
- One side advertises, the other discovers, and **both** accept before data moves.
- Payload types: bytes (documented limit 32 KB), files of any size, and streams.
- The SDK named in the data-collection section is the Google Play services Nearby SDK. Phones without Play services are outside this candidate.
- Users can control Play services usage analytics in Settings > Google > Usage & diagnostics.

Source: [Nearby Connections overview](https://developers.google.com/nearby/connections/overview).

Strategy candidate for a one-to-one large file: point-to-point, which the strategies page describes as the highest-throughput one-to-one option and the one that does not keep multiple connections. Star and cluster trade bandwidth for more peers. Source: [strategies](https://developers.google.com/nearby/connections/strategies).

**NEEDS VERIFICATION:** Windows and web clients. The pages above describe nearby devices in the Android Nearby model. They do not document a Windows companion API. Android-to-Windows nearby transfer may need a different transport.

## Local-network communication

When two devices already share a home Wi-Fi network, a direct TCP or QUIC session on the LAN is a candidate. No protocol is chosen.

Requirements:

- LAN address discovery is not authentication. Pairing keys still have to match.
- The path must work with no route to the public internet.
- Firewalls on Windows may block inbound listeners. **NEEDS VERIFICATION** for the companion's installer guidance.
- Guest Wi-Fi that isolates clients will make LAN mode fail even though both devices "have Wi-Fi." The UI should say the devices cannot see each other, not that LINK is offline in general.

How devices find each other on the LAN (mDNS, a QR of a local address, or a manually entered address) is **NEEDS VERIFICATION**.

## Wi-Fi Direct

Confirmed from Android's Wi-Fi Direct guide:

- Devices can connect without an access point and without an internet connection.
- The guide states that Wi-Fi Direct supports WPA2 and reaches beyond Bluetooth.
- Android does not support Wi-Fi ad-hoc mode.
- Targeting Android 13 (API 33) or higher requires `NEARBY_WIFI_DEVICES`, with `neverForLocation` when the app is not deriving location.
- `ACCESS_FINE_LOCATION` is documented with `maxSdkVersion="32"` in the sample pattern when location is not required.
- `discoverPeers`, `discoverServices`, and `requestPeers` also require location mode to be enabled.
- `INTERNET` is a required permission because the API uses Java sockets, even though no internet connection is required.
- Some connection broadcasts stopped being sticky in Android 10. Apps must query current state instead of relying on an old sticky broadcast.

Source: [Create P2P connections with Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct).

**NEEDS VERIFICATION:** whether a Windows companion can join an Android Wi-Fi Direct group reliably, and which Windows versions and Wi-Fi adapters allow it. Do not promise Android-to-Windows Wi-Fi Direct until that is tested on hardware.

## Bluetooth

Appropriate uses:

- Part of a higher-level stack that upgrades to Wi-Fi, which is what Nearby Connections says it does.
- Small control messages if no other radio exists.

Not appropriate:

- The primary transfer of a 1 GB movie, a large photo library, or screen video.
- Identity. A Bluetooth MAC is not a LINK device id.
- Silent bonding. Android's overview describes pairing, bonding, and key caching at the Bluetooth layer. That system bond is not Project LINK pairing. Source: [Bluetooth overview](https://developer.android.com/develop/connectivity/bluetooth).

Exact throughput numbers vary by radio and are **NEEDS VERIFICATION** on target hardware. The product decision does not need a precise megabit figure to reject Bluetooth as the movie path. The transfer time would be long, and the battery cost is the case Android already points at Classic Bluetooth for.

## Internet remote connectivity

Proposed pieces:

1. Both devices reach the signaling service over the internet.
2. They exchange WebRTC setup. MDN describes `RTCPeerConnection` for the peer link, media tracks for audio and video, and `RTCDataChannel` for arbitrary data such as files. Source: [MDN WebRTC API](https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API).
3. ICE gathers candidates. STUN is how a device asks what public address a peer might use. TURN is a relay for when the direct candidates fail.
4. The engine prefers a direct candidate and falls back to relay.

This task read the MDN overview. It did not re-read the IETF specifications linked from that page. Cipher suites, candidate types, and native libraries are **NEEDS VERIFICATION**.

Browsers have WebRTC built in. The Android app and the Windows companion need a native stack. Which library, and whether its license and maintenance fit this product, is **NEEDS VERIFICATION**.

## Direct connection versus relay

| Path | Who can read plaintext, if the proposed protections hold | When it is chosen |
| --- | --- | --- |
| Nearby or LAN | The two devices | Preferred whenever it works |
| WebRTC direct | The two devices | Remote, and ICE finds a direct candidate |
| TURN relay | The two devices. The relay sees addresses and sizes | Remote, direct candidates failed |
| Backend TLS termination of the file itself | The backend as well | Not a proposed path |

If relay setup fails, the session fails. The engine must not silently upload the file to object storage as a hidden third path. A future "cloud copy" feature would be a separate product decision.

## Large files

- Choose point-to-point Nearby, Wi-Fi Direct, LAN, or WebRTC data, not BLE.
- Agree the size before writing.
- Stream to disk. Do not buffer a 1 GB file in memory.
- Show progress from bytes acknowledged by the receiver.
- Hash the file with a standard hash after transfer. Algorithm choice is open; SHA-256 is the candidate.
- Respect storage space on the receiver before starting, where the OS can report it. **NEEDS VERIFICATION** per platform API.

## Interrupted transfers

States: `pending_acceptance`, `in_progress`, `interrupted`, `completed`, `failed`, `cancelled`.

On drop:

- Stop treating the partial file as complete.
- Keep a local checkpoint: transfer id, byte offset, and hash-so-far or a block size. The checkpoint format is **NEEDS VERIFICATION**.
- When the peer returns, offer resume if the protocol can prove the partial bytes. If it cannot, restart.
- A powered-off peer produces `interrupted` or `unavailable`, not `completed`.
- Revocation during transfer cancels the transfer and deletes the partial file on the receiver. Proposed. Confirm during security review so a revoke cannot be confused with a crash.

## Media streaming and screen sharing

Future phase.

- Android capture starts only after `MediaProjection` consent. The API reference states that `createScreenCaptureIntent()` leads to a system prompt, and that current target SDKs have extra foreground-service rules. The media projection guide describes per-session consent for apps targeting Android 14, including a `SecurityException` if one consent token is reused. Sources: [MediaProjectionManager](https://developer.android.com/reference/android/media/projection/MediaProjectionManager), [media projection](https://developer.android.com/media/grow/media-projection).
- The English guide fetch timed out during this task. The API reference was fetched, and the guide's per-session consent behavior was confirmed from Android's official guide content. Re-read the English guide before implementation.
- Frames use the media path, not the backend.
- The user can stop sharing locally even if the other side does not cooperate. Local stop must tear down the capture.
- Screen sharing while the phone is off is impossible.

## Connection state machine

```text
idle
  -> discovering
      -> peer_found
      -> discovery_failed
  -> connecting_local
      -> local_connected
      -> local_unsupported
      -> local_failed
  -> connecting_remote        (only if internet is up and the user asked)
      -> remote_direct
      -> remote_relay
      -> remote_failed
  -> in_transfer or in_media
      -> interrupted
      -> completed
      -> cancelled
  -> unavailable              (powered off, airplane mode with no path, or revoked)
```

Rules:

- `local_connected` does not require the signaling socket to be up.
- Loss of internet does not kill a nearby transfer that is still moving bytes.
- `remote_*` states are not entered when the device has no internet.
- `unavailable` is not retried in a tight loop. The next attempt is user-driven or a slow backoff. Exact backoff is **NEEDS VERIFICATION**.
- Entering `revoked` (represented here as `unavailable` plus a reason code) clears queued commands for that peer.

## Failure handling

| Failure | User-visible result |
| --- | --- |
| Bluetooth off, Wi-Fi off | Ask to enable the radio the chosen API needs. Do not claim a transfer is running |
| No Play services | Nearby Connections candidate is unavailable. Offer another path or stop |
| Location mode off | Wi-Fi Direct discovery will not run. Explain the platform requirement |
| Peer powered off | "Unavailable. It will not receive this until it is on." |
| NAT traversal failed and TURN is down | "Remote connection failed." Local options stay visible if the devices might still be near each other |
| Unsupported Android version or Windows adapter | Name the missing capability. Do not fall through into a silent Bluetooth movie transfer |

## Platform matrix to verify before phase 2

This matrix is empty on purpose. Filling it requires devices, not more speculation.

| Check | Android result | Windows result |
| --- | --- | --- |
| Nearby Connections present | NEEDS VERIFICATION | NEEDS VERIFICATION |
| Wi-Fi Direct group with the other platform | NEEDS VERIFICATION | NEEDS VERIFICATION |
| LAN transfer with client isolation off | NEEDS VERIFICATION | NEEDS VERIFICATION |
| WebRTC data channel of a 1 GB file | NEEDS VERIFICATION | NEEDS VERIFICATION |
| Behavior with internet disabled | NEEDS VERIFICATION | NEEDS VERIFICATION |
