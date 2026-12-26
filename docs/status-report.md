# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Release:** `v0.5.0` (CI-verified on `main` commit `a1807e6`). All builds, tests, simulations, lint gates, wiring audits, license checks, benchmarks, live daemon RPC checks, visual screenshot renders, and Android 14 emulator crash checks run in GitHub Actions (zero heavy local builds).

## 1. Completed & Verified in CI (`v0.5.0`)
- **Green CI run (`v0.5.0`):** [`WhineChat CI` run `51988749955`](https://github.com/ycftbwc/whinechat/actions/runs/51988749955) (`a1807e6`) — **5/5 jobs green**:
  - `security-and-secrets`: `python3 scripts/secret_scan.py` passed (0 matches).
  - `rust-core`: All workspace tests (`--all-features`, incl. `openmls`, `arti-client`, `emissary-core`, `str0m` WebRTC loopback, `wtransport` HTTP/3 loopback, embedded `libp2p`, Reticulum HDLC+UDP) + **10/10** `whinechat-sim --release` scenarios passed, `cargo clippy --workspace --all-targets --all-features -- -D warnings` passed, `python3 scripts/audit_wiring.py` passed (**81/81 UniFFI exports wired, 0 stubs**), `python3 scripts/check_licenses.py` passed (**877 resolved Rust crates + Android deps**), and both Criterion benchmark suites completed — see [docs/performance.md](performance.md).
  - `linux-node`: static musl binaries (`x86_64` **13 MB**, `aarch64` **11 MB**, under 25 MB budget) with `wtransport 0.7.2` HTTP/3 RPC (`listen_port + 2`), `libp2p 0.57.1`, bundled SQLite WAL (`rusqlite 0.38.0`), `qrcode 0.14.1`, and embedded 145 instances. Verified live TCP daemon RPC (`ping` `0.5.0`, `pair_verify`, `mailbox_put`, `mailbox_fetch`, `relay`, `check_dialback`), Unicode `Dense1x2` QR output, `status` showing `2 blobs`, and clean `SIGTERM` shutdown on BOTH native `x86_64` and `qemu-aarch64`.
  - `android-build`: OFL static fonts fetched, `cargo-ndk` + `uniffi-bindgen` generated Kotlin bindings (`libwhinechat_ffi.so` arm64-v8a **21.33 MB / 26.00 MB**), `detekt`, `:data`, `:network` (incl. `LoraMeshtasticAdapterTest` `0x94 0xC3` Protobuf roundtrip), `:application` tests (incl. `MainActivityLaunchTest` in-memory Room override) + **18 Roborazzi PNGs**, `:application:lintDebug`, R8 release APK (`application-release.apk` arm64-v8a **27.39 MB / 35.00 MB**), and `scripts/check_budgets.py` passed.
  - `android-emulator-smoke`: Installed `x86_64` Debug APK with all embedded Rust crates onto Android 14 emulator via `scripts/emulator_smoke.sh` — **zero crashes after 12s**, **118.3 MB PSS** (`121,165 KB` PSS / `235,968 KB` RSS).
- **`v0.5.0` Embedded Pure-Rust & Wiring Highlights:**
  - **Real RFC 9420 MLS (`openmls 0.10.0`):** `core/whinechat-chat/src/mls.rs` implements `KeyPackage` generation, group creation with embedded ratchet-tree extension, `Welcome` join, member removal (TreeKEM forward secrecy + PCS), application/commit processing, and deterministic serverless BLAKE3 commit tie-breaking (`select_winning_commit`).
  - **Embedded Pure-Rust Overlay & Privacy Transports (`core/whinechat-transport/`):** `libp2p 0.57.1` manager (`embedded_libp2p.rs`), `arti-client 0.49.0` embedded Tor (`embedded_tor.rs`, on-demand), `emissary-core 0.4.0` embedded I2P with inline OpenSSL-free Tokio runtime (`embedded_i2p.rs`, on-demand), `str0m 0.26.0` WebRTC DataChannels (`webrtc_dc.rs`, `rust-crypto`), `wtransport 0.7.2` HTTP/3 RPC (`webtransport_bridge.rs`, `ring`), and pure-Rust Reticulum HDLC/UDP (`reticulum.rs`).
  - **Real Android LoRa / Meshtastic (`LoraMeshtasticAdapter.kt`):** Official `0x94 0xC3` stream framing, zero-dep Protobuf `ToRadio`/`FromRadio` (`PRIVATE_APP = 256`), `UsbManager` bulk serial I/O, and Meshtastic BLE GATT UUIDs.
  - **All 5 previously caught `v0.4.0` gaps wired end-to-end:** Negentropy LAN reconciliation (`DirectTcpTransport`), signed CBOR records (`wccbor:` offline bundles), friends-only restricted field encryption (`friend_tags` in presence), `poolRecordOutcome` + `poolPruneDead`, and Stage-5 DNS TXT emergency fallback.
  - **Crash hardening (`v0.4.0`/`v0.5.0`):** Fixed Android 16 startup crash (`CHANGE_WIFI_STATE` + isolated `runCatching` around radio startup hooks).

## 2. Known Caveats & User-Action Items
- **`ktlintCheck` advisory mode:** Runs with `ignoreFailures = true` in `app/build.gradle.kts` (formatting-only advisory); `detekt`, `lintDebug`, unit tests, and R8 remain strict.
- **Persistent release signing:** APKs fall back to debug signing until repository signing secrets are configured via `.github/workflows/generate-signing-keys.yml`.
- **Weekly `verify-instances.yml` PR creation:** GitHub repo default blocks `GITHUB_TOKEN` from creating PRs; toggle in *Settings → Actions → General → Workflow permissions* if automatic PRs are desired.
- **Non-fatal Cargo manifest warnings:** Minor `cargo::unused_dependencies` warnings remain (`whinechat-protocol` in `node-core`, `reqwest` in `transport`, `hex`/`whinechat-protocol` in `chat`) without failing compilation or `clippy -D warnings`.

## 3. Requires Physical Hardware (Always Marked Untested in CI)
- Two-phone end-to-end runtime verification across live Wi-Fi LAN TCP, mDNS, Bluetooth LE Mesh Presence + GATT bursts, CameraX static/animated QR scanning, STUN, public Nostr WSS relays, `ntfy`, MQTT TLS 8883, live Tor/I2P internet bootstrap, WebRTC across NATs, and UnifiedPush wake pings.
- Real idle battery drain & wakeup counts (Perfetto / Battery Historian) across OEM Android builds.
- Real BLE 1M PHY vs LE Coded PHY open-air and urban range.
- Real Wi-Fi Aware / Wi-Fi Direct peer discovery across different chipsets.
- Real USB-Serial / BLE LoRa (Meshtastic) radio operation.
- Real ultrasonic/FSK acoustic transfer across physical speaker/microphone hardware.
- TalkBack screen-reader usability pass and real NFC tap exchange on physical devices.

## 4. Physically Impossible or Intentionally Out of Scope
- Instant delivery with zero internet, zero nearby peers, and zero out-of-band invite.
- Bypassing OS background limits/task killers or full physical radio/network shutdowns without store-carry-forward delay.
- Hiding traffic existence from a global passive adversary correlating endpoints in real time.
- Guaranteeing message delivery when sender wipes pre-handoff or all mailboxes expire.
- Google Play Services / FCM / Google Nearby Connections (excluded by core principle).
- Container images, Windows, or macOS builds (excluded by deliverable scope).
- Embedded Go `yggdrasil-go` daemon (external Yggdrasil peer app probing shipped instead).
