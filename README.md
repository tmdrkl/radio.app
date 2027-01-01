# radio.app

A lightweight Android internet radio player designed for devices with a
D-pad or hardware keypad, including legacy Android phones. Browse stations
by country, search by name, and listen in the background — no account required.

- **Package:** `app.radio.prime`
- **Version:** 1.0.5 (versionCode 8, see `app/build.gradle`)
- **Requires:** Android 4.4 (API 19) or newer · target/compile SDK 35

## Features

- Browse the 100 most popular stations (by click count, broken streams
  hidden) for a country, or worldwide via **All countries**. On first launch
  it defaults to the country detected from the device's public IP address
  (no location permission needed), falling back to **Indonesia** when the
  IP lookup fails or the detected country has no stations. Your last country
  choice (including Favorites/Recent) is remembered across launches.
- Save stations to **Favorites** (★ in the source selector) for quick access;
  favorites are stored on-device and can be added/removed from the now-playing bar.
- **Recent** stations are remembered automatically so you can quickly replay
  what you listened to last.
- Quick source switching: horizontal swipe on touchscreen cycles Favorites,
  Recent, and the current country/all-countries list. The app icon / Menu
  control reveals source and search controls when needed.
- Search stations by name, scoped to the selected country (unscoped with
  **All countries**). An empty search reloads the popular list (and forces
  a refresh of its cache).
- Cached playlists: popular station lists, search results, the country
  list, and the IP-detected country are cached on-device (station lists
  for 6 hours, countries/IP country for 24 hours), so revisits and
  relaunching load instantly without a network round trip. If a refresh
  fails, the stale cached list is shown instead of an error.
- Playback in a foreground service with notification controls, so audio
  keeps playing when the app is in the background. Playback pauses when
  headphones are unplugged.
- Now-playing metadata: shows the current track/title from the stream
  (ICY metadata) in the player and notification when available.
- Reliable streams: ExoPlayer with HLS support, automatic fallback to a
  station's alternate URL, and an HTTPS→HTTP retry when a certificate
  can't be validated (common on old Android versions).
- Directory failover: station data comes from the
  [Radio Browser](https://www.radio-browser.info) API. The app discovers
  mirror servers at runtime and falls back across hosts (HTTPS first,
  then HTTP) plus built-in defaults, so a single dead server doesn't
  break browsing.
- Legacy TLS help: an ISRG Root X1 certificate is bundled so HTTPS works
  on devices whose built-in trust store predates it.

## Controls

Touch, D-pad, and on-screen buttons work throughout (focused controls get a
lime outline). Hardware keypad keys:

| Key | Action |
| --- | --- |
| `0` | Focus the play/pause control |
| `*` | Volume down |
| `#` | Volume up |
| Menu / app icon | Show/hide source and search controls |
| Source button | Open source/country selector |
| Enter / D-pad Center (in search) | Run the search |

Note `0`, `*`, and `#` keep their playback/volume meaning even while the
search field is focused. Use D-pad navigation to move between controls (sleep
timer, play/pause, stop). On touch screens, tap a station to play it, tap the
app icon for menu/search/source controls, and tap the sleep timer icon to set an
auto-stop timer. Long-press a station (or long-press D-pad Center on it) to
add/remove it from Favorites. The playback notification offers Play/Pause and
Stop actions.

## Build

Requirements: JDK 17, Android SDK Platform 35 and Build-Tools 35.0.0. Or
simply open the project in Android Studio.

```sh
./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease  # app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A Gradle wrapper (Gradle 8.5) is included; you can also use a compatible
system Gradle.

Release builds use R8 minification and resource shrinking, but are
currently signed with the **debug** key (`signingConfig signingConfigs.debug`
in `app/build.gradle`). Configure your own release keystore before
publishing or distributing a production build.

## Tech notes

| | |
| --- | --- |
| Language / build | Kotlin 1.9.0, Android Gradle Plugin 8.1.0, Java 8 bytecode target |
| UI | Single `Activity` with framework views/XML layout (no Compose) |
| Playback | ExoPlayer 2.19.1 — `exoplayer-core` and `exoplayer-hls` only, to keep the APK small |
| Station data | Radio Browser JSON API via `HttpURLConnection` / `org.json` |
| Cleartext | Permitted, because many radio streams are HTTP-only |

Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`
(media playback), `WAKE_LOCK`, and `POST_NOTIFICATIONS` (requested at
runtime on Android 13+).

## Project structure

```
app/src/main/java/com/example/radio.app/
  MainActivity.kt          # UI, browsing/search, keypad & D-pad handling
  RadioPlaybackService.kt  # Foreground playback service + notification
app/src/main/res/
  layout/activity_main.xml # Single-screen layout
  raw/isrg_root_x1.pem     # Bundled root CA for legacy devices
```

## Releases

See [GitHub Releases](https://github.com/tmdrkl/radio.app/releases). Release
APKs are the R8-optimized, debug-signed builds described above,
for Android 4.4 (API 19) and newer.

- **v1.0.5** — Adds a sleep timer, moves menu control to the app icon, simplifies D-pad/focus navigation for playback controls, shows a favorite indicator, improves now-playing/station text scrolling, and adds a playback connect-timeout fallback.
- **v1.0.4** — Adds Favorites and Recent stations, quick source cycling (D-pad/swipe), on-device country sorting by IP/nearest country, now-playing marquee, and compact hidden search/source controls.
- **v1.03** — Fixes D-pad focus highlighting, corrects play/pause notification icon, adds audio-focus handling, and hardens playback/error state handling.
- **v1.01** — Adds IP-based default country, on-device playlist caching, and small-screen bottom-bar fixes.

## License

Licensed under the [MIT License](LICENSE). Third-party components retain their
own licenses (e.g. ExoPlayer, Apache-2.0); station data via the Radio Browser
API is public domain.
