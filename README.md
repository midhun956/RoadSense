<div align="center">

<img src="assets/roadsense-logo.svg" alt="RoadSense Logo" width="110" height="110" />

# RoadSense

**Understand every kilometre.**

*An intelligent vehicle cockpit, telemetry computer, road quality analyzer, and touring companion for Android.*

![Android 10+](https://img.shields.io/badge/Android-10%2B%20(API%2029)-34D399?style=flat-square&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-FF8C42?style=flat-square&logo=kotlin&logoColor=white)
![Offline First](https://img.shields.io/badge/Offline--First-No%20Accounts%20%7C%20No%20Ads-19212C?style=flat-square)
![MapLibre](https://img.shields.io/badge/Maps-MapLibre%20%2B%20OpenFreeMap-3B82F6?style=flat-square)

</div>

---

## Screenshots

<div align="center">
  <img src="assets/screenshots/screenshot-1.jpg" alt="RoadSense Screenshot 1" width="260" />
  &nbsp;&nbsp;&nbsp;
  <img src="assets/screenshots/screenshot-2.jpg" alt="RoadSense Screenshot 2" width="260" />
</div>

---

## Why RoadSense?

Most speedometer apps are cluttered with ads or burn through your battery running every sensor at full blast. **RoadSense** is designed like a dedicated motorsport instrument cluster:

- **100% Standalone & Private** — No accounts, no backend, no ads, no tracking, and no Bluetooth/OBD-II dongles required.
- **No Camera, Mic, or Unnecessary Permissions** — Only uses location and motion sensors when a feature actually needs them.
- **Battery & Thermal Smart** — Demand-based sensor subscriptions, hardware batching, and automatic thermal throttling keep your phone cool on long rides.
- **Built for Two-Wheelers & Four-Wheelers** — Tailors dashboards, lean angle availability, and road-impact thresholds to your ride.

---

## Key Features

### 1. Four Live Cockpit Modes
Switch seamlessly between views without interrupting an active recording:

| Mode | Best For | Highlights |
| :--- | :--- | :--- |
| **Telemetry** | Everyday riding & data lovers | Custom 270° speedometer, GNSS accuracy, and customizable telemetry cards |
| **Road View** | Free-drive situational awareness | Smooth 2D/3D vector map, lower-third vehicle puck, accuracy halo, and 60fps compass rotation |
| **Hybrid** | Best of both worlds | Perspective road map paired with speed, lean/G-force, altitude, distance, and duration (plus side-by-side Landscape layout) |
| **Minimal** | Night rides & maximum battery | Pure black `#000000` AMOLED screen with large orange speed, heading, distance, duration, and 12h GNSS time |

> **Tip:** Tap the **Fullscreen** icon next to the mode switcher to enable **Immersive Mode** and hide system bars.

---

### 2. Road Intelligence *(Experimental)*
RoadSense uses your phone's motion sensors and a **1.5–10 Hz band-pass filter** (designed to ignore engine acceleration buzz) to map road quality locally on your device:
- Classifies road segments into **Smooth** (green), **Moderate** (yellow), and **Rough** (red).
- Logs potential **potholes**, **speed breakers**, and **bumps** with impact G-force and waveform inspection.
- Calculates an estimated **Ride Comfort Score (0–100)**.

---

### 3. Instrument Lab
Six dedicated diagnostic and telemetry tools in a clean grid:
- **Vehicle Dynamics:** Aviation-style Artificial Horizon (roll & pitch), G-Force radar with fading trail, 2W Lean Angle analyzer, and cornering metrics.
- **Vibration Lab:** Live acceleration waveform and **FFT frequency spectrum** with dominant Hz and RMS vibration.
- **Performance Lab:** 0–40, 0–60, 0–100 km/h, rolling 30–70 km/h, 1/4 mile, and 60–0 braking timers *(for closed tracks only)*.
- **Gradient & Altimeter:** GNSS altitude and road slope percentage (`%`).
- **Orientation:** True-North corrected compass, pitch, roll, and yaw rate.
- **Hardware Inspector:** Inspect every sensor on your phone, its FIFO buffer, power draw, and live active sampling rate.

---

### 4. Ride History, Timeline & Exports
- **Interactive Route Map:** Replay your ride on a colour-coded road-quality map.
- **Timeline Scrubber:** Drag the slider to inspect your exact **speed, altitude, lean angle, road surface, and 12h time** at any point along the trip.
- **Charts & Logs:** Speed, elevation, and lean-angle history graphs, plus a manual **Fuel Log** for tracking efficiency (`km/L`).
- **One-Tap Export:** Share rides as **GPX 1.1**, **CSV**, or **JSON**.

---

## Quick Start for Riders

1. **Choose Your Vehicle:** Open **Settings** and select **Two-Wheeler** or **Four-Wheeler**.
2. **Calibrate Your Mount:** Park on level ground (engine idling is fine—RoadSense filters out idle vibration) and tap **Calibrate Mount Now**.
3. **Pick a Power Profile:** Use **Balanced** (default) for daily rides, **Battery Saver** for all-day touring, or **Maximum Precision** for detailed dynamics.
4. **Start Riding:** Tap **Start ride** in Cockpit—recording continues reliably in the background even if you lock your screen.

---

## Building from Source

### Prerequisites
- **JDK 17+** (verified with JDK 21)
- **Android SDK** with Platform 37 (`android-37.0`) and Build Tools `35.0.0+`

### Run Tests & Build Debug APK

```bash
# macOS / Linux
./gradlew :app:testDebugUnitTest :app:assembleDebug

# Windows PowerShell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

The APK will be output to `app/build/outputs/apk/debug/app-debug.apk`.

---

## Tech Stack

- **Language & UI:** Kotlin, Jetpack Compose, Material 3, Custom Compose Canvas
- **Architecture:** MVVM, Coroutines & `StateFlow`, `RoadSenseContainer` DI
- **Maps:** [MapLibre Native Android](https://maplibre.org/) (`13.7.1`) + [OpenFreeMap](https://openfreemap.org/) (`liberty` vector style — **no API key required**)
- **Storage:** Room (`2.8.5` via KSP) & Jetpack DataStore (`1.3.0`)
- **Hardware APIs:** `SensorManager`, `LocationManager` + `GnssStatus`, `PowerManager` thermal status (`API 29+`), `GeomagneticField`

---

## Map Attribution & Privacy

- Map tiles are provided by **OpenFreeMap** using **OpenStreetMap** data (**© OpenFreeMap © OpenStreetMap contributors**).
- Online map requests communicate only the viewed map area to OpenFreeMap. All telemetry, road quality analysis, and ride recording work **100% offline**.
- Offline region downloads respect OpenFreeMap's Terms of Service (`<= 3,000` tiles and `<= 50 MB` per download).

---

## Disclaimer

Measurements such as two-wheeler lean angle, road surface classification, pothole/bump detection, inertial dead reckoning, and performance timing are **experimental estimates** derived from consumer smartphone sensors and GNSS. Always ride safely and adjust settings only while parked.
