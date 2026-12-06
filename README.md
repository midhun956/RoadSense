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
- Free search suggests towns and recent destinations on-device as you type. With a location fix, it also searches nearby OpenFreeMap tiles for business names and lists matching places by distance. Tap Search to check a wider area and include address and settlement results. Category buttons find nearby mapped points of interest. OSRM receives the selected start and destination. Navigation marks the drivable endpoint and shows its distance from the selected point when they are at least 50 metres apart. Telemetry, road quality analysis, and ride recording work offline.
- The offline locality index adapts the GeoNames populated-place and administrative region extracts under CC BY 4.0. To refresh it, run `python tools/build_town_index.py cities500.zip admin1CodesASCII.txt app/src/main/assets/towns-v1.db.gz` and change the local database filename for the updated release. [GeoNames data](https://download.geonames.org/export/dump/) · [License](https://creativecommons.org/licenses/by/4.0/)
- Offline region downloads respect OpenFreeMap's Terms of Service (`<= 3,000` tiles and `<= 50 MB` per download).

---

## Optional navigation services

The default build uses Android place search, OSRM and MapLibre. It needs no RoadSense server or Google credential.

For a shop outside your current area, enter its name followed by the town and tap **Search**. For example, `Centreal Bazaar, Pala, Kerala` searches around the specified town. Distances in the results are measured from your location when available.

To navigate to a Google Maps pin, open the place in Google Maps, tap **Share**, and choose **RoadSense**. You can also copy a Maps link or latitude and longitude, open **Search places** in Road view, and tap the clipboard icon. Review the destination and choose **Start route** or **Replace route**. RoadSense reads coordinates locally. Short links and links that identify a business by its Google Maps ID need internet access. RoadSense checks the place ID before showing the pin. If Google does not supply a verifiable pin, you can paste coordinates in the import dialog or enter the Plus Code and town in Road search.

**Google map display.** To build with Google map display, set `ROADSENSE_MAPS_SDK_KEY` in the ignored `local.properties` file or a private Gradle property. Enable the Maps SDK for Android for this key and restrict it to that API, the app's package and its signing certificate. The SDK reads the key from the APK manifest. Map loads from installations of that build use the key owner's project. A rider who enables Google navigation supplies a separate Routes and Places key in Settings. Google routes and POIs use Google Maps. OSRM routes use MapLibre. [Google Maps SDK setup](https://developers.google.com/maps/documentation/android-sdk/config)

**Optional shared OpenStreetMap search.** Run `node server/search-proxy.mjs` with Node 22+ on one host, behind an HTTPS reverse proxy. It listens on loopback port 8080 (`PORT` overrides it). Set `ROADSENSE_SEARCH_URL=https://your-host.example/search` in the app's local build properties. Keep one running instance for the entire app. It coalesces identical requests, caches up to 1,024 results for an hour, and spaces upstream requests at least one second apart. An uncached search that arrives while the service is busy receives HTTP 429. Configure access logs to omit queries and location bias. To change geocoders without releasing another APK, set the server's `NOMINATIM_SEARCH_URL` to a compatible endpoint and restart it. The public endpoint is intended for moderate use and limits combined application traffic. [Nominatim usage policy](https://operations.osmfoundation.org/policies/nominatim/)

## Disclaimer

Measurements such as two-wheeler lean angle, road surface classification, pothole/bump detection, inertial dead reckoning, and performance timing are **experimental estimates** derived from consumer smartphone sensors and GNSS. Always ride safely and adjust settings only while parked.
