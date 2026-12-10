# SignalWalk

## 1.2.0

- Monochrome. Black, white and grey only, in both themes. Signal strength is
  read by brightness, not by colour.
- **Cells** card: the serving cell and the neighbours the modem reports, with
  dBm, band, PCI and RSRQ. The card says how many cells the modem shared.


A precision-finding dial for cellular reception on Android. It shows the live
serving-cell level, learns which way the tower is by measuring while you turn,
and leads you there with a needle, a haptic rhythm, one short line of text and a
small map of the field.

Everything happens on the phone. There is no network access, no analytics and no
account: the radio reading, the heading and the position are only used locally.

> **Which project this is.** This repository is the working app, and it is the
> only one that builds. The earlier draft of SignalWalk never linked — no
> activity, theme, launcher icon, layout or cell reader — and is kept only as a
> record in
> [SignalWalk-legacy](https://github.com/ahasnimsandu/SignalWalk-legacy). Do not
> build that one; its code has been removed from its working tree and left in
> its history.

## What it does

- **Live signal** — reads the serving cell every 0.7 s. On Android 12 and up it
  uses `requestCellInfoUpdate` with one `TelephonyCallback`; on Android 11 and
  older it uses `getAllCellInfo` plus a `PhoneStateListener`. It shows dBm, bars,
  technology, band, cell id, PCI and tracking area. Levels are smoothed so the
  number settles instead of flickering. When the firmware hides cell data the
  level from `SignalStrength` is used and the technology name is marked with
  `~`, so a rough value is never passed off as a measured one.
- **Heading** — the rotation vector sensor first, an accelerometer plus
  magnetometer matrix as the fallback, the legacy orientation sensor last, and
  GNSS course only while walking above 1.2 m/s.
- **The field** — `SignalMap` files every sample into one of 24 headings (15°
  each) and keeps a smoothed peak per heading, with a slow decay so an old part
  of the turn stops steering the needle. From that table it gives a best bearing
  (a power-weighted circular mean near the peak), a confidence, a dB spread and
  the best measured spot. A serving-cell change clears the table, because
  averaging two towers would point at neither.
- **Guidance** — "walk forward", "bear right 32°", or the distance and direction
  back to the best spot. The accuracy cone on the rim narrows as confidence
  grows, the pulse rhythm quickens as you come onto the answer, and one crisp
  tap confirms the moment you reach it.
- **Views** — the dial is drawn with `Canvas` and driven by damped springs: it
  carries momentum, tilts under your finger, and runs its entrance as a staged
  timeline. Beside it are a five-slot meter, a one-minute history strip with the
  best point marked, and a small polar chart of the measured field: a sharp lobe
  points at the tower, a circle means the room is flat.
- **Themes** — system, light or dark, from one button, stored in preferences.
  Every surface uses one colour set, including the status bar.

## Build

No Gradle. `aapt2` → `javac` → `d8` → `zip` → `apksig`:

```bash
bash tools/build.sh
```

Needs JDK 17 and an Android SDK with platform 33 and build-tools 34. Override the
paths with `ANDROID_HOME`, `ANDROID_JAR`, `AAPT2`, `D8` or `APKSIG_JAR` if yours
live elsewhere. `tools/apksig.jar` ships with the project. A signing keystore is
generated on the first build if `tools/signal-signing.jks` is missing.

Output: `SignalWalk.apk`. The version in `version.txt` drives both the version
name and the version code (currently 1.1.0, code 10100).

## Install

```bash
adb install -r SignalWalk.apk
```

Or download `SignalWalk.apk` from the releases page and open it on the phone
(sideloading has to be allowed for the app that opens it).

Grant location and phone state. On Android 13 and newer the notification prompt
also appears.

## Permissions

| Permission | Why |
| --- | --- |
| `ACCESS_FINE_LOCATION` | cell readings and the GPS course and position |
| `ACCESS_COARSE_LOCATION` | the same, at lower accuracy |
| `READ_PHONE_STATE` | cell signal and serving-cell identity |
| `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | tell "on Wi-Fi" from mobile data |
| `VIBRATE` | the guidance pulses |
| `POST_NOTIFICATIONS` | only used by the permission prompt; nothing posts a notification |

`FLAG_KEEP_SCREEN_ON` is held while the dial is on screen, because the whole
point is walking around with it visible.

## Source map

```
app/src/main/java/com/signalwalk/app/
  MainActivity.java  polls the radio, drives the map, themes, text and haptics
  SignalMap.java     24 measured headings, best bearing, confidence, best spot
  FindView.java      the dial: geometry, springs, intro, cone, pulses, particles
  BarsView.java      five-slot meter, one spring per slot, held peak
  HistoryView.java   last minute of level as a line
  FieldView.java     polar chart of the measured field
  CellReader.java    cell info reading, both platform paths, dBm and bars
  Heading.java       sensors, GPS fallback, bearing maths
  Palette.java       the light and dark colour sets
  Spring.java        damped harmonic integrator (fixed 4 ms sub-steps)
  Motion.java        spring interpolators, entrances, pop, reduced-motion check
```

## Limits

- An unrooted app cannot see tower positions, so the direction is learned by
  measuring: turning the phone through the circle is what makes the answer
  meaningful. Standing still can only repeat the current reading.
- On LTE the reported level is RSRP, which reads lower than a plain signal meter.
  Compare the number against the same phone in the same place, not against bars.
- WCDMA RSSI is an approximation (`-113 + 2 * asu`) because the raw level is not
  exposed.
- On a phone that hides serving-cell data from third-party apps the readout stays
  at `--`; the dial still works as a compass and a field recorder.
- The best measured spot needs a location fix. Without one the app still shows
  the spread of the field.
- The field is measured in buckets of 15°, so the bearing is as fine as the
  survey is long: a slow full turn with the phone held out gives the best result.
