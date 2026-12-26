# Performance, Efficiency & Resource Budgets

> Status: M0 target budgets (unmeasured). Empirical numbers will be recorded after Phase F CI benchmarks, simulations, and emulator tests run. Physical radio battery/range numbers remain marked **untested** until real-device tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Enforcement | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35 MB | CI hard gate | Pending Phase F |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 20 MB | CI hard gate | Pending Phase F |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25 MB | CI hard gate | Pending Phase F |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Sim + budget gate | Pending Phase F |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Sim + device model | Pending Phase F (real HW untested) |
| Helper daily background data (non-user messages) | <= 5 MB / day | Hard runtime cap + sim | Pending Phase F |
| Idle RAM (Android app / Linux node) | <= 120 MB / <= 64 MB | Budget check | Pending Phase F |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | `whinechat-sim` gate | Pending Phase F |
| Hardware-accelerated vs software crypto/BLAKE3/RS | HW >= SW correctness; speedup logged | Criterion bench | Pending Phase F |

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
