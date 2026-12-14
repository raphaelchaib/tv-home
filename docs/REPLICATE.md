# Replicating this setup on another Android TV

A step-by-step playbook to turn another Android TV / Google TV into the same home screen, with the
exact commands, the order that matters, and the traps that cost us a session. It assumes the
`tv-home` launcher in this repository.

Verified on a Philips/KTC "2K SMART TV PH" (Android 14, Realtek RTD2841A) on 2026-12-13 — see
[PHILIPS-KTC-2K-22GV1.md](PHILIPS-KTC-2K-22GV1.md) for that device's record.

---

## 0. Prerequisites

- TV and computer on the same Wi-Fi.
- TV: Settings → System → About → press **OK on "Build" 7 times** → back → **Developer options** →
  **USB debugging** on.
- Computer: `adb` (or the bundled Python client), JDK 17, Android SDK `build-tools;34.0.0` and
  `platforms;android-34`.

```bash
adb version
ls "$ANDROID_HOME/build-tools/34.0.0" "$ANDROID_HOME/platforms/android-34"
```

## 1. Find the TV

```bash
# mDNS: Android TV advertises its remote service
dns-sd -B _androidtvremote2._tcp local.      # name, then:
dns-sd -L "<name>" _androidtvremote2._tcp local.   # host:6466, bt=<MAC>, wp=<port>
dns-sd -G v4 <host>.local                    # -> IPv4

# Cast (Chromecast built-in) reveals the model
dns-sd -B _googlecast._tcp local.
dns-sd -L "<instance>" _googlecast._tcp local.   # md=2K SMART TV PH, fn=Living Room TV
```

Other ways: `tools/find-tv.sh`, or scan the /24 for TCP **5555** (adb), **8008/8009** (Cast),
**6466/6467** (Android TV remote), **1925/1926** (Philips JointSpace, if enabled).

```bash
adb connect <IP>:5555
adb devices -l          # must say "device"; accept "Allow USB debugging?" on the TV
```

`unauthorized` means the TV is waiting for the dialog; `offline` usually means it rebooted — retry
`adb connect` once the network is back.

## 2. Inventory before changing anything

```bash
D=<IP>:5555
adb -s $D shell getprop ro.product.model
adb -s $D shell getprop ro.product.manufacturer          # ODM: KTC, TCL, Hisense...
adb -s $D shell getprop ro.build.version.release         # 11, 12, 14 ...
adb -s $D shell 'wm size; wm density'                    # panel vs. rendering size
adb -s $D shell 'cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME'
adb -s $D shell 'pm list packages -d'                    # already disabled
adb -s $D shell 'cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER'
```

From the leanback list, note: the **Live TV / tuner** app, the manufacturer **input picker**, and
which apps the household actually uses. Record the current HOME activity — it is the undo anchor.

## 3. Adapt the launcher to this TV

`launcher/res/values/config.xml`:

| Key | What to put |
|---|---|
| `dock_apps` | apps the household uses (skip missing ones automatically) |
| `hidden_apps` | never show as tiles: Settings, manual, the tuner app |
| `live_tv_package` | e.g. `com.realtek.tv`, `com.tcl.tv`, `com.mediatek.wwtv.tvcenter` |
| `input_picker_package` | the manufacturer source picker |
| `columns` | tiles per row (5 fits 16:9 at 720p) |
| `weather_city` | city for the weather line (empty hides it) |
| `bing_wallpaper` | `true` to use Bing's photo of the day as the wallpaper |
| `photos_folder` | folder the launcher reads user photos from (`Pictures/tvhome`) |
| `screensaver_minutes` | idle minutes before the clock screensaver (`0` disables it) |
| `ai_endpoint` / `ai_model` | leave empty: the key belongs in `ai.json` on the device |
| `key_map` | remote remapper, `KEYCODE=app:<pkg> \| inputs \| assist \| home` |

`launcher/AndroidManifest.xml` → `<queries>`: **declare the same packages you reference** (Live TV,
input picker, and any package the launcher checks). Android 11+ hides packages from apps that do
not declare them, and the symptom is silent: "Live TV" simply never appears in the Inputs menu.

```xml
<queries>
  <intent>
    <action android:name="android.intent.action.MAIN" />
    <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
  </intent>
  <package android:name="com.realtek.tv" />
  <package android:name="com.realtek.menu" />
</queries>
```

## 4. Build

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=$HOME/Library/Android/sdk      # or /opt/homebrew/share/android-commandlinetools
bash launcher/build-and-install.sh --build          # -> launcher/build/tvhome.apk
```

The build is plain `aapt2` + `javac` + `d8` + `apksigner`; no Gradle. Verified with build-tools
34.0.0 and platform android-34.

## 5. Install and grant the permissions

`build-and-install.sh` (no `--build`) does all of this, one `adb shell` per command:

```bash
adb -s $D install -r launcher/build/tvhome.apk
adb -s $D shell 'pm grant com.mihir.tvhome android.permission.ACCESS_FINE_LOCATION'
adb -s $D shell 'appops set com.mihir.tvhome GET_USAGE_STATS allow'
adb -s $D shell 'pm grant com.mihir.tvhome android.permission.READ_TV_LISTINGS'
adb -s $D shell 'cmd notification allow_listener com.mihir.tvhome/.MediaListenerService'
adb -s $D shell 'pm grant com.mihir.tvhome android.permission.RECORD_AUDIO'
adb -s $D shell 'pm grant com.mihir.tvhome android.permission.READ_MEDIA_IMAGES'
adb -s $D shell 'pm grant com.mihir.tvhome android.permission.WRITE_SECURE_SETTINGS'
```

| Permission | Why | If missing |
|---|---|---|
| `ACCESS_FINE_LOCATION` | read the Wi-Fi SSID for the pill | pill says "Wi-Fi" |
| `GET_USAGE_STATS` (appop) | the "recently used" row | row is hidden |
| `READ_TV_LISTINGS` | Watch Next rows | only the session history is used |
| notification listener | read media sessions (now playing + continue watching) | both are hidden |
| `RECORD_AUDIO` | Ask AI (speech recogniser) | it falls back to typing the question |
| `READ_MEDIA_IMAGES` | own wallpapers from `Pictures/tvhome` | Bing / bundled photos only |
| `WRITE_SECURE_SETTINGS` | re-add **our own** accessibility service after a force-stop | screen tools stay off until you re-enable them |

Then, once, the opt-in accessibility service for screen control (an app cannot inject key events):

```bash
adb -s $D shell 'settings put secure enabled_accessibility_services \
  com.mihir.tvhome/com.mihir.tvhome.TvAccessibilityService'
adb -s $D shell 'settings put secure accessibility_enabled 1'
```

`ENABLE_ACCESSIBILITY=1 bash launcher/build-and-install.sh` does that for you on every rebuild, and
remember whether it was on before reinstalling (this TV drops the grant when the package is
replaced or force-stopped).

`READ_TV_LISTINGS` is `dangerous` on the Philips/KTC we tested, so `pm grant` works. On a build
where it is signature-only, skip it: the session-history fallback still works.

## 6. Take over HOME (order matters)

```bash
adb -s $D shell 'cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity'
adb -s $D shell 'pm disable-user --user 0 com.google.android.apps.tv.launcherx'   # or com.google.android.tvlauncher
adb -s $D shell 'pm disable-user --user 0 com.google.android.tungsten.setupwraith'
adb -s $D shell 'cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity'
adb -s $D shell 'am force-stop com.android.tv.settings'
adb -s $D shell 'input keyevent KEYCODE_HOME'
```

- **Set the home activity before disabling the stock launcher.** Reversed, the TV can end up with no
  home.
- `setupwraith` holds a higher HOME priority on Google TV and hijacks the Home button.
- The ADB transport may drop for a few seconds when the launcher changes; reconnect and continue.
- Never `pm uninstall`: everything here is `pm disable-user` and reversed with `pm enable`.

## 7. Debloat (optional, reversible)

Copy `examples/<vendor>-<model>/debloat.txt` and adapt. Apply one package per shell call:

```bash
while read -r pkg; do
  adb -s $D shell "pm disable-user --user 0 $pkg" </dev/null
done < examples/<vendor>-<model>/debloat.txt
```

Then verify against the device, not the list:

```bash
adb -s $D shell 'pm list packages -d' | wc -l
```

**Do not disable** on a Realtek/KTC set: `com.google.android.tv.remote.service` (phone remote),
`com.google.android.tv.dfuservice` + `com.realsil.ota` (remote firmware), `com.realtek.tv` (tuner),
`com.realtek.menu` (source picker), `com.realtek.systemservice`, `com.realtek.power` (standby, it
also toggles Bluetooth), `com.kgzn.serialport`, the tuner stack.

Useful targets: ACR/telemetry (`tv.anoki.acr.*`), store/demo mode, feedback consent, partner setup,
the stock launcher's promo customizer, factory test apps, the built-in browser, the built-in manual.

`tools/restore.sh <same list>` re-enables everything and brings the stock launcher back.

## 8. Verify

- [ ] Home pressed inside a third-party app returns here, with focus kept.
- [ ] Down walks: dock → continue watching → recents → all apps, and Up walks back.
- [ ] From the pills, Down enters the now playing (play/pause) and then the dock card focused before.
- [ ] Repeated Down never jumps backwards.
- [ ] Pause hides the cover backdrop with a fade; a track change swaps the art instantly.
- [ ] Inputs menu lists the HDMI/AV inputs and Live TV (proves the `<queries>` block).
- [ ] Wi-Fi pill shows the SSID (proves the location grant).
- [ ] Now playing appears with art and controls while something plays; pause hides the cover backdrop.
- [ ] Recents updates after opening an app and pressing Home.
- [ ] Long-press a tile: pin/unpin, app info, open.
- [ ] Reboot: the launcher is still HOME, the disabled packages are still disabled.

## 8b. Ask AI (optional)

Any OpenAI-compatible endpoint works (OpenAI, DeepSeek, Groq, OpenRouter, Ollama's OpenAI shim, LM
Studio). Nothing is stored in the repository: the key lives in the app's own external folder.

```bash
cat > /tmp/ai.json <<'JSON'
{"endpoint":"https://api.deepseek.com/v1/chat/completions",
 "model":"deepseek-chat",
 "key":"sk-..."}
JSON
adb -s $D push /tmp/ai.json /sdcard/Android/data/com.mihir.tvhome/files/ai.json
adb -s $D shell 'chmod 644 /sdcard/Android/data/com.mihir.tvhome/files/ai.json'
```

Press **✦ IA**, ask out loud; the answer appears and is spoken. Delete the file to disable it (the
pill then shows the setup instructions). A plain-HTTP endpoint on the LAN also works, because the
manifest sets `usesCleartextTraffic`.

## 8c. Stremio (optional)

The poster row ("EM ALTA AGORA") reads the public Cinemeta catalogs and needs no account. To open a
title, the app must be installed — Stremio is not on Google Play, so sideload the TV build:

```bash
adb -s $D shell getprop ro.product.cpu.abi          # armeabi-v7a on the Philips/KTC
# pick the matching APK from https://www.stremio.com/downloads (Android TV build)
adb -s $D push stremio-tv.apk /data/local/tmp/stremio.apk
adb -s $D shell 'pm install -r /data/local/tmp/stremio.apk'
```

Then log in on the TV (QR code / `link.stremio.com/XXXX`). The row's click uses
`stremio://detail/<type>/<imdb_id>`, which Stremio TV declares for `VIEW`.

Change the catalog in `config.xml`: `stremio_catalog` = `movie/top`, `series/top`,
`movie/imdbRating`, `series/imdbRating`, `movie/year`, `series/year`.

## 8d. Trakt (optional)

```bash
# create an API application at https://trakt.tv/oauth/applications/new
#   redirect URI: urn:ietf:wg:oauth:2.0:oob
echo '{"client_id":"...","client_secret":"..."}' > /tmp/trakt.json
adb -s $D push /tmp/trakt.json /sdcard/Android/data/com.mihir.tvhome/files/trakt.json
adb -s $D shell 'chmod 644 /sdcard/Android/data/com.mihir.tvhome/files/trakt.json'
```

Pair over MCP (`trakt_login` → code + `https://trakt.tv/activate`), or watch the TV: it shows the
code. Once linked, "continue watching" gains the Trakt titles and the launcher scrobbles
`start`/`pause`/`stop` from the active video session. `trakt_logout` removes the tokens.

Field notes: `/sync/playback` returns `paused_at` (UTC ISO), `progress` (0-100) and either a `movie`
or a `show`+`episode` pair; posters are not part of it, so they come from Metahub by IMDb id. A
suspended player can sit in `STATE_NONE`, which is why scrobbling is fed by the poll in
`MediaListenerService` (it already sees every session) and not by the home screen.

## 9. Record the model

Add `examples/<vendor>-<model>/debloat.txt` and a short note with the profile (SoC, Android version,
panel/render size, live TV package). The next setup starts from that instead of guessing.

---

## Traps (each one cost time)

1. **`adb shell` inside `while read` swallows the loop's stdin** — only the first package is
   processed and it looks like it worked. Redirect (`</dev/null`) or read the list into a variable.
2. **This vendor's Watch Next is broken.** `RtkTvProvider` registers `watch_next_program` and rejects
   the standard `watch-next-programs`; YouTube logs `Unknown URI` and the table stays empty. A normal
   app cannot fix it (the `android.media.tv` authority is the system's). The launcher falls back to
   media-session history.
3. **YouTube destroys its media session on Home.** To keep "continue watching", record from a
   background listener or a 15 s poll, not when the home screen resumes.
4. **`hasFocus()` is true for descendants** — use `isFocused()` to style the focused view itself.
5. **Emoji glyphs render in colour.** `⏸` (U+23F8) came out as a yellow square on this TV. Draw
   transport icons with `Path`, or force text presentation.
6. **`defaultFocusHighlight` (API 26+)** paints an accent-coloured highlight on focusable views with
   no background. `setDefaultFocusHighlightEnabled(false)` (or give them a background).
7. **`HorizontalScrollView` clips scaled children.** The 1.1x focus scale got cut; set
   `setClipChildren(false)` and add padding.
8. **Scrolling to a section by its row cuts the heading.** Anchor on the row minus the label height.
9. **`android.media.MediaMetadata` has no `VIDEO_*` constants.** Check the string keys
   (`"android.media.metadata.HAS_VIDEO"`, `VIDEO_WIDTH`, `VIDEO_HEIGHT`) from `keySet()`.
10. **Session art is small.** Spotify inline art is 300×300 but `METADATA_KEY_ART_URI` points at a
    640 px CDN image. Fetch it (needs `INTERNET`), cache, fall back to the bitmap.
11. **Full-size banners eat memory.** `loadBanner` returns panel-sized bitmaps (1280×720 ≈ 3.7 MB)
    for 226 px cards; downscale on load.
12. **Decode thumbnails off the UI thread** — `BitmapFactory.decodeFile` on the main thread shows up
    as "Slow UI thread" frames.
13. **Rebuilding rows on every resume is wasted work.** Compare a signature (packages + positions)
    and skip identical rebuilds.
14. **The tuner reopens by itself.** `com.realtek.globalkeyhandler` forwards `GLOBAL_BUTTON` and opens
    the channel list; disabling it is reversible. Also, when the launcher process dies (e.g. during
    `adb install`), Android brings the tuner task forward.
15. **`am start -W` reports `TotalTime: 0`** on this TV; measure cold start with
    `logcat -b events` (`am_proc_start` → `wm_on_resume_called`).
16. **A stale bond cannot be re-paired.** The TV deletes the bond when SMP times out; the remote keeps
    its own keys. Remove/reinsert the batteries to reset the remote, then pair again.
17. **Weak batteries look like a software bug.** When the LED dies at the start of pairing and the
    stack reports `HCI_ERR_HOST_TIMEOUT`, replace the cells (fresh alkaline, not NiMH).
18. **`content delete` refuses `--where`** on the TV provider; delete by URI with the id
    (`.../watch_next_program/<id>`).
19. **Marquee needs `setSelected(true)`** (or focus) — `setEllipsize(MARQUEE)` alone does nothing.
20. **The notification-listener registration can throw at `onCreate`** if it runs before the grant is
    effective; poll `getActiveSessions(getComponentName())` on a timer instead of relying on it.
21. **`am force-stop <your pkg>` wipes the accessibility grant** on this TV (the setting becomes
    `null`), so screen control "breaks" after every force-stop. Re-apply it, or grant
    `WRITE_SECURE_SETTINGS` and let the app re-add its own component (it never touches another).
22. **A suspended streamer keeps a session in `STATE_NONE`** with metadata and working transport
    controls. Filtering only `PLAYING`/`PAUSED` renders a dead-looking card without buttons.
23. **Show cached data before the network.** A deferred fetch that also owns the first paint makes a
    cold start look broken (weather blank, wallpaper black).
24. **Scoped storage blocks `File.listFiles()` on `/sdcard/Pictures`** even with the permission:
    list through `MediaStore` and open the `content://` URI.
25. **Cleartext HTTP is blocked** (targetSdk ≥ 28): a LAN LLM endpoint fails with a bare `IOException`
    until `android:usesCleartextTraffic="true"`.
26. **`adb install` of a big APK over Wi-Fi can drop the device** (`device offline`, empty error).
    Push it first and install locally: `adb push x.apk /data/local/tmp/` then
    `pm install -r /data/local/tmp/x.apk`. 87 MB went through in 27 s this way.
27. **`adb push` into `/sdcard` gives the file the shell uid**; the app cannot read it unless it is
    world-readable. `/sdcard/Android/data/<pkg>/files/` is the folder that works for config files
    (that is where `ai.json` goes).

## What not to do

- Do not rewrite the launcher in Compose or swap the ScrollView for a RecyclerView: ~45 views and a
  ~180 ms cold start do not justify the cost.
- Do not disable the stock launcher before the replacement is the resolved HOME.
- Do not disable the tuner/Live TV or the input picker without the owner's agreement — the input
  picker is the way back to HDMI if the launcher misbehaves.
- Do not disable the phone-remote service or the remote firmware updater: they are features.
