# SignalWalk

A precision-finding dial for cellular reception on Android. It shows the live
serving-cell signal in dBm, keeps the dial pointed at the direction that has been
measuring best, and pulses a short haptic tap whose rhythm quickens as you come
onto that direction.

Everything happens on the phone. There is no network access, no analytics and no
account: the radio reading and the heading are only used locally.

> **Which project this is.** This repository is the working app, and it is the
> only one that builds. The earlier draft of SignalWalk never linked — no
> activity, theme, launcher icon, layout or cell reader — and is kept only as a
> record in
> [SignalWalk-legacy](https://github.com/ahasnimsandu/SignalWalk-legacy). Do not
> build that one; its code has been removed from its working tree and left in
> its history.

## What it does

- **Live signal** — reads the serving LTE / 5G / WCDMA cell from
  `TelephonyManager.getCellInfoList()` about every 0.7 s, with RSSI, band and
  cell id. dBm is smoothed so the number settles instead of flickering.
- **Heading** — rotation-vector sensor first, GPS bearing as the fallback when
  the sensor is missing.
- **Survey** — every sample is filed into one of 16 heading buckets and combined
  as a power-weighted circular mean, which gives both a best bearing and a
  confidence. A serving-cell change resets the survey.
- **Guidance** — the accuracy cone on the rim narrows as confidence grows, and
  the pulse interval shortens with two things: weak signal (something is wrong)
  and how closely you are facing the answer (you are warm). A single crisp tap
  confirms the moment you come onto it.
- **The dial** is drawn with `Canvas` and driven by damped springs, not by
  interpolation: the needle carries momentum, the card follows it a beat later,
  and every entrance is a staged timeline rather than a fade.

## Build

No Gradle. `aapt2` → `javac` → `d8` → `zip` → `apksig`:

```bash
bash tools/build.sh
```

Needs JDK 17 and an Android SDK with platform 33 and build-tools 34. Override the
paths with `ANDROID_HOME`, `ANDROID_JAR`, `AAPT2`, `D8` or `APKSIG_JAR` if yours
live elsewhere. `tools/apksig.jar` ships with the project. A signing keystore is
generated on the first build if `tools/signal-signing.jks` is missing.

Output: `SignalWalk.apk`, version `1.0.0` (`version.txt` drives both version name
and version code).

## Install

```bash
adb install -r SignalWalk.apk
```

Or download `SignalWalk.apk` from the releases page and open it on the phone
(sideloading has to be allowed for the app that opens it).

Grant location and, on Android 13+, notifications. On Android 11 and older the
notification prompt does not exist and nothing needs doing.

## Permissions

| Permission | Why |
| --- | --- |
| `ACCESS_FINE_LOCATION` | GPS-bearing heading fallback |
| `ACCESS_COARSE_LOCATION` | same, at lower accuracy |
| `READ_PHONE_STATE` | cell signal and serving-cell identity |
| `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | tell "on Wi-Fi, radio idle" from mobile data |
| `VIBRATE` | the guidance pulses |
| `POST_NOTIFICATIONS` | only needed if the foreground service is used |

`FLAG_KEEP_SCREEN_ON` is held while the dial is on screen, because the whole
point is walking around with it visible.

## Source map

```
app/src/main/java/com/signalwalk/app/
  MainActivity.java    polls the radio, runs the survey, animates the text
  FindView.java        the dial: geometry, springs, intro, cone, pulses, particles
  BarsView.java        five-slot meter, one spring per slot, held peak
  DirectionSurvey.java heading buckets + circular mean + confidence
  CellReader.java      cell info reading and dBm/bars conversion
  Heading.java         orientation sensor, GPS fallback, bearing maths
  Spring.java          damped harmonic integrator (fixed 4 ms sub-steps)
  Motion.java          spring interpolators, entrances, pop, reduced-motion check
  SignalService.java   foreground service (declared; the activity does the polling)
```

## Limits

- An unrooted app cannot see tower positions, so the direction is learned by
  walking: a few seconds of movement in each direction is what makes the survey
  meaningful. Standing still can only reproduce the current reading.
- WCDMA RSSI is an approximation (`-113 - 2 * rusf`) because the raw level is not
  exposed.
- On a phone that hides serving-cell signal from third-party apps the readout
  stays at `--` and the dial still works as a compass and survey logger.
