# Dependency License Inventory

> Verified automatically in CI via `scripts/check_licenses.py` once `Cargo.lock` and Gradle dependency graphs resolve in Phase F.

## Android App (`/app`, FOSS Allowlist)

| Dependency | Version | License |
|---|---|---|
| AndroidX Core / Lifecycle / Activity / Navigation / Work / Biometric / DataStore / CameraX | Pinned in `libs.versions.toml` | Apache-2.0 |
| Jetpack Compose BOM / Material 3 | `2026.12.00` / `1.5.0` | Apache-2.0 |
| Room | `2.8.5` | Apache-2.0 |
| SQLCipher for Android (`net.zetetic:sqlcipher-android`) | `4.22.0` | BSD-3-Clause (Community Edition) |
| Koin | `4.2.2` | Apache-2.0 |
| Kotlinx Coroutines / Serialization | `1.11.0` / `1.13.0` | Apache-2.0 |
| JNA (`net.java.dev.jna:jna`) | `5.19.1` | Apache-2.0 OR LGPL-2.1-or-later |
| ZXing Core (`com.google.zxing:core`) | `3.6.0` | Apache-2.0 |
| UnifiedPush Connector | `3.3.6` | Apache-2.0 |
| OkHttp (`com.squareup.okhttp3:okhttp`) | `5.5.1` | Apache-2.0 |
| CameraX (`androidx.camera:camera-*`) | `1.7.0` | Apache-2.0 |
| Bricolage Grotesque & Source Sans 3 (bundled fonts) | google/fonts main | OFL-1.1 |
| JUnit / Turbine / Roborazzi / Robolectric (test only) | `4.13.2` / `1.2.1` / `1.79.0` / `4.18.1` | EPL-1.0 / Apache-2.0 / MIT |

## Shared Rust Core & Linux Node (`/core`, `/node`)

| Crate | Version | License |
|---|---|---|
| `uniffi` | `0.29.5` | MPL-2.0 |
| `libp2p` | `0.57.1` | MIT |
| `tokio` | `1.55.0` | MIT |
| `ed25519-dalek` / `x25519-dalek` | `2.2.0` / `2.0.1` | BSD-3-Clause |
| `aes-gcm` / `chacha20poly1305` | `0.10.3` / `0.10.1` | Apache-2.0 OR MIT |
| `blake3` | `1.8.9` | CC0-1.0 OR Apache-2.0 OR Apache-2.0 WITH LLVM-exception |
| `argon2` / `hkdf` / `hmac` / `sha2` | `0.5.3` / `0.12.4` / `0.12.1` / `0.10.9` | MIT OR Apache-2.0 |
| `zeroize` / `subtle` / `cpufeatures` / `rand` | `1.9.2` / `2.6.1` / `0.2.17` / `0.8.5` | Apache-2.0 OR MIT / BSD-3-Clause |
| `totp-rs` / `bip39` | `5.7.2` / `2.2.2` | MIT / CC0-1.0 |
| `serde` / `serde_json` / `ciborium` / `toml` | `1.0.230` / `1.0.157` / `0.2.2` / `0.8.22` | MIT OR Apache-2.0 / Apache-2.0 |
| `zstd` | `0.14.6` | BSD-3-Clause |
| `reed-solomon-simd` | `3.1.0` | MIT AND BSD-3-Clause |
| `negentropy` | `0.5.3` | MIT |
| `geohash` | `0.13.2` | MIT OR Apache-2.0 |
| `rustls` / `tokio-rustls` / `webpki-roots` | `0.23.49` / `0.26.6` / `1.0.12` | Apache-2.0 OR ISC OR MIT |
| `mdns-sd` / `igd-next` | `0.23.1` / `0.18.0` | Apache-2.0 OR MIT / MIT |
| `rusqlite` | `0.38.0` | MIT |
| `openmls` / `openmls_rust_crypto` / `openmls_basic_credential` / `tls_codec` | `0.10.0` / `0.7.0` / `0.7.0` / `0.5` | MIT |
| `arti-client` / `tor-rtcompat` (embedded Tor) | `0.49.0` | MIT OR Apache-2.0 |
| `str0m` (embedded WebRTC, `rust-crypto`) | `0.26.0` | MIT OR Apache-2.0 |
| `wtransport` (WebTransport HTTP/3, `ring`) | `0.7.2` | MIT OR Apache-2.0 |
| `emissary-core` (embedded I2P) | `0.4.0` | MIT |
| `tokio-util` / `flate2` | `0.7` / `1.1` | MIT / MIT OR Apache-2.0 |
| `k256` / `base32` / `qrcode` | `0.13.4` / `0.5.1` / `0.14.1` | Apache-2.0 OR MIT / MIT OR Apache-2.0 / MIT OR Apache-2.0 |
| `clap` / `tracing` / `thiserror` / `anyhow` | `4.6.10` / `0.1.45` / `2.0.24` / `1.0.105` | MIT OR Apache-2.0 |
| `criterion` (bench only) | `0.5.1` | Apache-2.0 OR MIT |
