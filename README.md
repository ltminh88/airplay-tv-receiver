# AirPlay Receiver for Android — TV-box hardened fork

> Fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server) (itself based on
> [UxPlay](https://github.com/FDH2/UxPlay)), hardened for cheap **Amlogic Android TV boxes**. Validated on
> **X96Air_P2** (Amlogic, Android 9). GPL-3.0.

## ⚡ Quick install (no build needed)

1. From the [**Releases**](https://github.com/ltminh88/airplay-tv-receiver/releases) page download the APK for the
   box's Android version (Settings → About, or `adb shell getprop ro.build.version.sdk`: 24–25 is Android 7,
   26 and up is Android 8+; some boxes claim a newer version than they run):
   - **`airplay-tv-receiver-…-android7-debug.apk`** — Android 7.0 / 7.1 (32-bit ARM)
   - **`airplay-tv-receiver-…-android8-and-newer-debug.apk`** — Android 8.0 and newer

   The Android 8 file does not install on Android 7. Both are the same app, so one replaces the other.
2. Sideload onto the TV box:
   ```bash
   adb connect Android.local:5555     # or <box-ip>:5555; needs "USB debugging" on in Developer options
   adb install -r airplay-tv-receiver-*-debug.apk
   adb shell monkey -p io.github.jqssun.airplay -c android.intent.category.LAUNCHER 1
   ```
   Without adb: open the Releases page in a browser on the box (or copy the APK over on a USB stick), open
   the file and allow installing from that source. Open the app once: only then does it start at boot.
3. On the Mac/iPhone: **Screen Mirroring → the box's name**. That is the box's Android "Device name",
   else its model, so two boxes on one network show up apart; "Android AirPlay" only when the box has
   neither. To pick another name: the app's Settings → Server name (empty brings the box's name back).

## What this fork adds (vs upstream)

- **No corruption ("vỡ hình"), by design:** mirror video is delivered over TCP (reliable, in-order), so a frame is
  never lost on the wire — the only thing that broke the H.264 reference chain was *us* dropping a frame on a
  backlog overflow. The renderer now **never drops an input frame**: if the pipeline falls behind it applies
  **backpressure** (the TCP feed waits, so macOS throttles its send rate). See `VideoRenderer._enqueue`.
- **Low latency without corruption:** decode and display are decoupled — every frame is *decoded* (references
  intact) but stale frames are *released without display* to fast-forward to the newest (`LATENCY_SKIP_THRESHOLD`).
  Typing stays responsive even during a macOS multi-Mbps burst.
- **Colour polish (GPU-cheap):** a GLES2 pass (`GlSharpenRenderer`) applies mild **contrast + saturation** to
  counter the slightly washed-out low-bitrate stream. The expensive 5-tap unsharp is **off by default**
  (`sharpen_strength=0`) because the Amlogic Mali GPU can't sustain it at 1080p60 — it's a uniform-branched opt-in.
  Falls back to direct rendering if GL init fails (never black-screens).
- **Amlogic decoder tuning:** sets the `4k-osd` decoder key; FULL-range BT.709 SDR colour.
- Full findings & rationale: [`docs/airplay-receiver-summary.md`](docs/airplay-receiver-summary.md).

## Build from source

Requires Android Studio JBR (JDK 17), Android SDK 35, NDK `27.0.12077973`, CMake. First build compiles OpenSSL
from source (~slow). Submodules **must** be initialised.

```bash
git submodule update --init --recursive
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleDebug
# APK -> app/build/outputs/apk/debug/app-debug.apk
```
The **debug** APK is the distributable one (debug-signed → sideload-installable). A release build needs your own
keystore in `local.properties` (`storeFile/storePassword/keyAlias/keyPassword`) and enables minify.

## Adjust image on-device (no rebuild)

The GL pass reads four prefs in `shared_prefs/settings.xml`, all applied on the next codec start (reconnect):

| Pref | Type | Default | Meaning |
|------|------|---------|---------|
| `sharpen_enabled` | bool | `true` | Enable the GL pass (colour polish). `false` = pure direct-surface. |
| `sharpen_strength` | int 0–100 | `0` | Unsharp-mask sharpen. **0 = off** (recommended — the 5-tap is too heavy for this GPU at 60fps). |
| `sharpen_contrast` | int (percent) | `101` | Contrast multiplier ×1.01. 100 = neutral. |
| `sharpen_saturation` | int (percent) | `102` | Saturation multiplier ×1.02. 100 = neutral. |

Example — bump saturation a touch (stop the app first so it doesn't overwrite on exit):
```bash
PKG=io.github.jqssun.airplay
adb shell am force-stop $PKG
adb shell "run-as $PKG sh -c 'cd /data/data/$PKG/shared_prefs && sed -i \"s/sharpen_saturation\\\" value=\\\"[0-9]*\\\"/sharpen_saturation\\\" value=\\\"110\\\"/\" settings.xml'"
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1
```
Contrast/saturation above ~115 quickly looks over-vivid/harsh on a TV; 101–102 is a calm, natural default.

### iPhone: fill the TV at real 1080p
An iPhone fits its whole 19.5:9 screen into the display size the receiver tells it, so told the TV's
1920x1080 it sends landscape as 1920x886. With **Settings → Resolution** = Auto (the default) the receiver
therefore tells an iPhone 2340x1080 and every other sender the TV's own size: the iPhone then sends
2340x1080 in H.265, whose 16:9 middle is real 1920x1080, and with **Fill the screen when the bars are
black** on, a 16:9 film covers the TV pixel for pixel. A Mac keeps getting 1920x1080 and fills the TV as
before. A size typed in by hand is told to every sender.

## Known limitations (Amlogic box + AirPlay-1)

- **Static-screen softness:** macOS sends very low bitrate (~50 kbps) when the screen is static — inherent to
  AirPlay-1 adaptive encoding (AirScreen behaves the same). GL sharpening mitigates it; it cannot be forced higher.
- **Sustained high-motion video** (e.g. YouTube fullscreen) can still wedge the Amlogic HW decoder → disconnect +
  reconnect to clear.
- **Boot auto-start** works on the X96Air_P2: the server is up about 15 s after the home screen appears
  and the TV stays on its launcher until a sender connects. An app that was never opened since it was
  installed, or was force-stopped, gets no boot signal from Android: open it once.
- **Other devices are untested.** Everything here was measured on one box (X96Air_P2, Amlogic, Android 9).
  The Android 8 APK carries arm64-v8a, armeabi-v7a and x86_64; the Android 7 one armeabi-v7a only (it was
  started on one box, an MXQ Pro, see `docs/airplay-receiver-summary.md`). With Resolution on "Auto" an iPhone
  is asked for 2340x1080, which it sends as H.265; the app does not check that the device's H.265 decoder
  can take that size. If an iPhone gives a black or frozen picture on another device, set Resolution to
  the screen's size by hand (e.g. 1920x1080): the iPhone then sends H.264, at most 1920 wide. On Android
  10+ the picture only comes up by itself when the app may "display over other apps" (see its Settings).
- **Sharpen (unsharp) is off by default** — the Mali GPU on these boxes can't sustain the 5-tap at 1080p60 (it
  throttled display to ~35fps → lag). Colour polish (contrast/saturation) is cheap and stays at 60fps.

## Changelog

### v0.2.0-tvbox (2026-12-26) — delay, lost senders, HDMI rate (measured on the X96Air_P2, wired)
- **Less delay inside the box.** The Amlogic decoder is asked for its low-latency mode
  (`vendor.low-latency.enable`) and the GL pass no longer waits for the display on every swap
  (`eglSwapInterval(0)`). From a frame's arrival to the swap: 139 ms before, about 30 ms after
  (decoder 90 → 22 ms, GL pass and swap 48 → 10 ms), nothing dropped. Other decoders ignore the option.
- **30 Hz HDMI output is raised to 60 Hz (Amlogic boxes).** A box that follows a TV taking 4K only at
  24–30 Hz outputs `2160p30hz`: half of a 60 fps stream is never shown and each frame is on screen
  about 110 ms after it was drawn. The app now moves the box to a 60 Hz mode the TV offers (31 ms
  measured at `1080p60hz`) at start and when a sender connects; setting **Raise a 30 Hz HDMI output to
  60 Hz**, on by default. It needs Amlogic's systemcontrol service to accept the app, as on boxes whose
  SELinux is permissive; where it cannot change the mode, the waiting screen says so and offers the
  box's display settings. The box keeps the new mode (its "auto best resolution" is switched off).
- **A sender that leaves the network no longer holds the session.** Any hard error on the mirror
  stream closes the connections at once instead of leaving the last picture up until TCP gives up
  (about ten minutes). Built; not yet seen with a real sender dropping out.
- **Server threads survive signals.** A thread dump of the app (Android takes one for an ANR report)
  interrupted `select()` and ended UxPlay's server thread: the name stayed advertised with nothing
  listening. `select()`/`recv()` now carry on after `EINTR` (patched at CMake configure time).
- **Timing in the log:** the `video:` line ends with how late frames are against the sender's time
  stamp on arrival, after the decoder and after the swap (`late(ms avg/max)`).

### v0.2.0-tvbox, continued — iPhone / multi-session fixes (2026-12-25; iPhone checked on the box; Mac: one short session)
- **Decoders are really released.** `stopCodec()` never reached `stop()`/`release()` (a rejected
  `setCallback(null)` in the same `try`), so every restart left the old hardware decoder alive next to the
  new one. Inherited from upstream; affects Mac and iPhone alike.
- **Decoder follows the stream.** It is recreated when the frame size changes (iPhone rotation, another
  device connecting) and when the mirror stream stops; the cached keyframe is cleared with it. Before, a
  new size was fed into the old decoder, which on the Amlogic codec accepts input and emits nothing.
- **Decryption.** Undecryptable packets are dropped instead of fed to the decoder, and UxPlay's AES-CTR
  state is reset when the client re-keys the mirror stream (patched at CMake configure time).
- **GL viewport** follows the real output surface size, so portrait and rotated streams fill the view.
- **No frames lost at session start:** the stream since the last keyframe is kept for ~5 s and replayed
  into any decoder that starts late (surface not up yet, windowed→fullscreen swap, watchdog restart).
- **Recovery:** the watchdog now fires on a decoder that stops taking input, no longer fires when there
  is no decoder, the restart cap holds, and a failing decoder start no longer crashes the app.
- **Black screen with sound on connect (iPhone):** UxPlay closed the mirror stream when the iPhone's first
  packet was an empty "stream stops" marker; that packet is now skipped (patched at CMake configure time).
- **Fill the screen:** a picture that is not 16:9 (a film on an iPhone held sideways) is zoomed to the full
  TV while the part that gets cut off is black, and comes back whole when something is drawn there
  (setting `auto_fill`, default on).
- **Rotate button** in the fullscreen overlay, for a picture the sender delivers lying on its side (a clip
  whose recording was started with the iPhone upright and continued with it turned). Works from a TV
  remote: Right, then OK; the selected overlay button is highlighted.
- **Display size per sender:** an iPhone is told its own 19.5:9 shape (2340x1080) so that it sends real
  1080p; a Mac and everything else get the TV's size.
- **UxPlay debug log on demand:** `adb shell setprop debug.airplay.log 7`, then restart the app.
- **Still open:** a surface swap in mid-stream (fullscreen/PiP toggle) still restarts on a stale keyframe.
- Details: [`docs/airplay-receiver-summary.md`](docs/airplay-receiver-summary.md).

### v0.1.0-tvbox (2026-07-02)
Root-caused and fixed the recurring "vỡ hình" (macroblock corruption) and lag under real use (multi-pane iTerm2):
- **Corruption fixed at the root.** Mirror is TCP, so frames are never lost on the wire — the corruption was
  self-inflicted by dropping frames on a backlog overflow (which broke the H.264 reference chain until macOS's rare
  next IDR). Replaced the drop-on-overflow with **backpressure**: never drop an input frame; let the TCP feed wait so
  macOS throttles instead. Removed the old restart-loop that turned corruption into a minute-long freeze.
- **Lag fixed.** Decouple decode from display: decode every frame (references intact) but **skip *displaying* stale
  frames** to fast-forward to the newest (`LATENCY_SKIP_THRESHOLD`). Input-to-display latency stays low even during
  a 4–7 Mbps burst.
- **GPU-appropriate image polish.** The 5-tap unsharp overloaded the Mali GPU (throttled to ~35fps → lag), so it's
  now **off by default**; the GL pass keeps only cheap **contrast (×1.01) + saturation (×1.02)** to de-wash the
  colour without the framerate hit. Optimised the GL renderer (reuse vertex buffer, no per-frame `eglMakeCurrent`).
- **Buildable from a fresh clone again.** The UxPlay submodule now pins the public tag **`v1.73.6`** (`21eef8df`)
  instead of a local-only commit, so `git submodule update --init --recursive` works anywhere.

### v0.0.9-tvbox (2026-06-19)
Initial TV-box hardening: async MediaCodec renderer, keyframe-resync, stall watchdog, GL unsharp sharpening,
`4k-osd` decoder key, FULL-range BT.709 colour, boot auto-start.

---

[![Stars](https://img.shields.io/github/stars/jqssun/android-airplay-server)](https://github.com/jqssun/android-airplay-server)
[![GitHub](https://img.shields.io/github/downloads/jqssun/android-airplay-server/total?label=GitHub&logo=GitHub)](https://github.com/jqssun/android-airplay-server/releases)
[![license](https://img.shields.io/badge/License-GPLv3-blue.svg)](https://github.com/jqssun/android-airplay-server/blob/main/LICENSE)
[![build](https://img.shields.io/github/actions/workflow/status/jqssun/android-airplay-server/apk.yml?label=build)](https://github.com/jqssun/android-airplay-server/actions/workflows/apk.yml)
[![release](https://img.shields.io/github/v/release/jqssun/android-airplay-server)](https://github.com/jqssun/android-airplay-server/releases)

A fully featured free and open-source implementation of AirPlay for Android that turns your device into an AirPlay-compatible display and speaker, based on [UxPlay](https://github.com/FDH2/UxPlay).

<video loop src='https://github.com/user-attachments/assets/77c827d3-4f4e-4cfa-8698-3aa8ae557d54' alt="demo" width="200" style="display: block; margin: auto;"></video>

## Features

- Screen mirroring with H.264 and H.265 (HEVC) video decoding
- Audio streaming with AAC-ELD, AAC-LC and ALAC audio decoding
- Music streaming with track information, cover art, and playback controls
- Support for Picture-in-Picture, automatic resolution and mode switching
- Optional PIN authentication
- Video resolution, overscan, and frame rate control
- Audio latency control and support for software decoder fallback
- Debug overlay with real-time statistics (FPS, bitrate, codec, resolution, frame count, audio volume, etc.)
- Android native media session integration with notification controls

> [!WARNING]
> DRM content (e.g. from the Apple TV application) is not supported.

## Compatibility

- Android 7.0+
- Devices on the same subnet

## Implementation

This application uses the C-based [UxPlay](https://github.com/FDH2/UxPlay) library to implement the AirPlay/RAOP protocol, with a JNI bridge to the Android application layer. Audio is decoded via Android MediaCodec (AAC) or the Apple ALAC decoder (software fallback). Video is decoded via MediaCodec and rendered to a SurfaceView.

```mermaid
flowchart LR
    AppleDevice["Apple Device (Sender)"]
    UxPlay["UxPlay (C/JNI)<br/>RAOP + mDNS<br/>FairPlay"]
    AndroidApp["Android (Receiver)<br/>MediaCodec + AudioTrack"]

    AppleDevice -- "RAOP" --> UxPlay
    UxPlay --> AndroidApp
```

CMake is used for native C/C++ components under [`app/src/main/cpp`](app/src/main/cpp). Submodules must be initialized before building. 

```bash
git submodule update --init --recursive
./gradlew assembleDebug
```

Check out the [CI](https://github.com/jqssun/android-airplay-server/blob/main/.github/workflows/apk.yml) for more details on reproducible builds.

## Credits

- [UxPlay](https://github.com/FDH2/UxPlay) for the AirPlay/RAOP server implementation
- [ALAC](https://github.com/macosforge/alac) for the lossless audio decoder


---

Disclaimer: This project is not affiliated with Apple Inc.
