# RoadSense v2.1.0

**Release Date:** 2026-12-21  
**Version Code:** 5  
**Previous Release:** v2.0.1

---

## Highlights

- **Fuel Log & Mileage Prediction Overhaul** — Accurate full-tank-to-full-tank mileage tracking with a clear "How it works" guide, partial fill support, cost tracking, and live range prediction.
- **Road View Defaults to HDG (Heading-Up)** — The map now opens facing your direction of travel by default, with your manual toggle to North preserved across screen rotations.
- **CSV Export Fix & Stability Improvements** — Fixed ride CSV sharing, tightened Google idle map gating in Hybrid mode, and hardened backup exclusion rules.

---

## What's New

### Fuel Log & Range Prediction
- Added a concise **How it works** note right inside the Fuel Log explaining baseline fills, subsequent full fills, and partial top-ups.
- Switched to **full-tank-to-full-tank** mileage calculation with **Full tank / Partial fill** chips so mid-trip top-ups are properly accumulated into the next full tank interval.
- Sorted entries strictly by **odometer reading** ascending so backdated or out-of-order entries calculate accurately.
- Changed average mileage to a true **fuel-weighted average** (`total distance ÷ total fuel`).
- Added live **Estimated Range** and **Next Fill Odometer** predictions based on your vehicle's average mileage (pre-filled with your latest fill volume and editable).
- Added optional **Total cost** (calculates average **cost per km/mi**) and optional **Note** fields.
- Added full **Metric** (`km`, `L`, `km/L`) and **Imperial** (`mi`, `gal`, `mpg`) unit support that stays in sync if you switch units.
- Added **input validation** (positive fuel, non-negative odometer/cost, duplicate odometer checks) with clear inline error messages.
- Added a **Recent Fill-Ups** list showing each entry's calculated mileage/status and a **Delete** button with confirmation.

### Navigation & Map
- **Road View** now opens in **HDG (Heading-Up)** mode by default so you can switch to North (`N`) whenever you prefer.
- Preserved the user's `HDG` / `N` toggle state across configuration changes (such as screen rotation).

---

## Bug Fixes & Improvements

- **Fixed CSV ride export:** Tapping **CSV** in Ride Details now opens the Android share sheet via `FileProvider` (matching GPX export) instead of silently saving to cache.
- **Fixed Hybrid Dashboard map provider check:** Aligned `googleIdleMap` with Road View so it checks for a valid Google API key and map availability instead of relying on nearby search results.
- **Precision Altimeter safety:** Replaced unsafe non-null assertions on mutable session state with safe local captures.
- **Backup rule fix:** Updated Android backup/data extraction exclusions to use the correct `datastore/` file paths for `roadsense_prefs.preferences_pb` and `roadsense_api_usage.preferences_pb`.
- **Automated testing:** Added 8 new unit tests in `FuelLogCalculatorTest` covering weighted averages, out-of-order entries, partial fills, cost tracking, validation, and Imperial conversions. All **67/67** unit tests pass.

---

## Release & Signing CI

- Added a GitHub Actions workflow (`release-apk.yml`) to run unit tests, build a **signed release APK** (`assembleRelease`), and publish it to GitHub Releases when a `v*` tag is pushed.

---

## Compatibility & Notes

- **No database migration required** — All existing rides, track points, road events, and fuel logs remain intact (Room schema v4). Existing fuel log entries default cleanly to full-tank fills.
- **Update compatibility** — Installable directly over signed builds sharing the same release signing key.
