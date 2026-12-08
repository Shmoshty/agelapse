<img src="assets/icon.svg" width="64" height="64" alt="Agelapse">

# Agelapse

Local-first Android app for face-aligned selfie timelapses. All detection, alignment, playback, backup, and H.264 MP4 export run on-device with zero ads, zero watermarks, and zero uploads.

## Key capabilities

- **Sub-pixel eye-locked alignment**: Two-stage on-device ML Kit face detection plus 468-point 3D mesh Procrustes fit, refined with eye-dominant Lucas-Kanade registration against the project baseplate.
- **Baseplate & photo batches**: Shoot multi-photo selfie batches guided by an optional baseplate ghost overlay and framing reticle. Agelapse picks the closest match to your baseplate, deletes rejected shots, adapts recommended batch size from your track record, and never overrides earlier same-day batches.
- **Smart daily import**: Multi-day photo imports group automatically by calendar day and keep the best match per day.
- **Ignorable photo preview**: Compare newly added photos directly against your baseplate using Overlay, Split wipe, or Flicker.
- **Live timelapse studio**: 60fps real-time zoom, drag-to-offset, 1 to 30 FPS, 5 aspect ratios, natural blurred backdrops, lighting match, seamless looping, and a 0% to 150% Smooth Blend slider with pinned presets.

## Download

Download the latest signed Android APK from [GitHub Releases](https://github.com/Shmoshty/agelapse/releases/latest).

- Requires Android 10 (API 29) or newer.
- Choose the `arm64` APK for modern Android phones, or the `universal` APK for older devices.

## Build and test

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For signed release APKs, point `AGELAPSE_SIGNING_PROPERTIES` at a local properties file with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`:

```sh
AGELAPSE_SIGNING_PROPERTIES=/path/to/signing.properties ./gradlew :app:assembleRelease
```

## License

MIT. See [LICENSE](LICENSE).
