# HEB List (Pebble)

A Pebble watchapp (Core Devices SDK / `pebble-tool`) that shows an H-E-B shared
shopping list on your wrist and lets you check items off while you shop.

* Item name is the top line(s) — long names **wrap** (up to 3 lines) instead of truncating.
* Aisle / store location is shown as the subtitle.
* Items are grouped by category with inverted section headers.
* Select toggles an item's check (box fills + strikethrough); long-press select
  refreshes from H-E-B; select on the info row also refreshes.
* Sort order is configurable in settings, matching H-E-B's own options:
  category (default), most efficient route (store-location order, asc/desc),
  A-Z, Z-A — passed through to H-E-B's query; on any non-category sort the
  category headers are hidden.
* Touch (Core Time 2 / Core 2 Duo): swipe to scroll the list, tap an item to
  check it off, tap the info row to refresh. Requires *Touch navigation*
  enabled in the watch's system settings; buttons keep working either way.
* Follows the watch's preferred text size (the OS content-size setting; Extra
  Large on the Time 2), respects Quiet Time for vibrations, and uses the color
  backlight for refresh feedback where available (green fresh, yellow cached
  fallback, red on error).
* Check-off state is **local** (per item, persisted on the phone) — H-E-B's public
  API does not expose a check-off mutation for shared lists, which are view-only
  to guests. See `docs/api-notes.md` for details.
* A **"Forget check-offs and reload"** button in the settings page restores the
  list as H-E-B has it: local check-offs and the cached copy are dropped and
  the list refetches immediately.
* The list is cached on the phone, so the app opens instantly with the last known
  list and refreshes in the background.
* The header row shows the remaining count in the title — `(5) List name`, or
  `(5*)` when displaying the cached list — and shrinks to one line; a second
  status line appears only while loading or on errors.

## Setup

Requirements: [uv](https://docs.astral.sh/uv/getting-started/installation/), then:

```sh
uv tool install pebble-tool
pebble sdk install   # first run, downloads toolchain + QEMU
pebble package install   # installs @rebble/clay from package.json deps
```

## Build

```sh
pebble build           # produces build/heb-watch.pbw
pebble install --emulator basalt   # run in QEMU
pebble logs --emulator basalt
```

Gotcha: when changing `messageKeys` in `package.json`, run `pebble clean` before
the next build — the SDK does not regenerate the C-side message-key constants
(`build/include/message_keys.auto.*`) on an incremental build, leaving the watch
and phone halves disagreeing on key indices.

## Install on your watch

The bundle targets every platform (aplite … emery/gabbro), so the same `.pbw`
runs on a Pebble Time 2 (emery) via the Core Devices app. Two ways to get it
there:

1. Copy `build/heb-watch.pbw` to your phone (AirDrop / file transfer) and open
   it with the Core Devices app (share sheet on iOS, file manager on Android).
2. Or enable the Developer Connection in the Core Devices app (phone and
   computer on the same Wi-Fi) and run `pebble install --phone <phone-ip>`.

Then open the app's **Settings** (gear) in the Core Devices app and paste your
shared list URL, e.g. `https://www.heb.com/shopping-list/shared/<uuid>`.

Verified live (Sept 2026): real list from `www.heb.com/graphql` through the
Core Devices app on a Pebble Time 2 — fetch, display, and check-off all work;
the phone-side request is not blocked by H-E-B's bot protection.

## Companion app (share from the H-E-B app)

`companion/` is an Android share-target app that takes the shared list link
from the H-E-B app's **Share** sheet (the My H-E-B app's share action sends
the list title + `https://www.heb.com/shopping-list/shared/<uuid>`), loads the
shared list page in a WebView (a real browser context — passes Imperva's
sensor challenge), reads `props.pageProps.listData` from `__NEXT_DATA__`, and
pushes the items — name, **aisle/location**, category, quantity, checked —
straight to the watch over the Core Devices app's AppMessage broadcast
protocol (JSON dialect).

It's plain Java with no AndroidX/Gradle: build with the SDK command-line
tools only.

```sh
./companion/build.sh                       # -> build/companion/heb-list-bridge.apk
adb install -r build/companion/heb-list-bridge.apk   # or copy to the phone and open
```

(`ANDROID_HOME` / `BUILD_TOOLS` override the SDK location. The first build
generates a local signing keystore at `companion/heblist.keystore` — it's
gitignored; keep it so later builds install over the top.)

**Using it**

1. In the H-E-B app, open your shopping list → Share → **HEB List Bridge**.
   The first time, the Core Devices app pops a permission prompt — allow
   PebbleKit messages from HEB List Bridge. The watch app opens and fills in
   (H-E-B name, items, aisles, categories).
2. Checking an item off on the watch is recorded locally by the companion (per
   item id) and merged into every later push, same idea as the pkjs checks.
3. Refresh on the watch (long-press select) → the companion posts a
   notification; tap it to re-fetch from H-E-B and push the fresh list.
4. The sort spinner in the companion app offers the same five orders as the
   watch settings (category, most efficient route ±, A-Z, Z-A).

Leave the watch app's *Shared list URL* empty when using the companion (the
header shows *Share from H-E-B app*). The companion's AppMessage key numbers
are hardcoded in `PebbleBridge.java` — they must match `package.json`'s
`messageKeys` order (10000 + index).

> **WebView note:** the companion relies on the phone's Android System
> WebView passing H-E-B's Imperva sensor challenge. Verified live on a Pixel
> 11 Pro (Android 17, WebView 159): the challenge passes, the shared list is
> extracted and pushed to the watch. Emulators (even the current Android 16 /
> WebView 133 image) stay in H-E-B's 403 challenge loop — emulator detection
> — so the emulator is only useful for testing the pipeline against a captured
> page.

## H-E-B's bot protection (401)

H-E-B's web API sits behind Imperva bot protection: plain HTTP clients —
including the watch app's PebbleKit JS XHR — get a `401` JSON `errorCode 15`
denial, and browser-like headers get a JS sensor challenge that only a real
browser can solve. That's why a direct `Shared list URL` fetch from the phone
shows `Blocked by HEB (401)` in practice, and why the **companion app**
(above) is how lists get to the watch: sharing from the H-E-B app goes
through a WebView, which is a real browser context.

## How it works

```
H-E-B app share → HEB List Bridge (WebView + __NEXT_DATA__) → AppMessage broadcast
                                                                 ↓
HEB (www.heb.com/graphql)  <-minimal GraphQL query-  PebbleKit JS (src/pkjs)
                              |  localStorage: settings, local checks, cache
                              v  AppMessage (item name/location/checked...)
                          Watch UI (src/c) — MenuLayer, wrapped text, checkbox
```


```
HEB (www.heb.com/graphql)  <-minimal GraphQL query-  PebbleKit JS (src/pkjs)
                              |  localStorage: settings, local checks, cache
                              v  AppMessage (item name/location/checked...)
                          Watch UI (src/c) — MenuLayer, wrapped text, checkbox
```

## Emulator testing (no real list needed)

The settings UI can't be driven in QEMU, so settings are injected directly into
the emulator JS runtime's localStorage:

```sh
python3 tools/mock-heb-graphql.py &            # mock HEB gateway on :8917
python3 tools/inject_settings.py basalt \
  "http://localhost:8917/graphql/12345678-1234-4321-8765-432109876543"
pebble install --emulator basalt
```

The injector also accepts `[hide_checked] [sort_order]` (one of `category`,
`aisle`, `aisle-desc`, `az`, `za` — `aisle` is H-E-B's "most efficient route")
for testing sorts; the mock honors the requested sort, and the real gateway's
sort enum is documented in `docs/api-notes.md`. It writes into the newest
installed SDK version's emulator storage automatically.

Any URL containing a UUID that is **not** heb.com is used verbatim as the GraphQL
endpoint (that's how the mock works). See `docs/api-notes.md` for the
reverse-engineered H-E-B API.

> **Manifest v2 note:** SDK 4.44 builds stamp `manifestVersion: 2`, under which
> the Core Devices app only allows network requests covered by the app's
> `usesPermissions`. This app declares `LocalNetwork` (for localhost mock
> testing) and `Internet` — keep those in `package.json`.