# Architectural Decision Log (DECISIONS.md)

Every non-trivial technical choice is recorded here with context, rationale, and honest tradeoffs.

## ADR-001: Shared Rust core via UniFFI 0.29.5
- **Context:** Both the Android app and the headless Linux node (`x86_64` and `aarch64`) must implement the exact same wire format, cryptography, CRDTs, transports, mesh forwarding, and mailbox logic.
- **Decision:** Put the protocol core in a Cargo workspace (`/core`) and expose it to Android via UniFFI `0.29.5` (proc-macro library mode) + JNA `5.19.1`. Build the Linux node binary (`/node`) directly against the same crates.
- **Tradeoff:** Adds cross-compilation complexity (`cargo-ndk` + musl toolchains in CI), mitigated by splitting CI jobs and using pure-Rust TLS (`rustls` + `ring`) with zero OpenSSL C dependency.

## ADR-002: Pure-Rust TLS (`rustls` + `ring`) everywhere
- **Context:** OpenSSL frequently breaks static `aarch64-unknown-linux-musl` and Android NDK builds.
- **Decision:** Standardize on `rustls 0.23.49` with `ring` and `webpki-roots` across `reqwest`, `tokio-tungstenite`, `tokio-rustls`, and `libp2p`.
- **Tradeoff:** Uses `ring` assembly (fast hardware AES/PMULL/SHA) and keeps binaries self-contained with predictable cross-compilation.

## ADR-003: Koin 4.2.2 instead of Hilt on AGP 9.5.3
- **Context:** AGP 9.5.3 enables built-in Kotlin and breaks older Hilt Gradle transform plugins.
- **Decision:** Use Koin `4.2.2` (`koin-core`, `koin-android`, `koin-androidx-compose`), pure Kotlin DSL, zero annotation-processor overhead.
- **Tradeoff:** Runtime graph resolution instead of compile-time codegen; verified with a lightweight unit check of DI module wiring.

## ADR-004: Constellation M3 Theme without Dynamic Color
- **Context:** Product requires a calm, recognizable "Constellation" visual identity (exact hex tokens in light and dark, gold shared-interest highlights, Bricolage Grotesque + Source Sans 3).
- **Decision:** Disable Material You dynamic color. Use exact color tokens in `:designsystem` with explicit `LocalContentColor` and `on*` colors on every custom surface to prevent dark-mode contrast regressions.

## ADR-005: Roborazzi 1.79.0 + Robolectric 4.18.1 for CI visual review
- **Context:** Every screen and state must be rendered in light, dark, small phone (`360x640`), 200% font scale, and RTL inside CI without an emulator GPU.
- **Decision:** Adopt Roborazzi JVM screenshot tests running on Robolectric native graphics, uploading PNG artifacts for visual inspection.

## ADR-006: Audited-primitive Double Ratchet + Sender-Key/TreeKEM-aligned Groups
- **Context:** `openmls 0.10.0` requires MSRV `1.94.0` and pulls large transitive dependencies that risk Android NDK/musl size and compile budgets.
- **Decision:** Implement Double Ratchet (1:1) and epoch-rekeyed Sender-Key/pairwise-distributed group encryption strictly over audited RustCrypto/dalek primitives (`x25519-dalek 2.0.1`, `ed25519-dalek 2.2.0`, `hkdf 0.12.4`, `hmac 0.12.1`, runtime `aes-gcm`/`chacha20poly1305`). Document the exact gap vs RFC 9420 TreeKEM (no sub-linear O(log N) group commit scaling for huge groups; target group size <= 100 members). Re-evaluate `openmls` once CI toolchain headroom is measured.

## ADR-007: Pure-Rust MQTT 3.1.1 & RFC 8484 DoH / RFC 7858 DoT clients
- **Context:** Heavy resolver/MQTT crates introduce duplicate TLS versions (`rustls` 0.21 vs 0.23) and bloat APK size.
- **Decision:** Write minimal, strictly bounded MQTT 3.1.1 framing over `tokio-rustls` and minimal RFC 8484 DoH / RFC 7858 DoT queries over our existing `reqwest`/`tokio-rustls` stack.

## ADR-008: Cohesive Rust crypto crate generation (`rand_core 0.6` / `digest 0.10` / `aead 0.5`)
- **Context:** Late-2026 crates.io contains both 0.x stable releases (`ed25519-dalek 2.2.0`) and 3.0/0.11 RC-transitive releases (`ed25519-dalek 3.0.0` depending on `blake2 0.11.0-rc.6`).
- **Decision:** Pin the cohesive, battle-tested non-RC generation (`ed25519-dalek 2.2.0`, `x25519-dalek 2.0.1`, `aes-gcm 0.10.3`, `chacha20poly1305 0.10.1`, `argon2 0.5.3`, `hkdf 0.12.4`, `hmac 0.12.1`, `sha2 0.10.9`, `rand 0.8.5`) so every crypto primitive shares one audited trait version and avoids release-candidate dependencies.

## ADR-009: Anonymous-only public carrier rule
- **Context:** No backend exists and users must never register accounts, pass CAPTCHAs, provide emails/phones, or store API keys to use carriers.
- **Decision:** Include only carriers usable anonymously via throwaway/key-based access (Mainline DHT, BT trackers, libp2p/IPFS, Nostr relays, STUN, open MQTT, ntfy, Tor/I2P/Yggdrasil peers). Exclude Matrix/XMPP/IRC/paste hosts unless an instance explicitly allows unverified anonymous use per its terms; document every skipped carrier in `docs/instances.md`.

## ADR-010: Runtime-dispatched AEAD (AES-256-GCM vs ChaCha20-Poly1305)
- **Context:** Hardware AES instructions (`AES-NI` / ARMv8 Crypto) are far faster and lower-power than software ChaCha20, while devices without hardware AES are safer and faster with constant-time ChaCha20-Poly1305.
- **Decision:** Envelope cipher byte (`0x01 = AES-256-GCM`, `0x02 = ChaCha20-Poly1305`) is selected at runtime via `cpufeatures` detection; recipients decrypt whichever cipher ID the envelope declares, and unit tests verify both paths plus a forced-software mode.

## ADR-011: No GPU/NPU acceleration for crypto or networking
- **Context:** On mobile SoCs, transferring small P2P packets (0.25–16 KiB) to a GPU or NPU incurs wake/DMA latency and energy overhead vastly higher than inline ARMv8 AES/SHA/NEON CPU instructions, and risks non-constant-time execution.
- **Decision:** Reserve the GPU exclusively for Constellation graph rendering (`Compose Canvas`) and keep crypto/hashing/erasure coding on CPU SIMD/crypto extensions with scalar fallbacks.

## ADR-012: Room KSP schema export serialization
- **Context:** Parallel AGP 9 + KSP builds can race when exporting Room `schemas/*.json`.
- **Decision:** Enforce `mustRunAfter` ordering across `kspDebugKotlin`, `kspReleaseKotlin`, and `ksp*UnitTestKotlin` in `app/data/build.gradle.kts`.

## ADR-013: Repository Layout (`/app`, `/core`, `/node`, `/docs`)
- **Context:** Matches Phase F deliverable specification cleanly.
- **Decision:** Keep `/app` as the standalone Gradle root (so Android Studio/Gradle doesn't scan Rust artifacts), root `Cargo.toml` covering `/core/*` and `/node`, and shared scripts/workflows at top level.

## ADR-014: Optional `arti-client` and `openmls` deferred from default Android `.so`
- **Context:** Embedding Tor (`arti-client 0.49.0`) directly inside `libwhinechat_ffi.so` adds ~10–15 MB per ABI and requires MSRV 1.92+.
- **Decision:** Ship Tor pluggable-transport config management, bridge gossip, and SOCKS5 routing (works with Orbot / external Tor daemon / Linux `tor` package) in the default binary, and keep an optional Cargo feature (`embedded-tor`) documented honestly in `ARCHITECTURE.md` and `docs/status-report.md`.
