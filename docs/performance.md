# Performance, Efficiency & Resource Budgets

> Status: **v0.3.0 CI-verified** on commit `3b94e2f` ([`WhineChat CI` run `51973975970`](https://github.com/ycftbwc/whinechat/actions/runs/51973975970), `ubuntu-latest` x86_64 runner). Physical radio battery, RAM, and two-phone transport interoperability remain marked **untested** until real-device tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Measured (`v0.3.0` CI Run `51973975970`) | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35.00 MB | **8.49 MB** (`application-release.apk`, incl. full Rust FFI + UnifiedPush + Biometric + OkHttp + CameraX) | PASS |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 20.00 MB | **2.47 MB** (incl. Argon2id, Ed25519, Double Ratchet, Escalation, QR/FSK, UPnP, `k256` BIP-340) | PASS |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25.00 MB | **12 MB** (`x86_64`), **11 MB** (`aarch64`) incl. `libp2p 0.57.1` + bundled SQLite WAL + QR | PASS |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Verified `<= 6/hr` in `whinechat-mesh` & `whinechat-sim` | PASS (sim; real HW untested) |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Verified `<= 1.5%/day` in duty-cycle model | PASS (model; real HW untested) |
| Helper daily background data (non-user messages) | <= 5 MB / day | Hard runtime cap in `HelperCaps` + `MeshBundlePool` | PASS (sim/unit; real HW untested) |
| Idle RAM (Android app / Linux node) | <= 120 MB / <= 64 MB | Not yet profiled on physical hardware | Untested on real hardware |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | Passed in `whinechat-sim --release` (`sim_dense_mesh_storm_suppression_meets_budget`) | PASS |
| Crypto microbenchmarks (`ubuntu-latest` x86_64) | HW >= SW correctness; timings logged | `aead_aes256gcm_4k`: **17.012 µs** (`[16.995, 17.034]`); `aead_chacha20poly1305_4k`: **17.596 µs** (`[17.583, 17.611]`); `blake3_16k`: **2.2641 µs** (`[2.2624, 2.2661]`) | PASS |
| Erasure microbenchmarks (`ubuntu-latest` x86_64) | SIMD RS(3+2) vs scalar XOR(3+1) on 16 KiB | `rs_simd_encode_3_2_16k`: **9.6330 µs** (`[9.6184, 9.6515]`); `rs_simd_decode_2lost_16k`: **512.07 µs** (`[511.39, 512.96]`); `scalar_xor_encode_3_1_16k`: **6.1901 µs** (`[6.1860, 6.1942]`); `scalar_xor_recover_1lost_16k`: **4.6648 µs** (`[4.6609, 4.6700]`) | PASS |

> Note: Size progression across releases (`arm64-v8a` release APK / `libwhinechat_ffi.so` / Linux node): `v0.1.0` `5.19 MB` / `0.59 MB` / `~3 MB`; `v0.2.0` `6.14 MB` / `0.77 MB` / `3.5 MB (x86_64), 3.1 MB (aarch64)`; `v0.3.0` `8.49 MB` / `2.47 MB` / `12 MB (x86_64), 11 MB (aarch64)` (now including real `libp2p`, bundled SQLite WAL, `qrcode`, `tokio`+`igd-next`, full FFI crypto/ratchet/escalation/OOB). All artifacts remain well below half of their CI budget gates.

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
