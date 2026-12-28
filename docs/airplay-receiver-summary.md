# Android TV AirPlay Receiver — Final Summary

Fork of `jqssun/android-airplay-server` (GPL-3.0), hardened for low-end Amlogic TV boxes.
Branch: `feat/android-tv-render-fixes`. Validated on **X96Air_P2** (Amlogic `franklin`, Android 9 / API 28).
Since 2026-12-28 the app runs from Android 7.0 (`minSdk 24`) and was also started on an **MXQ Pro**
(Rockchip RK3229 `rk322x_box`, Android 7.1.2 / API 25 that calls itself 12.0, 32-bit only, Mali-400,
1 GB of RAM that calls itself 8 GB): iPhone mirroring over the GL path, H.264 1560x720 at 60 frames a
second fed and drawn. That box follows its TV into `4096x2160p-30` (`/sys/class/display/HDMI/mode`),
so only 30 of those frames reach the screen until its output is set to `1920x1080p-60`; the 60 Hz
switch in the app is Amlogic-only. With Resolution on "Auto" the app asks the sender for the box's
1280x720 UI size. Not measured there yet: latency, a Mac as sender, a long session.

Two APKs are built since then (Gradle flavors `android7`: `minSdk 24`, armeabi-v7a; `android8`:
`minSdk 26`, three ABIs). The name in a sender's AirPlay list is no longer the fixed "Android AirPlay",
which made two boxes on one network indistinguishable: without a name typed in Settings it is the
box's Android device name (`Settings.Global` `device_name`), else `Build.MODEL` (`ServerName`, cut to
50 bytes so that "<device id>@<name>" fits one DNS label). The app log has `AirPlay name: …`.

## What works
- iPhone (iOS) + macOS screen mirroring, full **1920×1080**, hardware H.264 decode.
- **Sharpness on par with AirScreen** once macOS ramps the mirror bitrate up.
- No cursor trails, no permanent freeze in normal desktop use (~98% of frames rendered, near-zero drops).
- Correct colors (not the harsh "fake HDR" look), screen stays awake.

## Key findings (measured)
- **Bitrate ramps over a session:** macOS starts the AirPlay mirror around **~80 kbps** (soft/blurry)
  and ramps up to **~14 Mbps** as the session stabilises — hence "the longer it runs, the sharper it gets."
- **Same stream as AirScreen:** both receive H.264 1920×1080 SDR via the same `amlogic.avc.decoder`.
  AirScreen's edge is proprietary vendor decode tuning, not a higher-quality stream.
- **Advertised model does NOT control bitrate.** Tested advertising `AppleTV6,2` + srcvers `377.40.00`
  (vs default `AppleTV3,2`/`220.68`) — connected fine, ran 5h stable, but **zero sharpness change**.
  Bitrate is set by the macOS adaptive encoder (network + content), not the receiver's model string.
  Measured on wired LAN: idle/static screen ≈ **19–56 kbps** (soft, faint cursor ghosting), active use
  ramps to **2–4.4 Mbps** (sharp, ~0 drops). The "sharp" experience = sustained activity holding bitrate
  high; it cannot be forced up while the screen is static. Current advertised model: `AppleTV6,2`
  (kept — legacy features bitmap retained so the AirPlay-1 path still works).
- **H.265 mirror CANNOT be triggered from macOS (empirically tested).** The receiver already has full
  HEVC support (decode path in `VideoRenderer.kt`, feature bit 42 set, `DEF_H265_ENABLED=true`). Tested
  with every condition met: `AppleTV6,2` + multicodec bit 42 + Apple-Silicon **MacBook Air M2** sender +
  advertised display `3840×2160`. Result: macOS sent **4K but still H.264, never H.265**, and it was
  **not sharper** — because bitrate stayed adaptive/low (~50 kbps idle) and spreading the same bits over
  4× the pixels gives no detail gain (then downscaled to the 1080p panel). The Amlogic box decoded 4K
  H.264 fine (63fps, ~0 drops). Conclusion: macOS does NOT send HEVC for desktop *mirroring* to
  third-party receivers (the "4K→HEVC" rule is for AirPlay *video* streaming, not mirroring). Reverted
  advertised resolution to 1080p (auto) — 4K = 4× decode cost + heat + wedge risk for zero benefit.
  **This is the absolute ceiling of AirPlay-1 screen mirroring; do not re-try H.265/4K/model levers.**
- **AirPlay-1 sends IDRs rarely** → any dropped/skipped frame ghosts (cursor trails) until the next
  keyframe. Fix: feed every frame in order, never drop mid-GOP.
- **Amlogic HW decoder wedges** under sustained high-motion video (fed continues, output stops).
  A fresh IDR is needed to recover, which only a client reconnect provides.

## Render design (`VideoRenderer.kt`)
- Async `MediaCodec` (setCallback) → renders continuously, independent of input cadence.
- **Never drop an INPUT frame.** Mirror video is TCP (reliable, in-order) → nothing is lost on the wire,
  so any dropped frame is self-inflicted and breaks the H.264 reference chain (→ macroblock corruption
  until macOS's rare next IDR). On backlog, apply **backpressure** (the feed thread waits → TCP throttles
  macOS) instead of dropping. Only a genuine >1.5s decoder wedge hard-resyncs to a keyframe.
- **Decouple decode from display for low latency.** Decode every frame (references intact) but release
  stale frames WITHOUT displaying (`releaseOutputBuffer(index, false)`) when input is backlogged, to
  fast-forward to the newest — keeps input→display latency low during macOS multi-Mbps bursts. The stall
  watchdog keys off decoder OUTPUT (displayed + skipped), not displayed-only, so catch-up ≠ false wedge.
- Keyframe detection: 3-byte AND 4-byte Annex-B start codes; bounded keyframe-resync.
- Color: FULL-range BT.709; input buffer sized to the frame so 1080p keyframes aren't truncated.
- **GL pass (`GlSharpenRenderer`)** applies cheap contrast+saturation; the 5-tap unsharp is off by default
  (Mali GPU can't sustain it at 1080p60 — it throttled display to ~35fps and added lag).

## iPhone / multi-session faults (2026-12-25 — fixed in code; iPhone checked on the box; Mac: one short session)
Found by reading the code against upstream `jqssun/android-airplay-server`, which fixed the same faults
after this fork was taken. First run on the X96Air the same afternoon: see "iPhone on the box" below.

- **A "stopped" decoder was never stopped (inherited from upstream, all sessions).** `stopCodec()` ran
  `setCallback(null); stop(); release()` in one `try`. MediaCodec rejects `setCallback` on a running codec
  (`IllegalStateException`, see `kWhatSetCallback` in AOSP `MediaCodec.cpp`), the empty `catch` swallowed
  it, and `stop()`/`release()` were never reached. Every restart, surface change and session end left the
  old hardware decoder alive until the garbage collector finalized it, next to the new one. On a box with
  very few decoder instances this is the most likely reason a watchdog restart rarely un-stuck anything
  ("wedge beyond recovery → reconnect"). Each step now runs on its own, off-thread with a 2 s limit so a
  truly stuck `stop()` cannot hang the feed or the UI. Confirmed from AOSP source, not yet seen on the box.
- **The decoder outlived its stream.** It was only ever recreated when the display surface changed. A new
  frame size (iPhone rotation, an iPhone connecting after a Mac) was fed into the decoder configured for
  the old size — and this Amlogic codec, when configured size ≠ coded size, accepts input and emits
  nothing (the same behaviour documented for the unaligned 498 px width). Now: `setResolution()` drops the
  decoder on a size change and `endSession()` drops it when the mirror stream stops.
- **Stale keyframe across sessions.** `cachedKeyframe` survived until the server stopped, so a new session
  bootstrapped its decoder with the previous session's last IDR (wrong picture, possibly wrong size).
  It is now cleared with the stream.
- **Undecryptable packets were fed to the decoder.** UxPlay marks them (`data[0] = 1`); the JNI bridge
  ignored the mark. They are dropped and logged now (`video packet decryption failed`).
- **AES-CTR state not reset on re-key (UxPlay v1.73.6).** When the client re-SETUPs the mirror stream on
  a live connection, `mirror_buffer_init_aes()` kept the previous stream's keystream offset → every packet
  of the new stream decrypted to garbage. Patched at CMake configure time (the submodule stays on the
  public tag); see `app/src/main/cpp/CMakeLists.txt`.
- **GL viewport used the video size, not the surface size.** Portrait and rotated streams were drawn into a
  corner of the surface or cropped. The viewport now follows the real surface size every frame.
- **Frames dropped while the surface was not up yet.** At session start the first P-frames could arrive
  before the fullscreen surface existed and were thrown away, breaking the reference chain from the
  start. The renderer now keeps a *stream log*: every frame since the last keyframe, while that is short
  (≤300 frames / 16 MB, ~5 s). Any decoder started inside that window (late surface, the
  windowed→fullscreen surface swap right after connect, a watchdog restart) is primed with keyframe + log
  and is in sync at once. During the replay every 30th frame is shown, so the screen fast-forwards
  instead of staying black.
- **Watchdog ran with no decoder.** While frames arrived and no surface existed it counted "stalls",
  logged restarts and used up the restart budget in 12 s; it could also kill the decoder that was just
  started. It only counts while a decoder runs now, with one second of grace after a start.
- **Watchdog could not fire on a hard wedge.** When the decoder stops returning input buffers the feed
  thread is either blocked in backpressure or skipping frames for the keyframe wait, so the per-second
  stall counter never reached 2. A second backlog stall with no decoder output in between now restarts
  the codec. The restart cap (6) was also reset by every restart's own bootstrap keyframe; it now needs
  5 s of real output.
- **Crash paths.** A failing `MediaCodec` start in `setSurface` ran on the main thread uncaught, and a
  non-`IllegalStateException` in `_pumpInputs` escaped into the codec callback thread. Both are caught;
  a failed start is retried after 1 s and the half-built decoder is released.

Correction to the "Key findings" above: the build advertises **`AppleTV3,2` / srcvers `220.68`** — the
values of the public UxPlay tag the submodule pins. The `AppleTV6,2` experiment lived in a local-only
submodule commit that was dropped in v0.1.0-tvbox.

### Still open
- **Surface swap in mid-stream** (fullscreen / PiP toggle more than ~5 s after the last keyframe): the
  stream log is gone by then, so the new decoder gets the stale keyframe, waits 3 s for an IDR that
  macOS will not send, then decodes on a broken chain. Same as before this change. The real fix is
  upstream's design: a persistent decoder → SurfaceTexture pipeline that survives display-surface changes
  and only swaps the EGL window surface.
- **A decoder that wedges in mid-GOP** on high-motion macOS content still cannot be recovered cleanly:
  there is no way to ask the sender for an IDR. Whether it still happens once decoders are really
  released is the first thing to check on the box.
- The patched `mirror_buffer_init_aes()` does not free the previous AES context (upstream's patch does):
  it runs on the httpd thread and a client that re-keys without TEARDOWN would leave the mirror thread
  decrypting with freed memory. A few hundred bytes per re-key leak instead.

### What to look for in logcat when validating
`adb logcat -s VideoRenderer GlSharpenRenderer AirPlayNative AirPlayService`
- `resolution AxB -> CxD` then `Video codec started ... coded=…` on every rotation / new device.
- `decoder primed: N frames, in sync` after each start; `waiting for keyframe` means the stream log was
  already gone (expected only for a mid-stream surface swap).
- `decoder stop failed` / `decoder did not stop within 2000ms` — should never appear in a healthy run.
- `decoder input buffer capacity=N first frame=M` — settles whether `KEY_MAX_INPUT_SIZE` is honoured.
- `video: fed/s=… out/s=…` — `fed>0, out=0` for more than a few seconds is still a fault; note which of
  `decoder stuck (…)`, `video packet decryption failed`, `does not fit input buffer` precedes it.

## iPhone on the box (2026-12-25, measured)
An iPhone mirroring to the test build (`io.github.jqssun.airplay.iostest`) on the X96Air, about 50 minutes
over several connections, H.264 and H.265.

**What held up.** Every rotation and every switch into or out of the Photos video mode gave
`resolution AxB -> CxD`, `Video codec started`, `decoder primed: 1 frames, in sync` within about 0.2 s.
Over more than 17,000 H.264 and 17,000 H.265 frames: `queue=0`, `dropped=0`, decoded = fed, and no
watchdog, `decoder stuck` or `decoder did not stop` line. Not exercised: a Mac sender, the AES re-key
path, the undecryptable-packet drop, the watchdog.

- **Black screen with sound on connect.** Log: `video_pause`, `Video size: 0.0x0.0`, UxPlay's
  `received type 0x01 packet with no payload`, `mirror running: 0`, then audio only. When mirroring starts
  while the iPhone has no picture to send (it was in the Photos video player), its first codec packet is
  an empty "stream stops" marker (`packet[6]` 0x56/0x5e, no payload). UxPlay takes any empty codec packet
  as "codec not advertised" and ends the mirror thread; UxPlay master does the same. Patched at configure
  time (`uxplay_patched_source` in `app/src/main/cpp/CMakeLists.txt`): an empty packet on a suspended
  stream is skipped and the stream waits for the resume. Seen working at 16:06: the same empty `56`
  marker came first, `video_resume` followed 0.3 s later and the picture came up.
- **The picture size is the iPhone's choice.** It fits its whole 19.5:9 screen into the display size the
  receiver advertises (`resolution` pref; `auto` = the TV, 1920x1080). With 1920x1080 it sends portrait
  498x1080 and landscape **1920x886** (H.264), never 1920x1080. With `2340x1080` it switches to H.265 and
  sends landscape **2340x1080**, so the 16:9 middle is real 1920x1080; the box decodes that at 30 fps with
  no backlog. A Mac given 2340x1080 lays out a 2340x1080 desktop (H.264), which the TV can only show
  letterboxed at 1920x886, so that size must not go to every sender.
- **Display size per sender** (`_report_client_request` in `android_raop_callbacks.c`,
  `nativeSetPhoneDisplaySize`). With UxPlay's debug log on, the order of an iPhone's requests is: `GET
  /info` with the `txtAirPlay` qualifier (TXT record only), pairing, the first `SETUP` (which names the
  sender's `model`), and only then the full `GET /info` that carries the display size. The model is
  therefore known in time. With `resolution` = `auto` an `iPhone*` model is told its own 19.5:9 shape at
  the TV's height (2340x1080), every other sender the TV's size; a size set by hand goes to every sender.
  Seen on the box: `sender Mac14,2: display size 1920x1080` then a 1920x1080 H.264 stream filling the TV,
  and `sender iPhone15,4: display size 2340x1080` then 498x1080 / 2340x1080 H.265. Not seen yet: a Mac
  connecting straight after an iPhone (it relies on the Mac following the same request order).
- **Fill the screen** (`auto_fill`, default on; `MirroringView.videoBox`,
  `GlSharpenRenderer._checkOverhang`). A picture that does not have the TV's shape is letterboxed. When
  the part a cover-zoom would cut off is black (a 16:9 film inside the phone's 19.5:9 frame), the view
  takes the whole screen and the GL pass crops. Every 6th frame the renderer draws the picture into a
  480x270 corner and reads back the two bands that would be cut: 6 black checks in a row switch to fill,
  2 non-black ones switch back, so player controls that show up in the bands bring the whole picture
  back. Log: `side bands black (8% each) -> picture can fill the screen` / `bands in use -> whole
  picture`. Both directions seen on the box, also on a turned picture (`top and bottom bands black`).
  A small thing that stands still in a band counts as black (`StillMarkFilter`, 2026-12-28): a YouTube
  channel logo sits in the phone's right bar for the whole film and kept the picture from ever
  filling. Each band is cut into 64 cells; a cell lit without a break for 3 s is left out, as long as
  a band has at most 6 of them lit, so controls that come and go still bring the whole picture back.
  Log: `still mark in the bands (3 cells) -> counts as black`, seen on the MXQ Pro with a logo of
  about 60x60 px: the picture filled half a second later and stayed filled for the minute watched.
  Not measured: how many cells YouTube's own controls light. Up to 6 per band, held for 3 s, would be
  taken for a mark and cut off (to measure: hold the controls 4 s on a film without a logo and read
  the cell count in that log line). A cell next to a logo that flickers around the 3-pixel threshold
  would make the picture pump: `bands in use` / `side bands black` repeating while the mark stays.
  Both bands are now read and scanned in full at every check, which costs more than before while
  the bands are in use (a portrait phone); the cost was not measured.
- **Rotate button** (first of the three overlay buttons; `VideoRenderer.rotate`, drawn as a UV rotation
  in `GlSharpenRenderer._drawPicture`). In the Photos video mode the iPhone composes the frame itself at
  the full advertised size. One clip arrived, every time, as a 9:16 strip with its content turned 90°
  clockwise, while another clip opened the same way seconds earlier (phone upright, same session) arrived
  upright. So the iPhone treats that clip as a portrait video although its content is landscape: the
  orientation stored with the clip, not anything the receiver does. **The stream says nothing about it:**
  with a temporary dump of the whole 128-byte codec-packet header, the two clips' headers were identical
  byte for byte apart from the timestamp, and so were their VPS/SPS/PPS. The receiver therefore cannot
  tell such a clip from a real portrait video, and a turn has to come from the viewer. One press turns
  the picture a quarter turn counter-clockwise (seen on the box: that clip came upright and filled the
  screen). The turn lasts until the stream changes size or ends (`picture back to 0 degrees` in the log):
  leaving a clip for the phone's portrait mirror drops it. Dropping it at every stream restart was tried
  and was wrong, because pausing a clip on the phone restarts the stream at the same size and the viewer
  had to turn the clip again. The lasting fix is on the phone: rotate the clip in Photos' editor. Cause confirmed by the owner: the clip was started with the phone upright and
  the phone was turned during the recording (an iPhone fixes a clip's orientation when recording starts).
- **TV remote:** the three overlay buttons take focus from the arrow keys; Right then OK presses the
  rotate button (seen with simulated key events). The stock focus mark is invisible on a picture, so the
  selected button gets a light disc behind it (`OverlayButton` in `MainScreen.kt`).
- **Codec-packet header, bytes 48-55** (UxPlay's "unidentified extra header data"): two floats that look
  like the picture's x/y offset inside the advertised display. 0, 0 for a full 2340x1080 frame;
  921, 0 for the 498x1080 portrait mirror, and (2340 - 498) / 2 = 921.
- **UxPlay debug log on demand:** `adb shell setprop debug.airplay.log 7`, then restart the app (the
  property is gone after a reboot; default is 3, errors only). It logs every packet, so use it for one
  debugging session and set it back.
- **Stalls of a few seconds followed by a catch-up were not the decoder** (`queue=0` throughout). Ping
  from the box to the iPhone every 0.5 s for 25 minutes: 8% lost, median 74 ms, 5% above 1.3 s, worst
  4.6 s. Three of the six feed gaps over 2 s inside a running stream coincide with round trips of
  1.5-2.3 s; the other three had normal ping (an iPhone also sends nothing while its screen is static).
  The box's Wi-Fi chip is an RTL8188F, 2.4 GHz only, and its Ethernet port had no cable. Not separated:
  which Wi-Fi hop is the bad one, the phone's or the box's. First thing to try: wire the box.

**Second network, 2026-12-26 (same build, box rebooted by the owner):** the app was started by the
boot broadcast (service created in the background about a minute after power-on) and an iPhone then
mirrored H.265 2340x1080 at 60 fps for five minutes, no frame dropped, queue 0. Every fault of that
morning was the box's Wi-Fi (RTL8188F, 2.4 GHz), not the app:
- The access point disconnected the box ten times in twelve minutes (deauth reason 3 / disassoc
  reason 1 from the AP; twice the box gave up itself when DHCP did not answer after re-association).
  Android then aborts every socket on the interface: `recv error 103: Software caused connection
  abort` on the mirror and control sockets, `Client disconnected`. The iPhone keeps showing
  "connected" and plays on from its own speaker.
- With a Mac mirroring: box to router over Wi-Fi 44% ping loss, 321 ms average, 2 s worst; Mac to
  router over cable 0% and 2.6 ms. Frames reached the box at 2-62 per second and were shown as they
  came (queue 0, nothing dropped); the Mac lowered its bitrate to 1-3 Mbps. Seen by the viewer as a
  delayed mouse pointer. The Mac session itself held for 29 minutes, until the cable came up.
- The box's Ethernet port reported no carrier from boot (09:13) until about 10:03 although the owner
  had a cable in; it then came up at 100 Mbps and stayed up. What changed at 10:03 is not known
  (re-seated or other cable, other router port).
- A Mac that connected after iPhone sessions, in the same app run, got `display size 1920x1080`: the
  iPhone's 2340x1080 does not stick.

The app holds a multicast lock but no high-performance Wi-Fi lock; whether one would help this
driver is not tested.

**Same day, box on cable:** box to router 0% loss, 3 ms; Mac to box 0% loss, 1.9 ms average, 3.7 ms
worst. A Mac then mirrored H.264 1920x1080 for 25 minutes (ended by an app install, not by a fault):
30 frames per second on a still desktop, 50-60 while the picture moved, queue 0, nothing dropped,
about 2.4 Mbps. The owner still saw the mouse pointer lag. Network and queueing are ruled out by the
numbers above; what is left is the sender's capture and encode, the decoder, the GL pass and the
TV's own processing. From the counters in the `video:` log line, the number of frames fed but not
yet out of the decoder stayed at 3 while the rate was 26-35 fps (185 of 214 seconds read), which
would be about 0.1 s; this is read from counters and may include one or two inputs that are not
pictures, so it is an estimate.

To measure it, the working tree logs how late frames are against the sender's time stamp at three
points (`LatencyMeter.kt`; `late(ms avg/max): arrive=… decoded=… drawn=…` at the end of the `video:`
line) and dumps the first 96 bytes of each keyframe (`keyframe head:`) so the SPS can be read. The
stamp is the sender's, converted to the box's clock by UxPlay, so the three figures share one unknown
offset; the differences between them do not. The meters are a diagnostic and have not been reviewed.

**Measured with it, Mac on the wired box (16:50, H.264 1920x1080, 31 seconds at 50-70 fps, 1,836
frames, none dropped, queue 0):**

| Point | ms after the stamp (average) | Stage |
|---|---|---|
| frame reaches the app | -85 (before the stamp) | sender + network: not late |
| decoder gives it back | +5 | decoder: 90 ms |
| `eglSwapBuffers` returns | +53 | GL pass and swap: 48 ms |

So about 139 ms inside the box before the display system has the picture, with single seconds up to
480 ms; after that come one or two screen refreshes and the TV's own processing, which the box
cannot measure. The earlier estimate from counters (three frames held) was the same delay seen at
30 fps. The decoder holds frames although the stream forbids reordering: the Mac's SPS carries
`bitstream_restriction` with `max_num_reorder_frames = 0` and `max_dec_frame_buffering = 1`, and the
iPhone's H.265 SPS has `max_num_reorder_pics = 0`. Rewriting the SPS would therefore change nothing.

Two changes were made for it (built 16:55, on the box since 17:35):
- `vendor.low-latency.enable = 1` on the decoder's format. The box's decoder lists that option when it
  is created (`OMX-VENDOR-EXT: vendor.low-latency{{ enable : Int32 }}` in logcat).
- `eglSwapInterval(0)` in the GL pass, so a swap no longer waits for the display.

**Measured with both, same Mac on the wired box (session from 18:53, H.264 1920x1080; the screen was
mostly still, so 47 seconds carried frames in 45 minutes: 8 s at 50-70 fps, 10 s at 36-49, 27 s at
24-35; the session's first second is left out):**

| Stage | Before (16:50) | With both changes |
|---|---|---|
| decoder (arrival to output) | 90 ms | 22 ms |
| GL pass and swap | 48 ms | 10 ms |
| arrival to swap | 139 ms | 31-33 ms |
| worst single frame, arrival to swap stamp (`drawn` max) | 483 ms | 113 ms |
| frames fed / shown / dropped | 1,962 / 1,877 / 0 | 1,742 / 1,740 / 0 |

The three rate bands agree within 2 ms. The split per change is by stage and not from testing each
change alone: both went into one build, and a GL thread that waits in a swap can also hold back the
decoder's output. `eglSwapInterval(0)` was accepted (no refusal logged). The 85 frames the old build
decoded without showing were the catch-up skipping late frames; with the delay gone it skipped none.
Not judged yet: how the pointer feels to the owner, and whether moving video is as smooth without
the swap waiting for the display (frames can now be replaced before they are shown, and nothing in
these figures shows judder). Log: `.takumi/outputs/artifacts/box-logcat-261226-latency-4-lowlatency.log`.
A second reading in the same session (19:41-19:45, 17 s at 50-70 fps, 992 frames) gave the same:
decoder 21 ms, GL pass and swap 8 ms, arrival to swap 29 ms, worst 56 ms, none dropped. The owner's
verdict on the pointer: "a little less delay".

**After the swap: the HDMI mode (found 19:46, not changed).** The box was sending `2160p30hz` to the
TV (`/sys/class/display/mode`; `vinfo` 29.97 Hz), the TV's preferred mode: on that HDMI port it
offers 4K at 24/25/30 Hz only, and 1080p up to 60 Hz. The app draws 1920x1080 either way, the box
scales it. Two costs, read from `dumpsys SurfaceFlinger --latency` on the app's SurfaceView during
60 fps mirroring (127 frames): frames reach the screen 33 ms apart, so half of a 60 fps stream is
never shown; and a frame is on screen 110 ms on average after it was queued (median 121, 29-152),
about three refresh periods. With the 29 ms before the swap that is about 140 ms in the box, most
of it now behind the app. SurfaceFlinger itself reports a 20 ms refresh period, which does not match
the panel. Expected from `1080p60hz`, not measured: the same number of periods at 16.7 ms each, so
roughly 55 ms less, and twice the picture rate. The mode node is writable by `system` only, so the
change goes through the box's Settings (Display, screen resolution, auto-best off) or the TV is set
to offer 4K at 60 Hz on that port. Sample: `.takumi/outputs/artifacts/box-surfaceflinger-latency-261226-1946-2160p30.txt`.

**Changed to `1080p60hz` at 19:58 (owner agreed), and measured:** frames reach the screen 17 ms
apart and a frame is on screen 31 ms on average after it was queued (three samples of 126-127
frames: 29.9-31.4 ms, range 14-49), against 110 ms before. The stream at that moment was an iPhone's
(H.265 498x1080), not the Mac's. In the box that leaves about 29 ms to the swap plus 31 ms to the
screen, against about 139 + 110 ms the same afternoon.

The change was made from the app's own uid and SELinux domain, without root: Amlogic's
`SystemControlManager.setMboxOutputMode()` from the box's `/vendor/framework/droidlogic.jar`, run in
`app_process` with `LD_LIBRARY_PATH=/vendor/lib:/system/lib` (the jar's JNI library is in
/vendor/lib, which an app class loader does not search on Android 9), after setting
`ubootenv.var.is.bestmode=false` so the box stops following the TV's preferred mode. It works here
because this box runs SELinux permissive (`getenforce`), which also lets the app read the two sysfs
nodes. The box now stores `hdmimode=1080p60hz`; to go back: Settings, Display, auto-best on.

**In the app (`display/AmlogicHdmiMode.kt`, on the box since 20:13):** at server start and when
a sender connects, the service reads the mode; below 50 Hz it picks a faster mode the TV offers
(same height at 60 Hz, else 1080p60, then the 50 Hz ones, then 720p) and asks systemcontrol for it
through a helper process whose entry point is the app's own APK (`AmlogicModeCli`). Setting
"Raise a 30 Hz HDMI output to 60 Hz", on by default. When the mode stays slow (setting off, nothing
faster offered, or the call fails) the waiting screen says so and offers the box's display settings.
Seen on the box, with the output put back to `2160p30hz` for the test: with the setting off the
app logged `HDMI output is 2160p30hz (1080p60hz is offered, changing it is switched off)` and the
waiting screen showed the notice and its button; with the setting on it logged `HDMI output changed
from 2160p30hz to 1080p60hz` 1.8 s after `Server started` and the notice was gone. The button first
opened Android's own display page, which has no resolution entry on this box; it now asks
`com.droidlogic.tv.settings` first (that page has "Screen resolution"; the intent was checked with
`am start`, the button itself was not pressed again). The setting was switched by editing the
preferences file, not through the settings screen. Not seen: the check when a sender connects.
Not written: the standard-API route (`preferredDisplayModeId`) for boxes that list more than one
mode; a 64-bit userspace is handled in code and untested. Build:
`.takumi/outputs/artifacts/app-debug-hdmi60-261226-2011.apk`.

**A sender that leaves the network (iPhone, 16:32-16:45):** the session started slowly (first frames
4.7 s after their stamp) and after 16:33 no frame came. At 16:35:47 the mirror stream ended with
`raop_rtp_mirror error in recv: 110 Connection timed out`; neither the box nor the Mac could reach
the phone's address any more. UxPlay reports a lost sender only for "connection reset", so the
session stayed: last picture on the TV, client still counted, the control connection waiting for
TCP to give up (it was still open ten minutes later). Two faults were fixed for this:
- Every hard error on the mirror stream now counts as a lost sender, and the app acts on UxPlay's
  `conn_reset`, which it only logged before: it stops and restarts the httpd thread on the same port
  (`nativeResetConnections`), as UxPlay's own program does, which closes every connection through
  the normal path. Built, not yet seen working on the box.
- While the session hung, a stack dump of the app was requested for diagnosis (`kill -3`). Android
  signals every thread for that, `select()` in UxPlay's httpd thread returned EINTR, and UxPlay took
  it for a failure and ended the thread: process alive, name still advertised, nothing listening on
  port 7000 until the app was restarted (16:45:34-16:47:17). Android does the same on its own when it
  collects traces for an ANR report. `select()` and `recv()` in the httpd, mirror and audio threads
  now carry on after EINTR. Tried on the box at 18:36 with no sender connected: the app logged
  `reacting to signal 3` and `Wrote stack traces`, port 7000 kept listening and took a new
  connection. That exercises the httpd thread only; the mirror and audio threads need a session.

Why the phone left the network is not known. Other devices on that Wi-Fi renewed their addresses in
the same minutes, and the same access point had disconnected the box ten times that morning.

**Open after this session:** the owner's verdict on the pointer at 60 Hz, and the delay figures of
a Mac session at 60 Hz; whether swapping without waiting costs smoothness on moving video; the lost-sender
path seen working, and the EINTR handling during a session;
a session that is only sound has no stream keep-alive, so a sender lost in that mode is still held
until TCP gives up; a Mac session longer than 25 minutes on the wired box; whether the
picture comes up over the launcher by itself when a sender connects to the boot-started app (it was
on screen, the log of that moment was gone); the turn surviving a pause on the phone (changed after
the last test, built and installed, not tried). Since 2026-12-25 the box carries one
build of this project, `io.github.jqssun.airplay.iostest` (the owner had the old stable copy and the
`iphonetest` copy removed), so nothing of ours competes for port 7000 at boot; AirScreen is still
installed and would if it were opened.

**From the code review of 2026-12-25 (read from the code, nothing run on a device; full report in
`.takumi/outputs/reports/261225-ios-mirroring-fixes-review.md`, not committed):** no crash, deadlock or
leak found. Left as they are, because the box was off and any change would no longer be the build that
was checked on it:
- The iPhone size (2340x1080, sent as H.265) is set for every iPhone whenever Resolution is "Auto",
  with no check that the device's H.265 decoder supports that size and no check that the screen is
  landscape. Fine on the X96Air; on a device with a weaker or software-only H.265 decoder the picture
  can fail until Resolution is set by hand. Wanted: ask `MediaCodecInfo.VideoCapabilities` first and
  keep the display size when the answer is no.
- The build is still the test app (`io.github.jqssun.airplay.iostest`, "AirPlay iOS Test"). It
  installs next to v0.1.0 (`io.github.jqssun.airplay`), and both use the name "Android AirPlay" and
  port 7000. The owner decides whether the next release goes back to the main id.
- `rotate()` only stores the turn; it shows with the next decoded frame, so on a paused clip the view
  resizes at once and the picture turns when the phone sends a frame again.
- The auto-fill verdict is not reset by a turn: a filled landscape film that is turned stays
  cover-cropped for about 0.4 s (two band checks).
- The black-band check (two `glReadPixels` every 6th frame) also runs with "Fill the screen" off and
  in the windowed view, where its result is not used.
- With `debug.airplay.log` raised, UxPlay's debug lines show as errors and its errors as info: the
  log callback in `native_bridge.cpp` reads the syslog-style levels the wrong way round (older code).

## History note
The earlier "sharpness is hên xui / low bitrate" theory was superseded (2026-07): the real recurring faults
were **macroblock corruption** (from dropping frames on overflow) and **lag** (from the GL unsharp GPU
bottleneck + oversized backpressure buffer). Both are fixed above. See README changelog v0.1.0-tvbox.

## Known limitation
- **Sustained high-motion video (e.g. YouTube fullscreen)** can wedge the Amlogic HW decoder beyond
  watchdog recovery → **disconnect + reconnect** the mirror to clear it. Inherent to this cheap SoC +
  the open-source AirPlay-1 path. (Matching AirScreen here would require AirPlay 2, which is not openly
  implemented.)

## Operating notes
- **Boot auto-start:** works on the X96Air_P2 (`BootReceiver` + `boot_auto_start` pref, default ON).
  Measured over two reboots on 2026-12-25. Android hands `BOOT_COMPLETED` to one app after another:
  filters with a priority first, then system apps, then the rest by package name, and this box has
  about 60 receivers. At the default priority the app's turn came 2 min 12 s after the home screen
  (3 min after `adb reboot`); with `android:priority="999"` on the filter it comes 14 s after the home
  screen and the server is up 69 s after `adb reboot` (`AirPlayBoot` log line). Only the service
  starts: the TV stays on the launcher and the service opens the picture when a sender connects.
  The older note here ("the ROM does not deliver boot broadcasts to sideloaded apps") was wrong; it
  most likely came from looking too early, or from an app in the *stopped* state. Android gives no
  boot broadcast to a stopped app, i.e. one never opened since install or stopped with
  `am force-stop` / "Force stop": open it once and the next boot starts it.
- **Box tuning (2026-12-25, measured over adb, no root):** ten minutes after boot the box is not short
  of anything: CPU about 90% idle, 1.1 GB of its 2 GB RAM available, zram barely used. What costs time
  is the boot itself (53 user-installed apps, about 25 of them started by the boot broadcast, the queue
  takes 2.5 minutes) and storage (`/data` was 89% full). Done: animation scales 1.0 -> 0.5
  (`settings put global window_animation_scale|transition_animation_scale|animator_duration_scale`,
  undo with 1.0); `pm trim-caches 8G` freed 1.1 GB (89% -> 78%, mostly Google Photos and Facebook
  caches; Google Photos still holds 2.1 GB of data, Facebook 0.8 GB); `sm fstrim`; the AirPlay debug
  build was the only app left uncompiled (`verify`), so `cmd package compile -m speed -f
  io.github.jqssun.airplay.iostest`, to be repeated after every `adb install`. Heat: the SoC idles at
  59-64 C; thermal policy `power_allocator` with trip points 60 (monitoring starts), 75 (the
  temperature it holds by limiting CPU/GPU speed), 85 and 110 C. Only the idle box was logged (2.5
  minutes, 58.5-65.5 C, no speed limit active,
  `.takumi/outputs/artifacts/box-temperature-261225-1729.txt`). While mirroring (2026-12-26, 30
  minutes of iPhone H.265 2340x1080 at 60 fps and then Mac H.264 1080p, 75 readings): 46-62 C, no
  speed-limit step ever active, CPU at top speed throughout. Heat is not what stalls the picture. The load average of about 3 on the idle box is two kernel threads (`videosync`,
  `hdmi_cec_loop`) that wait uninterruptibly, not work. Not done, the owner's call: removing or
  disabling apps that start at boot.
- **One receiver at a time:** AirScreen and this app both bind AirPlay port 7000 — stop one before the
  other (`adb shell am force-stop com.ionitech.airscreen`).
- **Harsh/oversaturated colors?** Turn OFF the box's SDR→HDR: open
  `com.droidlogic.tv.settings/.display.DisplayActivity` → **SDR to HDR → Off**
  (`adb shell am start -n com.droidlogic.tv.settings/.display.DisplayActivity`).
- **Box sleeps / HDMI drops to "no signal" or CVBS:** the app holds `FLAG_KEEP_SCREEN_ON`; if it still
  happens, the box's display subsystem can degrade after long use — **reboot the box** to clear it
  (`adb reboot`). A fresh boot restores clean 1080p60 mirroring.
- **Connecting with ADB over the network** (checked on the box 2026-12-25): this firmware has no
  "Network debugging" option in any of its settings apps. `adbd` listens on TCP 5555 from boot whenever
  **USB debugging** is on (Settings → Device Preferences → Developer options), so nothing has to be
  re-enabled after a reboot. What does change is the IP (DHCP, or a different network), which is what
  makes a saved `adb connect <old-ip>:5555` fail. Connect by name instead, with the Mac on the same
  network as the box:
  ```bash
  adb connect Android.local:5555        # the box's mDNS hostname, no IP needed
  dns-sd -G v4 Android.local.           # if you want the current IP (Ctrl+C to stop)
  dns-sd -B _adb._tcp local.            # lists "adb-1234567890" when the box is on and ADB is reachable
  ```
  `Android.local` is a generic name: on a network with other Android devices it can resolve to someone
  else's device (seen on an office LAN, 2026-12-25, while the box was on another network). Before
  installing anything, check it is the box: `_adb._tcp` lists `adb-1234567890`, or
  `adb shell getprop ro.product.device` prints `franklin`.

## Build / install
See `docs/build-setup.md`. Quick: `./gradlew assembleDebug` →
`adb install -r app/build/outputs/apk/debug/app-debug.apk`.

## Distribution
GPL-3.0 + reverse-engineered FairPlay → sideload only (not Play-Store eligible). Free, no time limit.
