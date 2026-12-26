# radio.app

A lightweight Android internet radio player with country browsing, station search, hardware keypad controls, and background playback. Supports Android 4.4 (API 19) and newer.

## Build

Open this project in Android Studio or run:

```sh
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Controls

- Search stations in the selected country, or choose **All countries**.
- D-pad left focuses search; D-pad right opens the country selector.
- `0` toggles playback; `*` lowers volume; `#` raises volume.
- Playback continues in the background with notification controls.

## Releases

The v1.0.0 GitHub release includes an R8-optimized, debug-signed APK for Android 4.4 (API 19) and newer. A production APK should be signed with a private release keystore.
