# Laser Engraver

Control software for the **Two Trees TTS-20 Pro** diode laser engraver (MKS DLC32 board, GRBL 1.1h / Grbl_ESP32 firmware), with no vendor software and no cloud: an **Android app** that turns photos into engravings, and a small **Python command-line tool** for text engraving and machine control from a computer.

Both talk to the laser directly, over the laser's own WiFi access point or over USB serial.

> ⚠️ **Laser safety:** a 20 W diode laser can blind you and start fires. Always wear laser safety glasses rated for the wavelength, never leave a running job unattended, and keep a fire extinguisher nearby. This software is provided as is, without warranty.

---

## Contents

| Path | What it is |
|------|------------|
| [`android/`](android/) | Android app (Kotlin, Jetpack Compose): photo → engraving, workpiece mapping, templates |
| [`laser.py`](laser.py) | Python CLI: status, jog, home, unlock, frame and engrave text |

---

## Android app

A phone app for engraving pictures on wood. It is designed for people who just want to put a photo on a piece of wood: you pick a photo, adjust it, check the preview, frame it, and press Engrave.

### Features

- **Four image modes**
  - **Line art** – black & white threshold, for drawings, logos and text
  - **Dots** – dithering, best for photos
  - **Shades** – laser power follows brightness (grayscale), soft photo look
  - **Sketch** – edges and outlines only, like a pencil drawing
- **Picture editing** – brightness, contrast, line weight, detail, invert, size in mm, and an image editor
- **Laser settings** – power, minimum power for the lightest tone, speed, number of passes, line spacing (Fine / Normal / Fast / Draft), and power/speed presets for wood (Very light … Dark) based on tests on this machine
- **Live preview** with size and estimated job time
- **Frame** – traces the outline of the job with the laser off (or with an optional faint 1 % aiming dot) so you can check placement
- **Jobs run from the laser's SD card** – the G-code is uploaded over HTTP and started on the controller, so the engraving continues even if the phone disconnects or the screen turns off. Pause, resume and cancel are supported
- **Workpiece mapping** – jog the head to points on the edges of your piece of wood and the app draws a map of it; place the picture on the map, center it, fit it, drag it
- **Multiple copies** – put several copies of the picture on one board and arrange them automatically (e.g. a batch of keychains)
- **Templates** – save a workpiece (mapped shape, picture position and size, laser settings) and reuse it later
- **Engraver orientation** – tell the app how the machine is turned relative to you; all arrows, the map and the picture are shown from where you stand and converted to machine coordinates only when talking to the laser. A test button moves the head along each axis to verify the setup
- **Control tab** – jog pad, Home, Unlock, live state and position, limit switch warning, and a log of messages from the laser
- **Emergency STOP** always visible (feed hold + soft reset)
- **Safety confirmation** before every job
- **Languages** – Serbian (Cyrillic, default) and English, switchable per app (Android 13+ app language setting)

### How it connects

The TTS-20 Pro creates its own WiFi network. The app uses:

- **Telnet (TCP 8080)** on `192.168.4.1` for GRBL commands and status reports
- **HTTP (port 80)** on the same address to upload job files to the SD card (the same request the controller's built-in web page uses)

Because the laser's WiFi has no internet, the app binds its sockets to that WiFi network explicitly, so Android doesn't route the traffic over mobile data.

### Building

Requirements: Android SDK (compileSdk 36), JDK 17. Minimum Android version: 9 (API 28).

```bash
cd android
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/debug/app-debug.apk
```

Or open the `android/` folder in Android Studio and press Run.

### Usage

1. Turn on the laser and connect the phone to its WiFi (`Laser_…`, default password `12345678`). If Android warns that the network has no internet, choose to stay connected.
2. Open the app and tap **Connect**.
3. *(Optional)* **Home** the machine on the Control tab. Positions recorded after homing stay valid across power cycles.
4. On the **Engrave** tab choose a photo, pick a mode and adjust it until the preview looks right.
5. Move the head to where the picture should go (or map the workpiece on the **Workpiece** tab and place it there).
6. Tap **Frame** to check the placement, then **Engrave**.

Without a workpiece map, the head's current position is the bottom-left corner of the picture as seen from where you stand.

### Code overview

| File | Responsibility |
|------|----------------|
| `LaserClient.kt` | WiFi network binding, telnet connection, GRBL command/response handling, status parsing, SD card upload/delete, error explanations |
| `LaserViewModel.kt` | App state, connection lifecycle, job flow (upload → run → monitor), settings |
| `Engraver.kt` | Image processing (threshold, dithering, grayscale, edge detection) and G-code generation; wood presets |
| `ImageEditor.kt` | Picture editing screen |
| `Workspace.kt` | Mapped workpiece: points, copies and their positions, validity after reset/homing |
| `BoardMap.kt` | Drawing and interacting with the workpiece map |
| `WorkpieceTab.kt` | Workpiece tab UI: mapping, copies, arranging |
| `Orientation.kt` | Conversion between the user's view and machine coordinates |
| `Templates.kt` | Saving and loading workpiece templates |
| `MainActivity.kt` | Compose UI: tabs, engrave and control screens, dialogs |

---

## Python CLI (`laser.py`)

A single-file tool for controlling the laser from a computer. No dependencies except [Pillow](https://pypi.org/project/pillow/) for rendering text.

```bash
pip install pillow
```

### Commands

```bash
python3 laser.py status                  # firmware info, state and position
python3 laser.py home                    # homing cycle ($H)
python3 laser.py unlock                  # clear an alarm ($X)
python3 laser.py jog --x 10 --y -5       # move the head (mm), laser off
python3 laser.py frame "Hello"           # trace the outline of the text, laser off
python3 laser.py text "Hello"            # engrave the text
python3 laser.py stop                    # stop motion and laser immediately
```

Text options:

| Option | Default | Meaning |
|--------|---------|---------|
| `--height` | 10 | letter height in mm |
| `--power` | 50 | laser power in % |
| `--speed` | 2000 | mm/min |
| `--line` | 0.1 | raster line spacing in mm |
| `--save FILE` | – | only write the G-code (and a preview PNG) to FILE, don't connect |

Connection options:

- WiFi (default): join the laser's network, then run the commands. `--host` / `--port` override `192.168.4.1:8080`.
- USB: add `--usb /dev/ttyUSB0` (macOS: `--usb /dev/cu.usbserial-XXXX`). The serial link uses the standard library `termios`, so USB mode works on Linux and macOS.

### How it works

- Jobs start at the current head position, which becomes the bottom-left corner of the design (`G92` temporary offset, cleared at the end with `G92.1`).
- Text is rendered with Pillow, scaled to the requested height and converted to a **bidirectional raster** with run-length segments, using dynamic laser power mode (`M4`).
- G-code is sent with **character-counting streaming**, keeping GRBL's 128-byte receive buffer full for smooth motion, with a live progress display.
- A **preflight check** refuses to start if the machine is not idle or the head is resting on a limit switch.
- **Ctrl-C** or any error during a job sends feed hold + soft reset, so the laser stops immediately.
- Jog uses GRBL's `$J=` jog command, so the laser is always off while jogging.

---

## Hardware

Tested with:

- **Two Trees TTS-20 Pro** (20 W optical output diode laser)
- MKS DLC32 controller, GRBL 1.1h (Grbl_ESP32 based firmware)
- Laser power range `S0…S1000` (`$30=1000`)

Other GRBL-based diode lasers with a similar WiFi/telnet setup will probably work with small changes (host, port, power range).

## License

[MIT](LICENSE)
