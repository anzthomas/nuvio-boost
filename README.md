<div align="center">

<br />

<img src="docs/assets/logo.svg" width="88" height="88" alt="Nuvio Boost" />

# Nuvio Boost

**Dual-network Wi-Fi + mobile data bonding companion and local Stremio/Nuvio addon proxy.**

**[Download v0.6.1](https://github.com/anzthomas/nuvio-boost/releases/latest)** &nbsp;·&nbsp; **[Quick Start](#quick-start)** &nbsp;·&nbsp; **[Architecture](#under-the-hood)** &nbsp;·&nbsp; **[Build](#build--test)** &nbsp;·&nbsp; **[License](LICENSE)**

<br />

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-light.svg" />
  <img src="docs/assets/hero-dark.svg" width="900" alt="Nuvio Boost: Wi-Fi and Mobile Data bonded through local 127.0.0.1:8765 proxy into Nuvio ExoPlayer" />
</picture>

</div>

<br />

> Your phone already has both Wi-Fi and mobile data. Yet streaming apps drop to one link and buffer anyway.
>
> **Nuvio Boost bonds both networks locally** — no root, no cloud relay, no VPN tunnel. It runs on `127.0.0.1:8765`, keeps Wi-Fi default, enforces a durable mobile data cap, and hands Nuvio clean, seekable streams for HTTP, HLS, DASH, and Torrent/Magnet sources.

<br />

## Quick Start

| Platform | Download |
| :--- | :--- |
| **Android** · 7.0+ | **[NuvioBoost-v0.6.1.apk](https://github.com/anzthomas/nuvio-boost/releases/latest/download/NuvioBoost-v0.6.1.apk)** (~11.0 MB) · [All Releases](https://github.com/anzthomas/nuvio-boost/releases) |

1. **Install & open** **Nuvio Boost** (Android 7.0+).
2. **Enable Boost Mode** (or add the **Nuvio Boost** Quick Settings tile) and configure your daily/monthly mobile data cap and torrent cache limit in **Settings**.
3. **Route your addons:**
   - **Option A — Automatic (Recommended):** Open **Addons**, sign in to Nuvio Cloud, and tap **Route via Boost**. Stream addons are paused in Nuvio and routed through Boost automatically, then restored when Boost stops.
   - **Option B — Manual:** Add or update your addon manifest URLs in **Addons**, copy `http://127.0.0.1:8765/manifest.json` from the **Boost** tab, and paste it in **Nuvio → Addons → Add addon**.
4. **Player setting:** Set Nuvio's **Settings → Playback → Player** to **Internal (ExoPlayer)**.

> **Debrid & IP-locked links:** Known debrid domains (Real-Debrid, AllDebrid, TorBox, Premiumize, Offcloud, Debrid-Link), `Cookie`/`Authorization` headers, and YouTube/GoogleVideo hosts are skipped on mobile data by default to avoid HTTP 403s or dual-IP account flags. You can override this in **Settings**.

<br />

## Under the Hood

<div align="center">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/arch-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/arch-light.svg" />
  <img src="docs/assets/arch-dark.svg" width="900" alt="Nuvio Boost local loopback architecture diagram" />
</picture>
<br /><br />
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/stack-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/stack-light.svg" />
  <img src="docs/assets/stack-dark.svg" width="900" alt="Nuvio Boost modular Kotlin stack" />
</picture>
</div>

<br />

- **Dual-network bonding with strict safety guards** — Requests `TRANSPORT_CELLULAR` via `ConnectivityManager.requestNetwork()` while keeping Wi-Fi default. Built-in guards for VPN (60s quiet window), roaming, Data Saver, Battery Saver, thermal throttling, charging-only, and a durable lease-based daily/monthly data cap (`boost.json` with `fsync` + atomic rename).
- **All stream & download types** — Parallel byte-range striping for HTTP/MP4/MKV with automatic Wi-Fi fallback on HTTP 401/403/404/410/416, manifest rewriting + segment prefetch for HLS (`.m3u8`) and DASH (`.mpd`), and a full BitTorrent/magnet engine with persistent resume bitfields (`.resume.bits`) and LRU cache eviction (2 GB / 5 GB / 10 GB / Unlimited).
- **Inline ExoPlayer playback** — Proxy URLs include file extension hints (`/boost/stream.mp4`, `/boost/stream.m3u8`, `/torrent/video.mkv`) and strip `externalUrl`, `notWebReady`, and `proxyHeaders` (forwarded inside `&h=`) so Nuvio plays inline without launching the Android player chooser.
- **Unified Addons & Sync** — Edit addon names and manifest URLs in-place, refresh manifests, or pull remote changes from Nuvio Cloud. Turning Boost ON routes stream addons through `127.0.0.1:8765` while keeping catalog/meta/subtitle-only addons native; turning Boost OFF restores your exact original order and enabled states.
- **Fast fan-out & Quick Settings control** — Parallel addon fan-out with warm OkHttp pooling, tight timeouts (5s connect / 8s read / 8s deadline), 60s in-memory stream cache, `BoostTileService`, and a silent ongoing notification showing combined speed, Wi-Fi vs. mobile split, and cap progress.

<br />

## Protocol & Safety Matrix

| Capability | Support | Details |
| :--- | :---: | :--- |
| **HTTP / MP4 / MKV** | Yes | Parallel byte-range striping (`BoostedStreamProxy`, `BoostedHttpDownloader`), Wi-Fi fallback |
| **HLS (`.m3u8`) & DASH (`.mpd`)** | Yes | Manifest/key/init rewriting and dual-network segment prefetch |
| **Torrents & Magnets** | Yes | BEP-03, BEP-05 DHT, BEP-09/10 `ut_metadata`, BEP-11 PEX, BEP-15 UDP/HTTP, BEP-19 web seeds, BEP-27 private-torrent protection, `HTTP 206` seekable |
| **Mobile Data Budget** | Yes | Durable lease-based daily/monthly cap (`boost.json`, `fsync` + atomic rename) |
| **Safety Guards** | Yes | VPN (60s quiet window), roaming, Data Saver, Battery Saver, thermal throttling, charging-only |
| **Cloud Sync & Tile** | Yes | Nuvio Cloud addon sync, in-place edits, `BoostTileService`, optional `nuvio-plugin/` JS bridge |

<br />

## Build & Test

<details>
<summary><b>Module layout &amp; build commands</b></summary>

<br />

```text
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

```bash
# Run core JVM unit & loopback end-to-end tests
gradle :boost-core:test

# Build the Android debug / release APKs
gradle :android-app:assembleDebug :android-app:assembleRelease
```

Release APKs are built automatically by GitHub Actions on every push to `main`. To sign with a permanent keystore so in-place self-updates verify cleanly, configure repository secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD`.

</details>

<br />

## Credits

Adapted from the Boost Mode design, lease-based data budget, SOCKS5 relay isolation, and cellular torrent rules of [Kaos599/Maglev](https://github.com/Kaos599/Maglev) (GPL-3.0).

---

<div align="center">

<sub>
Licensed under <a href="LICENSE">GPL-3.0</a> · Built by <a href="https://github.com/anzthomas">Anz Thomas</a> · <a href="https://github.com/anzthomas/nuvio-boost/releases">Releases</a>
</sub>

</div>
