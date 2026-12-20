# RokuMirror

Native Android app (Kotlin, Jetpack Compose, minSdk 29) that mirrors the phone's screen and internal audio to a Roku over the local Wi-Fi. Screen mirroring only.

**Pipeline:** MediaProjection + VirtualDisplay → MediaCodec H.264 (+ AudioPlaybackCapture → AAC) → MPEG-TS muxer → 1–2 s HLS segments in memory → embedded HTTP server (NanoHTTPD) → `POST :8060/launch/2213?url=…&videoName=Phone&videoFormat=hls` to Roku Media Player.

## Build and install

Requirements: JDK 17 or newer, Android SDK (platform 35, build-tools).

```bash
export ANDROID_HOME=$HOME/Android/Sdk        # or put sdk.dir=... in local.properties
./gradlew test                               # all unit tests (4 modules)
./gradlew :app:lintDebug                     # optional
./gradlew :app:assembleDebug                 # -> app/build/outputs/apk/debug/app-debug.apk
```

Sideload (enable Developer options → USB debugging on the Motorola):

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
# wireless: adb pair <ip:port>; adb connect <ip:port>; then the same install command
```

The debug APK is signed with the auto-generated debug key, which is fine for sideloading.

## Roku setup (one-time)

1. Install **Roku Media Player** (free, Channel Store). The app checks and tells you if it is missing.
2. Roku: Settings → System → Advanced system settings → Control by mobile apps → Network access → **Default** or **Permissive**. "Limited" makes the Roku reject the launch request (HTTP 403; the app tells you).
3. Phone and Roku must be on the same Wi-Fi (not a guest/isolated network).

## Using it

Pick a Roku (auto-discovered via SSDP, or type its IP), tap **Start mirroring**, and on the system dialog choose **Entire screen**. Mute the phone, or you'll hear audio twice. The Quick Settings tile ("Mirror to Roku") stops immediately; to start it opens the app, because Android demands a fresh capture-consent dialog every session.

## Modules

| Module | Contents | Tests |
|---|---|---|
| `discovery` | SSDP M-SEARCH, response parser, discoverer, LAN-address/subnet choice | 11 |
| `ecp` | ECP URL builder, XML readers, client, manual-IP parsing, playback monitor (stop/stall detection) | 21 |
| `hls` | Annex-B/ADTS helpers, TS muxer, keyframe segmenter, playlist generator, segment store, HTTP server, delay model | 31 (incl. an ffmpeg decode check) |
| `app` | UI, foreground service, capture/encoders, tile, throttle policy | 5 + UI tests |

The `hls` interop test makes ffmpeg encode real H.264/AAC, runs it through the segmenter, and has ffprobe/ffmpeg demux and decode every segment and the playlist (it skips itself if ffmpeg isn't installed).

## Behaviour

- **Security:** the server answers only the chosen Roku's IP and only on a random per-session path token.
- **Wi-Fi change / IP change:** the Roku is re-pointed at the new URL; if Wi-Fi is gone for 30 s the session ends.
- **Roku leaves Media Player / closes playback:** mirroring stops. **Roku stops pulling segments:** playback is relaunched up to 3 times, then stops with an error.
- **Rotation:** fixed 16:9 canvas, the system letterboxes the screen into it; no encoder restart.
- **Thermal/battery:** moderate/severe heat or low battery/battery saver lowers bitrate (×0.75 / ×0.5); critical heat or battery under 5% stops with a notification.
- **Android 14+:** `mediaProjection` foreground-service type, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, service started right after consent, callback registered before the virtual display, full-screen-only consent.

## Delay (honest numbers)

**Not measured: I had no phone or Roku.** The UI's "estimated delay" is a model: `3 × segment length + 0.3 s encode/publish + 0.5 s decode`, i.e. **≈3.8 s with 1 s segments, ≈6.8 s with 2 s segments**. Expect roughly 4–8 s in practice. ffmpeg joining my live playlist started exactly 3 segments from the end, which supports the 3× hold-back assumption, but the Roku's own player may differ. Whether Roku Media Player accepts 1 s segments is unverified, so use 2 s if it stutters. To measure: film the phone's stopwatch app next to the TV and read the difference.

## Known limits

- **DRM apps (Netflix, Disney+, etc.) show black** (and are silent) when mirrored. Apps can also opt out of audio capture.
- **Several seconds of delay**, so it's poor for games and anything interactive.
- **Roku Media Player is picky about codecs.** This app sends H.264 (Main) + AAC-LC in MPEG-TS HLS, the safest combination, but a given Roku model/firmware may still refuse it.
- Needs the Roku to stay on Media Player; pausing the live stream on the Roku will eventually stall it.
- Settings apply only to the next session; resolution can't change mid-session.
- Android Wi-Fi power/latency behaviour varies by phone; the Motorola's thermal behaviour is untested.
