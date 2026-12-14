# TV fleet — index

The fleet's records, one per TV. The convention is defined by the harness skill `android-tv-fleet`;
this file answers "what does the fleet run today", each record answers "what is on this TV and how do
I put it back".

**Shippable version: launcher 1.4** (`versionCode` 4, release `v0.5.0`). A device is only listed as
*1.4* after it was verified on 1.4 with evidence.

| Slug | Model | ODM / SoC | Android / SDK | ABI | Connection | Launcher | Disabled | MCP | A11y | Last verified |
|---|---|---|---|---|---|---|---|---|---|---|
| [`living-room-ktc`](living-room-ktc.md) | 2K SMART TV PH | KTC / Realtek RTD2841A | 14 / 34 | armeabi-v7a | `192.168.0.75:5555` | **1.4** | 13 | on | on | 2026-12-13 |

## How a device joins

1. Copy an existing record, rename the slug to something stable and device-shaped (never an IP or a
   serial), and fill every field from the commands in `android-tv` §2-3.
2. Write the profile (the keys that differ) under `examples/<slug>/`, or point at the repo
   `launcher/res/values/config.xml` when this TV is the reference device.
3. Deploy the fleet's shippable APK, verify it on that TV, and only then flip its row to the version.
