# Learning resources

Read official documentation first. Community posts and videos are listed only when this task actually has a source. No video URL is recommended here, because none was opened and checked.

URLs below were fetched while writing the foundation docs on 2026-12-27, unless a line says otherwise.

Recommended order for a new contributor:

1. Product constraints in [PRODUCT_REQUIREMENTS.md](PRODUCT_REQUIREMENTS.md) and [STATUS.md](STATUS.md).
2. Android platform limits that change the design (Nearby, Wi-Fi Direct, Bluetooth, MediaProjection, accessibility, Keystore).
3. The language and UI toolkit for the client they own.
4. WebRTC only when remote connectivity starts.
5. OWASP MASVS for mobile work and ASVS for API work, before calling a feature done.

## Android platform

| Resource | What it teaches |
| --- | --- |
| [Kotlin and Android](https://developer.android.com/kotlin) | Why Android's docs are Kotlin-first, and how that relates to Compose and Android Studio. The page also points at JetBrains' Kotlin language documentation. The JetBrains entry URL was not reliably readable in this session (a fetch of `https://kotlinlang.org/docs/home.html` returned an empty scripted page), so that specific URL is **NEEDS VERIFICATION** before it is assigned as required reading. |
| [Jetpack Compose](https://developer.android.com/jetpack/compose) | Android's recommended UI toolkit. The page also points at the Android Developers YouTube channel. That is a video source, not a substitute for the written guide, and no individual video was verified. |
| [Nearby Connections overview](https://developers.google.com/nearby/connections/overview) | Offline peer discovery, both-sides acceptance, encrypted links, payload types, and Play services analytics. |
| [Nearby Connections strategies](https://developers.google.com/nearby/connections/strategies) | Cluster, star, and point-to-point bandwidth and topology trade-offs. |
| [Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct) | Android P2P Wi-Fi permissions, WPA2, and the lack of ad-hoc mode. |
| [Bluetooth overview](https://developer.android.com/develop/connectivity/bluetooth) | Classic Bluetooth versus BLE, and the system pairing model LINK must not confuse with its own pairing. |
| [MediaProjectionManager](https://developer.android.com/reference/android/media/projection/MediaProjectionManager) | Screen-capture consent intent and current foreground-service rules. |
| [Media projection guide](https://developer.android.com/media/grow/media-projection) | Per-session consent for current target SDKs. The English page fetch timed out; the guide path and its consent rules were confirmed from official Android documentation content. Re-read it before implementing capture. |
| [Create an accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service) | What an accessibility service is for, and the caution that it is not the standard way to make an app accessible or, by extension, a remote-control shortcut. |
| [Android Keystore system](https://developer.android.com/privacy-and-security/keystore) | On-device key storage, hardware backing, and StrongBox limits. |

## Windows and .NET

| Resource | What it teaches |
| --- | --- |
| [Introduction to .NET](https://learn.microsoft.com/en-us/dotnet/core/introduction) | The modern .NET runtime, C# as the primary language, and the split between .NET and .NET Framework. |
| [C# documentation](https://learn.microsoft.com/en-us/dotnet/csharp/) | The language guide, plus pointers to WPF, Windows Forms, and .NET MAUI as application types. The Windows UI choice for LINK is still open. |

Microsoft's C# page also links a "Learn C# video series." That is a video resource and was not reviewed. Use the written guide first.

## Web

| Resource | What it teaches |
| --- | --- |
| [TypeScript documentation](https://www.typescriptlang.org/docs/) | The language used by the proposed web and backend stacks. |
| [Next.js docs](https://nextjs.org/docs) | The proposed dashboard framework. Read this when phase 5 starts, not before pairing works. |

## Backend and data

| Resource | What it teaches |
| --- | --- |
| [NestJS docs](https://docs.nestjs.com/) | The proposed API framework and its TypeScript structure. |
| [NestJS WebSocket gateways](https://docs.nestjs.com/websockets/gateways) | Socket lifecycle, and the warning that connection hooks are not an authorization gate. |
| [PostgreSQL documentation](https://www.postgresql.org/docs/current/) | The proposed metadata database. The current docs home at the time of writing was PostgreSQL 19. |

## Realtime connectivity

| Resource | What it teaches |
| --- | --- |
| [MDN WebRTC API](https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API) | Browser peer connections, data channels, media, and the list of underlying specifications. Read MDN before any unofficial WebRTC tutorial. Individual IETF RFCs linked from that page were not opened in this task. |

MDN is maintained by Mozilla. It is reference documentation, not a community blog. Native Android and Windows libraries are not covered there. Those are **NEEDS VERIFICATION**.

## Security standards

| Resource | What it teaches |
| --- | --- |
| [OWASP MASVS](https://mas.owasp.org/MASVS/) | Mobile verification areas: storage, crypto, auth, network, platform, code, resilience, privacy. The page names MASTG and MASWE as companions. A separate MASTG URL was not fetched in this task. |
| [OWASP ASVS](https://owasp.org/www-project-application-security-verification-standard/) | Web and API verification requirements. Version 5.0.0 was the stable release identified on the project page. |

## Community tutorials and videos

Not used as evidence for this foundation:

- Android Developers YouTube, mentioned from the Compose documentation. No video URL checked.
- Microsoft "Learn C# video series," mentioned from the C# documentation. No video URL checked.
- Kotlin community links and Medium articles, mentioned from the Android Kotlin page. Not used.

Do not add a blog or video to this list until someone has opened it and written one sentence on what it adds beyond the official page. If a community source disagrees with the official page, the official page wins until a platform bug is confirmed.
