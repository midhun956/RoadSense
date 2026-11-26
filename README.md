# RoadSense

**Understand every kilometre.**

RoadSense is a standalone, offline-first native Android application built in **Kotlin** and **Jetpack Compose** that turns a smartphone into an automotive/motorcycle instrument cluster, vehicle dynamics telemetry computer, road quality analyzer, and touring companion—using only built-in device hardware while minimizing sensor activity, battery drain, and thermal load.

---

## Core Principles

- **Completely Standalone & Offline-First:** No mandatory accounts, no backend, no ads, and no analytics trackers.
- **Zero Invasive Permissions:** No camera, no microphone, no Bluetooth, and no OBD-II dependencies.
- **Battery & Thermal Efficiency:** Demand-based, reference-counted sensor subscriptions (`CentralizedSensorManager`), hardware FIFO batching, stationary throttling, and Android 10+ (`API 29+`) `PowerManager` thermal protection.
- **Scientific Integrity:** Clearly distinguishes direct hardware measurements, derived calculations, external map data, and experimental estimates.

---

## Features

### 1. Live Cockpit (4 Interchangeable Modes)
- **Telemetry:** Custom Canvas 270° speedometer with smooth arc animation, tabular numerals, GNSS fix/accuracy readout, and customizable telemetry cards filtered by vehicle type (**Two-Wheeler** / **Four-Wheeler**).
- **Road View:** Immersive 2D/3D free-drive vector map with lower-third vehicle puck framing, GNSS accuracy halo, heading-up / north-up toggle, stationary drift gating, and 60fps frame-interpolated camera movement.
- **Hybrid:** Combines the live perspective map with essential telemetry (with a dedicated side-by-side landscape layout).
- **Minimal (AMOLED):** Pure `#000000` ultra-low-power dashboard displaying large orange speed, heading, distance, duration, and 12-hour GNSS time.
- **Immersive Mode:** Dedicated toggle to hide system status and navigation bars for distraction-free mounting.

### 2. Road Intelligence (Local & Experimental)
- Uses a **1.5–10.0 Hz band-pass filter** on gravity-compensated vehicle-vertical acceleration, with idle-vibration baseline subtraction and dynamic acceleration margin to reject engine buzz.
- Classifies road segments as **Smooth** (green), **Moderate** (yellow), **Rough** (red), or **Unknown** (grey).
- Detects potential **potholes**, **speed breakers**, and **bumps**, computing an estimated **Ride Comfort Score (0–100)** with tappable event waveform inspection.

### 3. Instrument Lab
- **Vehicle Dynamics:** Aviation-style Artificial Horizon, G-Force distribution radar with fading trail, 2W Lean Angle analyzer with animated silhouette, and cornering metrics.
- **Vibration Lab:** Real-time acceleration waveform, Hann-windowed Radix-2 **FFT frequency spectrum**, dominant frequency, RMS, peak, and peak-to-peak amplitude.
- **Performance Lab:** 0–40, 0–60, 0–100 km/h, rolling 30–70 km/h, 1/4 mile, and 60–0 braking timers with explicit GNSS timing uncertainty and closed-track safety notice.
- **Gradient & Altimeter:** GNSS altitude and road gradient estimation.
- **Orientation:** True-North corrected (`GeomagneticField`) heading, pitch, roll, and yaw rate.
- **Hardware Inspector:** Enumerates all Android sensors with vendor, version, range, FIFO batching, reported power, wake-up support, and live active Hz.
- **Data Recorder:** Selective raw sensor recording with live sample count and size estimate.

### 4. Ride Recording, History & Touring
- **Foreground Recording Service** (`foregroundServiceType="location"`) preserves recording across screen switches and screen-off states.
- **Post-Ride Analysis:** Interactive route map with colour-coded road quality trail, **Timeline Scrubber** (speed, altitude, lean, surface, and 12h timestamp at any point), Speed & Elevation profile charts, and Road Events timeline.
- **Export & Fuel Log:** Buffered **GPX 1.1**, **CSV**, and **JSON** ride exports, plus manual odometer fuel logging.

### 5. Power Management & Mounting Calibration
- **Three Power Profiles:** **Battery Saver**, **Balanced** (default), and **Maximum Precision**, plus live inspection of active sensors and their reasons/Hz in Settings.
- **Vibration-Tolerant Calibration:** Guided 2-second stationary calibration using trimmed-mean filtering to handle idling engine vibrations, plus mount-shift detection and **Pocket Mode** fallback.

---

## Tech Stack

- **Language & UI:** Kotlin, Jetpack Compose, Material 3 foundation, custom Canvas instruments
- **Architecture:** MVVM + `RoadSenseContainer` manual DI, Kotlin Coroutines & `StateFlow`
- **Maps:** [MapLibre Native Android](https://maplibre.org/) (`13.7.1`) + [OpenFreeMap](https://openfreemap.org/) (`https://tiles.openfreemap.org/styles/liberty`, no API key required)
- **Persistence:** Room (`2.8.5` with KSP) & Jetpack DataStore Preferences (`1.3.0`)
- **Hardware APIs:** Android `SensorManager`, `LocationManager` + `GnssStatus`, `PowerManager` thermal status (`API 29+`), `GeomagneticField`
- **SDK Targets:** `minSdk = 29` (Android 10), `targetSdk = 36`, `compileSdk = 37`

---

## Building & Testing

### Prerequisites
- JDK 17+ (tested with JDK 21)
- Android SDK with Platform 37 (`android-37.0`) and Build Tools `35.0.0`+

### Run Unit Tests & Build Debug APK

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

On Windows PowerShell:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

The debug APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.

---

## Map Data, Offline Limits & Attribution

RoadSense uses **OpenFreeMap** vector tiles backed by **OpenStreetMap** data. No API key is required.
Online map tile requests communicate the requested geographic area to the map tile provider; all telemetry, sensor fusion, road quality analysis, and ride recording work 100% offline.

User-initiated offline map downloads enforce OpenFreeMap's Terms of Service limits:
- Maximum **3,000 tiles** per download
- Maximum **50 MB** per download
- Custom application `User-Agent`

Map attribution: **© OpenFreeMap © OpenStreetMap contributors**

---

## Disclaimer

RoadSense telemetry—including two-wheeler lean angle, road surface classification, pothole/bump detection, inertial dead reckoning, and performance timing—uses consumer smartphone MEMS sensors and GNSS and is provided as an **experimental estimate**, not a certified measurement or safety instrument. Always ride safely and adjust settings only while parked.
