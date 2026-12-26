# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Release:** `v0.3.0` (CI-verified on `main` commit `3b94e2f`). All builds, tests, simulations, lint gates, benchmarks, live daemon RPC checks, visual screenshot renders, and live instance probes run in GitHub Actions (zero heavy local builds).

## 1. Completed & Verified in CI
- **Green CI run (`v0.3.0`):** [`WhineChat CI` run `51973975970`](https://github.com/ycftbwc/whinechat/actions/runs/51973975970) (`3b94e2f`) — **4/4 jobs green**:
  - `security-and-secrets`: `python3 scripts/secret_scan.py` passed (0 matches).
  - `rust-core`: **49/49** workspace tests passed (42 unit/integration + 7 `whinechat-sim --release` scenarios), `cargo clippy --workspace --all-targets -- -D warnings` passed, `python3 scripts/check_licenses.py` passed, and both Criterion suites (`crypto_bench` and `erasure_bench`) completed cleanly — see [docs/performance.md](performance.md).
  - `linux-node`: static musl binaries built via `cargo-zigbuild` (`x86_64` **12 MB**, `aarch64` **11 MB**, under 25 MB budget) with `libp2p 0.57.1`, bundled SQLite WAL (`rusqlite 0.34.0`), `qrcode 0.14.1`, and embedded 145 instances. Verified live TCP daemon RPC (`ping`, `pair_verify`, `mailbox_put`, `mailbox_fetch`, `relay`), Unicode `Dense1x2` QR output, `status` showing `2 blobs`, and clean `SIGTERM` shutdown on BOTH native `x86_64` and `qemu-aarch64`.
  - `android-build`: OFL static fonts fetched, `cargo-ndk` + `uniffi-bindgen` generated Kotlin bindings (`libwhinechat_ffi.so` arm64-v8a **2.47 MB / 20.00 MB**), `detekt`, `:data`, `:network` (incl. `MeshBundlePool`, `DeviceLink`, `DohDnsResolver`, MQTT framing, Goertzel FSK round-trip, animated QR), `:application` tests + **18 Roborazzi PNGs**, `:application:lintDebug`, R8 release APK (`application-release.apk` arm64-v8a **8.49 MB / 35.00 MB**), and `scripts/check_budgets.py` passed.
- **Visual Screenshot Audit (`v0.3.0`):** All **18 Roborazzi PNGs** visually inspected (including new `app_lock_light.png` and `dedicated_node_light.png`), verifying crisp branding, notched gear Settings icon, bounded Discover graph, zero text overlaps (even at 200% font scale and 360dp width), clean RTL mirroring, all 9 live transport rows in Network, and zero "Write about yourself" or "Quick picks".
- **Live Public Instance Verification:** [`verify-instances.yml` run `51955568734`](https://github.com/ycftbwc/whinechat/actions/runs/51955568734) probed **145 public instances** across 10 types, bundled into both Android assets and the Linux node binary.
- **`v0.3.0` Zero-Stub Implementation Highlights:**
  - **Rust core & FFI (`core/`):** `DoubleRatchetSession::to_json`/`from_json`, `erasure_bench.rs`, `try_upnp_unmap`, `try_natpmp_map` (RFC 6886), concurrent `probe_stun_servers`, and signed-primitive UniFFI exports (`argon2id_hash_hex`, `ed25519_sign_hex`, `ed25519_verify_hex`, Double Ratchet session API, `classify_and_escalate`, `split_qr_frames`/`reassemble_qr_frames`, `encode_fsk_tones`, `verify_update_manifest_json`, `verify_instance_bundle_json`, `try_upnp_map_blocking`/`try_upnp_unmap_blocking`). Signed `i32`/`i64` types eliminate Kotlin unsigned inline-class bytecode name mangling in reflection.
  - **Headless Linux daemon (`node/src/main.rs`):** SQLite WAL `mailbox.db` with cap/rate enforcement and expiry purge, TCP newline-JSON listener (`ping`/`hello`/`pair_verify`/`mailbox_put`/`mailbox_fetch`/`relay`), `libp2p 0.57.1` overlay swarm (`dht_server_mode = true`), UPnP IGD -> NAT-PMP fallback + STUN probe, `runtime_status.json`, Unicode QR pairing, zero traffic-metadata logging.
  - **Android transports & radios (`app/network/`):** `BleGattMeshChannel`, real `BleScanReceiver` -> `BleMatchBus`, `MotionSensorWatcher` + `BatteryManager` -> Rust `compute_mesh_duty_cycle`, `WifiAwareDirectAdapter` wired, `WhineChatUnifiedPushService` + `UnifiedPushHelper` (`connector:3.3.6`), `DohDnsResolver` (RFC 8484 Quad9/Cloudflare), `NtfyMailboxTransport` (DoH + Tor SOCKS5 `127.0.0.1:9050`), `MqttCarrierTransport` (MQTT 3.1.1 QoS-0), `MeshBundlePool` (5 MB/day SCF pool), `AcousticFskModem` (`AudioTrack` + Goertzel `AudioRecord`), `OutboxRetryWorker` (`WorkManager` backoff + jitter), `DirectTcpTransport` node RPC + signed ACKs, `RustBackedEngine` full wiring, Argon2id password verifier + ratchet/paired-node/UnifiedPush persistence.
  - **Android UX & flows (`app/application/`):** `AppLockScreen` (`BiometricPrompt` + Argon2id + TOTP), `DedicatedNodeScreen` (pairing QR + battery exemption), `FragmentActivity` + `ACTION_NDEF_DISCOVERED`/`whinechat://` deep links, device-linking QR+PIN flow in Onboarding & Settings, `AnimatedQrCode` + multi-frame `WCQR` scanner reassembly, dynamic `MatchExplanation`, contact-request gating, group invite from peer detail, offline tools (`.wcbundle`, animated QR, acoustic FSK), avatar badge color cycle, Force transport pin (`Auto` / `Local only` / `Nostr` / `ntfy + DoH` / `Tor`), community blocklist export/import, opt-in local installed-app category suggestions, signed update/instance bundle verification UI, and UnifiedPush registration row.

## 2. Known Caveats & User-Action Items
- **`ktlintCheck` advisory mode:** Runs with `ignoreFailures = true` in `app/build.gradle.kts` (formatting-only advisory); `detekt`, `lintDebug`, unit tests, and R8 remain strict.
- **Persistent release signing:** APKs fall back to debug signing until repository signing secrets are configured via `.github/workflows/generate-signing-keys.yml`.
- **Weekly `verify-instances.yml` PR creation:** GitHub repo default blocks `GITHUB_TOKEN` from creating PRs; toggle in *Settings → Actions → General → Workflow permissions* if automatic PRs are desired.
- **Non-fatal Cargo manifest warnings:** `cargo::unused_dependencies` warnings remain in a few workspace `Cargo.toml` files without failing compilation or `clippy -D warnings`.

## 3. Requires Physical Hardware (Always Marked Untested in CI)
- Two-phone end-to-end runtime verification across live Wi-Fi LAN TCP, mDNS, Bluetooth LE Mesh Presence + GATT bursts, CameraX static/animated QR scanning, STUN, public Nostr WSS relays, `ntfy`, MQTT, Tor/Orbot SOCKS5 (`127.0.0.1:9050`), and UnifiedPush wake pings.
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
- Reticulum / cjdns / Veilid clients (documented in `ARCHITECTURE.md` Transport Catalog).
- Embedded `arti-client` Tor binary in default APK (external Tor/Orbot SOCKS5 bridge transport shipped to respect APK size budgets).
- `openmls` full RFC 9420 TreeKEM (audited-primitive Double Ratchet + epoch-rekeyed group Sender-Key shipped instead, see ADR-006).
