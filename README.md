# FlipperTripper (`flipper_nav_ble`) — Turn-by-Turn Navigation for Flipper Zero & Android

A Royal Enfield Tripper–style turn-by-turn navigation system that turns a **Flipper Zero** into a handlebar navigation & map display (`flipper_nav_ble.fap`), wirelessly fed over Bluetooth Low Energy (BLE) from an **Android companion app** (`FlipperTripperNav.apk`).

---

## Prebuilt Binaries (`build/`)

Ready-to-install builds are included directly in [`build/`](build/):

- **Flipper Zero App:** [`build/flipper_nav_ble.fap`](build/flipper_nav_ble.fap) (also in [`dist/flipper_nav_ble.fap`](dist/flipper_nav_ble.fap))
- **Android APK:** [`build/FlipperTripperNav.apk`](build/FlipperTripperNav.apk) (also in [`dist/FlipperTripperNav.apk`](dist/FlipperTripperNav.apk))

---

## What It Does

**FlipperTripper** lets you keep your phone safely in your pocket while mounting your **Flipper Zero** on your scooter or motorcycle handlebar:

1. **Plan or Sync Routes on Android:** Search destinations and route directly inside the Android app on a daylight Google Maps tile map (Nominatim geocoding + OSRM routing), **or** start navigation in the official **Google Maps** app (`google.navigation:`).
2. **Stream Telemetry Over BLE:** The Android app's foreground `NavigationService` and `GoogleMapsNotificationListener` extract the upcoming maneuver type, distance to turn, full street instruction, secondary `Then` cue, ETA, speed, remaining distance, and heading-up 2D route geometry, and stream compact framed packets to Flipper Zero over BLE Serial.
3. **Ride with a Dedicated Handlebar Display:** Flipper Zero renders either a high-contrast **Turn HUD** (directional arrow, distance, scrolling street name, next `Then` step, ETA, and live RTC clock) or a **Live 2D Route Map** in **Landscape (`128x64`)** or **Portrait (`64x128`)** mode, vibrates on new turns, and automatically turns the screen backlight **ON at night (`18:00`–`06:00`)** and **OFF during daytime**.
4. **Track Vehicle & Fuel Economy:** Inside **My Bike**, track your **Scooty Pep** trip distance and compute fuel efficiency (`km/L`) synced directly to the map overlay badge, while **Flipper Zero Hub** remembers your paired Flipper and reconnects automatically after first pairing.

---

## Requirements & Firmware Compatibility

### Flipper Zero Firmware Compatibility
- **Tested Hardware / Firmware:** Tested on a Flipper Zero running **Unleashed Firmware** (`Target 7`, `API 88.2`).
- **Works on Any Firmware:** Built using standard Flipper Zero F7 GUI (`gui`, `canvas`, `view_port`), Bluetooth Serial (`bt`, `ble_profile_serial`), Notification, and RTC HAL APIs — compatible with **any Flipper Zero firmware** (Official, Unleashed, Momentum, Xtreme, etc.). If your firmware uses a different FAP API version, rebuild `.fap` once with `ufbt` against your firmware's SDK.

### Android Phone Requirements
- **Android Version:** **Android 8.0 (Oreo, API 26)** or newer (`minSdk 26`, `targetSdk 34` / Android 14).
- **Hardware:** **Bluetooth Low Energy (BLE)** required (`android.hardware.bluetooth_le`), GPS / Location services, and active Internet connectivity (for Google Maps tiles, Nominatim place search, and OSRM turn routing).
- **Permissions Required:**
  - **Location** (`ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`) — live speed, heading, route progress, and BLE scanning on Android 8–11.
  - **Bluetooth / Nearby Devices** (`BLUETOOTH_SCAN` & `BLUETOOTH_CONNECT` on Android 12+; `BLUETOOTH` & `BLUETOOTH_ADMIN` on Android 8–11) — BLE discovery, pairing, and auto-reconnection.
  - **Notifications** (`POST_NOTIFICATIONS` on Android 13+) — foreground ride notification.
  - **Notification Access** (`Tripper Google Maps Sync`) — optional, enables reading turn-by-turn cues directly from the official Google Maps app.

---

## Screenshots

### Android Companion App

| Active Turn-by-Turn Navigation | Bike Dashboard & Fuel Calculator | Flipper Zero Connection Hub |
| :---: | :---: | :---: |
| <img src="docs/screenshots/navigate_screen.jpg" width="240" alt="Active Turn-by-Turn Navigation Screen"/> | <img src="docs/screenshots/my_bike_screen.jpg" width="240" alt="Scooty Pep Vehicle Dashboard and Fuel Economy Calculator"/> | <img src="docs/screenshots/flipper_hub_screen.jpg" width="240" alt="Flipper Zero BLE Connection Hub"/> |

### Flipper Zero App (Captured on Unleashed Firmware)

| Waiting for Phone (BLE) | Landscape Turn HUD | Portrait Turn HUD |
| :---: | :---: | :---: |
| <img src="docs/screenshots/flipper_waiting.png" width="260" alt="Flipper Zero Waiting for Phone Screen"/> | <img src="docs/screenshots/flipper_landscape_hud.png" width="260" alt="Flipper Zero Landscape Turn HUD"/> | <img src="docs/screenshots/flipper_portrait_hud.png" width="260" alt="Flipper Zero Portrait Turn HUD"/> |

| Landscape Map Mode | Portrait Map Mode |
| :---: | :---: |
| <img src="docs/screenshots/flipper_landscape_map.png" width="280" alt="Flipper Zero Landscape Map Mode"/> | <img src="docs/screenshots/flipper_portrait_map.png" width="280" alt="Flipper Zero Portrait Map Mode"/> |

---

## Features

### Flipper Zero App (`flipper_nav_ble.fap`)
- **Turn HUD & Live 2D Map Modes:** Toggle between Turn-by-Turn HUD (directional arrow, next turn distance, street/direction cue, `THEN` upcoming maneuver strip, ETA, remaining distance, live RTC clock) and a heading-up 2D route map with turn node & rider puck.
- **Landscape (`128x64`) & Portrait (`64x128`) Modes:** Switch screen orientation at any time for horizontal or vertical handlebar mounting.
- **Rolling Marquee Directions:** Street names and instructions that exceed the card or `THEN` pill width automatically scroll across the display (`draw_rolling_text`, `240 ms` tick with initial pause) across both HUD and Map screens without overlapping adjacent telemetry.
- **Auto Day/Night Backlight:** Automatically keeps the backlight **ON** at night (`18:00`–`06:00` via Flipper RTC) and **OFF** during daytime (`06:00`–`18:00`), with manual cycle override (`Auto -> On -> Off`).
- **Haptic Turn Alerts:** Optional vibration alert (`sequence_single_vibro`) when the active turn instruction changes.
- **Custom 10x10 App Icon:** Embedded 1-bit turn-right arrow icon (`flipper_nav_ble.png`) built into `.fap` metadata.

### Android Companion App (`FlipperTripperNav.apk`)
- **Navigate (`Tab 1`):**
  - Daylight Google Maps tile map (`osmdroid` `MapView`) with place search (Nominatim) and turn-by-turn routing (OSRM), rendered with a red `#D32F2F` route polyline and Red Scooty Pep rider marker.
  - Top green `#0F766E` maneuver card + `#181A1F` `Then` secondary cue bar, floating telemetry (`Scooty Pep` + `Garage` mileage pill), bottom-left live speedometer with `60` limit badge, and bottom ETA/arrival ride sheet.
  - **Google Maps App Integration:** One-tap launch into Google Maps (`google.navigation:`) plus a `NotificationListenerService` (`GoogleMapsNotificationListener`) that captures live turn notifications from `com.google.android.apps.maps` and streams them to Flipper.
- **My Bike (`Tab 2`):**
  - **Scooty Pep** vehicle showcase dashboard with live speed/distance/ETA telemetry.
  - **Fuel Economy Calculator:** Syncs trip distance from active navigation, calculates fuel economy (`km/L`) from odometer delta or trip distance and fuel used (`L`), persists readings in `SharedPreferences`, and updates the map `Garage` pill.
- **Flipper Hub (`Tab 3`):**
  - BLE discovery and pairing for Flipper Zero, **automatic reconnection** (`FlipperBleManager.tryAutoConnect`) after first pairing across app launches, Bluetooth toggles, or unexpected drops, a **Forget** button to clear saved pairing, and Google Maps notification sync status.

---

## Flipper Zero Controls

| Button | Action |
| --- | --- |
| `OK` | Toggle between **Turn HUD** and **2D Map Mode** |
| `LEFT` / `RIGHT` | Toggle **Landscape (`128x64`)** / **Portrait (`64x128`)** orientation |
| `UP` | Toggle **Vibration Alerts** on new turns |
| `DOWN` | Cycle **Backlight Mode** (`Auto Day/Night` → `Always On` → `Always Off`) |
| `BACK` | Exit app cleanly & restore default BLE profile |

---

## BLE Interface & Wire Protocol

The Android app connects as a GATT Central to Flipper Zero's Serial BLE service (`bt_profile_start(bt, ble_profile_serial, NULL)`):

- **Serial Service UUID:** `8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000`
- **RX Characteristic UUID:** `19ed82ae-ed21-4c9d-4145-228e62fe0000`
- **TX Characteristic UUID:** `19ed82ae-ed21-4c9d-4145-228e61fe0000`
- **Requested MTU:** `247` bytes (chunked writes up to `240` bytes per packet)

Newline-terminated UTF-8 frames sent from Android to Flipper:

1. **Navigation Telemetry Packet (`N`)**
   ```text
   N|<CODE>|<DIST>|<ETA>|<SPEED>|<INSTRUCTION>[|<THEN_TEXT>|<THEN_DIST>|<REM_DIST>]\n
   ```
   - `<CODE>`: `S` (Straight), `L` (Left), `R` (Right), `SL` (Slight Left), `SR` (Slight Right), `U` (U-Turn), `RB` (Roundabout), `F` (Arrive)
   - Example: `N|R|250m|18m|42|Nandi Foothills Rd|THEN KEEP L|1.4km|14.2km\n`

2. **Heading-Up 2D Map Packet (`M`)**
   ```text
   M|<ux>,<uy>,<hx>,<hy>|<x0>,<y0>;<x1>,<y1>;...\n
   ```
   - Pre-projected into Flipper's `128x64` canvas coordinates (`x` clamped `2..125`, `y` clamped `12..51`), looking ~`500 m` ahead at `9 m/px` scale (sampled up to `24` points on Android, `MAX_MAP_PTS = 28` on Flipper).

---

## Repository Structure

```text
.
├── README.md
├── application.fam                   # Flipper Zero FAP manifest (Target 7, API 88.2)
├── flipper_nav_ble.c                 # Flipper Zero C app (BLE serial, HUD/Map UI, marquee, RTC backlight)
├── flipper_nav_ble.png               # 10x10 1-bit Flipper app icon
├── build/
│   ├── flipper_nav_ble.fap           # Prebuilt Flipper Zero application
│   └── FlipperTripperNav.apk         # Prebuilt Android debug APK
├── dist/
│   ├── flipper_nav_ble.fap           # Prebuilt Flipper Zero application (uFBT output)
│   └── FlipperTripperNav.apk         # Prebuilt Android debug APK
├── docs/
│   └── screenshots/                  # Android & Flipper Zero screenshots
└── android-app/
    ├── build.gradle.kts              # Top-level Gradle config
    ├── settings.gradle.kts           # Module configuration
    └── app/
        ├── build.gradle.kts          # App module config (minSdk 26, targetSdk 34, osmdroid 6.1.18)
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/com/flipper/trippernav/
            │   ├── TripperApp.kt
            │   ├── MainActivity.kt
            │   ├── ble/FlipperBleManager.kt
            │   └── nav/
            │       ├── NavModels.kt
            │       ├── RoutingRepository.kt
            │       ├── NavigationService.kt
            │       └── GoogleMapsNotificationListener.kt
            └── res/                  # Layouts, drawables, Redline Moto palette
```

---

## Prebuilt Installation

1. **Flipper Zero:** Copy `build/flipper_nav_ble.fap` to your Flipper SD card under `/ext/apps/Bluetooth/flipper_nav_ble.fap` and launch **Apps → Bluetooth → Flipper Nav BLE**.
2. **Android Phone:** Install `build/FlipperTripperNav.apk`. Grant **Location**, **Nearby Devices / Bluetooth**, and (if syncing with the official Google Maps app) **Notification Access** for *Tripper Google Maps Sync* in the **Flipper** tab.
3. Pair once via **Connect Flipper**; subsequent launches automatically reconnect to your saved Flipper Zero.

---

## Building from Source

### 1. Build Flipper Zero `.fap`
Requires [uFBT](https://pypi.org/project/ufbt/) (`uv tool run ufbt` or `ufbt`):

```bash
python -m uv tool run ufbt
```

Output `.fap` is installed to `dist/flipper_nav_ble.fap` (copy to `build/flipper_nav_ble.fap` if updating prebuilt binaries).

### 2. Build Android APK
Requires **JDK 17** and **Android SDK (API 34)**:

```bash
cd android-app
./gradlew assembleDebug --no-daemon
```

> **Note:** `android-app/app/build.gradle.kts` directs Gradle's intermediate build output to `${java.io.tmpdir}/flipper_tripper_build/app` to prevent cloud-sync file locks. After building, copy `outputs/apk/debug/app-debug.apk` from that directory to `build/FlipperTripperNav.apk` and `dist/FlipperTripperNav.apk`.
