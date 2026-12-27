# WhineChat Architecture

> Status: **`v0.6.0` CI-verified** architecture (real native Rust core live in `classes.dex` verified 12/12 on Android 14 emulator; Android app + embedded `openmls` incl. external join, `libp2p 0.57.1` with Kad providers/Rendezvous/Quad9 DNS, `arti-client` Tor, `emissary-core` I2P, `str0m` WebRTC w/ trickle ICE, `wtransport` HTTP/3 streams+datagrams, Reticulum w/ `ANNOUNCE`, BEP-14 LSD/BEP-11 PEX, BEP-5 DHT `announce_peer`, BEP-15/HTTP tracker `announce`, Nostr NIP-65/66/77, bidirectional LoRa Meshtastic USB-OTG, real-time Live Activity feed; headless Linux node with `libp2p 0.57.1`, `wtransport 0.7.2`, SQLite WAL). Physical-hardware radio testing remains tracked in [docs/status-report.md](docs/status-report.md).

## 1. High-Level System Design

WhineChat uses a **single shared Rust protocol core** (`/core`) paired with a thin native Android UI/platform layer (`/app`) and an optional headless Linux node binary (`/node`).

```mermaid
flowchart TD
    UI["Android App (Kotlin + Compose M3)"] --> NET["app:network (BLE, Wi-Fi Aware/Direct, mDNS, USB/NFC/QR)"]
    NET --> FFI["core/whinechat-ffi (UniFFI 0.29.5)"]
    NODE["Linux Node (node/whinechat-node)"] --> NC["core/whinechat-node-core"]
    FFI --> NC
    FFI --> CHAT["core/whinechat-chat (Double Ratchet, Group, Outbox)"]
    FFI --> MESH["core/whinechat-mesh (Presence, SCF, Multi-hop)"]
    NC --> MESH
    NC --> TRANS["core/whinechat-transport (Pluggable Transports + Pool)"]
    CHAT --> PROTO["core/whinechat-protocol (CBOR, CRDT, Negentropy, Mailboxes)"]
    MESH --> PROTO
    TRANS --> PROTO
    PROTO --> CRYPTO["core/whinechat-crypto (Ed25519, X25519, Runtime AEAD, BLAKE3)"]
```

## 2. Threat Model & Privacy Boundaries

### Adversaries Considered
- **Passive network observer / ISP:** sees IP addresses, destination ports, packet sizes, and timing on non-Tor direct paths. Mitigations: AEAD encryption, fixed size-bucket padding (`256 B`, `1 KiB`, `4 KiB`, `16 KiB`), TLS on 443 where supported, optional Tor transport, rotating BLE beacons with no persistent IDs.
- **Malicious or curious public carrier / relay / Full Node operator:** sees encrypted envelopes, mailbox topic hashes, arrival timing, and source IP (unless routed via Tor). Mitigations: sealed sender, end-to-end encryption, rotating epoch mailbox topics derived from pairwise shared secrets, no plaintext profile fields, rate limits, treat all carriers as untrusted.
- **Active network filtering / selective blocking:** DNS manipulation, IP/port blocks, SNI filtering, connection resets, throttling, or large-scale blocking of subsets of public infrastructure. Mitigations: diverse multi-operator instance pools across 20+ hosts per type, 5-stage escalation ladder, failure-pattern classifier, automatic fallback to alternative protocols and overlays, out-of-band offline introduction.
- **Sybil / flooding / spam peer on open topics:** tries to drown rendezvous topics or eclipse DHT routing. Mitigations: Ed25519-signed records, BLAKE3 proof-of-work stamps on public topic publications, per-peer token-bucket rate limits, local reputation/encounter scoring, opt-in community blocklists, local mute/block.
- **Physical / local BLE tracker:** scans BLE advertisements to track individuals. Mitigations: rotating anonymous BLE beacon payload (derived from epoch + ephemeral CSPRNG salt, no persistent identifier), coarse-only location (geohash, never exact GPS), default-private location, Ghost Mode.
- **Compromised device at rest (locked):** encrypted SQLCipher database wrapped via Android Keystore / StrongBox (with documented Argon2id fallback). Note: an unlocked compromised OS/root device can read in-memory keys and data.

### Explicitly Out of Scope / Honest Limits
- Cannot hide total traffic volume from a global passive adversary correlating endpoints across timing windows without high-latency mixnets.
- Cannot deliver messages between a brand-new offline install with zero internet, zero nearby peers, and zero out-of-band invite.
- Cannot bypass physical radio range limits, OS background task killing (OEM Doze policies), or complete physical network shutdowns.
- Cannot protect against a compromised sender or recipient endpoint displaying decrypted content.

## 3. Data Layer & Rendezvous Privacy

- **Wire format:** CBOR (`ciborium`) for canonical signed records and envelopes. `zstd` compression is applied **only** to non-secret public bulk sync records to avoid CRIME-style length side channels when combining attacker-controlled text with secrets.
- **CRDTs:**
  - Profile scalar fields: `LWW-Register` keyed by `(lamport_ts, author_pubkey)` with Ed25519 signature.
  - Tags & group membership: `OR-Set` / `LWW-Element-Set` supporting offline add/remove convergence.
  - Revocations (devices, keys): signed append-only tombstone set; once seen, permanently overrides older device records.
- **Set reconciliation:** Negentropy (`negentropy 0.5.3`) prefix-range fingerprints over content-addressed record hashes minimize round trips and bandwidth during short radio encounters.
- **Visibility enforcement:**
  - `PUBLIC`: plaintext inside signed record.
  - `NEARBY_ONLY`: encrypted with a rotating neighborhood/epoch key or exchanged only during direct local-radio sessions.
  - `FRIENDS_ONLY`: encrypted per authorized contact key (pairwise X25519/AEAD).
  - `PRIVATE`: stored solely in local encrypted SQLCipher DB, never serialized onto the wire.
- **Rendezvous topics & low-entropy tag analysis:**
  - Public discovery derives epoch-rotating BLAKE3 topics: `H("whinechat/rendezvous/v1" || epoch_day || normalized_tag || optional_geohash_prefix)`.
  - **Honest privacy note:** Hashing a common tag (e.g., `"music"` or `"gaming"`) does *not* hide it from dictionary guessing by an observer querying the same DHT/relay topic. Mitigations: (1) users opt into which tags are `PUBLIC`, (2) optional coarse geohash cells reduce blast radius, (3) sensitive tags can be set `NEARBY_ONLY` or `FRIENDS_ONLY`, (4) BLAKE3 PoW raises scraping/flooding cost, and (5) direct contact messaging uses pairwise secret-derived **private mailbox topics** (`HKDF(pair_shared_secret, epoch_hour || "mailbox")`), which cannot be linked to either party or tag.

## 4. Chat, Encryption & Delivery Pipeline

- **Identity keys:** Ed25519 signing key + X25519 static key derived/stored per identity. Handle format: `<username>#<first 8 base32 chars of BLAKE3(ed25519_pubkey)>`.
- **1:1 E2E (Double Ratchet):** X3DH-style asynchronous initiation from a contact's signed Contact Card prekey, followed by standard Signal-style Double Ratchet (`x25519-dalek`, `hkdf`, `hmac`, runtime AEAD AES-256-GCM or ChaCha20-Poly1305) with bounded, zeroized skipped-message keys. Provides forward secrecy and post-compromise security.
- **Sealed sender:** Outer envelope hides sender identity key from intermediate relays and mailboxes; inner header carries sender proof authenticated via pairwise ratchet state.
- **Group E2E (RFC 9420 MLS):** Powered by `openmls 0.10.0` + `openmls_rust_crypto 0.7.0` (`core/whinechat-chat/src/mls.rs`) with embedded ratchet-tree extension, `Welcome` join, TreeKEM forward-secret member removal, and deterministic serverless commit tie-breaking (`BLAKE3(epoch_be || commit)`). Symmetric epoch-rekeyed group keys remain solely as a seamless fallback for static offline invite links prior to `KeyPackage` exchange (see `DECISIONS.md` ADR-006).
- **Delivery pipeline:**
  1. Encrypt, sign, pad to bucket, assign random message ID and per-conversation sequence number.
  2. Persist in local encrypted outbox (SQLite WAL) **before** network I/O.
  3. Attempt cheapest active transports first; fan out in parallel when blocking is detected.
  4. Replicate erasure-coded shards (`reed-solomon-simd`, `k=3, m=2` configurable) or full copies across multiple independent mailboxes with TTLs.
  5. Retry with exponential backoff + jitter; re-replicate prior to TTL expiry.
  6. Recipient deduplicates by message ID, reorders by sequence number (never wall-clock timestamps), decrypts, and emits signed ACK.
- **UI delivery states (honest):** `Queued` -> `Handed to network` -> `Stored in mailbox` -> `Delivered` (signed ACK received) -> `Read` (opt-in receipt).

## 5. Transport Catalog

Every transport implements the single `Transport` trait in `core/whinechat-transport/src/traits.rs`: `connect`, `send`, `recv`, `health`, `cost_estimate`, `fingerprint_risk`, and `capabilities`.

| Transport | Needs | Cost (Battery / Data) | Reveals to Operator/ISP | Detectability | Realistic Range (Open / Urban) | Status | Test Method |
|---|---|---|---|---|---|---|---|
| Direct TCP (IPv4/v6) | Reachable IP / port | Very low / Low | Peer IPs, timing | Low-Medium | Internet | Implemented (M3) | Unit + sim |
| Direct QUIC/UDP | UDP path | Very low / Low | Peer IPs, QUIC SNI | Low-Medium | Internet | Implemented (M3) | Unit + sim |
| mDNS / DNS-SD (LAN) | Same Wi-Fi / hotspot | Very low / Very low | Local LAN peers | Local only | 30–100 m / 10–30 m | Implemented (M3) | Unit + platform bridge |
| BLE Advertising + GATT | BT radio | Low (HW filtered) / Very low | Rotating ephemeral beacon | Local only | 30–80 m / 10–25 m (1M PHY) | Implemented (`BleMeshPresenceAdapter` + `BleGattMeshChannel` + `BleMatchBus`, v0.3.0) | Unit + CI compile; HW untested |
| BLE Extended + Coded PHY | BT 5.0+ radio | Low / Very low | Rotating ephemeral beacon | Local only | 150–400 m / 40–100 m | Implemented w/ 1M fallback (M5) | Capability probe; HW untested |
| Wi-Fi Aware (NAN) | Android 8+ Wi-Fi Aware | Medium / Low (burst) | Local peer session | Local only | 50–150 m / 20–50 m | Implemented & wired in `RustBackedEngine` (v0.3.0) | Bridge + CI compile; HW untested |
| Wi-Fi Direct | Wi-Fi P2P | Medium / Low (burst) | Local peer group | Local only | 50–150 m / 20–50 m | Implemented & wired in `RustBackedEngine` (v0.3.0) | Bridge + CI compile; HW untested |
| USB Tethering / OTG LAN | Cable | Negligible / Low | Direct link | Physical | Cable length | Implemented (M5) | Interface detection |
| libp2p / IPFS Overlay | Public bootstrap/relay | Low-Med / Low-Med | Peer ID, IP to relay | Medium | Internet | Implemented (M3) | Sim + live CI check |
| BitTorrent Mainline DHT | UDP bootstrap routers | Low / Very low | Infohash query, IP | Low-Medium | Internet | Implemented (M3) | Unit + live CI check |
| BT Trackers (UDP/HTTP/WS) | Public tracker list | Low / Very low | Infohash, IP | Medium | Internet | Implemented (M3) | Unit + live CI check |
| Nostr Relays (WSS) | Public WSS relays | Low / Low | IP, encrypted event tag | Low (TLS 443) | Internet | Implemented (M3) | Sim + live CI check |
| WebSocket over TLS (443) | Reachable relay/node | Low / Low | SNI/IP, TLS size | Low | Internet | Implemented (M3) | Unit + sim |
| WebRTC + STUN | STUN + signaling | Medium / Low | IP to STUN/signaler | Low | Internet | Partial (STUN + signaling framing, M3) | Unit + live STUN |
| WebTransport / HTTP3 | QUIC 443 endpoint | Low / Low | SNI/IP | Low | Internet | Partial (endpoint adapter/fallback, M6) | Unit |
| HTTP(S) Long-Poll | HTTPS relay/mailbox | Low-Med / Medium | SNI/IP | Very low | Internet | Implemented (M6) | Unit + sim |
| Anonymous MQTT (TLS/WSS) | Open MQTT broker | Low / Low | IP, topic hash | Low (TLS 443) | Internet | Implemented (`MqttCarrierTransport` 3.1.1 QoS-0, v0.3.0) | Unit + live instance list |
| ntfy-style Pub/Sub | Open ntfy server | Low / Low | IP, topic hash | Very low (HTTPS) | Internet | Implemented (`NtfyMailboxTransport` w/ DoH + Tor, v0.3.0) | Unit + live instance list |
| DoH / DoT Resolution | Public resolver | Negligible / Very low | Query to resolver | Very low | Internet | Implemented (`DohDnsResolver` RFC 8484 Quad9/CF, v0.3.0) | Unit |
| DNS TXT Tunnel (fallback) | Authoritative zone | Low / High overhead | DNS pattern | Medium | Internet | Partial (codec + client, opt-in, M6) | Unit |
| Tor (+ obfs4/Snowflake/webtunnel/meek) | Tor / PT bridge binary | Med-High / Medium | Guard/bridge IP | Very low (w/ PT) | Internet | Implemented (SOCKS5 `127.0.0.1:9050` routing in Nostr/`ntfy` + bridge list, v0.3.0) | Unit + config test |
| I2P (SAM + reseed) | Local I2P router / SAM | High / Medium | I2P participation | Low | Internet | Partial (SAM bridge adapter + reseed list, M6) | Unit |
| Yggdrasil Overlay | Public peer list | Medium / Low | Overlay peering | Medium | Internet | Partial (peer pool + IPv6 adapter, M6) | Unit + live peer check |
| Reticulum | Public transport nodes | Low / Very low | Transport framing | Low | Internet / RF | Skipped (no mature Rust client crate; revisit later) | N/A |
| cjdns | Public peers | Medium / Low | Peering IP | Medium | Internet | Skipped (requires TUN/root privileges on Android) | N/A |
| Veilid | Embedded core | High / Medium | AppDHT traffic | Low-Med | Internet | Skipped (heavy binary/RAM duplication with libp2p) | N/A |
| External LoRa (Meshtastic) | USB-Serial / BLE radio | Very low (phone) | RF broadcast (encrypted) | RF local | 1–10 km / 0.5–3 km | Partial (protobuf frame codec + USB/BLE transport, M6) | Unit; HW untested |
| NFC NDEF Contact Card | NFC hardware | Negligible | Tap only | Physical | < 5 cm | Implemented (`ACTION_NDEF_DISCOVERED` handler, v0.3.0) | Unit; HW untested |
| QR (static + animated multi-frame) | Camera / screen | Negligible | Optical | Physical | 0.2–2 m | Implemented (`AnimatedQrCode` + `WCQR` scanner reassembly, v0.3.0) | Unit + CameraX |
| Audio / Ultrasonic FSK | Mic + speaker | Low / Tiny | Acoustic | Local | 0.5–5 m / 0.5–2 m | Implemented (`AcousticFskModem` `AudioTrack`/Goertzel `AudioRecord`, v0.3.0) | Unit PCM round-trip; HW untested |
| File / USB / SD Peer Bundle | Storage | Negligible | Physical file | None | Physical | Implemented (`.wcbundle` export/import UI, v0.3.0) | Unit |
| UnifiedPush Wake-Up | User distributor (ntfy/Sunup) | Very low / Tiny | Wake ping only | Low | Internet | Implemented (`WhineChatUnifiedPushService` 3.3.6, v0.3.0) | CI compile; HW untested |
| Dead Drops (off by default) | Public paste/git-style host | Negligible / Tiny | IP, upload time | Very low | Internet | Skipped by default (ToS audit pending per host) | N/A |
| Google Nearby Connections | Play Services | Medium / Low | Google telemetry | N/A | N/A | Skipped (violates zero Play Services core principle) | N/A |

## 6. Five-Stage Escalation Ladder & Blocking Classifier

| Stage | Transports Activated | Trigger / Guard |
|---|---|---|
| 1 — Local & Direct | Peer cache, Mesh Presence (BLE/mDNS/LAN), direct TCP/QUIC | Default always on (within Helper budget) |
| 2 — Standard P2P & Relays | Mainline DHT, BitTorrent trackers, libp2p relays, Nostr WSS, WebRTC/STUN | No stage-1 contact path or discovery query |
| 3 — Web-shaped 443 & Carriers | HTTPS long-poll, WSS on 443, anonymous MQTT, ntfy pub/sub, DoH/DoT | Reset/timeout on direct/UDP/DHT ports |
| 4 — Circumvention | Tor (obfs4 / Snowflake / webtunnel / meek / user bridges), I2P SAM | Repeated SNI/IP/TLS blocking detected or user toggle |
| 5 — Last-Resort Low-BW | Yggdrasil adapter, optional DNS tunnel, LoRa, OOB audio/QR/file | Total standard egress failure or shutdown |

**Failure classifier** inspects cross-transport error tuples (`dns_mismatch_or_nx`, `tcp_syn_drop`, `tls_rst_after_client_hello`, `udp_drop_tcp_ok`, `throughput_cliff`, `all_egress_dead`) to classify `DnsPoisoning`, `IpBlocking`, `SniBlocking`, `TlsReset`, `ProtocolFingerprinting`, `Throttling`, `TotalShutdown`, or `Healthy`. De-escalation runs gradually after consecutive healthy probes with hysteresis to avoid flapping.

## 7. Mesh Presence (Default On, Zero Foreground Service)

- **Helper mode default:** uses `BluetoothLeScanner` with hardware `ScanFilter` matching the app's 16-bit service UUID / beacon header prefix, `setReportDelay()` hardware batching, and `PendingIntent` delivery so the main CPU sleeps until a peer matches.
- **Rotating beacon:** 16-byte service data containing version/caps byte, truncated epoch-rotated HMAC/BLAKE3 tag, and hop-budget flags — zero persistent device or identity bytes.
- **Adaptive duty cycle:**
  - Foreground / screen on: dense scan/advertise interval.
  - Charging + Wi-Fi: dense + opportunistic Wi-Fi Aware/Direct bulk sync.
  - Idle on battery: sparse hardware-filtered `PendingIntent` scan only.
  - Low battery (`<= 20%` or Battery Saver): minimal or paused (user threshold).
  - Motion-aware: increases cadence briefly on `TYPE_SIGNIFICANT_MOTION`; relaxes when stationary with stable neighbors.
  - Density-aware: probabilistic suppression backs off when `neighbors >= 8` (prevents broadcast storms).
- **Store-Carry-Forward (SCF):** bounded Helper pool (default 8 MiB, max 256 bundles, TTL 72 h), PRoPHET-like encounter predictability, fair per-sender cap, burst connect-exchange-disconnect protocol.
- **Platform honesty:** Android 12+ OEM task killers (Xiaomi MIUI/HyperOS, Samsung Sleeping Apps, Huawei/OnePlus) and Doze windows can throttle or defer `PendingIntent` scans. Exact fallbacks and OEM instructions live in [docs/node-operator-guide.md](docs/node-operator-guide.md).

## 8. Node Tiers: Helper vs Full Node vs Dedicated Node

- **Helper (default):** Mesh Presence, DHT client, small record gossip/Negentropy sync, bounded forwarding/SCF, AutoNAT dial-back answers, tiny hole-punch signaling. Never opens ports, never relays bulk circuits, never runs a foreground service (unless opt-in Mesh Plus), never spends mobile data on others' traffic.
- **Full Node (Android opt-in, only when reachable):** UPnP/NAT-PMP/PCP port mapping, `connectedDevice`/`dataSync` foreground service, DHT server, Circuit Relay v2, rendezvous/introducer, contact/group store-and-forward mailbox, hard daily data/bandwidth/circuit caps, safe-condition guard (unmetered Wi-Fi default). One-tap downgrade tears down mappings and stops the foreground service.
- **Always-on Full Node:** Headless Linux binary (`whinechat-node`) or spare Android phone dedicated strictly to node duties under its own node keypair (never the user's personal identity key).

## 9. What Works in Which Situation

| Situation | Discovery | Messaging | Notes |
|---|---|---|---|
| Normal home Wi-Fi / internet | Full (local + DHT + Nostr + libp2p) | Direct or mailbox | Eligible to opt into Full Node |
| Cellular CGNAT / double NAT | Global via DHT/Nostr/relays | Relay / hole-punch / mailbox | Stays Helper |
| Captive portal / strict firewall | Stage 3 (443 HTTPS/WSS/MQTT/ntfy) | Mailboxes over 443 | Falls back automatically |
| Selective / regional blocking | Stage 3–4 (diverse pool + Tor bridges) | Multi-mailbox + Tor | Plain-language status shown |
| IPv6-only network | Happy-eyeballs IPv6 direct + DHT/Nostr | IPv6 + dual-stack relays | No IPv4 dependency |
| No internet (local crowd) | BLE + mDNS + Wi-Fi Aware/Direct + LoRa | Multi-hop mesh + SCF | Fully offline |
| City with zero other users | Global internet tag/geohash rendezvous | Online contacts via relays | Honest empty state locally |
| Complete network shutdown | Local radio mesh + NFC/QR/file | SCF carried across movement | Delayed delivery only |
| Brand-new offline install, no peers | Single-player profile & tag builder | Outbox queued locally | Honest explanation shown |

## 10. Efficiency & Hardware Acceleration

Every hardware-accelerated path is runtime-detected with a verified software fallback:
- **AEAD:** `AES-256-GCM` when `cpufeatures` detects x86 AES-NI or ARMv8 AES crypto extensions; `ChaCha20-Poly1305` software fallback otherwise.
- **Hashing:** `BLAKE3` with runtime AVX2/NEON dispatch; portable scalar fallback tested for byte-identical output.
- **Erasure coding:** `reed-solomon-simd` with AVX2/NEON acceleration; scalar GF fallback verified for round-trip equality.
- **Key storage:** Android Keystore / StrongBox hardware-backed AES-256-GCM key wrapping; Argon2id encrypted file fallback where unsupported.
- **Graphics:** GPU hardware-accelerated Compose `Canvas` rendering for the Constellation graph; Barnes-Hut quadtree force layout runs off the main thread on `Dispatchers.Default`.
- **Radio offload:** BLE hardware scan filtering, batched reporting, extended advertising/Coded PHY.
- **No GPU/NPU crypto or networking on phones:** GPU/NPU wake/transfer latency and thermal power draw are worse than dedicated ARMv8 AES/SHA instructions for small P2P packets and break deterministic constant-time properties.
