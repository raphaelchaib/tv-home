# Philips / KTC "2K SMART TV PH" — device record

Everything applied to this specific TV: profile, configuration, permissions, debloat, measurements,
the remote-control diagnosis, and what is still open. Written 2026-12-13.

> **Status 2026-12-14 — back to the stock Google TV launcher.** The custom launcher was uninstalled
> and HOME returned to `com.google.android.apps.tv.launcherx`; the debloat was kept (12 packages
> disabled, see `examples/ktc-philips-2k-22gv1/debloat.txt`). Reasons: on this firmware the remote's
> **Input** and **Settings** keys, and the **Google TV account profiles**, are routed through the
> stock launcher — see the last two Learning Records. Everything below that describes the custom
> launcher (features, MCP, measurements) is the record of that phase and is not active on the TV now.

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
pm grant com.mihir.tvhome android.permission.RECORD_AUDIO              # Ask AI (speech)
pm grant com.mihir.tvhome android.permission.WRITE_SECURE_SETTINGS     # re-add our own a11y service
pm grant com.mihir.tvhome android.permission.READ_MEDIA_IMAGES          # own wallpapers
```

`INTERNET` covers the cover-art URL the media session declares (Spotify's 640 px CDN copy instead of
the 300 px inline bitmap), the weather, the photo of the day and the optional Ask AI endpoint.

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
| Launcher PSS | ≈ 95 MB (sum of `dumpsys meminfo` categories) | **44 MB** at 1.0 / **53 MB** at 1.1 |
| Java heap | ≈ 8 MB | **3.1 MB** (3.6 MB at 1.1) |
| Frame p99 | 69–77 ms | **30 ms**; idle home renders **0 frames** |
| Janky frames | 7.1 % | 5.9 % |
| Cold start (process → resume) | — | **168–197 ms** |
| Disabled packages | 1 (Netflix) | 13 |

PSS is dominated by shared `.so` mappings (~20 MB) and the bitmaps the UI keeps on purpose: the
two wallpaper layers (~1.8 MB each, RGB_565), the cover backdrop and the now-playing art. The 1.0 →
1.1 difference (44 → 53 MB) is exactly those features (photo of the day, cover backdrop, screensaver
layer); the app's own Java heap grew by 0.5 MB. Nothing redraws while the home is idle.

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
  today's high/low, `weather_city` in `config.xml`); painted from the cached reading on the first
  frame, refreshed every 30 minutes. Pills for **✦ IA** (Ask AI), **voice** (Assistant), **Inputs**,
  **Wi-Fi** (SSID), **Settings**.
- **Photo of the day**: optional (`bing_wallpaper` in `config.xml`), cached per date, falls back to
  the bundled photos when offline.
- **Em alta agora**: horizontal poster row from the public Stremio catalogs
  (`cinemeta-catalogs.strem.io`, no account), capped at 14 titles, cached 12 h, 132 dp 2:3 tiles.
  A click opens `stremio://detail/<type>/<imdb_id>`; without Stremio installed it says so.
- **Trakt (opt-in)**: continue-watching merged with `/sync/playback` (poster from Metahub by IMDb
  id, real percentage, `paused_at` ordering) and scrobbling from the media-session poll; paired by
  device code through the MCP tool `trakt_login`. Off unless `trakt.json` exists.
- **Ask AI**: ✦ pill → speech recogniser (pt-BR) or a typed question → any OpenAI-compatible
  endpoint. Credentials live in `/sdcard/Android/data/com.mihir.tvhome/files/ai.json`, never in the
  repo. The answer is shown and spoken (TTS, pt-BR).
- **Screensaver**: after `screensaver_minutes` (10) idle minutes the current photo dims and a large
  clock appears; the first key press only wakes it.
- **AI control (MCP)**: `:8765` in a **foreground service** (survives another app being in front),
  off by default; long-press Settings to enable and show a 6-digit pairing code. Tools:
  `get_status`, `list_apps`, `launch_app`, `media`, `volume`, `set_input`, `show_message`,
  `open_uri`, plus `read_screen`, `click_text`, `global_action`, `type_text` when the opt-in
  accessibility service is enabled. See [MCP.md](MCP.md).
- **Remote remapper**: `key_map` in `config.xml` (`KEYCODE=app:<pkg> | inputs | assist | home`).
- **Own wallpapers**: images in `Pictures/tvhome` (via MediaStore, `READ_MEDIA_IMAGES`) win over
  Bing and the bundled rotation.
- **Dock**: up to **8** slots, tiles capped at 150 dp (four apps no longer stretch into a tall row),
  no background band, **left-aligned with the title**. Apps persisted on the device; **long-press a
  tile** to pin/unpin, **move left/right** (edges dimmed), **create a folder with another dock app**,
  move an app into an existing folder, open app info, or open (a 9th app shows a toast). Apps declared
  in `config.xml` return to their configured position when re-pinned.
- **Dock folders**: one slot, up to four member icons laid out as a centred row (2) or a 2×2 grid
  (3-4); the tile opens a list (hold OK takes the app out, dissolving when one is left) and the menu
  renames or dissolves it. Stored with the dock order in the `dock` prefs.
- **Now playing**: sits **under the top-right pills**; compact (72 dp art, 13 sp title, 34×26 dp
  controls). Art, title (marquee), artist, progress, **prev / play-pause / next** as flat vector
  icons. Entering from the dock or the pills lands on **play/pause**, with the card ring lit and the
  focused control drawn as a **white pill with a black glyph**; card ⇄ controls cycle. Clicking the
  card opens the playing app. A session left in `STATE_NONE` by a suspended streamer (Spotify after a
  reboot) still binds, so the card keeps its controls; only when the session is really gone does it
  show the newest history entry with frozen progress and no buttons.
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

## Profiles (Google TV accounts)

There are **two different things** on this set:

- **Android users**: not switchable. `dumpsys user` says `Supports switchable users: false` and
  `am switch-user 10` fails with `Cannot switch to User #10: not supported`. The leftover
  `UserInfo{10:new_user}` never runs.
- **Google TV account profiles**: **they exist and work**. The stock launcher owns them
  (`com.google.android.apps.tv.launcherx/.profile.chooser.ProfileChooserActivity`, exported, plus
  `AccountModeContentProvider`/`DeviceModeContentProvider` and the managed-profile delegate). Two
  Google accounts are on the TV (`raphachaib@`, `carlosatg@`), which is what "2 contas" in Settings
  meant.

The chooser opens standalone, but the package has to be **enabled**, and while it is enabled this
image always resolves HOME to the stock launcher (priority 2; role holder and
`cmd package set-home-activity` are not enough — tested). Leaving it enabled costs ~100 MB of PSS
and takes HOME back.

So the supported way to switch profiles without giving up the fast launcher is
`tools/profiles.sh`: it enables the package, opens the chooser, waits for the pick (or Back), then
disables the package, re-sets our HOME and presses Home.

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
- Deferred: **Jellyfin/Plex/Emby/Kodi** rows (need the owner's server URLs and tokens) and
  **Trakt scrobbling** (needs a Trakt API application: client id + secret, then the device-code
  login). The Stremio row is already live with public catalogs; its logged-in half (library,
  progress) needs the account.
- Stremio TV was sideloaded from the vendor: `dl.strem.io/android/v1.10.4-androidTV/
  com.stremio.one-1.10.4-31048580-armeabi-v7a.apk` (this TV is `armeabi-v7a`). Remove with
  `adb uninstall com.stremio.one`.
- The vendor's own `com.android.tv.settings` sometimes reopens after `am force-stop`; the install
  script no longer force-stops it (Home is enough).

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

### [2026-12-13] Screen control, a foreground MCP service, Ask AI and a screensaver

- **Outcome**: done — implemented and validated on the device (curl + screenshots, cold-start
  screenshots at 1.4 s).
- **Decisions**:
  - Screen control through an opt-in accessibility service instead of key injection: an app cannot
    inject key events, and `read_screen`/`click_text`/`type_text` are what let an agent navigate
    inside Netflix/YouTube.
  - The MCP server moved from the activity into a `specialUse` foreground service, otherwise it dies
    exactly when it is needed (another app in front).
  - `open_uri` with a scheme deny list instead of a `play_title` tool: resolution belongs to the
    agent, and refusing `file`/`content`/`intent`/`javascript`/`data`/`market` keeps the promise of
    no arbitrary intents.
  - Ask AI credentials live in the app's own external folder (`ai.json`), so the key never enters the
    repository or the APK; the pill explains the setup when the file is missing.
  - Dock reordering in the long-press menu (edges shown dimmed) with focus following the moved tile.
  - Screensaver as an overlay in the activity (photo + clock), not a dreaming service: no extra
    process, and the first key only wakes it.
- **Learnings (portable)**: yes
  - **`am force-stop <pkg>` clears this TV's accessibility grant** (`enabled_accessibility_services`
    → `null`). Any "screen tools stopped working" report after a force-stop is this. Re-add the
    service and grant `WRITE_SECURE_SETTINGS` if the app should heal itself.
  - A suspended media session may sit in `PlaybackState.STATE_NONE` **with metadata and working
    transport controls** (Spotify after a reboot). Filtering on PLAYING/PAUSED makes a live card look
    dead; bind `NONE` as a last resort and the controls work.
  - A deferred network load must not own the *cached* paint: show the stored value on the first
    frame and let the fetch correct it, or a cold start looks like a regression.
  - Scoped storage: `File.listFiles()` on `/sdcard/Pictures` returns nothing even with the permission
    granted; list through `MediaStore` and open by `content://` URI.
  - Files pushed with `adb push` cannot be read by the app unless they are world-readable (0644); the
    app-specific folder `/sdcard/Android/data/<pkg>/files/` is the exception that works for config.
  - Android 9+ blocks **cleartext HTTP** in the client: a LAN LLM endpoint (`http://192.168.x.x:port`)
    fails with a bare `IOException` until `usesCleartextTraffic` is set.
  - Indexes into a `List` of pills break as soon as a pill is added: keep a reference to the widget
    instead of `pills.get(1)`.
- **Gotchas**: `input text` escapes spaces as `%s`; the accessibility grant is per component, so the
  package name alone is not enough to rebuild the setting string.
- **Evidence**: `tools/list` → 12 tools; `read_screen` → 12 nodes on the Settings app and 55 on the
  home; `global_action home`/`back` → `ok`; `get_status` with the launcher in the background reported
  `com.android.tv.settings`; Ask AI answered through a local mock endpoint (auth header and model
  received); screensaver screenshot at 1 idle minute and a second one after a single key press;
  cold-start screenshot at 1.4 s with weather, wallpaper and transport controls.
- **Verified at source**: n/a (Android framework behaviour observed on the device).
- **Open / next step**: plugins and Trakt/Simkl are deferred (need the owner's accounts).

### [2026-12-13] Public catalog row (Stremio/Cinemeta) and the Stremio install

- **Outcome**: done — row rendered on the device with live posters; a poster click opens Stremio's
  detail activity (verified with `dumpsys activity` → `com.stremio.one/.tv.MainActivity`).
- **Decisions**:
  - Use the **public** Cinemeta catalogs now (`cinemeta-catalogs.strem.io/top/catalog/<type>/<id>.json`)
    instead of Stremio's authenticated API: no key is needed to validate the row, and the owner's
    auth key stays out of the repository.
  - Cache the catalog JSON and every poster on disk for 12 hours; posters are decoded at half size in
    `RGB_565` and capped in an in-memory map, so the row costs no network work on resume.
  - Click = `stremio://detail/<type>/<imdb_id>`, the deep link Stremio TV declares for `VIEW`;
    fall back to opening the app, and say so when it is not installed.
  - Keep the row opt-in (`stremio_row`) and the catalog configurable (`stremio_catalog`).
- **Learnings (portable)**: yes
  - `v3-cinemeta.strem.io` now **307-redirects** to `cinemeta-catalogs.strem.io/top/...`; follow
    redirects or use the new host directly.
  - Metahub posters (`images.metahub.space/poster/small/<imdb_id>/img`) are stable and need no key;
    the catalog also carries a `poster` field, which is what the row prefers.
  - An 87 MB APK over `adb install` (streamed) dropped the connection; `adb push` + `pm install` on
    the device worked in 27 s.
- **Gotchas**: the poster row had to be threaded into the whole D-pad chain (dock ↓ progress ↓
  recents ↓ discover ↓ grid, and back up) or it is visible but unreachable.
- **Evidence**: screenshot of the row (14 posters, titles and years), `dumpsys package
  com.stremio.one` showing the `stremio:` VIEW filter, and the deep-link intent resolving to
  Stremio's `MainActivity`.
- **Verified at source**: Cinemeta and Metahub called live on 2026-12-13; Stremio APK from
  `dl.strem.io` (official), sha256 `e18a5405bb53e12a903ff477457318b8…`.
- **Open / next step**: the logged-in half (library / progress) needs the owner's Stremio auth key;
  Jellyfin/Plex rows need those servers; Trakt needs an API application (client id + secret).

### [2026-12-13] Trakt: device login, playback row and scrobbling

- **Outcome**: done and verified end to end against a local mock of the Trakt API (a real account
  needs the owner's client id/secret); with no `trakt.json` every path degrades to "not configured".
- **Decisions**:
  - Device-code OAuth, so the owner types a short code at trakt.tv/activate and no password ever
    touches the TV; tokens stay in the app's private storage.
  - Client id/secret in `/sdcard/Android/data/com.mihir.tvhome/files/trakt.json`, never in the repo
    or the APK (same rule as the Ask AI key).
  - Scrobbling lives in `MediaListenerService`, which already polls every session, instead of the
    home screen — the home is not in front while something plays.
  - The row merges Trakt playback only for titles the local history does not already have, and sorts
    by `paused_at`, so a stale Trakt entry does not outrank what was just watched here.
- **Learnings (portable)**: yes
  - Trakt returns `400 {"error":"authorization_pending"}` while the device code is not approved and
    `slow_down` when polled too fast; both must be handled or the login appears to fail.
  - `/sync/playback` has no images: posters come from `images.metahub.space/poster/small/<imdb>/img`.
  - Logout must clear the cached list, not just the token, or the row keeps showing the previous
    account's titles (caught in testing).
  - The device-code poller must run on its own thread: the launcher's IO executor is single-threaded
    and blocking it for minutes would freeze wallpapers, covers and app discovery.
- **Gotchas**: `TraktClient.ready()` has to gate the row merge, otherwise a cached list survives a
  logout.
- **Evidence**: mock server log — `POST /oauth/device/code`, two `POST /oauth/device/token`
  (pending → 200), `GET /sync/playback?limit=20` with `Authorization: Bearer` and
  `trakt-api-key`; screenshot of the row with "The Matrix" at 42% and "Test Show · T1E3"; a click
  resolved to `com.stremio.one/.tv.MainActivity`; `trakt_status` went `configured:true,
  linked:false` → `linked:true, items:2` → after logout `items:0` with the row cleared.
- **Verified at source**: `api.trakt.tv/oauth/device/code` answers `invalid_client` for a fake id
  (endpoint alive) and the full flow was exercised against the mock on 2026-12-13.
- **Open / next step**: real account pairing (owner's client id/secret), then check scrobbling with a
  real video; the TV has no local video session to test with otherwise.

### [2026-12-13] Dock folders, and why this TV has no profiles

- **Outcome**: done — folders created, opened, listed and dissolved on the device (screenshots at
  each step); the dock was returned to its original four apps afterwards.
- **Decisions**:
  - A folder is a **dock item**, not a separate screen: the entry is `folder:<id>` in the same
    ordering string, so move/reorder/focus keep working unchanged and a folder costs one slot.
  - The folder tile is a synthetic `App` (composite `FolderIconDrawable`, up to four member icons) so
    it travels through the existing tile/focus pipeline; members are removed from the app grid.
  - Two members render as one centred row and three/four as a 2×2 grid, each icon at its own aspect
    (a 16:9 banner must not be squashed).
  - Creating a folder is a single choice ("Juntar com …"), not a form: two steps on a TV remote is
    the limit before it feels like configuration.
  - Dissolving puts the members back in the folder's slot, with the 8-slot cap respected.
- **Learnings (portable)**: yes
  - A `PopupWindow`'s dismiss handler must focus a **live** view: a stale anchor leaves focus to the
    first focusable view (here a top pill) and the next key press opens the wrong thing.
  - Clicking a row that opens a second popup must re-capture the anchor (`getCurrentFocus()`) at click
    time; reusing the one from the previous menu is the same bug.
  - A `Drawable` without intrinsic size is ignored by `FIT_CENTER`; either give it one or use
    `CENTER_CROP` and draw the composition against the view bounds.
  - Per-child aspect: `drawable.setBounds()` alone stretches a `BitmapDrawable`; fit inside the cell
    using the intrinsic ratio first.
- **Gotchas**: the folder payload lives in a second preference (`folders` JSON); a `folder:` entry
  whose payload disappeared (uninstall, restore) is dropped on read so the dock has no ghost slot.
- **Verified at source**: n/a.
- **Open / next step**: profiles — see below.

### [2026-12-13] Android TV profiles: the feature was never available on this set

- **Outcome**: investigated — **nothing was lost by the launcher change**; the TV does not support
  switching Android users.
- **Evidence**:
  - `pm list users` → `UserInfo{0:Proprietário:4c13} running` and `UserInfo{10:new_user:1090}` (a
    leftover second user that is never running).
  - `dumpsys user` → **`Supports switchable users: false`**.
  - `am switch-user 10` → `Error: Failed to switch to user 10`; logcat:
    `ActivityManager: Cannot switch to User #10: not supported`.
  - `pm get-max-users` → 7 (the cap exists, the switch does not).
  - `com.android.tv.settings` has **no** user-switch activity — only `CreateRestrictedProfileActivity`,
    `EnterRestrictedProfileActivity`, `RestrictedProfileActivityLauncherEntry` and
    `ManageUserServicesActivity`; and no profile/kids package is installed at all.
  - `android.settings.USER_SETTINGS` resolves to the **accounts** screen
    (`com.google.android.tv.settings.AccountActivity`) — the "2 contas" in Settings are Google
    accounts, not profiles.
- **Learnings (portable)**: yes
  - On Android TV, "profiles" can be either Android **users** (framework) or the **launcher's**
    profile switcher (Google TV). The framework half is gated by `config_supportsMultiUser`; when it
    is off, no launcher — stock or custom — can switch users, and the stock switcher would not have
    worked either.
  - `Supports switchable users: false` is the one line to check before promising profiles on any
    Android TV; `pm get-max-users` is misleading on its own.
- **Gotchas**: the leftover `new_user` (id 10) is harmless; removing it needs `pm remove-user`, which
  is a system operation and was left alone.
- **Open / next step**: if the owner wants separation per person on this TV, the only honest options
  are a launcher-level "mode" (its own dock/hidden list, optionally PIN-gated) or the Android TV
  restricted profile, which this vendor image also cannot enter.

### [2026-12-13] Correction: the Google TV profile chooser does exist (Android users do not)

- **Outcome**: done — the chooser was opened on the device (screenshot: "Escolha uma conta" with
  Raphael / carlosatg / Adicionar conta) and `tools/profiles.sh` was written and tested end to end
  (chooser open → Back → package disabled → our HOME back, no crash).
- **Correction to the previous record**: "profiles never existed" was too broad. What is unavailable
  is **Android user switching** (`Supports switchable users: false`); the **account-profile chooser**
  lives in the stock Google TV launcher and works.
- **Decisions**:
  - Keep the stock launcher **disabled** by default (HOME + ~100 MB saved) and switch profiles with a
    script instead: enable → chooser → wait → disable → Home.
  - Do not put a "Perfis" button in the launcher: it cannot enable a package without
    `CHANGE_COMPONENT_ENABLED_STATE`, and while the package is enabled it takes HOME anyway.
- **Learnings (portable)**: yes
  - `pm enable <stock launcher>` makes the vendor's HOME resolution pick it again **even when**
    `cmd role get-role-holders` reports our package and `set-home-activity` returned Success; the only
    reliable way back is `pm disable-user`.
  - `pm disable-user --user 0 <pkg>/<activity>` on the stock launcher's HOME activity is rejected
    (Binder exception) — component-level disabling does not work as a middle ground.
  - The chooser is exported only for `com.google.android.gms.account.ProfilePickerDelegation`, which
    does **not** resolve standalone; the explicit component does.
- **Gotchas**: waiting for the chooser to appear before watching for it to close — the first poll
  runs before it is on screen and the script would disable the package underneath the user.
- **Verified at source**: n/a.

### [2026-12-13] Launcher modes ("perfis") and the profile shortcut

- **Outcome**: done — a second mode was created, an app hidden in it, the PIN prompt verified with a
  wrong and a right code, and the mode removed; the TV was left with the single "Principal" mode.
  `tools/profiles.command` (double-click) opens the Google TV account chooser and restores HOME.
- **Decisions**:
  - A mode is its **own dock + hidden set + optional 4-digit PIN**; the active mode is persisted and
    its dock is snapshotted on every switch, so the two never bleed into each other.
  - Hiding is per mode and filtered at app-resolution time, which is why the recents and
    continue-watching rows follow automatically (they are built from the resolved app map).
  - PIN prompts on switching *into* a locked mode; the code is stored in the launcher's prefs
    (mode separation, not a security boundary — stated in the docs).
  - Profile management lives in the Perfis pill menu (switch, new, rename, PIN, hidden apps, remove).
- **Learnings (portable)**: yes
  - **`read_screen` only returns visible nodes.** After scrolling to the grid the header and the
    pills are simply absent, so "not in the list" is not evidence that an app is hidden. Add a
    read-only state tool (`profiles_status`) and assert on that instead.
  - "Remove this profile" aimed at the **active** profile can never succeed (it is refused), which
    makes the action dead; offer a list of the *other* profiles instead.
  - Per-mode hidden lists interact well with the existing pipeline only because hidden apps are
    removed before the rows are computed; filtering later would leave ghost entries in recents.
- **Gotchas**: a mode with an empty dock looks like a broken home — new modes copy the current dock.
- **Open / next step**: per-mode wallpapers/measurements are not implemented; the profile data lives
  in one prefs JSON (`profiles`), easy to export into the fleet record later.

### [2026-12-14] Revert to the stock Google TV launcher, debloat kept

- **Outcome**: done — custom launcher (`com.mihir.tvhome`) uninstalled; HOME + role back to
  `com.google.android.apps.tv.launcherx`; `com.realtek.globalkeyhandler` re-enabled; accessibility
  setting cleared; notification listener gone with the package. **12 packages disabled** (the
  debloat, updated list in `examples/ktc-philips-2k-22gv1/debloat.txt`). Verified after a reboot:
  home is launcherx, Input key opens `SelectInputActivity`, Settings key opens the Google TV quick
  panel.
- **Why**: the remote's **Input** and **Settings** buttons did nothing with the custom launcher,
  and the **Google TV profiles** (Raphael / carlosatg) are features of the stock launcher.
- **Root cause (portable, and the reason no launcher can fix it from inside an app)**: on this
  Realtek/KTC firmware the framework intercepts the special remote keys **before apps and before
  the accessibility key filter**:
  - `KEYCODE_TV_INPUT` → `GLOBAL_BUTTON` broadcast → system-uid `com.realtek.globalkeyhandler`
    (`RtkGlobalKeyReceiver`, "handleSevenKey") → explicit resend to
    `com.realtek.tv/.receiver.GlobalKeyReceiver` → it checks the top activity and only for
    `com.google.android.apps.tv.launcherx` starts `com.android.tv.action.VIEW_INPUTS`
    (`com.google.android.tv.inputplayer/.switcher.SelectInputActivity`). With any other top package
    it does nothing.
  - `KEYCODE_SETTINGS` → `TvNotificationPanel` (TvSystemUI) resolves
    `android.app.action.TOGGLE_NOTIFICATION_HANDLER_PANEL` → `launcherx/.dashboard.DashboardHandler`
    (the Google TV quick panel). The handler must hold/require `STATUS_BAR_SERVICE`; a third-party
    activity is not picked.
  - Both handlers are dead while the stock launcher is disabled or `globalkeyhandler` is disabled —
    disabling `globalkeyhandler` was in our debloat list and must be removed from it on this model.
- **Debloat kept** (12): ACR (`tv.anoki.acr.anokiacroptin`), partner customizer, store mode, feedback
  consent + Google feedback, partner setup, googletvremotepairer sample, tvfactory,
  `com.google.android.tungsten.setupwraith`, Vewd browser, electronic manual. Re-enabled:
  `launcherx` and `globalkeyhandler`.
- **Learnings (portable)**: yes
  - Check where the vendor routes the remote's special keys before promising them in a custom
    launcher: on Realtek/KTC sets they never reach third-party apps.
  - `pm list packages -d` after uninstalling the custom launcher is the honest state; the a11y
    `enabled_accessibility_services` entry must be cleared by hand (`settings put secure ... ""`).
  - `adb shell uninstall` does not exist on this TV (`inaccessible or not found`); use
    `adb uninstall <pkg>` from the host.
- **Verified at source**: device, after `adb reboot`; screenshots of the launcher home, the quick
  panel after `KEYCODE_SETTINGS`, and `SelectInputActivity` after `KEYCODE_TV_INPUT`.
- **Open / next step**: debloat review with the owner (optional additions), Stremio left installed
  for the owner's account.
