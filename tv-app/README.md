# Peanuts TV receiver (prototype)

Standalone, zero-dependency Android TV receiver app for Peanuts TV Cast. It listens for low-latency H.264/HEVC video and 48 kHz stereo PCM16 audio over the local network and renders directly to a full-screen `SurfaceView` and low-latency `AudioTrack`.

## Building

Build from the repository root using the existing Gradle wrapper:

```sh
./app/gradlew -p tv-app assembleDebug
```

The debug APK is written to `tv-app/app/build/outputs/apk/debug/app-debug.apk`.

## Installing and running

Install onto an Android TV device with ADB:

```sh
adb -s <device ip>:<port> install -r tv-app/app/build/outputs/apk/debug/app-debug.apk
adb -s <device ip>:<port> shell am start -n dev.peanuts.tv/.MainActivity
```

On startup **Peanuts TV** shows its friendly name, LAN IPv4 address and listening port (`<tv ip>:5004`), discovery status, active display mode (for example `TV Native (3840x2160 @ 59.94 Hz)`), build/protocol tag, and connection tips over the scrolling peanut background (paused while streaming). During first-run shader prep on the handheld, the TV shows a matching **Preparing shaders** progress card. While casting, press **OK / Info** to toggle the stats HUD, **Menu / Down** to open the D-pad settings overlay (HUD mode, Low Latency vs Wi-Fi Smooth audio preset, display mode, Refresh Stream, and Disconnect Session), or **Back** twice to disconnect and return to the idle screen without exiting the app.

For architecture, protocol details, benchmarks, and the roadmap, see [peanuts-docs/development/tv-cast.md](../peanuts-docs/development/tv-cast.md) and [peanuts-docs/players/tv-cast.md](../peanuts-docs/players/tv-cast.md).
