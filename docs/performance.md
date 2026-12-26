# Performance, Efficiency & Resource Budgets

> Status: **v0.5.0 CI-verified** on commit `a1807e6` ([`WhineChat CI` run `51988749955`](https://github.com/ycftbwc/whinechat/actions/runs/51988749955), `ubuntu-latest` x86_64 runner). Physical two-phone transport interoperability and battery drain remain marked **untested** until real-device field tests occur.

## 1. CI-Enforced Resource Budgets (`scripts/check_budgets.py`)

| Metric | Budget Target | Measured (`v0.5.0` CI Run `51988749955`) | Status |
|---|---|---|---|
| Android APK (arm64-v8a release, R8 + shrink) | <= 35.00 MB | **27.39 MB** (`application-release.apk`, incl. `openmls`, `libp2p`, `arti-client` Tor, `emissary-core` I2P, `str0m` WebRTC, `wtransport` HTTP/3, Reticulum, LoRa Meshtastic, SQLCipher, Compose) | PASS |
| Native library (`libwhinechat_ffi.so` arm64, stripped) | <= 26.00 MB | **21.33 MB** (raised from 20 MB -> 26 MB in `v0.5.0` to embed all pure-Rust overlays & privacy routers) | PASS |
| Linux node binary (`whinechat-node`, stripped musl) | <= 25.00 MB | **13 MB** (`x86_64`), **11 MB** (`aarch64`) incl. `wtransport 0.7.2` HTTP/3 + `libp2p 0.57.1` + bundled SQLite WAL (`rusqlite 0.38.0`) + QR | PASS |
| Helper Mesh Presence idle CPU wakeups | <= 6 / hour | Verified `<= 6/hr` in `whinechat-mesh` & `whinechat-sim` | PASS (sim; real HW untested) |
| Helper Mesh Presence daily battery estimate | <= 1.5% / day idle | Verified `<= 1.5%/day` in duty-cycle model | PASS (model; real HW untested) |
| Helper daily background data (non-user messages) | <= 5 MB / day | Hard runtime cap in `HelperCaps` + `MeshBundlePool` | PASS (sim/unit; real HW untested) |
| Android 14 Emulator launch RAM (cold start) | <= 160 MB PSS | **118.3 MB PSS** (`121,165 KB` PSS / `235,968 KB` RSS; **0 crashes after 12s**) | PASS |
| Redmi Android 16 live device (`25062RN2DY`, `v0.5.0`) | 0 crashes >= 20s; cold start & RAM logged | **0 crashes after 20+ s** (PID alive, empty crash buffer); **1,039 ms** cold start (`WaitTime: 1044 ms`); **84.9 MB PSS** (`86,977 KB` PSS / `244,536 KB` RSS / `390 KB` SwapPss) | PASS (live device) |
| Dense mesh broadcast-storm suppression (30 peers) | >= 60% duplicates suppressed | Passed in `whinechat-sim --release` (10/10 scenarios) | PASS |
| Crypto microbenchmarks (`ubuntu-latest` x86_64) | HW >= SW correctness; timings logged | `aead_aes256gcm_4k`: **16.189 µs** (`[16.147, 16.256]`); `aead_chacha20poly1305_4k`: **17.566 µs** (`[17.511, 17.655]`); `blake3_16k`: **2.2428 µs** (`[2.2417, 2.2440]`); `sha256_16k`: **14.383 µs** (`[14.379, 14.388]`) | PASS |
| Erasure microbenchmarks (`ubuntu-latest` x86_64) | SIMD RS(3+2) vs scalar XOR(3+1) on 16 KiB | `rs_simd_encode_3_2_16k`: **10.298 µs** (`[10.286, 10.312]`); `rs_simd_decode_2lost_16k`: **523.88 µs** (`[522.88, 524.88]`); `scalar_xor_encode_3_1_16k`: **6.1635 µs** (`[6.1550, 6.1746]`); `scalar_xor_recover_1lost_16k`: **4.6324 µs** (`[4.6283, 4.6379]`) | PASS |

> Note: Size progression across releases (`arm64-v8a` release APK / `libwhinechat_ffi.so` / Linux node): `v0.1.0` `5.19 MB` / `0.59 MB` / `~3 MB`; `v0.2.0` `6.14 MB` / `0.77 MB` / `3.5 MB (x86_64), 3.1 MB (aarch64)`; `v0.3.0` `8.49 MB` / `2.47 MB` / `12 MB (x86_64), 11 MB (aarch64)`; `v0.5.0` `27.39 MB` / `21.33 MB` / `13 MB (x86_64), 11 MB (aarch64)` (now embedding pure-Rust `openmls 0.10.0`, `libp2p 0.57.1`, `arti-client 0.49.0` Tor, `emissary-core 0.4.0` I2P, `str0m 0.26.0` WebRTC, `wtransport 0.7.2` HTTP/3, and Reticulum).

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
