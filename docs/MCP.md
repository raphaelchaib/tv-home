# AI control over MCP

The launcher can expose a small [MCP](https://modelcontextprotocol.io/) server on the LAN so any AI
client (Claude, ChatGPT, a local agent) can read the TV state and drive it.

**Off by default.** Long-press the **Settings** pill to turn it on; the TV shows the port and a
6-digit pairing code (valid for 5 minutes). The pill shows a dot (`Settings ●`) while the server is
running. Long-press again to turn it off.

The server runs in a **foreground service** (`McpService`), so it keeps working while another app is
in front — which is when screen control matters. The service is `START_STICKY`, keeps the token
across restarts, and reuses the one stored on the device; only the pairing code is regenerated.

## Pairing

```bash
# 1. exchange the code shown on the TV for a bearer token
curl -s -X POST http://<tv-ip>:8765/pair -d '{"code":"123456"}'
# -> {"token":"<32 hex chars>"}

# 2. use the token
curl -s -X POST http://<tv-ip>:8765/mcp \
  -H "Authorization: Bearer <token>" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}'
```

Requests without the token get `401`. The code expires after 5 minutes; toggle the server off/on for
a new one.

## Tools

| Tool | Arguments | What it does |
|---|---|---|
| `get_status` | — | time, foreground app, active media (package / title / state), volume |
| `list_apps` | — | installed TV apps (`package`, `label`) |
| `launch_app` | `package` | open an app |
| `media` | `action`: `play｜pause｜next｜previous` | active session transport |
| `volume` | `action`: `up｜down｜mute｜level`, `value` | TV volume |
| `set_input` | `name` | switch input by label (`hdmi1`, `av`, `live tv`…) |
| `show_message` | `text` | toast on the TV |
| `read_screen` | — | visible text/descriptions with bounds (needs accessibility) |
| `click_text` | `text` | click the clickable element whose text contains the query |
| `global_action` | `action`: `back｜home｜recents｜notifications` | system navigation |
| `type_text` | `text` | fill the focused input field |
| `open_uri` | `uri` | open a title by link (`https`, `spotify:`, app links). `file:`, `content:`, `intent:`, `javascript:`, `data:` and `market:` are refused |
| `profiles_status` | — | launcher modes: active one, dock size, hidden apps, PIN |
| `trakt_status` | — | `{configured, linked, items}` |
| `trakt_login` | — | starts the Trakt device-code pairing, returns `{user_code, url, expires_in}` and shows the code on the TV |
| `trakt_logout` | — | forgets the tokens and empties the row |

## Screen control (opt-in accessibility)

`read_screen`, `click_text`, `type_text` need the accessibility service, because an ordinary app
cannot inject key events. Enable it once:

```bash
# either on the TV: Settings → Accessibility → "Home AI control"
# or over ADB:
adb shell settings put secure enabled_accessibility_services \
  com.mihir.tvhome/com.mihir.tvhome.TvAccessibilityService
adb shell settings put secure accessibility_enabled 1
```

The service never collects anything by itself: it only serialises the visible node tree when a tool
asks, and `read_screen` is capped at 80 nodes. Turn it off in Settings to revoke it.

Two behaviours worth knowing on this vendor image:

- **A force-stop of the app clears the grant** (`enabled_accessibility_services` becomes `null`) and
  silently kills the screen tools. The launcher therefore re-adds *its own* component a few seconds
  after it starts, once the owner has enabled it at least once. That needs
  `WRITE_SECURE_SETTINGS`, which the install script grants (`pm grant`); without the grant the
  restore is a no-op and nothing else changes.
- After a reboot the grant survives; after an app update it may not, so keep
  `ENABLE_ACCESSIBILITY=1` in the install script when you rebuild.

## Playing a title (`play_title`)

There is no universal search API on Android TV, so the agent resolves the title itself and then
navigates with the screen tools:

1. `list_apps` → pick the service (Netflix, Prime, YouTube, Spotify…).
2. `launch_app` with its package, or `open_uri` straight at the title:
   `https://www.netflix.com/watch/<id>`, `https://www.primevideo.com/detail/<id>`,
   `spotify:track:<id>`, `vnd.youtube:<id>`.
3. `read_screen` to see the result, `click_text` on the poster/play label if the app landed on a
   detail page, then `media {action:"play"}` if needed.

`open_uri` only forwards the URI to the app that owns it — it cannot build an intent, read a file or
launch a component, which is why it is safe to expose.

Example:

```bash
curl -s -X POST http://<tv-ip>:8765/mcp \
  -H "Authorization: Bearer <token>" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call",
       "params":{"name":"media","arguments":{"action":"pause"}}}'
```

## Trakt (optional)

Nothing is configured by default. Two files in the app's own folder, never in the repository:

```bash
# 1. API application: https://trakt.tv/oauth/applications/new
#    redirect URI: urn:ietf:wg:oauth:2.0:oob
echo '{"client_id":"...","client_secret":"..."}' > /tmp/trakt.json
adb push /tmp/trakt.json /sdcard/Android/data/com.mihir.tvhome/files/trakt.json
```

Then `trakt_login` (or the toast the TV shows) gives a short code to type at
`https://trakt.tv/activate` — the password never reaches the TV. With the account linked:

- the **continue watching** row gains the titles Trakt knows about (across devices, and for apps
  that expose no media session), with the poster and the real percentage;
- the notification listener scrobbles `start` / `pause` / `stop` from whatever video session is
  active. Only the **title and the percentage** are sent.

`trakt_logout` removes the tokens and clears the row.

## Security model

- Off unless explicitly enabled on the TV; turning it off closes the socket.
- Bearer token, never logged. The pairing code is short-lived and shown only on the TV screen.
- **LAN only** — no relay, no cloud. Do not expose the port to the internet.
- Tools are limited to what the launcher itself can do. No shell, no file access, no arbitrary
  intent: `set_input` only opens a passthrough input the TV already reports and `open_uri` refuses
  the schemes that can read local data or build an intent.
- Trakt sends only the title and the progress percentage, only after the owner pairs an account;
  the client id/secret and the tokens stay on the TV.
- Screen control is a second, separate opt-in (accessibility). Without it, `read_screen` returns
  `[]` and `click_text`/`type_text` say `error: not found` / `error: no focused field`.

## Extending

Add the descriptor in `McpServer.tools()`, the dispatch in `McpServer.call()` and the
implementation in `TvHost` (the `McpServer.Host` implementation), keeping the same rule: only
actions the launcher can perform itself.
