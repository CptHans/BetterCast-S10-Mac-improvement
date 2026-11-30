# CM USB accessory tunnel (AOA) — contract

Goal: replace `adb forward` on the wired Android path with our own raw USB channel (Android Open
Accessory v2), without touching the streaming protocol. Both ends bridge the USB link to a local TCP
socket, exactly like adb forward does today:

    Mac pipeline ──TCP──▶ 127.0.0.1:51825 (Mac AOATunnel) ══USB bulk══▶ Android AccessoryTunnel ──TCP──▶ 127.0.0.1:51820 (receiver)

The Tab S10 Ultra answers AOA protocol version 2 (verified 2026-11-30 with a read-only probe).

## Accessory identity (both sides must match)
manufacturer `CMST`, model `BetterCast`, description `BetterCast USB tunnel`, version `1`,
uri `https://git.cmst.hu/hans/bettercast`, serial `bc-aoa-1`.

## Mode switch (Mac)
Control requests on the Android device (any VID, chosen by the existing "Android (USB)" device pick):
`51` GET_PROTOCOL (IN, 2 bytes, must be ≥ 1) → `52` SEND_STRING index 0..5 (OUT, NUL-terminated) →
`53` START (OUT, no data). The device re-enumerates as VID `0x18D1`, PID `0x2D01` (accessory + adb;
`0x2D00` = accessory only). The accessory interface is interface 0 (class 0xFF), one bulk IN + one bulk OUT.
adb keeps working on its own interface of `0x2D01`.

## Link framing (USB bulk, both directions)
Every message on the bulk pipes is `[1 byte type][4 bytes BE length][payload]`:
- `0x01 OPEN`  (Mac → Tab, length 0): a local client connected on the Mac; Tab opens a TCP connection to
  127.0.0.1:51820 (TCP_NODELAY). If one is already open, the Tab closes it first.
- `0x02 DATA`  (both ways): payload bytes of the current session, in order.
- `0x03 CLOSE` (both ways, length 0): the sender's side of the session ended; the receiver closes its socket.
- `0x04 PING` / `0x05 PONG` (length 8, payload = sender's monotonic ns): link health / RTT probe.
Max DATA payload per message: 16 379 bytes (header + payload ≤ 16 384, the Android accessory request size).
Only one session at a time. DATA for no open session is dropped.

### Zero-length packets
A bulk transfer whose length is an exact multiple of the endpoint's max packet size (512 on USB 2.0, 1024 on
USB 3) does not complete on the reading side until more data arrives. The Mac MUST send a zero-length
packet after any OUT transfer whose length is a multiple of the max packet size. The Tab side pads instead:
if a message's total length is a multiple of 512, append one PING (13 bytes) after it in the same write.

## Fallback and switches
- Mac UserDefaults `cm.transport.aoa` (Bool, default **false** until verified): when true, "Android (USB)"
  tries the tunnel first; if the accessory is not ready within 8 s, it falls back to adb forward and logs why.
- Every state change is logged on both sides with the prefix `AOA:`.

## v2 (2026-11-30, after the first hardware test) — supersedes the framing section above
First hardware run: the Tab opened the accessory while the Mac was already streaming, read from the
middle of a message (`invalid frame length 215910991 for type 0x92`), dropped the link permanently and
waited for an attach that never came. v2 makes the link self-synchronising and handshaked:

- **Header is 6 bytes:** `[0xBC magic][type][4-byte BE length][payload]`. Max DATA payload 16 378
  (header + payload ≤ 16 384). Types: 0x01 OPEN, 0x02 DATA, 0x03 CLOSE, 0x04 PING, 0x05 PONG, **0x06 HELLO**.
- **Resync, never fail on framing:** a header is valid only if magic == 0xBC, type ∈ 1…6, and length fits
  the type (OPEN/CLOSE/HELLO: 0; PING/PONG: 8; DATA: 1…16 378). Otherwise drop ONE byte and rescan.
  Count skipped bytes and log one line per resync episode (`AOA: resynced after N bytes`).
- **HELLO (Tab → Mac, length 0):** the Tab sends it immediately after opening the accessory, and again in
  reply to every PING while it has no open session. On HELLO the Mac: if a local client is connected,
  sends OPEN (Tab closes any old socket and opens a fresh one to 127.0.0.1:51820) followed by any data it
  buffered; if no client is connected, does nothing.
- **Mac holds data until HELLO:** after (re)opening the USB interface, the Mac sends no OPEN/DATA until it
  has received a HELLO. Client data arriving before that is buffered (max 4 MB; on overflow close the local
  client). PINGs are sent every 500 ms until the first HELLO, then every 2 s.
- **Tab self-recovers:** when the USB link fails, the Tab retries `openAccessory` every 1 s for as long as
  UsbManager still lists the CMST/BetterCast accessory (no re-plug or attach intent needed).
- Padding rule unchanged (total write length % 512 == 0 → append a PING, now 14 bytes).
