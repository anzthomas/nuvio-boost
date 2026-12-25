# Nuvio Boost (Wi-Fi + Mobile Data Companion for Nuvio)

A free, open-source (GPL-3.0) Android companion app and local Stremio/Nuvio addon proxy that brings **Maglev-style Boost Mode** (simultaneous Wi-Fi + mobile data bonding) to official Nuvio **for streaming and downloading across HTTP, HLS, DASH, and Torrent/Magnet sources**.

Design credits: Boost Mode policy, lease-based mobile data accounting, SOCKS5 relay isolation, and download-only cellular torrent rules are adapted from [Kaos599/Maglev](https://github.com/Kaos599/Maglev) (GPL-3.0).

## How It Works

Because Android blocks sandboxed JS plugins inside Nuvio from binding cellular sockets directly, **Nuvio Boost** runs as a lightweight foreground companion app on `http://127.0.0.1:8765`:

1. **Dual-network controller (`AndroidBoostController`)**: Requests `TRANSPORT_CELLULAR` via `ConnectivityManager.requestNetwork()` while Wi-Fi remains default, with safety guards for VPN (60s quiet window), roaming, Data Saver, Battery Saver, thermal throttling, charging-only, and a durable lease-based daily/monthly mobile data cap (`boost.json` with `fsync` + atomic rename).
2. **HTTP / MP4 / MKV Booster**: Splits byte-range requests across Wi-Fi and mobile data (`BoostedHttpDownloader` for multi-part downloads, `BoostedStreamProxy` for live `HTTP 206` range-striping into Nuvio's ExoPlayer/mpv or sequential downloader).
3. **HLS (`.m3u8`) & DASH (`.mpd`) Booster**: Rewrites manifests and prefetches upcoming segments across Wi-Fi + mobile data (`HlsDashRewriter`, `HlsSegmentCache`).
4. **Torrent / Magnet Booster (`BoostedTorrentEngine`)**: BEP-03 peer wire + BEP-10/BEP-09 (`ut_metadata` for magnet links and Stremio `infoHash` streams) + BEP-11 PEX + BEP-19 web seeds + BEP-27 private-torrent protection, enforcing Maglev's mobile rules:
   - **Extra, never instead**: cellular peers only fill extra slots when Wi-Fi slots are full.
   - **Download-only on mobile**: never unchoked, never serves uploads/metadata/PEX over mobile data.
   - **Seeds first**: non-seed mobile peers keeping us choked > 60s are dropped.
   - **Piece-priority streaming**: exposes seekable `HTTP 206` streams at `/torrent?...` so Nuvio streams P2P torrents while downloading over both networks!
5. **Local Stremio Addon Proxy (`StremioAddonProxy`)**: Wrap all your existing Stremio/Nuvio addon manifest URLs once, paste `http://127.0.0.1:8765/manifest.json` into Nuvio, and every direct HTTP/HLS/DASH/Torrent/Magnet stream automatically routes through Boost Mode.
6. **Optional Nuvio JS Plugin (`nuvio-plugin/`)**: Included for users who also want a bridge inside Nuvio's **Plugins** tab (`manifest.json` + QuickJS/Hermes-safe `providers/nuvio-boost.js`).

## Quick Setup in Nuvio

1. Install and launch **Nuvio Boost** on Android (7.0+), enable **Boost Mode**, and set your daily/monthly mobile data cap.
2. In the **Addons** tab, paste your existing Stremio/Nuvio addon manifest URL(s).
3. In the **Boost** tab, copy `http://127.0.0.1:8765/manifest.json`.
4. Open **Nuvio → Addons → Add addon** and paste it.
5. Play or download any **`⚡ Boost`** stream right inside Nuvio! (Or use **Open in external player / Share → Nuvio Boost** for any un-proxied link or magnet.)

> **Note on Debrid & IP-locked Links:** By default, Boost skips known debrid domains (Real-Debrid, AllDebrid, TorBox, Premiumize, Offcloud, Debrid-Link), `Cookie`/`Authorization` headers, and YouTube/GoogleVideo hosts to prevent HTTP 403 errors or account-sharing bans from dual public IPs. You can override this in **Settings** at your own risk.

## Building & Testing

```bash
# Run core JVM unit + loopback end-to-end tests (HTTP, HLS, SOCKS5, Torrent/BEP-19)
gradle :boost-core:test

# Build the Android debug APK
gradle :android-app:assembleDebug
```
