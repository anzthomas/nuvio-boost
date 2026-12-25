# Nuvio Boost

A free, open-source (GPL-3.0) Android companion app and local Stremio/Nuvio addon proxy that brings **Maglev-style Boost Mode** (simultaneous **Wi-Fi + mobile data** bonding) to official **Nuvio** for **streaming and downloading** across HTTP, HLS, DASH, and Torrent/Magnet sources.

Adapted from the Boost Mode design, lease-based data budget, SOCKS5 relay isolation, and cellular torrent rules of [Kaos599/Maglev](https://github.com/Kaos599/Maglev) (GPL-3.0).

---

## Features

- **Dual-Network Boost Mode (Wi-Fi + Mobile Data):** Requests `TRANSPORT_CELLULAR` via `ConnectivityManager.requestNetwork()` while keeping Wi-Fi default, with safety guards for VPN (60s quiet window), roaming, Data Saver, Battery Saver, thermal throttling, charging-only, and a durable lease-based daily/monthly mobile data cap (`boost.json` with `fsync` + atomic rename).
- **All Stream & Download Types:**
  - **HTTP / MP4 / MKV:** Parallel byte-range striping (`BoostedStreamProxy` for ExoPlayer/mpv, `BoostedHttpDownloader` for multi-part downloads) with automatic Wi-Fi fallback on HTTP 401/403/404/410/416.
  - **HLS (`.m3u8`) & DASH (`.mpd`):** Rewrites manifests, keys, and init segments and prefetches upcoming segments across both networks.
  - **Torrents & Magnets:** BEP-03 peer wire, BEP-10/09 `ut_metadata`, BEP-11 PEX, BEP-15 UDP/HTTP trackers, BEP-19 web seeds, and BEP-27 private-torrent protection. Enforces Maglev's mobile rules (*extra slots only*, *download-only on mobile*, *drop choked non-seeds after 60s*) with seekable `HTTP 206` streaming at `/torrent/...`.
- **Inline ExoPlayer Playback:** Proxy URLs include file extension hints (`/boost/stream.mp4`, `/boost/stream.m3u8`, `/torrent/video.mkv`) and strip `externalUrl`, `notWebReady`, and `proxyHeaders` (already forwarded inside `&h=`) so Nuvio plays inline inside ExoPlayer instead of launching the Android player chooser.
- **Nuvio Companion Sync & Dynamic Routing:**
  - Sign in with your Nuvio Cloud account (or a self-hosted backend) — passwords are never stored.
  - **When Boost turns ON:** Automatically pauses stream-providing addons inside Nuvio, routes them through `http://127.0.0.1:8765/manifest.json`, and keeps catalog/meta/subtitle-only addons enabled natively so your home screen and search keep working.
  - **When Boost turns OFF (or stops):** Removes the local proxy addon and restores your exact original addon order and enabled states.
- **Fast Stream Fetching:** Parallel addon fan-out with warm OkHttp connection pooling, tight timeouts (5s connect / 8s read / 8s deadline), and a 60s in-memory stream response cache.
- **Optimized Background Service & Rich Notification:** In-memory preference/addon caching, `SO_REUSEADDR` socket restarts, adaptive idle polling, and a silent ongoing notification showing combined speed, Wi-Fi vs. mobile split, data cap progress bar, and one-tap **Pause/Resume Boost** / **Stop** actions.
- **Optional Nuvio JS Plugin (`nuvio-plugin/`):** Hermes/QuickJS-safe bridge for users who also want a plugin under Nuvio's Plugins tab.

---

## Download & Install

Grab the latest debug APK from [GitHub Releases](https://github.com/anzthomas/nuvio-boost/releases) (`NuvioBoost-v0.5.0-debug.apk` — built automatically by GitHub Actions on every push to `main`).

## Setup in Nuvio

1. Install and open **Nuvio Boost** (Android 7.0+).
2. Turn on **Boost Mode** and set your daily/monthly mobile data cap in **Settings**.
3. **Option A — Automatic (Recommended):** Open the **Sync** tab, sign in to Nuvio Cloud, and tap **Route via Boost**. Stream addons are paused in Nuvio and routed through Boost automatically.
4. **Option B — Manual:** Add your addon manifest URLs in the **Addons** tab (with live **Test All** health checks), copy `http://127.0.0.1:8765/manifest.json` from the **Boost** tab, and paste it in **Nuvio → Addons → Add addon**.
5. Make sure Nuvio's **Settings → Playback → Player** is set to **Internal (ExoPlayer)**.

> **Debrid & IP-locked Links:** Known debrid domains (Real-Debrid, AllDebrid, TorBox, Premiumize, Offcloud, Debrid-Link), `Cookie`/`Authorization` headers, and YouTube/GoogleVideo hosts are skipped on mobile data by default to avoid HTTP 403s or dual-IP account flags. You can override this in **Settings**.

---

## Architecture

```
nuvio-boost/
├── boost-core/                 # Pure Kotlin JVM engine (policy, budget, HTTP/HLS/DASH, P2P, proxy, sync)
│   ├── core/policy/            # BoostPolicy, BoostPrefs, MobileDataBudget
│   ├── core/net/               # DualNetworkProvider, SocketCancelRegistry, LocalSocks5Relay, SkipHostRules
│   ├── core/http/              # BoostedHttpDownloader, BoostedStreamProxy
│   ├── core/hls/               # HlsDashRewriter, HlsSegmentCache
│   ├── core/torrent/           # Bencode, TorrentMetadata, TrackerClient, BoostedTorrentEngine
│   ├── core/addon/             # StremioAddonProxy (parallel fan-out, cache, ExoPlayer rewrite, health checks)
│   ├── core/proxy/             # LocalBoostServer (127.0.0.1:8765)
│   └── core/companion/         # NuvioCloudSyncClient, DynamicAddonRouter
├── android-app/                # Material 3 Compose Android app + ForegroundService
└── nuvio-plugin/               # Optional QuickJS/Hermes-safe Nuvio JS plugin bridge
```

## Build & Test

```bash
# Run core JVM unit & loopback end-to-end tests
gradle :boost-core:test

# Build the Android debug APK
gradle :android-app:assembleDebug
```
