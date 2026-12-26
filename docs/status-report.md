# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Release:** `v0.1.0` (CI-verified on `main` commit `7ba4e9c`). All builds, tests, simulations, lint gates, benchmarks, visual screenshot renders, and live instance probes run in GitHub Actions (zero heavy local builds).

## 1. Completed & Verified in CI
- **Green CI run:** [`WhineChat CI` run `51961536913`](https://github.com/ycftbwc/whinechat/actions/runs/51961536913) (`7ba4e9c`) — **4/4 jobs green**:
  - `security-and-secrets`: `python3 scripts/secret_scan.py` passed (0 matches).
  - `rust-core`: **36/36** workspace unit & integration tests passed + **7/7** `whinechat-sim --release` scenarios passed; `cargo clippy --workspace --all-targets -- -D warnings` passed; `python3 scripts/check_licenses.py` passed for all 10 workspace crates; Criterion microbenchmarks recorded (`aead_aes256gcm_4k` 16.527 µs, `aead_chacha20poly1305_4k` 17.497 µs, `blake3_16k` 2.2508 µs); CI-generated `Cargo.lock` committed.
  - `linux-node`: static musl binaries built via `cargo-zigbuild` (`x86_64` **3.5 MB**, `aarch64` **3.1 MB**, both well under 25 MB budget) and smoke-tested (`init`, `status`, `pair`) natively on `x86_64` and under `qemu-aarch64`.
  - `android-build`: OFL static fonts fetched (`scripts/fetch_fonts.sh`), `cargo-ndk` + `uniffi-bindgen` generated Kotlin bindings (`libwhinechat_ffi.so` arm64-v8a **0.59 MB / 20.00 MB**), `detekt`, `:data:testDebugUnitTest`, `:application:testDebugUnitTest` (19/19 incl. all 16 Roborazzi PNGs), `:application:lintDebug`, `:application:assembleDebug`, `:application:assembleRelease` (`application-release.apk` arm64-v8a **5.19 MB / 35.00 MB**), and `scripts/check_budgets.py` passed.
- **Visual Screenshot Audit:** All **16 Roborazzi PNGs** inspected across Light/Dark, RTL, 200% font scale, and 360dp small-screen layouts (`onboarding_light`, `onboarding_dark`, `me_light`, `me_dark_font200`, `chats_light`, `chats_rtl`, `chats_empty`, `conversation_light`, `network_light`, `network_dark`, `network_small_360`, `discover_graph_light`, `discover_list_dark`, `discover_empty`, `settings_light`, `settings_dark`). Font weight, graph scaling/halos, empty-state gating, header `FlowRow` wrapping, switch label padding, bubble padding, and slider label alignment fixes verified visually.
- **Live Public Instance Verification:** [`verify-instances.yml` run `51955568734`](https://github.com/ycftbwc/whinechat/actions/runs/51955568734) fetched and live-probed **145 public instances** across 10 transport types (`mainline_dht=6`, `stun=30`, `bt_tracker=20`, `nostr=30`, `libp2p=5`, `yggdrasil=25`, `mqtt=2`, `ntfy=6`, `tor_bridges=15`, `i2p_reseed=6`), merged into `core/data/instances.json`.
- **Architecture & Docs:** `ARCHITECTURE.md`, `DECISIONS.md` (ADR-001..014), `docs/design.md`, `docs/instances.md`, `docs/performance.md`, `docs/node-operator-guide.md`, `docs/safety-guide.md`, `docs/LICENSES.md`, F-Droid `fastlane/metadata/android/en-US/`.
- **Core Features Implemented:**
  - Android 5-module Constellation M3 app (`:model`, `:designsystem`, `:data`, `:network`, `:application`), 4-step onboarding, Discover (Barnes-Hut quadtree Canvas + accessible list view), Chats (Double Ratchet, sealed sender, epoch-rekeyed groups, mailbox cluster display), Me (multi-script tag engine), Network (tier/caps/health/escalation), Settings (TOTP 2FA, backup/recovery, offline QR pairing, local hotspot APK QR), passive sensors, BLE Mesh Presence adapter, mDNS LAN bridge, Wi-Fi Aware/Direct adapter, opt-in `MeshPlusForegroundService`.
  - Shared Rust core (`crypto`, `protocol`, `transport` incl. `libp2p 0.57.1` & 5-stage escalation ladder & codecs, `mesh`, `chat`, `node-core`, `sim`, `ffi`, `uniffi-bindgen`) + headless Linux node (`whinechat-node` CLI + hardened `systemd` unit + `install.sh` + `config.example.toml`).

## 2. Known Caveats & User-Action Items
- **`ktlintCheck` advisory mode:** Runs with `ignoreFailures = true` in `app/build.gradle.kts` (formatting-only advisory); `detekt`, `lintDebug`, unit tests, and R8 remain strict.
- **Persistent release signing:** APKs fall back to debug signing until the repository owner configures `KEY_BACKUP_PASSPHRASE`, runs `.github/workflows/generate-signing-keys.yml`, backs up the keys offline, and sets `SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD`.
- **Weekly `verify-instances.yml` PR creation:** GitHub repo default blocks `GITHUB_TOKEN` from creating PRs. Enable *Settings → Actions → General → Workflow permissions → Allow GitHub Actions to create and approve pull requests* so the weekly job opens PRs automatically (it already pushes the `bot/instances-*` branch and uploads artifacts).
- **Non-fatal Cargo manifest warnings:** `cargo::unused_dependencies` warnings remain in a few workspace `Cargo.toml` files without failing compilation or `clippy -D warnings`.

## 3. Requires Physical Hardware (Always Marked Untested in CI)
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
