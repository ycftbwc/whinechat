# Performance, Efficiency & Resource Budgets

> Status: **v0.7.0 CI-verified** on commit `734b124` ([`WhineChat CI` run `52097684378`](https://github.com/ycftbwc/whinechat/actions/runs/52097684378), `ubuntu-latest` x86_64 runner). Physical two-phone transport interoperability and battery drain remain marked **untested** until real-device field tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Measured (`v0.7.0` CI Run `52097684378`) | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35.00 MB | **28.21 MB** (`application-release.apk`, incl. real UniFFI Kotlin bindings verified inside `classes.dex` by `scripts/verify_apk.py`) | PASS |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 26.00 MB | **21.94 MB** (stripped via NDK `llvm-strip --strip-all` *after* `uniffi-bindgen` so `.symtab` generates full 129 KB Kotlin bindings) | PASS |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25.00 MB | **13 MB** (`x86_64`), **12 MB** (`aarch64`) incl. `wtransport 0.7.2` HTTP/3 + `libp2p 0.57.1` + bundled SQLite WAL (`rusqlite 0.38.0`) + QR | PASS |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Verified `<= 6/hr` in `whinechat-mesh` & `whinechat-sim` | PASS (sim; real HW untested) |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Verified `<= 1.5%/day` in duty-cycle model | PASS (model; real HW untested) |
| Helper daily background data (non-user messages) | Customizable (`0` = unlimited) | Presets (`5 MB`–`5 GB` + `Unlimited`) + custom numeric MB input in Settings & node | PASS (unit; real HW untested) |
| Android 14 Emulator launch RAM + self-test | <= 160 MB PSS; 12/12 PASS | **142.1 MB PSS** (`145,495 KB` PSS / `260,040 KB` RSS / `0 KB` Swap); **1,652 ms** cold start; **`WHINECHAT_SELFTEST_PASS (12/12 checks)`**, **`core=0.7.0 native=true hwAes=true`**, **0 crashes** after 12 s stability window | PASS |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | Passed in `whinechat-sim --release` (10/10 scenarios) | PASS |
| Crypto microbenchmarks (`ubuntu-latest` x86_64) | HW >= SW correctness; timings logged | `aead_aes256gcm_4k`: **20.376 µs** (`[20.338, 20.467]`); `aead_chacha20poly1305_4k`: **20.742 µs** (`[20.732, 20.758]`); `blake3_16k`: **2.7683 µs** (`[2.7655, 2.7718]`); `sha256_16k`: **17.203 µs** (`[17.194, 17.211]`) | PASS |
| Erasure microbenchmarks (`ubuntu-latest` x86_64) | SIMD RS(3+2) vs scalar XOR(3+1) on 16 KiB | `rs_simd_encode_3_2_16k`: **10.308 µs** (`[10.289, 10.342]`); `rs_simd_decode_2lost_16k`: **654.12 µs** (`[644.50, 680.86]`); `scalar_xor_encode_3_1_16k`: **7.6993 µs** (`[7.6433, 7.7595]`); `scalar_xor_recover_1lost_16k`: **5.5556 µs** (`[5.4794, 5.6492]`) | PASS |

> Note: Size progression across releases (`arm64-v8a` release APK / `libwhinechat_ffi.so` / Linux node): `v0.1.0` `5.19 MB` / `0.59 MB` / `~3 MB`; `v0.2.0` `6.14 MB` / `0.77 MB` / `3.5 MB (x86_64), 3.1 MB (aarch64)`; `v0.3.0` `8.49 MB` / `2.47 MB` / `12 MB (x86_64), 11 MB (aarch64)`; `v0.5.0` `27.39 MB` / `21.33 MB` / `13 MB (x86_64), 11 MB (aarch64)`; `v0.6.0` `28.20 MB` / `21.94 MB` / `13 MB (x86_64), 12 MB (aarch64)`; `v0.7.0` `28.21 MB` / `21.94 MB` / `13 MB (x86_64), 12 MB (aarch64)` (now with non-destructive Nostr relay pool & reconnect-storm fix, "Data we read" persistence/masking, dual-stack IPv4+IPv6 BEP-14 LSD + BEP-11 PEX, and 38 live-verified UDP/HTTPS/HTTP/WSS BitTorrent trackers inside 163 bundled instances).

## 2. Fast-Iteration CI Architecture (`v0.6.0`)

- **Path filtering (`changes` job):** docs-only edits skip all builds (~10 s total); Kotlin/UI-only edits skip `rust-core` & `linux-node`; Criterion benches run only on crypto/bench/Cargo changes (or PR / manual dispatch).
- **Per-job `rust-cache` + `cache-on-failure: true`:** prevents losing 7-minute `x86_64` Android compiles on retry.
- **Prebuilt `.so` + UniFFI `actions/cache@v4`:** keyed by `hashFiles('Cargo.toml', 'Cargo.lock', 'core/**')`, letting Kotlin-only edits skip `cargo ndk` + `uniffi-bindgen` completely.
- **Parallel 3-stage `Release` workflow:** fans out `build-android-ffi` (3 ABIs) and `build-linux-node` (2 static musl targets) concurrently using `taiki-e/install-action@v2`.

## 3. Hardware Acceleration Matrix

| Operation | Hardware Path (Runtime-Detected) | Software Fallback | Correctness Check |
|---|---|---|---|
| AEAD Encryption | `AES-256-GCM` (AES-NI / ARMv8 AES) | `ChaCha20-Poly1305` | Round-trip + cross-mode test |
| Hashing & PoW | `BLAKE3` (AVX2 / NEON) | Portable scalar BLAKE3 | Identical digest vectors |
| Erasure Coding | `reed-solomon-simd` (AVX2 / NEON) | Scalar GF fallback | Shard reconstruction equality |
| Key Wrapping | Android Keystore / StrongBox | Argon2id encrypted file | Encrypt/decrypt/unlock test |
| Graph Rendering | GPU Compose `Canvas` | Software Canvas (Robolectric) | Roborazzi visual suite |
| BLE Discovery | Controller HW `ScanFilter` + batching + Coded PHY | 1M PHY + sparse timer fallback | Capability probe test |
| GPU/NPU Crypto | **Intentionally NOT used** | N/A | Documented in ADR-011 |

## 4. Untested Items (Requires Physical Hardware)

- Real idle battery drain (Perfetto / Battery Historian) across Xiaomi, Samsung, Pixel, OnePlus.
- Real BLE open-air vs urban range on LE Coded PHY vs 1M PHY.
- Real Wi-Fi Aware / Wi-Fi Direct transfer throughput and power draw.
- Real USB LoRa (Meshtastic) serial/BLE latency and range.
- Real ultrasonic/FSK acoustic transfer reliability across rooms/devices.
