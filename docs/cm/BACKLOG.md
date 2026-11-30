# CM fork backlog

Measured baseline (2026-11-30, Tab S10 Ultra on USB 2.0 via dock, HEVC 1440x900 @ 120, AVE encoder):
~114-116 fps sustained under motion, Mac capture→encoded 8.8 ms, Tab decoder dwell 9.3 ms avg,
estimated ~30 ms glass to glass.

## Pen
- **Local pen tip** (user decision 2026-11-30): draw the S Pen tip/hover dot on the Tab so it tracks with
  no round trip. Do it only after the pen has been tested end to end. The macOS cursor stays the real
  macOS cursor, NOT drawn locally (would look wrong).
- Verify tilt direction (`StylusMath.azimuthFromOrientation`) with a tilt brush.

## Latency ideas, measure first
1. Measure the adb forward tunnel cost (RTT + jitter at 50 Mbps) on the cable. If significant, try USB
   tethering (plain network over USB), then Android Open Accessory (custom raw USB channel) as the lean option.
2. Offline decode benchmark of a recorded stream (ByteBuffer output, no Surface) to split the 9.3 ms
   dwell into real decode time vs. waiting for an output buffer.
3. Mac capture tuning: ScreenCaptureKit queue depth / minimumFrameInterval / NV12 path; 1-2 ms at best.

Rejected: slice/sub-frame streaming (VideoToolbox emits whole frames; MediaCodec shows whole frames),
software encoders (too slow at this size/rate), MediaTek vendor keys (VPP off + CPU boost measured: no change).
