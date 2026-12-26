# WhineChat

**Serverless, local-first, mesh-by-default social discovery and encrypted messaging.**

WhineChat helps people find others who share their interests, music, coarse region, and hobbies with minimal setup. There is no project-operated server, no account service, no analytics, and no Google Play Services or FCM dependency. Every install runs locally on-device with encrypted storage, works offline with zero peers, and participates in a low-power Helper mesh by default.

> **Status notice:** All M0–M6 code is being authored locally and committed milestone by milestone before CI execution. Nothing is verified or claimed working until it builds and passes in GitHub Actions CI. See [docs/status-report.md](docs/status-report.md).

## Deliverables

1. **Android app (`/app`)** — Kotlin + Jetpack Compose (Material 3 "Constellation" theme), minSdk 26, targetSdk 36, de-Googled compatible, sideload / F-Droid ready, direct APK self-sharing.
2. **Shared Rust P2P core (`/core`)** — single protocol implementation compiled via UniFFI into Android (`libwhinechat_ffi.so`) and the Linux node binary.
3. **Headless Linux node (`/node`)** — native `x86_64` and `aarch64` (Raspberry Pi) binaries with hardened `systemd` unit, checksum/signature-verified install script, and offline QR pairing.

No container images, Windows, or macOS builds are produced.

## Repository Layout

```text
/app/               Android Gradle project (:model, :designsystem, :data, :network, :application)
/core/              Shared Rust workspace crates (crypto, protocol, transport, mesh, chat, node-core, sim, ffi)
/node/              Headless Linux node binary, systemd unit, config template, install script
/docs/              Design tokens/wireframes, instances audit, performance budgets, guides, status report
/scripts/           Font fetcher, live instance verifier, secret scanner, budget & license gates
/.github/workflows/ CI build/test/screenshot/sim, signing-key generator, release, weekly instance check
```

## Key Properties

- **Zero backend:** Local Ed25519/X25519 identity keypair; `username#shortKeyFingerprint` handles; optional TOTP 2FA and BIP-39 / encrypted backup recovery.
- **Mesh by default:** Hardware-filtered, batched, `PendingIntent`-based BLE Mesh Presence (no foreground service in Helper mode), adaptive duty cycling, bounded store-carry-forward, and optional Mesh Plus / Full Node tiers.
- **Multi-path transport abstraction:** Direct IP (TCP/QUIC), mDNS, BLE (with Coded PHY fallback), Wi-Fi Aware/Direct, Mainline DHT, BitTorrent trackers, libp2p/IPFS, Nostr relays, WebSocket/TLS, WebRTC/STUN, MQTT, ntfy, DoH/DoT, Tor pluggable transports, and optional LoRa/OOB.
- **Honest delivery:** Persistent outbox, multi-mailbox replication with Reed-Solomon erasure coding, Double Ratchet 1:1 & epoch-rekeyed group E2E encryption, and explicit states (`queued`, `handed to network`, `stored in mailbox`, `delivered`, `read`).
- **Consumer-first UI:** "Constellation" design system with four tabs (**Discover, Chats, Me, Network**), plain-language copy, graph + accessible list toggle, light/dark/small-phone/200%-font/RTL screenshot testing in CI.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — protocol design, threat model, transport catalog, escalation ladder, Mesh Presence, hardware acceleration
- [DECISIONS.md](DECISIONS.md) — architectural decision log with rationale
- [docs/design.md](docs/design.md) — Constellation visual tokens, navigation map, screen wireframes, state matrix
- [docs/instances.md](docs/instances.md) — public carrier sourcing policy, anonymous-only audit, liveness records
- [docs/performance.md](docs/performance.md) — resource budgets, microbenchmark plan, untested hardware list
- [docs/node-operator-guide.md](docs/node-operator-guide.md) — Android Full Node, dedicated spare phone, Linux/Raspberry Pi node setup
- [docs/safety-guide.md](docs/safety-guide.md) — privacy, location safety, ghost mode, delivery honesty, legal considerations
- [docs/status-report.md](docs/status-report.md) — honest done / missing / untested / physically impossible matrix
- [docs/LICENSES.md](docs/LICENSES.md) — dependency license inventory

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
