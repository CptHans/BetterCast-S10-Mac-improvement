# CM fork — Mac ⇄ Android wire contract additions (on top of upstream v24)

Both sides MUST follow this file exactly. Anything not listed here is unchanged upstream v24 behaviour.
All new JSON fields are optional; omit them (null) when not applicable. Android's
kotlinx `Json` must NOT encode null defaults (`explicitNulls = false` or `encodeDefaults = false`
with `null` defaults), so older Macs still decode the events.

## 1. Stream FPS control packet (Mac → Android, video channel)

Same framing as video/audio on the TCP video stream: `[4-byte BE length][type byte][payload]`.

| type byte | meaning | payload |
|---|---|---|
| 0x01 | video (unchanged) | |
| 0x02 | audio (unchanged) | |
| **0x03** | **stream FPS** | 2 bytes, big-endian UInt16: 30, 60 or 120. Any other value: ignore + log. |

Mac sends it (a) right after a pipeline starts, before the first keyframe, and (b) whenever the
pipeline's FPS changes. Android: request the matching native display mode / `Surface.setFrameRate`,
set the decoder operating rate, keep the stream running across 60↔120 changes. On UDP transports the
Mac does not send it; Android keeps its default (120 on wired, else v24 behaviour).

## 2. HDR / Main10 (no new packets)

HDR and 10-bit are signalled only by the HEVC bitstream itself (SPS profile = Main10, VUI
colour_primaries = 9 (BT.2020), transfer_characteristics = 16 (PQ) or 18 (HLG)). Android parses
the SPS (HevcSpsParser) and configures MediaCodec + window colour mode from it.

## 3. Stylus (Android → Mac, InputEvent JSON)

Existing fields keep their meaning. Stylus events are ordinary InputEvents with these extra fields:

| field | type | meaning |
|---|---|---|
| `pressure` | Double 0…1 | **Presence marks the event as stylus.** 0 while hovering, >0 in contact. On Android `MotionEvent.getPressure()` clamped to 0…1. |
| `altitude` | Double, radians | Angle between pen and screen surface. π/2 = upright. Android: `π/2 − AXIS_TILT`. |
| `azimuth` | Double, radians | Direction, in the screen plane (y axis points DOWN, angle measured from +x toward +y), from the pen tip toward the pen's top end. Android: `AXIS_ORIENTATION − π/2` (orientation 0 = pen top points to the screen top) — keep the conversion in ONE function `StylusMath.azimuthFromOrientation()` so the sign can be flipped after the manual tilt check. |
| `inRange` | Bool | Sent by receivers that report hover (Android always sends it on stylus events). `true` = pen is touching or hovering. A stylus `mouseMove` with `pressure = 0, inRange = false` means **the pen left hover range**. When absent (iPad/older receivers) the Mac keeps legacy behaviour: `leftMouseUp` ends proximity. |
| `eraser` | Bool | `true` when `getToolType() == TOOL_TYPE_ERASER`. Omit otherwise. |
| `clickCount` | Int | On pen down/up: 2 when this tap is within `ViewConfiguration.getDoubleTapTimeout()` and `getScaledDoubleTapSlop()` of the previous pen tap, else omit (=1). |

Event sequence for one pen interaction (Android):

1. Hover enter / hover move → `mouseMove {pressure: 0, inRange: true}` (every historical sample, oldest first).
2. Tip down → `leftMouseDown {pressure, altitude, azimuth, inRange: true}`.
   If the side button (`BUTTON_STYLUS_PRIMARY`) is held at tip-down → `rightMouseDown` instead (same fields).
3. Moves in contact → `mouseMove {pressure, altitude, azimuth, inRange: true}` for EVERY historical sample, then the current one.
4. Tip up → `leftMouseUp` (or `rightMouseUp` if the stroke began as right) `{pressure: 0, inRange: true}`.
5. Hover exit → `mouseMove {pressure: 0, inRange: false}` once.

Down/up events are "critical" (sent 3× over UDP with the same eventId, as v24 does); moves are sent once.

Mac behaviour (implemented on the Mac side, listed so Android knows what to expect):
- First stylus event for a connection → tablet proximity ENTER (pointer type pen, or eraser if `eraser`). A change of `eraser` while in range → proximity EXIT then ENTER with the new type.
- Every stylus event → CGEvent mouse event, subtype tabletPoint, with `.mouseEventPressure`, `.tabletEventPointPressure`, `.tabletEventPointButtons` (1 while tip down, 2 while right/side, 0 hovering), tilt X/Y, device id. `clickCount` → `.mouseEventClickState`.
- `inRange == false` → proximity EXIT. Connection closed → release held buttons and EXIT.
- Finger events (no `pressure`) are unchanged. Android is responsible for palm rejection.
