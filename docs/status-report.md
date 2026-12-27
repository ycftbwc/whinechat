# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Release:** `v0.7.0` (CI-verified on `main` commit `734b124`). All builds, tests, simulations, lint gates, wiring audits, license checks, benchmarks, live daemon RPC checks, visual screenshot renders, APK DEX/UniFFI checks, and Android 14 12/12 `NativeCoreSelfTest` runs execute in GitHub Actions (zero heavy local builds).

## 1. Completed & Verified in CI (`v0.7.0`)
- **Green CI run (`v0.7.0`):** [`WhineChat CI` run `52097684378`](https://github.com/ycftbwc/whinechat/actions/runs/52097684378) (`734b124`) — **6/6 jobs green** (`changes`, `security-and-secrets`, `rust-core`, `linux-node`, `android-build`, `android-emulator-smoke`), plus [`Verify Public Instance Lists` run `52097685572`](https://github.com/ycftbwc/whinechat/actions/runs/52097685572) (**163 live-verified public instances**):
  - `security-and-secrets`: `python3 scripts/secret_scan.py` passed (`0` matches).
  - `rust-core`: All workspace tests (`--all-features`, incl. dual-stack IPv4+IPv6 `pex_lsd` tests, `openmls` external join, `arti-client` `onion-service-client`/`bridge-client`, `emissary-core`, `str0m` WebRTC, `wtransport` HTTP/3 streams + datagrams, embedded `libp2p` Kad/Rendezvous, Reticulum `ANNOUNCE`) + **10/10** `whinechat-sim --release` passed, `clippy -D warnings` clean, `python3 scripts/audit_wiring.py` passed (**99/99 UniFFI exports wired, 0 stubs**), `python3 scripts/check_licenses.py` passed (**878 resolved Rust crates + Android deps**).
  - `linux-node`: static musl binaries (`x86_64` **13 MB**, `aarch64` **12 MB**, under 25 MB budget). Verified live TCP daemon RPC, Unicode QR, `status`, and clean `SIGTERM` on native `x86_64` and `qemu-aarch64`.
  - `android-build`: Generated real 129 KB `uniffi/whinechat_ffi/whinechat_ffi.kt` before stripping with NDK `llvm-strip --strip-all` (`libwhinechat_ffi.so` arm64-v8a **21.94 MB / 26.00 MB**); passed `detekt`, all JVM unit tests (incl. `btTrackerParsesIpv4Ipv6DictAndWebTorrentJson`, `nostrUpdatePoolDeduplicatesAndDoesNotChurnTrackedRelays`, `passiveSignalReaderPreservesEnabledFlagsAndIncludesRegion`), **18 Roborazzi PNGs**, `:application:lintDebug`, R8 release APK (`application-release.apk` arm64-v8a **28.21 MB / 35.00 MB**), `scripts/verify_apk.py`, and `scripts/check_budgets.py`.
  - `android-emulator-smoke`: Installed `x86_64` Debug APK on Android 14 emulator with `--ez run_self_test true` — **`WHINECHAT_SELFTEST_PASS (12/12 checks)`**, **`WhineChatCore: core=0.7.0 native=true hwAes=true`**, **0 crashes** after 12 s stability window, **1,652 ms** cold start, **142.1 MB PSS** (`145,495 KB` PSS / `260,040 KB` RSS).
  - `verify-instances`: **163** live-verified public instances bundled identically in `core/data/instances.json` and `app/network/src/main/assets/instances.json` (**38** BitTorrent trackers: **20** UDP, **10** HTTPS, **5** HTTP, **3** WSS; **15** Tor bridges; **30** Nostr; **30** STUN; **25** Yggdrasil; **6** Mainline DHT; **6** ntfy; **6** I2P reseed; **5** libp2p; **2** MQTT).

- **Critical Bugs Fixed in `v0.7.0`:**
  1. **Network Flickering & Reconnect Crash Storm (Root Cause Fixed):** NIP-65/66 relay discovery triggered un-deduplicated Room upserts → `syncInstances()` called `nostrTransport.start()` → rotated and closed healthy open WebSockets → re-fetched NIP-65/66 in an exponential reconnect storm. Fixed with `NostrRelayTransport.updatePool()` (non-destructive), `openSockets` vs `pendingSockets` separation, 60 s URL cooldowns, 5 s fallback replace rate limit, 15 s routing rebuild cooldown, deduplicated `onStatusChanged`, `knownInstanceIds` cap/dedup in `MainViewModel`, `lastInstancesSignature` + `reachabilityInFlight` + `hasActiveInternet` `onLost` guard + 60 s `publishPresence` throttle in `RustBackedEngine`.
  2. **"Data we read" Screen Fixes:** `MainViewModel.refreshPassiveSignals()` now preserves existing DB `enabled` flags across restarts; added permission-free `country_region` ("Device region", non-GPS); masked values when OFF (`"Paused — turn on to read locally and suggest a tag"`); added toggle banner feedback and one-tap `TagPill("Add \"<tag>\"")` when ON.
  3. **BitTorrent LSD, PEX & All 4 Tracker Types:** Added dual-stack IPv4+IPv6 BEP-14 multicast LSD (`239.192.152.143:6771` & `[ff15::efc0:988f]:6771` with `SO_REUSEPORT`), dual-stack IPv4 (6 B) + IPv6 (18 B) BEP-11 compact PEX (`5:added`/`7:dropped`/`6:added6`/`8:dropped6`) over WhineChat TCP (distinct from raw BEP-3/BEP-10 torrent wire), and full `BtTrackerRendezvous` support for all 4 tracker schemes (`udp://` BEP-15, `http://` & `https://` compact IPv4/IPv6 + dict, `wss://`/`ws://` WebTorrent JSON + WebRTC SDP offer/answer).
  4. **Instance Verifier Resilience:** Added jsDelivr CDN fallback + retry + `GET` probe fallback + `trackers_all_udp.txt` + isolated per-scheme `try/except` in `scripts/verify_instances.py` and copied `instances.json` to `app/network/src/main/assets/instances.json`.

- **Previously Shipped in `v0.6.0` (Retained):**
  1. **Native Rust Core Fallback (Root Cause Fixed):** `uniffi-bindgen 0.29.5` inspects `.symtab` (`elf.syms`), which `[profile.release] strip = "symbols"` deleted in `v0.5.0`, leaving `0` `Luniffi/` classes in `classes.dex`. Switched release profiles to `strip = "debuginfo"`, asserted `test -s whinechat_ffi.kt`, stripped `.so` with NDK `llvm-strip --strip-all` *after* bindgen, kept `NativeCryptoBridge` in ProGuard, and enforced `scripts/verify_apk.py`.
  2. **Android `wc-libp2p` `SIGABRT` Fixed:** Android lacks `/etc/resolv.conf`, so both `libp2p`'s `.with_dns()` and `.with_websocket()` invoked `hickory-resolver`'s `ndk_context::android_context()` panic (`SIGABRT` under `panic=abort`). Fixed in `core/whinechat-transport/src/libp2p_overlay.rs` via explicit Quad9 `ResolverConfig` (`with_dns_config`) and skipping `libp2p`'s websocket wrapper on Android (Nostr handles TLS WebSockets natively).
  3. **Stuck `QUEUED` Messages Fixed:** Refuses to persist/enqueue blank envelopes when native core or encryption keys are missing (`DeliveryState.FAILED`), and purges any blank rows on startup/retry.
  4. **False `SYMMETRIC_NAT` / Stage-3 Pinning Fixed:** `StunReachabilityProber` now reuses a single `DatagramSocket` across all 4 STUN probes, and `dnsFailures`/`tlsResets`/`tcpDrops` reset on healthy relay/STUN responses.
  5. **NetworkScreen UI Bugs Fixed:** Fixed crushed mid-word left labels (`0.56f`/`0.44f` weights), eliminated duplicate latency strings, replaced clipped `Preferred transport` `horizontalScroll` with `FlowRow`.
  6. **0–50 MB Sharing Cap Removed:** Settings now offers `5 MB` / `50 MB` / `250 MB` / `1 GB` / `5 GB` / `Unlimited` presets + custom numeric MB input (`0` = unlimited in `MeshBundlePool` and Linux node).

- **Completed Protocol-Native Peer Finding & Real-Time Live UI (`v0.6.0`):**
  - `libp2p` Kademlia Content Providers (`start_providing`/`get_providers`) + `libp2p::rendezvous` client (`register`/`discover`).
  - BEP-5 Mainline DHT `6:values` compact peer parsing + `5:token` extraction + real `announce_peer`.
  - BEP-15 UDP 98-byte `announce` + compact peer parsing + HTTP `5:peers` compact peer parsing.
  - BEP-14 multicast LSD (`239.192.152.143:6771`) + BEP-11 compact 6-byte PEX gossip + CBOR-wrapped universal instance gossip across all kinds.
  - Reticulum native `ANNOUNCE` (`0x01`) UDP broadcast + incoming announce parser.
  - Nostr NIP-65 (`kind: 10002`) + NIP-66 (`kind: 30166`) relay discovery + NIP-77 Negentropy (`NEG-OPEN`/`NEG-MSG`).
  - Bidirectional LoRa / Meshtastic USB-OTG contact-card broadcast + RX poll (`readViaUsbSerial`).
  - Extra protocol capabilities: `openmls` external commit join, `libp2p` Kad `put`/`get` + Identify learned instances, `wtransport` QUIC datagrams, `str0m` trickle ICE + STUN `srflx` candidate, `arti-client` `onion-service-client` + `bridge-client`.
  - Real-time **Live Activity feed** on `NetworkScreen`, live status pill on `DiscoverScreen`, and automatic **30 s discovery pulse** in `RustBackedEngine`.

## 2. Known Caveats & User-Action Items
- **Persistent release signing:** APKs fall back to debug signing until repository signing secrets are configured via `.github/workflows/generate-signing-keys.yml`.
- **Weekly `verify-instances.yml` PR creation:** Toggle *Settings → Actions → General → Workflow permissions → Allow GitHub Actions to create and approve pull requests* if automatic PRs are desired.

## 3. Requires Physical Hardware (Always Marked Untested in CI)
- Two-phone end-to-end runtime verification across live Wi-Fi LAN TCP, mDNS, BLE Mesh Presence + GATT bursts, CameraX static/animated QR scanning, STUN, public Nostr WSS relays, `ntfy`, MQTT TLS 8883, Tor/I2P internet bootstrap, WebRTC across NATs, and UnifiedPush wake pings.
- Real idle battery drain & wakeup counts (Perfetto / Battery Historian) across OEM Android builds.
- Real BLE 1M PHY vs LE Coded PHY range, Wi-Fi Aware / Direct across chipsets, physical USB-Serial/BLE LoRa (Meshtastic), acoustic FSK transfer, NFC tap, and TalkBack pass.

## 4. Physically Impossible or Intentionally Out of Scope
- Instant delivery with zero internet, zero nearby peers, and zero out-of-band invite.
- Bypassing OS background limits/task killers or full physical radio shutdowns without store-carry-forward delay.
- Hiding traffic existence from a global passive adversary correlating endpoints in real time.
- Google Play Services / FCM / Google Nearby Connections; container images, Windows, or macOS builds.
