# Performance, Efficiency & Resource Budgets

> Status: **v0.2.0 CI-verified** on commit `3d13a3d` ([`WhineChat CI` run `51969022203`](https://github.com/ycftbwc/whinechat/actions/runs/51969022203), `ubuntu-latest` x86_64 runner). Physical radio battery, RAM, and two-phone transport interoperability remain marked **untested** until real-device tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Measured (`v0.2.0` CI Run `51969022203`) | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35.00 MB | **6.14 MB** (`application-release.apk`, incl. OkHttp 5.5.1 + CameraX 1.7.0 + 145 instances) | PASS |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 20.00 MB | **0.77 MB** (incl. `k256` BIP-340 Schnorr) | PASS |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25.00 MB | **3.5 MB** (`x86_64`), **3.1 MB** (`aarch64`) | PASS |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Verified `<= 6/hr` in `whinechat-mesh` & `whinechat-sim` | PASS (sim; real HW untested) |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Verified `<= 1.5%/day` in duty-cycle model | PASS (model; real HW untested) |
| Helper daily background data (non-user messages) | <= 5 MB / day | Hard runtime cap in `HelperCaps` + sim | PASS (sim; real HW untested) |
| Idle RAM (Android app / Linux node) | <= 120 MB / <= 64 MB | Not yet profiled on physical hardware | Untested on real hardware |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | Passed in `whinechat-sim --release` (`sim_dense_mesh_storm_suppression_meets_budget`) | PASS |
| Crypto microbenchmarks (`ubuntu-latest` x86_64) | HW >= SW correctness; timings logged | `aead_aes256gcm_4k`: **15.564 µs** (`[15.384 µs, 15.773 µs]`); `blake3_16k`: **2.1490 µs** (`[2.1255 µs, 2.1784 µs]`); `aead_chacha20poly1305_4k`: **17.497 µs** (`51961536913`) | PASS |

> Note: On the prior `v0.1.0` run `51961536913` (`7ba4e9c`), `application-release.apk` was `5.19 MB` and `libwhinechat_ffi.so` was `0.59 MB`. Adding OkHttp 5.5.1 WebSockets, CameraX 1.7.0 QR scanning, `k256` BIP-340 Nostr signing, and 145 bundled instances added only `+0.95 MB` to the arm64 release APK and `+0.18 MB` to the native library.

## 2. Hardware Acceleration Matrix

| Operation | Hardware Path (Runtime-Detected) | Software Fallback | Correctness Check |
|---|---|---|---|
| AEAD Encryption | `AES-256-GCM` (AES-NI / ARMv8 AES) | `ChaCha20-Poly1305` | Round-trip + cross-mode test |
| Hashing & PoW | `BLAKE3` (AVX2 / NEON) | Portable scalar BLAKE3 | Identical digest vectors |
| Erasure Coding | `reed-solomon-simd` (AVX2 / NEON) | Scalar GF fallback | Shard reconstruction equality |
| Key Wrapping | Android Keystore / StrongBox | Argon2id encrypted file | Encrypt/decrypt/unlock test |
| Graph Rendering | GPU Compose `Canvas` | Software Canvas (Robolectric) | Roborazzi visual suite |
| BLE Discovery | Controller HW `ScanFilter` + batching + Coded PHY | 1M PHY + sparse timer fallback | Capability probe test |
| GPU/NPU Crypto | **Intentionally NOT used** | N/A | Documented in ADR-011 |

## 3. Untested Items (Requires Physical Hardware)

- Real idle battery drain (Perfetto / Battery Historian) across Xiaomi, Samsung, Pixel, OnePlus.
- Real BLE open-air vs urban range on LE Coded PHY vs 1M PHY.
- Real Wi-Fi Aware / Wi-Fi Direct transfer throughput and power draw.
- Real USB LoRa (Meshtastic) serial/BLE latency and range.
- Real ultrasonic/FSK acoustic transfer reliability across rooms/devices.
