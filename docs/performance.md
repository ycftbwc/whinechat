# Performance, Efficiency & Resource Budgets

> Status: **v0.1.0 CI-verified** on commit `7ba4e9c` ([`WhineChat CI` run `51961536913`](https://github.com/ycftbwc/whinechat/actions/runs/51961536913), `ubuntu-latest` x86_64 runner). Physical radio battery, RAM, and range numbers remain marked **untested** until real-device tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Measured (CI Run `51961536913`) | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35.00 MB | **5.19 MB** (`application-release.apk`) | PASS |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 20.00 MB | **0.59 MB** | PASS |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25.00 MB | **3.5 MB** (`x86_64`), **3.1 MB** (`aarch64`) | PASS |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Verified `<= 6/hr` in `whinechat-mesh` & `whinechat-sim` | PASS (sim; real HW untested) |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Verified `<= 1.5%/day` in duty-cycle model | PASS (model; real HW untested) |
| Helper daily background data (non-user messages) | <= 5 MB / day | Hard runtime cap in `HelperCaps` + sim | PASS (sim; real HW untested) |
| Idle RAM (Android app / Linux node) | <= 120 MB / <= 64 MB | Not yet profiled on physical hardware | Untested on real hardware |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | Passed in `whinechat-sim --release` (`sim_dense_mesh_storm_suppression_meets_budget`) | PASS |
| Crypto microbenchmarks (`ubuntu-latest` x86_64) | HW >= SW correctness; timings logged | `aead_aes256gcm_4k`: **16.527 µs** (`[16.509 µs, 16.548 µs]`); `aead_chacha20poly1305_4k`: **17.497 µs** (`[17.488 µs, 17.509 µs]`); `blake3_16k`: **2.2508 µs** (`[2.2481 µs, 2.2554 µs]`) | PASS |

> Note: On the prior run `51960784511` (`967e1e9`), the same Criterion benchmarks measured `aead_aes256gcm_4k` = `15.776 µs`, `aead_chacha20poly1305_4k` = `17.330 µs`, and `blake3_16k` = `1.9369 µs` (typical shared-runner jitter). Both runs confirm runtime-dispatched AES-256-GCM outperforms software ChaCha20-Poly1305 on AES-NI hardware while passing cross-path round-trip tests.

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
