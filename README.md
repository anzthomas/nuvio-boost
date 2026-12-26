# Nuvio Boost

A free, open-source (GPL-3.0) Android companion app and local Stremio/Nuvio addon proxy that brings **Maglev-style Boost Mode** (simultaneous **Wi-Fi + mobile data** bonding) to official **Nuvio** for **streaming and downloading** across HTTP, HLS, DASH, and Torrent/Magnet sources.

Adapted from the Boost Mode design, lease-based data budget, SOCKS5 relay isolation, and cellular torrent rules of [Kaos599/Maglev](https://github.com/Kaos599/Maglev) (GPL-3.0).

---

## Features

- **Dual-Network Boost Mode (Wi-Fi + Mobile Data):** Requests `TRANSPORT_CELLULAR` via `ConnectivityManager.requestNetwork()` while keeping Wi-Fi default, with safety guards for VPN (60s quiet window), roaming, Data Saver, Battery Saver, thermal throttling, charging-only, and a durable lease-based daily/monthly mobile data cap (`boost.json` with `fsync` + atomic rename).
- **All Stream & Download Types:**
  - **HTTP / MP4 / MKV:** Parallel byte-range striping (`BoostedStreamProxy` for ExoPlayer/mpv, `BoostedHttpDownloader` for multi-part downloads) with automatic Wi-Fi fallback on HTTP 401/403/404/410/416.
  - **HLS (`.m3u8`) & DASH (`.mpd`):** Rewrites manifests, keys, and init segments and prefetches upcoming segments across both networks.
  - **Torrents & Magnets:** BEP-03 peer wire, BEP-05 DHT (`get_peers` over UDP for trackerless magnets), BEP-10/09 `ut_metadata`, BEP-11 PEX, BEP-15 UDP/HTTP trackers, BEP-19 web seeds, and BEP-27 private-torrent protection (no DHT/PEX/mobile). Includes persistent resume bitfields (`.resume.bits`), size-based LRU cache cap eviction (2 GB / 5 GB / 10 GB / Unlimited), one-tap cache cleanup in **Downloads**, and seekable `HTTP 206` streaming at `/torrent/...`.
- **Inline ExoPlayer Playback:** Proxy URLs include file extension hints (`/boost/stream.mp4`, `/boost/stream.m3u8`, `/torrent/video.mkv`) and strip `externalUrl`, `notWebReady`, and `proxyHeaders` (already forwarded inside `&h=`) so Nuvio plays inline inside ExoPlayer instead of launching the Android player chooser.
- **Unified Addons & Sync + In-App Addon Updates:**
  - Single **Addons & Sync** tab combining Nuvio Cloud Sync and manual addon management.
  - Edit/update any addon's **name** or **manifest URL** in-place, refresh individual addon manifests, or tap **Pull Addon Updates from Nuvio** to sync remote changes.
  - **When Boost turns ON:** Automatically pauses stream-providing addons inside Nuvio, routes them through `http://127.0.0.1:8765/manifest.json`, and keeps catalog/meta/subtitle-only addons enabled natively.
  - **When Boost turns OFF (or stops):** Removes the local proxy addon and restores your exact original addon order and enabled states.
- **Quick Settings Tile & Rich Notification:** Toggle Boost Mode directly from the Android Quick Settings shade (`BoostTileService`). The silent ongoing notification uses a monochrome lightning bolt icon (`ic_stat_boost`), combined speed, Wi-Fi vs. mobile split, data cap progress bar, and **Pause/Resume Boost** / **Stop** actions.
- **Fast Stream Fetching:** Parallel addon fan-out with warm OkHttp connection pooling, tight timeouts (5s connect / 8s read / 8s deadline), and a 60s in-memory stream response cache.
- **Optional Nuvio JS Plugin (`nuvio-plugin/`):** Hermes/QuickJS-safe bridge for users who also want a plugin under Nuvio's Plugins tab.

---

## Download & Install

Grab the latest release APK from [GitHub Releases](https://github.com/anzthomas/nuvio-boost/releases) (`NuvioBoost-v0.6.1.apk` — built automatically by GitHub Actions on every push to `main`). To sign with a permanent keystore so in-place self-updates always verify cleanly, configure the repository secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD`.

## Setup in Nuvio

1. Install and open **Nuvio Boost** (Android 7.0+).
2. Turn on **Boost Mode** (or add the **Nuvio Boost** Quick Settings tile) and set your daily/monthly mobile data cap and torrent cache limit in **Settings**.
3. **Option A — Automatic (Recommended):** Open the **Addons** tab, sign in to Nuvio Cloud, and tap **Route via Boost**. Stream addons are paused in Nuvio and routed through Boost automatically.
4. **Option B — Manual:** Add or update your addon manifest URLs in the **Addons** tab, copy `http://127.0.0.1:8765/manifest.json` from the **Boost** tab, and paste it in **Nuvio → Addons → Add addon**.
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
│   ├── core/torrent/           # Bencode, TorrentMetadata, TrackerClient, DhtClient, BoostedTorrentEngine
│   ├── core/addon/             # StremioAddonProxy (parallel fan-out, cache, ExoPlayer rewrite, health checks)
│   ├── core/proxy/             # LocalBoostServer (127.0.0.1:8765)
│   └── core/companion/         # NuvioCloudSyncClient, DynamicAddonRouter
├── android-app/                # Material 3 Compose Android app + ForegroundService + Quick Settings Tile
└── nuvio-plugin/               # Optional QuickJS/Hermes-safe Nuvio JS plugin bridge
```

## Build & Test

```bash
# Run core JVM unit & loopback end-to-end tests
gradle :boost-core:test

# Build the Android debug / release APKs
gradle :android-app:assembleDebug :android-app:assembleRelease
```
