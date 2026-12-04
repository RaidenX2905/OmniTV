<p align="center">
  <img src="assets/omnitv-icon-rounded.png" alt="OmniTV Logo" width="120" />
</p>

# OmniTV

Lightweight, fast IPTV player for Android phones, tablets, and Android TV (minSdk 23, targetSdk 35) built with Kotlin, Jetpack Compose, and AndroidX Media3.

## Highlights (v1.0.6)

- **TV QR Playlist Setup (`QrCodeGenerator`, `LocalPairingServer`)**: Android TV / Google TV / Fire TV only — **Enter using phone** in the playlist dialog starts a temporary local HTTP server with a random single-use token (5-minute expiry, 4 KB request limit, local-network only, no cloud/accounts) and displays a QR code so you can paste and send your M3U URL from your phone browser. Note: local HTTP pairing is unencrypted on your LAN.

- **Authoritative Playback Controller (`PlaybackController`)**: Single debounced channel-switching path with cancellation of stale requests, real stall detection (buffer + download progress), bounded retries with exponential backoff, jitter, and `Retry-After` support.
- **Typed Error Classification (`ErrorClassifier`)**: Uses Media3 `PlaybackException` error codes and typed network/HTTP exceptions, preventing endless fallback cycling and surfacing actionable errors when recovery is exhausted.
- **Streaming Playlist & Cache (`M3uParser`, `PlaylistRepository`)**: Bounded streaming parser, atomic cache writes after validation, ETag/Last-Modified sync, HTTP 304 fallback refresh, URL scheme validation, region-safe channel grouping, and precomputed search keys.
- **Adaptive Audio Normalization (`AdaptiveAudioNormalizer`)**: Always-on 16-bit PCM loudness normalization with sample-rate/time-based attack and release, per-frame linear gain interpolation, silence gating, and monotonic soft-knee peak limiting.
- **Diagnostics (`PlaybackDiagnostics`)**: Per-channel time-to-first-frame, post-startup rebuffer counting, dropped frame tracking, and privacy-safe logging.

## Build

```bash
./gradlew test lint assembleDebug assembleRelease
```

Release APK output: `app/build/outputs/apk/release/app-release.apk` (~3.6 MB, R8 + resource shrinking enabled).

---

## v1.0.7 Performance & Build

- **Zero-Allocation Quality Parsing**: Eliminated per-channel `uppercase()` string allocations in `M3uParser`.
- **Release APK**: `OmniTV-v1.0.7.apk` (**3.6 MiB**, R8-minified)
- **Verification**: `./gradlew testDebugUnitTest assembleRelease` passing.
