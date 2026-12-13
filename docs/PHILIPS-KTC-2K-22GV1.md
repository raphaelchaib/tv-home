# Philips / KTC "2K SMART TV PH" — device record

Everything applied to this specific TV: profile, configuration, permissions, debloat, measurements,
the remote-control diagnosis, and what is still open. Written 2026-12-13.

## Profile

| Item | Value |
|---|---|
| Model / ODM | `2K SMART TV PH` / KTC (`mountbaker`) |
| SoC | Realtek RTD2841A |
| Android | 14 (SDK 34), build `UKRC.260302.025` (2026-04-08) |
| RAM | 1.5 GB (`MemTotal 1572864 kB`) |
| Panel | 1920×1080 physical, **override to 1280×720**, density 213 |
| Serial / BT | `C861D009B8D7` / `28:7B:11:90:84:17` |
| IP / Wi-Fi | 192.168.0.75, 5 GHz, RSSI ≈ −53 dBm, 390 Mbps |
| Stock HOME | `com.google.android.apps.tv.launcherx/.home.HomeActivity` |
| Live TV / picker | `com.realtek.tv` / `com.realtek.menu` |
| Remote | `PHLRC`, `A4:C1:38:F9:DD:6E`, BLE HID (Telink, vendor 0x248A) |
| Apps with a launcher | YouTube, YouTube Music, Prime Video, Apple TV, Claro TV, Play Games, Media Player, Miracast, Manual, Play Store |

## Applied configuration

`launcher/res/values/config.xml`:

```xml
<dock_apps>com.google.android.youtube.tv, com.amazon.amazonvideo.livingroom,
           com.apple.atve.androidtv.appletv, com.spotify.tv.android</dock_apps>
<hidden_apps>com.android.tv.settings, com.electronic.manual, com.realtek.tv</hidden_apps>
<live_tv_package>com.realtek.tv</live_tv_package>
<input_picker_package>com.realtek.menu</input_picker_package>
<columns>5</columns>
```

`AndroidManifest.xml` → `<queries>` declares `com.realtek.tv` and `com.realtek.menu` (without it the
"Live TV" row never appears in the Inputs menu).

`examples/ktc-philips-2k-22gv1/debloat.txt` is the list below.

## Permissions granted over ADB

```bash
pm grant com.mihir.tvhome android.permission.ACCESS_FINE_LOCATION     # Wi-Fi SSID pill
appops set com.mihir.tvhome GET_USAGE_STATS allow                     # recents row
pm grant com.mihir.tvhome android.permission.READ_TV_LISTINGS         # Watch Next (dangerous here)
cmd notification allow_listener com.mihir.tvhome/.MediaListenerService # media sessions
```

`INTERNET` is declared in the manifest and used only to fetch the cover-art URL the media session
declares (Spotify's 640 px CDN copy instead of the 300 px inline bitmap).

## HOME takeover

```bash
cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity
pm disable-user --user 0 com.google.android.apps.tv.launcherx
pm disable-user --user 0 com.google.android.tungsten.setupwraith
cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity
am force-stop com.android.tv.settings
input keyevent KEYCODE_HOME
```

## Disabled packages (13, all reversible)

| Package | Reason |
|---|---|
| `com.google.android.apps.tv.launcherx` | stock launcher (replaced) |
| `com.google.android.tungsten.setupwraith` | hijacks the Home button on Google TV |
| `com.realtek.globalkeyhandler` | forwards `GLOBAL_BUTTON`; reopened the tuner channel list on its own |
| `tv.anoki.acr.anokiacroptin` | automatic content recognition / ad targeting |
| `com.realtek.leanbacklauncher.partnercustomizer` | promo rows for the stock launcher |
| `com.realtek.storemode` | retail demo mode |
| `com.android.tv.feedbackconsent`, `com.google.android.feedback` | feedback agents |
| `com.google.android.partnersetup` | one-shot partner setup |
| `com.google.android.tv.googletvremotepairer.customizationsample` | sample pairer overlay |
| `com.kgzn.tvfactory` | factory test app |
| `com.vewd.core.service` | built-in browser (HbbTV/teletext) |
| `com.electronic.manual` | built-in manual (also hidden from the grid) |

**Kept on purpose:** `com.google.android.tv.remote.service` (phone remote), `com.google.android.tv.dfuservice`
and `com.realsil.ota` (remote firmware), `com.realtek.tv` / `com.realtek.menu` (tuner + source picker),
`com.realtek.systemservice`, `com.realtek.power` (standby; it also toggles Bluetooth),
`com.kgzn.serialport`, the tuner stack, Play Store, Assistant, TalkBack.

`com.netflix.ninja` was re-enabled at the owner's request.

## Measurements

| Metric | Before (stock) | After |
|---|---|---|
| HOME activity | `launcherx` | `com.mihir.tvhome` |
| Launcher PSS | ≈ 95 MB (sum of `dumpsys meminfo` categories) | **44 MB** |
| Java heap | ≈ 8 MB | **3.1 MB** |
| Frame p99 | 69–77 ms | **30 ms** |
| Janky frames | 7.1 % | 5.9 % |
| Cold start (process → resume) | — | **168–197 ms** |
| Disabled packages | 1 (Netflix) | 13 |

PSS is dominated by shared `.so` mappings (~20 MB); the app's own Java heap is small.

## Remote control — diagnosis and fix

Symptom: the paired remote connected, then dropped; re-pairing failed with
`HCI_ERR_HOST_TIMEOUT` and the LED went dark as pairing started.

- The TV's Bluetooth stack logged `BTM_SetEncryption busy` from several GATT clients at once
  (HID host, battery service, the RCU OTA app), treated the second request as an SMP failure and
  **deleted the bonding keys** — that is why the remote kept disappearing from the list. It is a
  stack race, not user error.
- The reason re-pairing never completed: **weak cells**. The remote's LED died exactly when the
  radio started transmitting (brownout), so the peer never answered. The GATT battery read (70 %) is
  taken at rest and does not rule this out.
- Fix: fresh alkaline batteries (no NiMH, no zinc-carbon), clean the contacts, and re-pair. Bonding
  completed in ~2 s and the HID link held.

## Watch Next is broken on this vendor

`RtkTvProvider` registers `watch_next_program` (via `content://android.media.tv/watch_next_program`)
and **rejects the standard `watch-next-programs`** path. YouTube queries the standard constant and
gets `IllegalArgumentException: Unknown URI`, so nothing is ever written and the table stays empty.
A normal app cannot fix it (the `android.media.tv` authority belongs to the system).

The launcher therefore records in-progress titles from **media sessions**: `MediaListenerService`
polls active sessions every 15 s (plus callbacks), keeps title / app / position / duration / artwork
for **video** apps, and `computeProgress()` merges that with any Watch Next rows, newest first.

## Launcher feature inventory (what "the same setup" means)

- **Wallpaper**: 12 nature photos, 10-minute crossfade.
- **Cover backdrop**: while media plays, the cover is pinned left at full height, fading into the dark
  right; the sharpest bitmap available (CDN art when declared). Show: 400 ms delay + 700 ms fade;
  hide: 1.2 s delay + 700 ms fade (tolerates buffering between tracks); **track changes swap the art
  instantly** while the backdrop is visible. `BUFFERING` counts as playing.
- **Header**: greeting, clock, date, **weather** (Open-Meteo, no key: current temperature plus
  today's high/low, `weather_city` in `config.xml`); pills for **voice** (Assistant), **Inputs**,
  **Wi-Fi** (SSID), **Settings**.
- **Photo of the day**: optional (`bing_wallpaper` in `config.xml`), cached per date, falls back to
  the bundled photos when offline.
- **AI control (MCP)**: `:8765`, off by default; long-press Settings to enable and show a 6-digit
  pairing code. Tools: `get_status`, `list_apps`, `launch_app`, `media`, `volume`, `set_input`,
  `show_message`, plus `read_screen`, `click_text`, `global_action`, `type_text` when the opt-in
  accessibility service is enabled. See [MCP.md](MCP.md).
- **Remote remapper**: `key_map` in `config.xml` (`KEYCODE=app:<pkg> | inputs | assist | home`).
- **Own wallpapers**: images in `Pictures/tvhome` (via MediaStore, `READ_MEDIA_IMAGES`) win over
  Bing and the bundled rotation.
- **Dock**: up to **8** apps, tiles capped at 150 dp (four apps no longer stretch into a tall row),
  no background band, **left-aligned with the title**. Apps persisted on the device; **long-press a
  tile** to pin/unpin, open app info, or open (a 9th app shows a toast). Apps declared in
  `config.xml` return to their configured position when re-pinned.
- **Now playing**: sits **under the top-right pills**; compact (72 dp art, 13 sp title, 34×26 dp
  controls). Art, title (marquee), artist, progress, **prev / play-pause / next** as flat vector
  icons. Entering from the dock or the pills lands on **play/pause**, with the card ring lit and the
  focused control drawn as a **white pill with a black glyph**; card ⇄ controls cycle. Clicking the
  card opens the playing app. When the session is gone, the card shows the newest history entry with
  frozen progress and no controls.
- **Continue watching**: video only, horizontally scrolled, up to 15 titles, title marquee while
  focused, progress line with a dark scrim.
- **Recents**: up to 5 apps by last use, refreshed on every return to the home.
- **App grid**: 5 columns, alphabetical, banners downscaled on load, debounced rebuilds, off-thread
  discovery.
- **Inputs menu**: HDMI/AV inputs + Live TV, active input marked with a dot; opened by the Inputs
  pill, the Menu key, or the Guide/TV key.
- **Navigation**: `pills ↓ → now playing → dock (last focused card) → in progress → recents → grid`.
  Down from a control returns to the dock card that was focused before the card was entered. Every
  row is pinned at the same offset, so repeated Down always scrolls forward (no back-jumps).

## Restore

```bash
# launcher
adb shell cmd package set-home-activity --user 0 com.google.android.apps.tv.launcherx/.home.HomeActivity
adb shell pm enable com.google.android.tungsten.setupwraith
adb shell pm enable com.google.android.apps.tv.launcherx
adb shell input keyevent KEYCODE_HOME

# debloat
tools/restore.sh examples/ktc-philips-2k-22gv1/debloat.txt
```

## Open / next

- Watch Next stays unusable until the vendor fixes the URI; revisit if a firmware update changes it.
- `com.google.android.tv.remote.service` was updated during the session and the Android phone remote
  flapped for a while; re-pairing fixed it. If it returns, `pm uninstall-system-updates` reverts it.
- Not implemented: in-app dock edit mode, custom wallpapers from `/sdcard/Pictures`.

---

## Learning Record

### [2026-12-13] Replace the home screen and stabilise the remote on a Philips/KTC TV

- **Outcome**: done — implemented and validated locally on the device (reboot test included).
- **Decisions**:
  - Keep the launcher dependency-free (framework views, no Gradle, no AndroidX) and build with the
    bare SDK tools.
  - Read Watch Next first, fall back to a media-session history (the vendor's provider is broken).
  - Fetch the session's declared art URL for the backdrop instead of upscaling the 300 px bitmap;
    `INTERNET` is the only new permission.
  - Record only video apps in "continue watching".
  - Disable `com.realtek.globalkeyhandler` so the tuner stops opening by itself (reversible).
- **Learnings (portable)**: yes
  - `TvContract` URIs can be renamed by the ODM; a launcher must tolerate the standard path failing.
  - Session art is usually small; `ART_URI` often points at a much larger copy.
  - `hasFocus()` vs `isFocused()` for focus styling.
  - Emoji glyphs render in colour; draw transport icons instead.
  - `defaultFocusHighlight` adds an accent ring on focusable views without a background.
  - `adb shell` inside `while read` eats stdin.
- **Gotchas**: see `docs/REPLICATE.md` → "Traps".
- **Evidence**: `pm list packages -d` → 13; `cmd package resolve-activity ... HOME` → `com.mihir.tvhome`;
  `dumpsys meminfo` → TOTAL PSS 44 MB; `dumpsys gfxinfo` → p99 30 ms; screenshots in the session log.
- **Verified at source**: n/a (no external rates or legal facts used; Android APIs verified against
  the framework behaviour on the device).
- **Open / next step**: see "Open / next" above.

### [2026-12-13] UI refinement pass (dock, now playing, navigation)

- **Outcome**: done — implemented and validated locally.
- **Decisions**:
  - Dock: cap at 8 tiles and 150 dp per tile, remove the frosted band, align left with the title —
    the stretch-to-fill row plus the band consumed too much vertical space.
  - Now playing: move under the top-right pills and compact it (72 dp art, 13 sp title); it becomes
    the first stop when leaving the pills or the dock, so the controls are reachable without crossing
    the screen.
  - Feedback: the card ring lights while the widget is engaged and the focused control is drawn as a
    white pill with a black glyph.
- **Learnings (portable)**: yes
  - A fixed maximum tile width is what keeps a dock row short; equal-weight tiles grow with the
    inverse of the count.
  - A track change briefly reports `BUFFERING`/`NONE`; treat `BUFFERING` as playing for ambient art and
    hide with a longer debounce, or the backdrop flashes off and on.
  - `nextFocusDownId` set on a parent is not updated when a sibling gains focus; the focus listener
    must refresh the children's targets too.
  - A "show the dock when the first grid row is focused" scroll rule makes repeated Down jump
    backwards; one uniform offset keeps the navigation monotonic.
- **Gotchas**: the pills' Down target was a legacy fixed middle dock card and skipped the card that
  now sits under them.
- **Evidence**: dock band ≈140 px (was ≈180 px), card ≈530×120 (was ≈648×150), screenshots of the ring
  + white control and of four consecutive Downs moving forward.
- **Verified at source**: n/a.
- **Open / next step**: with no remembered dock card yet (fresh start), Down still falls back to the
  middle dock card.

### [2026-12-13] Weather, photo of the day, and AI control over MCP

- **Outcome**: done — implemented and validated locally (curl from another machine).
- **Decisions**:
  - Weather from Open-Meteo (no key) under the clock; Bing's daily photo as an opt-in wallpaper.
  - MCP server implemented in the launcher itself (plain `ServerSocket` + JSON-RPC), not a relay:
    the TV keeps control, no cloud, no extra app.
  - Pairing by a short-lived 6-digit code shown on the TV, exchanged for a bearer token.
  - Tools limited to what the launcher can do itself: no shell, no arbitrary intents.
- **Learnings (portable)**: yes
  - A plain `ServerSocket` + `org.json` is enough for a minimal MCP endpoint; `Accept:
    text/event-stream` is not required if the client accepts JSON responses.
  - The pairing code must be shown **on the TV** and expire quickly; a static token in the app is a
    permanent key in a shared network.
  - `set_input` can only open a passthrough input the TV already reports — there is no public
    "tune" API.
- **Gotchas**: `org.json` throws checked `JSONException` from `put`, so the tool descriptor builder
  needs a try/catch; a missing paren surfaced as "')' expected" far from the cause.
- **Evidence**: `initialize`, `tools/list` (7 tools), `get_status` (Spotify title/state/volume) and
  `show_message` (toast on screen) answered from the Mac; a request without the token returned 401.
- **Verified at source**: Open-Meteo and Bing endpoints called live on 2026-12-13 (no key required).
- **Open / next step**: the server lives in the launcher activity, so it stops if the launcher process
  dies; move it to a foreground service if that becomes a problem.
