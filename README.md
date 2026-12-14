# tv-home

**Make a slow, ad-filled Android TV fast and clean again.** Debloat it over Wi-Fi and give it a
tiny Apple TV-style home screen with rotating nature wallpapers. You can hand the whole thing to
Claude Code with one prompt, or do it by hand with the scripts here.

![Before: Google TV home with a sponsored hero. After: clean dock over a Lake Louise wallpaper](before-after.png)

On a 2 GB TCL Google TV this disabled 25 bloat apps and cut the home screen's memory use from
192 MB to 83 MB. Everything is reversible: packages are disabled, never uninstalled.

> **Philips/KTC TV in this fork:** after a month of the custom launcher the owner returned it to the
> **stock Google TV launcher with the debloat kept** (the remote's Input/Settings keys and the Google
> TV profiles are routed through the stock launcher on that firmware). See
> [docs/PHILIPS-KTC-2K-22GV1.md](docs/PHILIPS-KTC-2K-22GV1.md) and
> [examples/ktc-philips-2k-22gv1/debloat.txt](examples/ktc-philips-2k-22gv1/debloat.txt).

## Do it with Claude Code (easiest)

1. On the TV: Settings → System → About → press OK on **Build** 7 times → back → Developer options
   → turn on **USB debugging**. Keep the TV on, on the same Wi-Fi as your computer.
2. Clone this repo, open Claude Code inside it (so it can reuse the launcher and scripts), and paste:

   ```text
   My Android TV is slow and full of ads. Find it on my Wi-Fi, connect over ADB, and debloat it:
   disable the manufacturer's ads, telemetry and junk (reversibly, never uninstall), asking me first
   about apps and features I might use. Then build and install a fast, minimal Apple TV-style home
   screen with a dock of my favourite apps and rotating nature wallpapers. Back up before changing
   anything, check every step with screenshots from the TV, and give me a restore script.

   Heads-up from people who've done this: use the adb-shell Python package if macOS blocks adb; on
   Google TV also disable com.google.android.tungsten.setupwraith or it hijacks the Home button; and
   test the Home button from inside an app.
   ```

3. Accept "Allow USB debugging?" on the TV when asked, then answer a few questions: which apps you
   use, which go in the dock, whether you want wallpapers.

The prompt is short on purpose; Claude works out the details. The gotchas below are there in case it gets stuck.

## Do it by hand (macOS)

```bash
./setup.sh                                                  # Python ADB client, JDK 17, Android SDK
tools/find-tv.sh                                            # finds the TV, saves its IP
tools/venv/bin/python -I tools/tv.py --probe                # model, Android version
tools/disable.sh examples/tcl-google-tv-g07/debloat.txt     # or your own list, see examples/
launcher/build-and-install.sh                               # build + install the launcher
```

Undo everything with `tools/restore.sh <the same list>`.

If `adb` is already on your PATH, `launcher/build-and-install.sh` uses it (and `TV_SERIAL`/
`TV_HOST` to pick the device); otherwise it falls back to the bundled Python client.

## What's here

| Path | What it is |
|---|---|
| [docs/REPLICATE.md](docs/REPLICATE.md) | Step-by-step playbook to set up another Android TV the same way, plus 27 traps that cost us time |
| [docs/MCP.md](docs/MCP.md) | AI control: pairing, bearer token, the twelve tools, screen control and the security model |
| [docs/PHILIPS-KTC-2K-22GV1.md](docs/PHILIPS-KTC-2K-22GV1.md) | Device record from the Philips/KTC install: profile, config, permissions, 13 packages disabled, measurements, remote-control diagnosis |
| [docs/tv-fleet/](docs/tv-fleet/INDEX.md) | Fleet index + one record per TV (version, profile, grants, quirks, rollback) — the convention comes from the harness skill `android-tv-fleet` |
| [PROMPT.md](PROMPT.md) | The prompt for Claude Code / any coding agent |
| [launcher/](launcher/) | The home screen. 4.7 MB including the wallpapers; plain Android, no libraries. Network use is limited to the weather, the optional photo of the day, the cover art URL the media session declares (cached, skipped offline) and the optional Ask AI endpoint. Two opt-in services: a foreground MCP server and an accessibility service for screen control |
| [launcher/res/values/config.xml](launcher/res/values/config.xml) | Dock apps, hidden apps, Live TV app, grid columns |
| [tools/tv.py](tools/tv.py) | Pure-Python ADB client: shell, batch, screenshots, chunked APK push |
| [tools/find-tv.sh](tools/find-tv.sh) | Finds Android TVs on your Wi-Fi |
| [tools/type.sh](tools/type.sh) | Type into the TV's on-screen keyboard from your laptop (`tools/type.sh` alone prompts hidden, for passwords) |
| [tools/profiles.command](tools/profiles.command) | Double-click (macOS) shortcut for `tools/profiles.sh`: open the Google TV account chooser and return to the fast launcher |
| [tools/profiles.sh](tools/profiles.sh) | Open the Google TV profile/account chooser and put the fast launcher back as HOME afterwards |
| [tools/disable.sh](tools/disable.sh), [tools/restore.sh](tools/restore.sh) | Apply / undo a debloat list |
| [examples/](examples/) | Debloat lists per TV model |

## The launcher

- Clock, greeting and date top-left. Frosted pills top-right for **✦ IA** (ask a question out loud,
  see below), **voice** (opens the Assistant), **Inputs** (HDMI/AV/Live TV dropdown; the remote's Menu
  key opens it too, and so does Guide), **Wi-Fi** (shows the network name) and **Settings**.
- A dock of your favourite apps (up to 8; tiles cap at 150dp so four apps do not stretch into a tall
  row). Left-aligned with the title, no background band. The focused app's name appears above it over
  a glow coloured from its banner. Press Down for every other app in a grid.
- **Hold OK on any tile** for Actions: pin/unpin from the dock, **move left/right** when it is pinned
  (the edges are shown dimmed), **create a folder with another dock app**, move an app into an
  existing folder, app info, open. The dock is stored on the device, so it no longer
  needs a rebuild to change; apps that are also in `config.xml` keep their configured position, and
  focus follows the tile you moved.
- **Weather** under the date (Open-Meteo, no API key; city in `config.xml`), shown from the last
  known reading on the first frame and refreshed every 30 minutes, so it never blinks out on a cold
  start. Optionally, **Bing's photo of the day** as the wallpaper (`bing_wallpaper`).
- **Ask AI (✦)**: hold nothing, just press it, speak the question (pt-BR) and the answer appears on
  screen and is read aloud; if the microphone is not available it asks you to type instead. It talks
  to any OpenAI-compatible endpoint configured in
  `/sdcard/Android/data/com.mihir.tvhome/files/ai.json` — the key never enters the repository or the
  APK. Without that file the pill explains how to create it.
- **Em alta agora**: a poster row from the public Stremio catalogs (Cinemeta, no account, cached
  12 h; `stremio_row` / `stremio_catalog`). Clicking a poster opens that title in Stremio through its
  `stremio://detail/<type>/<id>` deep link.
- **Trakt (opt-in, off without keys)**: the continue-watching row also shows what Trakt knows across
  devices (poster + real percentage), and the notification listener scrobbles `start`/`pause`/`stop`
  from the active video session. Credentials live in `trakt.json` on the TV; pairing is by device
  code, so the password never reaches the TV.
- **Dock folders**: a folder occupies one dock slot and shows up to four member icons; opening it
  lists the apps (hold OK to take one out), and the menu renames or dissolves it. Stored on the TV
  with the dock order.
- **Perfis (modos)**: each mode has its own dock and its own hidden apps, plus an optional 4-digit
  PIN. The **Perfis** pill (top right, shows the active name) switches, creates, renames and locks
  them; hold OK on any grid app → *Ocultar neste perfil*. Hidden apps disappear from the grid, the
  recents and the continue-watching rows of that mode only. An MCP tool (`profiles_status`) reports
  the modes read-only.
- **Google TV profiles**: `tools/profiles.command` (double-click on macOS) or `tools/profiles.sh` opens the stock profile chooser (Raphael / carlosatg /
  add account), waits while you pick one, then disables the stock launcher again. It is a script
  rather than a button on purpose: while `com.google.android.apps.tv.launcherx` is enabled this
  vendor always resolves HOME to it, so the launcher cannot host the chooser and stay in front
  (~100 MB of PSS and a HOME hijack are the cost of leaving it enabled).
- **Screensaver**: after 10 idle minutes (`screensaver_minutes`) the photo dims and a large clock
  appears; any key wakes it, and the press that wakes it does not also open an app. The clock nudges
  a few pixels every minute so a static panel does not burn in.
- **Remote remapper**: `key_map` in `config.xml` (`KEYCODE_TV=inputs` is already there) accepts
  `app:<package>`, `inputs`, `assist` and `home`.
- **Own wallpapers**: images in `Pictures/tvhome` (MediaStore, `READ_MEDIA_IMAGES`) win over Bing and
  the bundled rotation.
- **AI control (MCP)**: long-press Settings to expose a LAN-only MCP server on `:8765` in a foreground
  service, so any AI client can read the TV state and drive it — including screen reading and clicking
  through an opt-in accessibility service. Pairing code on screen, bearer token, twelve tools — see
  [docs/MCP.md](docs/MCP.md).
- A **now playing** card under the top-right pills (not above the dock): album art, title, artist, a
  progress line, and **previous / play-pause / next** buttons. It hides itself when nothing has
  played. The card is focusable and opens the app that is playing.
- While media is **playing**, its cover becomes the backdrop: pinned left at full height, fading into
  the dark on the right. Pausing brings the nature wallpaper back.
- A **recently used** row between the dock and the app list, newest first, filled from
  `UsageStatsManager` (usage access is granted by the install script with
  `appops set com.mihir.tvhome GET_USAGE_STATS allow`). This is app-level, not per-title: Watch Next
  (`TvContract.WatchNextPrograms`) would give posters and resume points, but the provider is empty on
  the TVs tested so far, so there is nothing to read. The row hides itself when usage access is
  missing or nothing qualifies.
- A **continue watching** row below it, per title: artwork, name and a progress line. It reads Watch
  Next when it has rows and falls back to a small history the notification listener records from the
  active media session (that is the only way to catch YouTube, which drops its session on Home). The
  row stays hidden while it is empty, and only **video** apps are recorded — music players are
  filtered out (known video packages, plus `HAS_VIDEO`/`VIDEO_WIDTH`/`VIDEO_HEIGHT` keys).
  - On the Philips/KTC set the vendor's TvProvider registers `watch_next_program` and rejects the
    standard `watch-next-programs` path, so apps that use the standard constant get "Unknown URI" and
    the table never fills. That is a vendor bug; the session history is the workaround.
- 12 nature photos crossfade every 10 minutes, with a scrim so text stays readable. Swap them in
  `launcher/assets/wallpapers/` (1920×1080 JPEGs, credits in `launcher/WALLPAPER-CREDITS.md`).
- Deterministic D-pad focus, remembers the last tile, picks up newly installed apps on return.
- App discovery, banner loading and glow-colour sampling run on one worker thread; the UI thread only
  attaches views. Package broadcasts are debounced, so a burst of installs at boot does not rebuild
  the grid over and over.

Change the dock: edit `config.xml`, then run `launcher/build-and-install.sh`.

## Gotchas we hit

- **macOS blocks the `adb` binary** on the local network ("No route to host"). `tools/tv.py` uses
  the `adb-shell` Python package instead.
- **Google TV hijacks the Home button.** With the stock launcher disabled, the setup app
  (`com.google.android.tungsten.setupwraith`) has a higher HOME priority than any third-party
  launcher. The install script disables it; `restore.sh` re-enables it.
- **Home opened the launcher behind the current app**, because of a stale home task from switching
  launchers. Force-stopping the launcher and pressing Home fixes it.
- **Chained `pm` commands** (`pm disable a; pm disable b`) can silently stop after the first. The
  scripts run one per shell call.
- **`adb shell` inside a `while read` loop swallows the loop's stdin**, so only the first package in
  the list is processed. Redirect it (`adb shell "…" </dev/null`) or read the list into a variable.
- **Apps installed from the Play Store didn't appear**, because the package broadcast was missed
  while another app was in front. The launcher re-checks with `getChangedPackages` on every return.
- **Unsplash blocks scripted downloads** with a bot check. The wallpapers come from Wikimedia
  Commons Featured Pictures instead.

## Supported TVs

Android TV and Google TV: TCL, Xiaomi/Redmi, Hisense, Sony, OnePlus, Realme, Nvidia Shield,
Chromecast with Google TV and most others. Not Samsung (Tizen), LG (webOS) or Fire TV.
Tested on: TCL Google TV (Android 11) and Philips/KTC "2K SMART TV PH"
(`mountbaker`, Android 14, Realtek RTD2841A, 1.5 GB RAM). Add yours to `examples/`.

## Credits

Inspired by [Gathin23/tv-vibehack](https://github.com/Gathin23/tv-vibehack). Wallpaper photos are
from Wikimedia Commons under their own licences, see
[launcher/WALLPAPER-CREDITS.md](launcher/WALLPAPER-CREDITS.md). Code is MIT, see [LICENSE](LICENSE).
