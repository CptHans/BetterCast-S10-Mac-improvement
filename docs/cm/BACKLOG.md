# CM fork backlog

Measured baseline (2026-11-30, Tab S10 Ultra on USB 2.0 via dock, HEVC 1440x900 @ 120, AVE encoder):
~114-116 fps sustained under motion, Mac capture→encoded 8.8 ms, Tab decoder dwell 9.3 ms avg,
estimated ~30 ms glass to glass.

## Pen
- **Local pen tip** (user decision 2026-11-30): draw the S Pen tip/hover dot on the Tab so it tracks with
  no round trip. Do it only after the pen has been tested end to end. The macOS cursor stays the real
  macOS cursor, NOT drawn locally (would look wrong).
- Verify tilt direction (`StylusMath.azimuthFromOrientation`) with a tilt brush.

## Results 2026-11-30 (evening)
- Mac split (1440x900→2960x1848, AVE HEVC): SCK delivery ~0.6–1.6 ms, encode-queue ~0.05 ms, **AVE encode ~8–9 ms**.
- Tab decode benchmark (29-frame sample): decoder latency ~7.5 ms/frame, throughput 335 fps; display adds ~nothing.
- USB tethering: impossible (Samsung RNDIS only; no NCM; macOS has no RNDIS driver).
- **Custom AOA tunnel works** (docs/cm/AOA.md v2): link RTT 0.5–1.1 ms vs adb 4.1 idle / 7.6 loaded (p99 21 ms);
  0 resyncs, 0 invalid frames. Enabled with `defaults write com.bettercast.sender cm.transport.aoa -bool true`.
  Bugs fixed on the way: COM double pointer, double plugin release, SEND_STRING index in wIndex, ZLP read as EOF
  by Android, OUT buffer lifetime, IOBufferMutableData setLength crash, tunnel stopped on activity recreation.

- **Capture A/B (2026-11-30, AOA tunnel, 2960x1848 @120, full-screen test animation, 20 s each):**
  base (queueDepth 2, maxInFlight 2): 110/104 fps, frame age 8.8/9.6 ms, 0 drops; queueDepth 3: 110 fps, 8.3 ms
  (within base-to-base noise); maxInFlight 1: 93 fps, 364 source drops — worse; queueDepth 1: ScreenCaptureKit
  stops delivering (25 fps repeats) — unusable. Keep the defaults. Each variant switch rebuilds the virtual
  display and reshuffles the user's screens (locked the Mac once) — never run A/B while the user works.

- **Tab display stage measured** (SurfaceFlinger --latency, video layer on HWC overlay): decoded→on-screen
  ~22 ms (≈2.6 refreshes; panel presentation deadline 11.3 ms at 120 Hz). CM Notch overlay off: no change.
  Receiver UI window: not redrawing while streaming. Explicit "now" present time: 21.0 vs 22.2 ms (adopted).
  Revised end-to-end estimate ≈ 9 encode + 0.5 USB + 9 decode + 21 display ≈ 40 ms (+ Mac compositor frame).

- **Front-buffered video (default since 2026-12-01):** decoded frame drawn straight into a front-buffer layer
  (androidx graphics-core GLFrontBufferedRenderer, FrontBufferVideoView.kt). Frame available → drawn ~3.8 ms;
  visible within the current scanout (~4 ms avg, est.). Display stage est. ~21 → ~8 ms; total est. ~40 → ~27 ms.
  User: clearly faster, no tearing/flicker. Unbuffered finger input added too. No tunneled playback on this Tab
  (no decoder/XML declares it, sideband streams unused). Not yet verified end-to-end (slow-mo clock test pending).

## Latency ideas, measure first
1. Measure the adb forward tunnel cost (RTT + jitter at 50 Mbps) on the cable. If significant, try USB
   tethering (plain network over USB), then Android Open Accessory (custom raw USB channel) as the lean option.
2. Offline decode benchmark of a recorded stream (ByteBuffer output, no Surface) to split the 9.3 ms
   dwell into real decode time vs. waiting for an output buffer.
3. Mac capture tuning: ScreenCaptureKit queue depth / minimumFrameInterval / NV12 path; 1-2 ms at best.

Rejected: slice/sub-frame streaming (VideoToolbox emits whole frames; MediaCodec shows whole frames),
software encoders (too slow at this size/rate), MediaTek vendor keys (VPP off + CPU boost measured: no change).
