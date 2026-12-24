# RoadSense v2.1.1 (Hotfix)

**Release Date:** 2026-12-24  
**Version Code:** 6  
**Previous Release:** v2.1.0

---

## Highlights

- **Moderated Road Quality & Bump Sensitivity** — Cuts false yellow (`MODERATE`) readings from high-RPM scooter vibration and prevents single sharp jerks from painting smooth road segments red (`ROUGH`), while keeping genuine bumps, potholes, and speed breakers detected.
- **Stable & Accurate G-Force (Braking Fix)** — Smooths live longitudinal G-force jitter and prevents gravity/bias filters from cancelling sustained braking deceleration.
- **3 Release APK Variants** — GitHub Actions now builds and uploads **universal**, **arm64-v8a** (64-bit), and **armeabi-v7a** (32-bit) signed release APKs for every `v*` tag.

---

## Bug Fixes & Improvements

### Road Intelligence (`RoadImpactProcessor`)
- Tightened vertical band-pass filtering from `0.8–14.0 Hz` to `1.0–11.5 Hz` to suppress aliased high-RPM engine vibration at 50 Hz sampling.
- Tuned trigger thresholds (`0.34 / 0.26 G` → `0.43 / 0.34 G` for 2W / 4W), speed scaling (`0.80–1.15×` → `0.88–1.25×`), adaptive in-band noise margin (`1.85×` → `2.1×`, capped at `0.68 / 0.52 G`), and dynamic longitudinal margin (`0.10×` → `0.12×`, capped at `0.07 G`).
- Raised waveform classification thresholds (`POTHOLE`: `0.56/0.44 → 0.62/0.49 G`, `SPEED_BREAKER`: `0.42/0.34 → 0.45/0.36 G`, `BUMP`: `0.25/0.20 → 0.32/0.25 G`).
- Extended event cooldown from `550–850 ms` (`wheelPass + 150 ms`) to `750–1100 ms` (`wheelPass + 250 ms`) so close pothole + rebound hits merge into a single event.
- Clamped isolated transient spikes to `±0.75 G` when computing the 1 s surface RMS (unclipped values are still used for discrete bump/pothole detection), added a gentle `+20%` speed allowance (`6.9–20 m/s`), raised `SMOOTH` limits to `0.12 / 0.09 G`, and required **2 consecutive rough windows** (or a single severe window ≥ `1.35× moderateLimit`) before marking `ROUGH` (red).

### G-Force & Braking (`SensorFusionEngine`, `AttitudeAndGravityCompensator`, `LongitudinalFusionFilter`)
- Added `displayLongLP = LowPassFilter(1.6f)` on the Kalman-fused longitudinal G-force output (previously unfiltered), lowered `accelLPX`/`accelLPY` (`4.5 → 1.6 Hz`) and `accelLPZ` (`8.0 → 2.5 Hz`), and eased `UI_PUBLISH_INTERVAL_MS` from `40 ms` to `80 ms` so live G-force readings stop flickering rapidly.
- Added tilt-error gating (`sinErr > 0.10`) in `AttitudeAndGravityCompensator` and clamped integral windup (`0.08`) so sustained braking (~17° specific-force tilt at `-0.30 G`) is not absorbed into the gravity vector.
- Reduced longitudinal Kalman bias adaptation (`qBias: 0.04 → 0.008 / trust`, `p11` cap `2.5 → 0.6`, `biasMps2` clamp `±2.0 m/s²`) and attenuated bias gain (`0.15×`) during strong acceleration/braking (`> 1.8 m/s²`) so lagged GNSS velocity does not cancel real braking force.

### Release CI & APK Variants
- Added opt-in ABI splits in `app/build.gradle.kts` (`-ProadsenseAbiSplits=true`) keeping normal local builds as a single APK.
- Updated `.github/workflows/release-apk.yml` to build, verify, checksum, and upload all 3 signed APKs while preserving `RELEASE_NOTES_<tag>.md` publishing:
  - `RoadSense.v2.1.1-universal.apk`
  - `RoadSense.v2.1.1-arm64-v8a.apk`
  - `RoadSense.v2.1.1-armeabi-v7a.apk`

### Verification
- All **69/69** unit tests pass (including new regression tests for 14 Hz buzz staying `SMOOTH`, 0.42 G ripple rejection, single 1.1 G jerk not marking `ROUGH`, rebound hit merging, sustained braking attitude preservation, and lagged-GNSS braking preservation).

---

## Which APK Should I Install?
- **`arm64-v8a`** — Recommended for almost all modern Android phones (smallest 64-bit build).
- **`armeabi-v7a`** — For older 32-bit Android devices.
- **`universal`** — Works on any device if you are unsure.

---

## Compatibility & Notes
- **No database migration required** — All existing rides, track points, road events, and fuel logs remain intact.
- **Update compatibility** — Installable directly over signed `v2.1.0` builds sharing the same release signing key.
