# DriveHome

A fast, minimal home screen (launcher) for a **TS18 Android car head unit**
(Unisoc UIS8581A, Android 10, 1280×720 @ 160 dpi). Plain Java, no libraries, no Gradle,
no animations, no live widgets — built to stay smooth on a weak chip.

The home screen is a "cockpit": what the driver glances at is the hero, apps are one tap away.
Look ("Precision"): near-black warm greys, panels faintly lit from above, one signal-orange
accent kept for the speed, the next prayer, what is on now and the main action; the
[Barlow](https://github.com/jpt/barlow) typeface (SIL Open Font License, `docs/fonts/Barlow-OFL.txt`).

- Speed gauge (GPS): large numeral inside a 0–160 km/h dial (ticks every 5 km/h, a marker at the
  exact value), redrawn only when the value changes.
- Clock + date.
- Prayer times under the clock, computed **offline** from the GPS position (no internet, no data
  files; the last position is saved, so they work at once after a restart and without signal).
  The next prayer is highlighted with the time left; tap for the whole day (Imsak and sunrise
  too), the calculation method (automatic by region: Kemenag in Indonesia, Umm al-Qura in Arabia,
  ISNA in North America, MWL elsewhere…) and the Asr rule. Kemenag times include its official
  margin (+2 min, Dhuhr +3) and match its published Jakarta schedule to the minute.
- Alert at the start of each prayer, also while Maps is in front: a heads-up notification and a
  sound — a built-in chime, or your own adhan (pick an audio file once from USB, SD card or
  Downloads; it is copied into the app). Plays at the media volume; music pauses for the adhan and
  resumes after. Tap the alert, its Stop button or the prayer strip to silence it. A parked
  (sleeping) unit is never woken, and an alert that would come late is dropped.
  Prayer sheet → **Alert**: chime / audio file / notification only / off, and **Test sound**.
- **Kajian near you** (the big card under the prayer times): the next two kajian within 15 km,
  soonest first, from the [KajianNow API](https://github.com/jadwal-kajian/kajiannow-ui/blob/master/docs/API.md),
  with their straight-line distance; "Ba'da Maghrib" shows that masjid's computed adhan time.
  **All kajian near you** → today's or tomorrow's list, nearest or soonest first; tap one for
  speaker, book, address, contact, the poster (tap to zoom) and **Navigate** (Google Maps).
  Internet only when there is something new: the day's list (~230 KB) once, then a 37-byte
  "changed?" check at most every 30 min while the home screen is in front. Today's and tomorrow's
  lists are kept, so they still show offline. Copies of one kajian sent in by several groups are
  merged.
- Dock of 8 pinned apps + **All apps** drawer.
  - Long-press an app in the drawer → **Pin to home screen** (pick the slot to replace) / App info.
  - Long-press a dock app → choose another app for the slot (an app already on home swaps places),
    or **Remove from home** (the slot goes back to its default).
- Long-press the gauge or the clock → original launcher / choose home app / Android settings /
  check for updates / move the gauge to the other side (left- or right-hand drive) / hide prayer
  times (and their alerts) / hide kajian (the card then shows now playing with prev / play-pause /
  next again).

## Work anywhere, go to the car only to deploy

| Task | Needs the car? | Command |
|---|---|---|
| Edit code | no | `src\com\drivehome\launcher\*.java`, `AndroidManifest.xml`, `res\` |
| Build APK | no | `.\build.ps1` → `out\drivehome.apk` |
| Test on an emulator that matches the unit | no | `.\tools\emulator.ps1` then `.\deploy.ps1 -Serial emulator-5554 -Build` |
| Install on the head unit | **yes** | enable ADB over Wi-Fi ([docs/HEADUNIT.md](docs/HEADUNIT.md#enable-adb-over-wi-fi-needed-for-every-deploy--resets-on-reboot)), then `.\deploy.ps1 -Scan -Build` |
| Screenshot the head unit | yes | `.\tools\screenshot.ps1` (fixes the unit's sideways screencap) |
| Put the original launcher back | yes | `.\deploy.ps1 -Revert` |
| Check prayer-time accuracy | no | `.\tools\prayercheck.ps1` (desktop JVM, against published schedules) |

Run scripts from this folder in PowerShell. If scripts are blocked:
`powershell -ExecutionPolicy Bypass -File .\deploy.ps1 -Scan -Build`.

## Requirements (this PC already has them)
- Android SDK at `%LOCALAPPDATA%\Android\Sdk` with build-tools 35.0.0, platform android-35, platform-tools.
- JDK: Android Studio's bundled `jbr` (path is a parameter in `build.ps1`).
- Emulator (optional): `system-images/android-29/default/x86_64`.

## Signing — important
Android only accepts an update signed with the **same key** as the installed copy.
`build.ps1` signs with `%USERPROFILE%\.android\drivehome-release.jks` (password in
`drivehome-release.properties` next to it). These live **outside the repo — never commit them.**
Back them up; if they're lost, the next install needs `adb uninstall com.drivehome.launcher` first
(tile layout resets). CI can sign with the same key via the `DRIVEHOME_KEYSTORE` /
`DRIVEHOME_STORE_PASS` environment variables.

## Layout
```
AndroidManifest.xml        app manifest (min/target SDK 29 are passed by build.ps1)
res/                       theme, icon, Barlow font (UI itself is built in code, no layouts)
src/com/drivehome/launcher Java sources
build.ps1                  Gradle-free build: aapt2 → javac → d8 → zipalign → apksigner
deploy.ps1                 connect, install, grant permissions, set as home
tools/screenshot.ps1       correctly rotated screenshots from the unit
tools/emulator.ps1         creates/boots an emulator matching the unit
docs/HEADUNIT.md           device facts, how to enable ADB, tweaks applied + undo commands
```
