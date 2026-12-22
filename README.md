# Klipper Dashboard

> **Inspired by [Mobileraker](https://github.com/Clon1998/mobileraker) and [OctoApp](https://octoapp.eu).**
> The layout is similar to these great apps, so huge thanks to their developers.
> No code or assets were copied: Klipper Dashboard is written from scratch (HTML/JS in an Android WebView).
> If you want a mature, full-featured app, check them out too!

**A completely free Android app for Klipper 3D printers.**
No ads, no account, no cloud. The app talks straight to your printer's Moonraker on your home network.

<p>
  <img src="docs/dashboard.png" width="200" alt="Dashboard">
  <img src="docs/temps-axis.png" width="200" alt="Toolheads in filament colour">
  <img src="docs/spoolman.png" width="200" alt="Spoolman tab">
  <img src="docs/spool-attach.png" width="200" alt="Attach a spool to a toolhead">
  <img src="docs/spool-new.png" width="200" alt="Add a new spool">
</p>
<p>
  <img src="docs/files.png" width="200" alt="Files tab">
  <img src="docs/print-mapping.png" width="200" alt="Start a print with slot mapping">
  <img src="docs/printer-screen.png" width="200" alt="Printer touchscreen in the camera card">
</p>
<p>
  <img src="docs/bed-mesh.png" width="200" alt="Bed mesh 3D view">
  <img src="docs/control.png" width="200" alt="Control tab">
  <img src="docs/notifications.png" width="200" alt="Notification settings">
</p>

## Features

- **Live WebRTC camera** with low latency. Supports camera-streamer (Crowsnest, Snapmaker U1 extended firmware) and go2rtc (e.g. Frigate)
- **Push notifications** for first layer done, print done (snapshot taken before the bed drops), filament runout, pause and error. Each one can include a camera snapshot
- **Print status in the notification bar** shows percentage, time left and a progress bar
- **Several printers** you can switch between in one tap
- **Temperatures** with ring gauges and presets
- **4-toolhead view** (e.g. Snapmaker U1): all toolheads side by side, active one marked, each drawn in its loaded filament's colour
- **Spoolman** tab (via Moonraker, no extra setup): browse and search spools, see remaining weight, and attach a spool to a toolhead. On the Snapmaker U1 extended (paxx12) firmware this uses `SET_SPOOL_ID`, so the printer tracks it per channel
- **Add, edit and archive spools** from the app: manufacturer and filament suggestions from your Spoolman and from SpoolmanDB, weigh-in helper (scale weight minus empty spool), and on the Snapmaker U1 a one-tap spool from the toolhead's RFID tag
- **Files** tab: every G-code file on the printer with thumbnail, print time, filament and last result; search, folders, and start a print. On the Snapmaker U1 you pick which slot each slicer filament prints from (`SET_PRINT_EXTRUDER_MAP`)
- **Printer screen**: switch the camera card to the printer's own touchscreen (Snapmaker U1 extended firmware `/screen/`, or any Moonraker webcam of type iframe) and use it by touch
- **Exclude objects** from a bed map while printing
- **Bed mesh** 3D view (rotate, zoom)
- **In-app updates**: checks GitHub releases, downloads the new APK and opens the installer
- **Axis control** with a jog dial, per-axis homed indicator, home all and motors off
- **Fans** with ring gauges, **speed and flow** (±1 / 5 / 10 %), extrude and retract, macros and a G-code console
- **Customizable dashboard** where you reorder, hide or move cards between tabs
- **Dark and light mode**
- **Languages:** English, plus Hungarian picked automatically from the phone's language
- **Remaining time** from the slicer estimate and calculated from progress, side by side, plus an **ETA** clock. The slicer countdown starts once PRINT_START (heating, mesh, priming) has finished
- **Live velocity** (mm/s) and **volumetric flow** (mm³/s) while printing
- **Printer alerts** (e.g. Snapmaker AI defect detection, filament tangle) as notifications with a snapshot
- Layer number is worked out from Z and the file's layer heights when the slicer doesn't report it

## Install

1. Download the latest `.apk` from [Releases](../../releases).
2. Open it on your phone and allow installing from this source.
3. Tap **Add printer**, then enter the printer's IP address (e.g. `192.168.1.50`).

Requirements: Android 8.0 or newer, and a Klipper printer with Moonraker on the same network.

### Camera

In the printer's ⚙ settings pick the camera type:

| Type | WebRTC endpoint |
|---|---|
| camera-streamer (Crowsnest, Snapmaker U1) | `/webcam/webrtc` |
| go2rtc | `http://<host>:1984/api/webrtc` plus the stream name |

Notification images use the snapshot URL from Moonraker's `[webcam]` config automatically. You can override it per printer.

### Notifications

Turn them on in **Settings → Notifications** and choose which events notify and which include an image.
If notifications stop after a while, set the app's battery usage to *Unrestricted*.

---

## For developers

| What | File |
|---|---|
| The whole UI (layout, colors, texts, logic) | `app/src/main/assets/index.html` |
| Translations | `I18N` object in `index.html` |
| Color themes | `THEMES` object in `index.html` |
| WebView wrapper (back button, fullscreen, bridge) | `app/src/main/java/com/klipperdash/app/MainActivity.java` |
| Background notifications | `app/src/main/java/com/klipperdash/app/PrinterMonitorService.java` |
| App icon | `app/src/main/res/drawable/ic_launcher_foreground.xml` |
| Version | `versionCode` / `versionName` in `app/build.gradle.kts` |

**Quick UI editing:** open `app/src/main/assets/index.html` in a desktop browser. It runs in demo mode with fake data, so you see changes instantly. Inside the Android app it switches to real mode.

**Build:** open the folder in Android Studio and use Build → Build APK(s), or run `./gradlew assembleRelease`.
Every push also builds an APK with GitHub Actions (Actions tab → latest run → *KlipperDashboard-apk*).

All builds are signed with the key in `app/signing/` so updates install over each other (also builds from GitHub Actions). It is a public development key: use your own private key for store releases.

**Releases:** the in-app update check reads the latest GitHub release. Tag it like `v2.0.5` and attach the `.apk`.

## License

MIT, see [LICENSE](LICENSE).

*Not affiliated with the Klipper or Moonraker projects.*

---

## ☕ Support

The app is and stays free. If you find it useful, you can buy me a coffee:

[![Ko-fi](https://img.shields.io/badge/Ko--fi-Support%20me-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/warloo93)

Bug reports and feature requests are welcome in [Issues](../../issues).
