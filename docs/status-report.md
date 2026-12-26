# WhineChat Status Report (Done / Missing / Untested / Impossible)

> **Current Phase:** M0 (architecture, design tokens, decisions, and baseline documentation). **All code is unverified until Phase F CI builds, tests, simulations, screenshot review, and live instance checks pass.**

## 1. Completed Locally (Unverified in CI)
- M0 repository layout, `.gitignore` (excludes `access.md`, `TASK.md`, secrets, build outputs), GPL-3.0-or-later notice.
- `ARCHITECTURE.md` (threat model, transport catalog, 5-stage escalation ladder, Mesh Presence design, situation table, HW accel table).
- `DECISIONS.md` (ADR-001 through ADR-014).
- `docs/design.md`, `docs/instances.md`, `docs/performance.md`, `docs/node-operator-guide.md`, `docs/safety-guide.md`, `docs/LICENSES.md`.

## 2. Planned Across M1–M6 (Not Yet Written)
- M1: Android Constellation design system, navigation shell, onboarding, profile, multi-script tag builder, passive signals, Roborazzi tests.
- M2: Barnes-Hut force-directed graph, Canvas discovery UI, list view toggle, debug-only simulation fixture.
- M3: Shared Rust core (`crypto`, `protocol`, `transport`, `mesh`, `chat`, `ffi`), UniFFI bindings, core public transports, Network Health screen.
- M4: Double Ratchet 1:1 chat, sealed sender, epoch-rekeyed groups, multi-mailbox erasure-coded replication, honest delivery UI.
- M5: Full adaptive Mesh Presence, multi-hop mixed-media forwarding, store-carry-forward, BLE Coded PHY, Wi-Fi Aware/Direct, Full Node upgrade/downgrade, port-forward helper.
- M6: Remaining transports (MQTT, ntfy, DoH/DoT, HTTP long-poll, Tor PT bridge adapter, I2P SAM, Yggdrasil, LoRa, QR/NFC/Audio/File OOB), blocking classifier & escalation ladder, multi-device + revocation + TOTP 2FA, Linux node + systemd + installer + QR pairing, dedicated-node-phone mode, P2P updates, APK self-share, full simulation suite, CI workflows & scripts.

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
