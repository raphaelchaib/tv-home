# living-room-ktc

Philips/KTC "2K SMART TV PH" — the reference device of the fleet. Full narrative, the remote-control
diagnosis and the learning records are in [../PHILIPS-KTC-2K-22GV1.md](../PHILIPS-KTC-2K-22GV1.md);
this page is the operational record: what is on the TV and how to put it back.

| Field | Value | Observed with |
|---|---|---|
| slug | `living-room-ktc` | — |
| model / ODM | `2K SMART TV PH` / KTC (`mountbaker`) | `getprop ro.product.model` |
| SoC | Realtek RTD2841A | `getprop ro.board.platform` |
| Android / SDK | 14 / 34 | `getprop ro.build.version.release` / `.sdk` |
| ABI | `armeabi-v7a` (32-bit) | `getprop ro.product.cpu.abi` |
| panel | 1920×1080 physical, render override 1280×720 | `wm size` / `wm density` |
| connection | `192.168.0.75:5555` (DHCP — re-read before every session) | `adb devices -l` |
| stock HOME | `com.google.android.apps.tv.launcherx/.home.HomeActivity` | `resolve-activity … HOME` before the takeover |
| launcher | `com.mihir.tvhome` **1.5** (`versionCode` 5) — release `v0.6.0` | `dumpsys package com.mihir.tvhome` |
| config profile | repo `launcher/res/values/config.xml` (reference device: no per-device override) | — |
| debloat list | [`examples/ktc-philips-2k-22gv1/debloat.txt`](../../examples/ktc-philips-2k-22gv1/debloat.txt), 13 packages | `pm list packages -d \| wc -l` → 13 |
| MCP | **on** (`:8765`, bearer token stored on the device, code shown on the TV) | `curl http://192.168.0.75:8765/` |
| accessibility | **on** — `com.mihir.tvhome/com.mihir.tvhome.TvAccessibilityService` | `settings get secure enabled_accessibility_services` |
| measurements | PSS **28–53 MB** (bitmap-dependent), Java heap **2.3–3.6 MB**, cold start **168–197 ms**, idle **0 frames** | `dumpsys meminfo`, `logcat -b events`, `dumpsys gfxinfo` |
| last verified | **2026-12-13** (1.5, launcher modes + profile shortcut) | this session |

## Grants applied (repeat after every reinstall)

```bash
adb -s 192.168.0.75:5555 shell 'pm grant com.mihir.tvhome android.permission.ACCESS_FINE_LOCATION'
adb -s 192.168.0.75:5555 shell 'appops set com.mihir.tvhome GET_USAGE_STATS allow'
adb -s 192.168.0.75:5555 shell 'pm grant com.mihir.tvhome android.permission.READ_TV_LISTINGS'
adb -s 192.168.0.75:5555 shell 'cmd notification allow_listener com.mihir.tvhome/.MediaListenerService'
adb -s 192.168.0.75:5555 shell 'pm grant com.mihir.tvhome android.permission.RECORD_AUDIO'
adb -s 192.168.0.75:5555 shell 'pm grant com.mihir.tvhome android.permission.READ_MEDIA_IMAGES'
adb -s 192.168.0.75:5555 shell 'pm grant com.mihir.tvhome android.permission.WRITE_SECURE_SETTINGS'
```

`launcher/build-and-install.sh` does all of this; `ENABLE_ACCESSIBILITY=1` also restores the
accessibility grant, which this build drops when the package is replaced or the app is force-stopped.

## Secrets on this device (never in the repository)

| File | Purpose | State |
|---|---|---|
| `/sdcard/Android/data/com.mihir.tvhome/files/ai.json` | OpenAI-compatible endpoint + key for the ✦ pill | not configured yet |
| `/sdcard/Android/data/com.mihir.tvhome/files/trakt.json` | Trakt client_id + client_secret | not configured yet |

## Sideloaded apps

| App | Version / origin | Remove with |
|---|---|---|
| Stremio TV | 1.10.4 `armeabi-v7a`, APK from `dl.strem.io/android/v1.10.4-androidTV/` | `adb uninstall com.stremio.one` |

Stremio was installed on 2026-12-13 and is **awaiting the owner's login** (QR / `link.stremio.com`).
Until then the "EM ALTA AGORA" row opens the app's login screen.

## Profiles

Two separate things:

- **Android users**: not switchable — `dumpsys user` reports `Supports switchable users: false` and
  `am switch-user 10` fails with `Cannot switch to User #10: not supported`.
- **Launcher modes ("perfis")**: one mode "Principal" (dock 4, no hidden apps, no PIN). Modes are the
  launcher's own separation (dock + hidden apps + PIN); audit with the MCP tool `profiles_status`.
- **Google TV account profiles**: **available** through the stock launcher's chooser
  (`com.google.android.apps.tv.launcherx/.profile.chooser.ProfileChooserActivity`). Two accounts are
  on the TV (`raphachaib@`, `carlosatg@`).

Switching is `tools/profiles.command` (double-click) or `tools/profiles.sh` (enable stock launcher →
chooser → pick/Back → disable → Home). The
stock launcher stays **disabled** by default: while enabled it takes HOME on this image (~100 MB PSS)
regardless of the role holder.

## Known quirks of this set

- `am force-stop com.mihir.tvhome` **clears the accessibility grant** (setting becomes `null`).
- The vendor Settings app reopens after `am force-stop com.android.tv.settings`; the install script no
  longer force-stops it.
- `RtkTvProvider` registers `watch_next_program` and rejects the standard `watch-next-programs`; Watch
  Next stays empty, the media-session history feeds "continue watching".
- `com.realtek.globalkeyhandler` is disabled (it reopened the tuner on its own).
- The BT remote needs fresh **alkaline** cells; a weak cell browns out at pairing and looks like a
  stack bug.

## Rollback

```bash
# launcher back to stock
adb -s 192.168.0.75:5555 shell 'cmd package set-home-activity --user 0 com.google.android.apps.tv.launcherx/.home.HomeActivity'
adb -s 192.168.0.75:5555 shell 'pm enable com.google.android.tungsten.setupwraith'
adb -s 192.168.0.75:5555 shell 'pm enable com.google.android.apps.tv.launcherx'
adb -s 192.168.0.75:5555 shell 'input keyevent KEYCODE_HOME'

# debloat
tools/restore.sh examples/ktc-philips-2k-22gv1/debloat.txt
```

Keep the previous APK (`launcher/build/tvhome.apk` of the released version) next to this record when
the launcher moves to a new version, so a rollback does not need a rebuild.

## Notes

- The owner prefers the launcher's own dock order: YouTube, Prime Video, Apple TV, Spotify.
- Own wallpapers are read through **MediaStore** from `Pictures/tvhome`; an `adb push` there is not
  indexed and belongs to the shell uid, so it is invisible to the app.
