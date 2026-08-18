# BetterCast Desktop Receiver — Build Instructions

Cross-platform C++ receiver for Windows and Linux.

## Prerequisites

### Windows
1. **Qt 6.5+** — Install via [Qt Online Installer](https://www.qt.io/download-qt-installer)
   - Select: Qt 6.x → MSVC 2019/2022 64-bit, Qt OpenGL Widgets
2. **FFmpeg** — Install via [vcpkg](https://vcpkg.io/) or pre-built binaries
   ```powershell
   vcpkg install ffmpeg:x64-windows
   ```
3. **CMake 3.20+** — Included with Visual Studio or install separately
4. **Visual Studio 2022** (Community edition is fine) — C++ Desktop workload
5. **(Optional) Bonjour SDK** — For mDNS auto-discovery
   - Install [Bonjour SDK for Windows](https://developer.apple.com/bonjour/)

### Linux
1. **Qt 6.5+**
   ```bash
   sudo apt install qt6-base-dev qt6-opengl-dev  # Debian/Ubuntu
   ```
2. **FFmpeg**
   ```bash
   sudo apt install libavcodec-dev libavutil-dev libswscale-dev
   ```
3. **Avahi** (for mDNS)
   ```bash
   sudo apt install libavahi-compat-libdnssd-dev
   ```
4. **CMake 3.20+**
   ```bash
    sudo apt install cmake
    ```

### Garuda / Arch Linux Wayland Sender (optimized Android receiver)

The Linux sender uses **Qt 6.8+ screen capture** (the API begins in Qt 6.5,
but Qt 6.8 added the required Wayland implementation), which delegates Wayland
permission and PipeWire transport to `xdg-desktop-portal`. It sends **HEVC** to
the optimized Android receiver, preferring NVIDIA NVENC and falling back to
`libx265` only when NVENC cannot be opened.

Install the required build/runtime packages:

```bash
sudo pacman -S --needed base-devel cmake ninja qt6-base qt6-wayland qt6-multimedia \
  qt6-multimedia-ffmpeg ffmpeg \
  xdg-desktop-portal pipewire wireplumber android-tools
```

Install exactly one portal backend appropriate to the desktop session (or the
one your compositor documents):

```bash
# KDE Plasma
sudo pacman -S --needed xdg-desktop-portal-kde

# GNOME (instead of the KDE backend)
sudo pacman -S --needed xdg-desktop-portal-gnome
```

For NVIDIA HEVC NVENC, install the driver package appropriate for the running
kernel (`nvidia`, `nvidia-open`, or the matching DKMS variant), plus the runtime
support used by Arch's FFmpeg build:

```bash
sudo pacman -S --needed nvidia-utils
```

`ffmpeg` supplies the FFmpeg headers/libraries on Arch. The separate
`ffnvcodec-headers` package is only needed when rebuilding FFmpeg itself, not
when building BetterCast against Arch's packaged FFmpeg. `avahi` is optional:
BetterCast has embedded discovery, but installing it can help with system mDNS
compatibility on networks that expect Avahi.

```bash
# Optional: supplies avahi-compat-libdns_sd.pc / libdns_sd.so for CMake's mDNS path
sudo pacman -S --needed avahi
```

Verify encoder availability before building or troubleshooting:

```bash
ffmpeg -hide_banner -encoders | grep -E 'hevc_nvenc|libx265'
ffmpeg -hide_banner -h encoder=hevc_nvenc
```

`hevc_nvenc` must be listed and open successfully for the hardware path. If it
is listed but cannot open, BetterCast logs the driver/FFmpeg error and uses
`libx265` when available; software HEVC is substantially more CPU-intensive.

## Build

### Windows (Visual Studio)
```powershell
mkdir build && cd build

# If using vcpkg for FFmpeg:
cmake .. -DCMAKE_PREFIX_PATH="C:/Qt/6.7.0/msvc2019_64" ^
         -DCMAKE_TOOLCHAIN_FILE="C:/vcpkg/scripts/buildsystems/vcpkg.cmake" ^
         -DBONJOUR_SDK_HOME="C:/Program Files/Bonjour SDK"

cmake --build . --config Release
```

### Linux
```bash
mkdir build && cd build
cmake ..
cmake --build . -j$(nproc)
```

### Garuda / Arch Linux sender build

From `Sources/BetterCastReceiverDesktop`:

```bash
cmake -S . -B build-linux-sender -G Ninja \
  -DENABLE_SENDER=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build-linux-sender -j"$(nproc)"
./build-linux-sender/BetterCastReceiver
```

Open the optimized Android receiver before starting the sender. On the same
Wi-Fi/LAN, select it from `_bettercast._tcp` discovery or enter its IP address,
choose 15–120 FPS and 2–100 Mbps, then click **Send Screen**. Wayland may show
a portal picker; its selected display is authoritative on compositors that do
not permit programmatic monitor selection.

For USB instead, authorize USB debugging, confirm `adb devices` reports exactly
the intended tablet, open the Android receiver, then click **Send to Android
via USB (ADB)**. The app runs `adb forward tcp:51821 tcp:51820` off the UI
thread and connects to localhost. For a diagnostic/manual equivalent:

```bash
adb devices
adb forward tcp:51821 tcp:51820
adb forward --list
```

If no portal prompt appears or capture is denied, check the session services
and retry after restarting the appropriate user services:

```bash
systemctl --user status xdg-desktop-portal pipewire wireplumber
journalctl --user -u xdg-desktop-portal -u pipewire -u wireplumber -b
QT_LOGGING_RULES='qt.multimedia.*=true' ./build-linux-sender/BetterCastReceiver
```

Avoid running multiple portal backends simultaneously unless the desktop
environment explicitly supports that configuration. Manual IP and USB remain
available if multicast discovery is blocked.

### macOS (for development/testing only)
```bash
brew install qt@6 ffmpeg
mkdir build && cd build
cmake .. -DCMAKE_PREFIX_PATH=$(brew --prefix qt@6)
cmake --build .
```

## Usage

1. Run `BetterCastReceiver` on the Windows/Linux machine
2. On the Mac sender, the receiver should appear via Bonjour auto-discovery
3. If auto-discovery doesn't work, use manual connect:
   - Enter the Mac sender's IP and port (default: 51820) in the receiver UI
   - Click "Connect"

## Architecture

```
main.cpp            → App entry point, OpenGL setup
MainWindow          → Qt window with connect UI + video display
NetworkListener     → TCP/UDP networking (same protocol as Swift receiver)
VideoDecoder        → FFmpeg video decode for desktop receiver compatibility
VideoRenderer       → OpenGL YUV→RGB rendering with aspect-ratio letterboxing
InputHandler        → Mouse/keyboard capture → normalized coordinates → JSON
ServiceDiscovery    → mDNS advertising (Bonjour on Windows, Avahi on Linux)
InputEvent          → Data model matching Swift InputEvent exactly
sender/ScreenCaptureLinux → Qt Wayland portal/PipeWire capture → CPU NV12
sender/VideoEncoderFF → Windows H.264 or Linux optimized-Android HEVC AVCC output
```
