# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Release:** `v0.2.0` (CI-verified on `main` commit `3d13a3d`). All builds, tests, simulations, lint gates, benchmarks, visual screenshot renders, and live instance probes run in GitHub Actions (zero heavy local builds).

## 1. Completed & Verified in CI
- **Green CI run (`v0.2.0`):** [`WhineChat CI` run `51969022203`](https://github.com/ycftbwc/whinechat/actions/runs/51969022203) (`3d13a3d`) — **4/4 jobs green**:
  - `security-and-secrets`: `python3 scripts/secret_scan.py` passed (0 matches).
  - `rust-core`: **39/39** workspace unit & integration tests (incl. 3 new `whinechat-ffi` tests for `k256` BIP-340 Schnorr NIP-01 signing, X25519+AEAD box round-trip, and TOTP Base32 secret generation) + **7/7** `whinechat-sim --release` scenarios passed; `cargo clippy --workspace --all-targets -- -D warnings` passed; `python3 scripts/check_licenses.py` passed for all 10 workspace crates; Criterion microbenchmarks recorded (`aead_aes256gcm_4k` 15.564 µs, `blake3_16k` 2.1490 µs).
  - `linux-node`: static musl binaries built via `cargo-zigbuild` (`x86_64` **3.5 MB**, `aarch64` **3.1 MB**, both well under 25 MB budget) and smoke-tested (`init`, `status`, `pair`) natively on `x86_64` and under `qemu-aarch64`.
  - `android-build`: OFL static fonts fetched, `cargo-ndk` + `uniffi-bindgen` generated Kotlin bindings (`libwhinechat_ffi.so` arm64-v8a **0.77 MB / 20.00 MB**), `detekt`, `:data`, `:network`, and `:application` unit tests (incl. 5 new `NetworkCoreTests` and all 16 Roborazzi PNGs), `:application:lintDebug`, R8 release APK (`application-release.apk` arm64-v8a **6.14 MB / 35.00 MB**), and `scripts/check_budgets.py` passed.
- **Visual Screenshot Audit (`v0.2.0`):** All **16 Roborazzi PNGs** visually inspected after the UX overhaul (adaptive/monochrome constellation logo, notched gear Settings icon, bounded/clipped Discover graph card with `Graph | List` toggle, always-visible `New chat` & `New / Join group` buttons in Chats, removed "Write about yourself" & "Quick picks" in Me, visible `Active connections` card in Network, TOTP QR & masked password in Settings).
- **Live Public Instance Verification:** [`verify-instances.yml` run `51955568734`](https://github.com/ycftbwc/whinechat/actions/runs/51955568734) fetched and live-probed **145 public instances** across 10 transport types (`mainline_dht=6`, `stun=30`, `bt_tracker=20`, `nostr=30`, `libp2p=5`, `yggdrasil=25`, `mqtt=2`, `ntfy=6`, `tor_bridges=15`, `i2p_reseed=6`), bundled directly into `app/network/src/main/assets/instances.json` and seeded into Room on first launch.
- **`v0.2.0` Key Fixes & Real Android Transports:**
  - Adaptive + monochrome speech-bubble constellation launcher icon & in-app `ConstellationLogo`.
  - Proper cogwheel gear Settings icon, 3-node constellation Discover icon, and crisp `QrScan`/`Copy`/`NewChat`/`ResetCenter` icons.
  - Proper Android system `BackHandler` + tab back stack across Onboarding, QR scanner, Settings, Conversation, and tabs.
  - Streamlined 3-step onboarding with upfront runtime permission request (`BLUETOOTH_SCAN/ADVERTISE/CONNECT`, `NEARBY_WIFI_DEVICES`, `POST_NOTIFICATIONS`, `CAMERA`, plus `ACCESS_FINE_LOCATION` on Android 11-) and zero prebaked quick picks.
  - Real `DirectTcpTransport` LAN listener, upgraded `MdnsLanBridge` (`MulticastLock`, API 34+ `registerServiceInfoCallback`, serialized legacy resolve), permission-aware `BleMeshPresenceAdapter` (foreground scan + advertising), `StunReachabilityProber` (parallel RFC 5389 UDP), `NostrRelayTransport` (persistent OkHttp 5.5.1 TLS WebSockets with real Rust `k256` BIP-340 Schnorr signing & failover), `PublicBootstrapProber` (UDP DHT BEP-5 + `ntfy` HEAD), real per-device TOTP QR/verification, and real ephemeral `LocalApkHttpServer` for local Wi-Fi APK QR sharing.

## 2. Known Caveats & User-Action Items
- **`ktlintCheck` advisory mode:** Runs with `ignoreFailures = true` in `app/build.gradle.kts` (formatting-only advisory); `detekt`, `lintDebug`, unit tests, and R8 remain strict.
- **Persistent release signing:** APKs fall back to debug signing until the repository owner configures `KEY_BACKUP_PASSPHRASE`, runs `.github/workflows/generate-signing-keys.yml`, backs up the keys offline, and sets `SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD`.
- **Weekly `verify-instances.yml` PR creation:** GitHub repo default blocks `GITHUB_TOKEN` from creating PRs. Enable *Settings → Actions → General → Workflow permissions → Allow GitHub Actions to create and approve pull requests* so the weekly job opens PRs automatically (it already pushes the `bot/instances-*` branch and uploads artifacts).
- **Non-fatal Cargo manifest warnings:** `cargo::unused_dependencies` warnings remain in a few workspace `Cargo.toml` files without failing compilation or `clippy -D warnings`.

## 3. Requires Physical Hardware (Always Marked Untested in CI)
- Two-phone end-to-end runtime verification across live Wi-Fi LAN TCP, mDNS, Bluetooth Mesh Presence, CameraX QR scanning, STUN, and public Nostr WSS relays.
- Real idle battery drain & wakeup counts (Perfetto / Battery Historian) across OEM Android builds.
- Real BLE 1M PHY vs LE Coded PHY open-air and urban range.
- Real Wi-Fi Aware / Wi-Fi Direct peer discovery across different chipsets.
- Real USB-Serial / BLE LoRa (Meshtastic) radio operation.
- Real ultrasonic/FSK acoustic transfer.
- TalkBack screen-reader usability pass on physical device.

## 4. Physically Impossible or Intentionally Out of Scope
- Instant delivery with zero internet, zero nearby peers, and zero out-of-band invite.
- Bypassing OS background limits/task killers or full physical radio/network shutdowns without store-carry-forward delay.
- Hiding traffic existence from a global passive adversary correlating endpoints in real time.
- Guaranteeing message delivery when sender wipes pre-handoff or all mailboxes expire.
- Google Play Services / FCM / Google Nearby Connections (excluded by core principle).
- Container images, Windows, or macOS builds (excluded by deliverable scope).
- Reticulum / cjdns / Veilid clients in v0.1 (documented in `ARCHITECTURE.md` Transport Catalog).
- Embedded `arti-client` Tor binary in default APK (optional feature; external Tor/Orbot/SOCKS5 bridge transport shipped by default to respect APK size budgets).
- `openmls` full RFC 9420 TreeKEM in v0.1 (MSRV/size tradeoff; audited-primitive Double Ratchet + epoch-rekeyed group Sender-Key shipped instead, see ADR-006).
