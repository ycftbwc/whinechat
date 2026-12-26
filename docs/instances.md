# Public Infrastructure & Instance Lists

> Status: M0 sourcing policy and official directory targets. Live liveness verification and `core/data/instances.json` population run in Phase F (`scripts/verify_instances.py` and `.github/workflows/verify-instances.yml`). **No unverified domains are hardcoded from memory.**

## 1. Anonymous-Only Policy

Every public carrier included in WhineChat must satisfy ALL of:
- Usable with a throwaway or locally generated key-based anonymous identity.
- Zero email, phone number, CAPTCHA, payment, or manual signup required.
- Published terms do not forbid small encrypted anonymous payloads / P2P discovery.
- Respects citizen rate limits: jitter, exponential backoff, per-instance byte caps, connection reuse, random health-weighted subset per attempt.

## 2. Official Sources to Fetch & Live-Check in Phase F

| Transport / Service | Target Min Live Pool | Official Directory / Source | Verification Date |
|---|---|---|---|
| BitTorrent Mainline DHT | All stable official routers (6+) | BitTorrent / libtorrent / transmission / bitmagnet canonical router lists | Pending Phase F |
| BitTorrent Trackers (UDP/HTTP/WS) | 20+ | `ngosang/trackerslist` (`trackers_best.txt` / `trackers_all.txt` / `trackers_all_ws.txt`) | Pending Phase F |
| libp2p / IPFS Bootstrap & Relay | All active public peers (7+) | `ipfs/kubo` `boxo/autoconf/fallbacks.go` & official autoconf endpoint | Pending Phase F |
| Nostr Relays (WSS, free/no NIP-42) | 20+ | `nostr-relays.com/free-nostr-relays` & `anchorman.lol/monitor` (live-probed WSS + NIP-01) | Pending Phase F |
| STUN Servers (non-Google-first) | 20+ | `pradt2/always-online-stun` (`valid_hosts.txt`, `valid_hosts_tcp.txt`, `valid_nat_testing_hosts.txt`) | Pending Phase F |
| Tor Bridges & Snowflake | Default set + P2P gossip | Tor Project `tor-browser-build` `pt_config.json` (obfs4, Snowflake, webtunnel, meek) | Pending Phase F |
| I2P Reseed Servers | Official active reseeds | I2P / i2pd official reseed list | Pending Phase F |
| Yggdrasil Public Peers | 20+ | `yggdrasil-network/public-peers` / `publicpeers.neilalexander.dev` | Pending Phase F |
| Anonymous MQTT Brokers | Best-effort open brokers | Official public broker docs (EMQX, Mosquitto, HiveMQ, etc.) — terms checked before inclusion | Pending Phase F |
| ntfy-style Pub/Sub Servers | Best-effort community servers | `docs.ntfy.sh/integrations` — terms/rate limits checked before inclusion | Pending Phase F |

## 3. Carriers Audited & Skipped

| Carrier | Decision | Reason |
|---|---|---|
| Matrix public homeservers | Skipped | Most public instances require email, CAPTCHA, or admin approval; violates anonymous-only rule. |
| XMPP public servers | Skipped | Most require CAPTCHA/email or block automated throwaway accounts. |
| IRC networks | Skipped | Most throttle/block anonymous mobile/datacenter traffic or require SASL/NickServ email. |
| Public paste / dead-drop hosts | Skipped by default | Off by default until individual host ToS explicitly permits automated pointer storage. |
| Google STUN as primary | Deprioritized | Non-Google operators placed first; never depend on a single company. |
| Reticulum public transport nodes | Skipped (v0.1) | No mature maintained Rust client crate matching our workspace targets. |
| cjdns | Skipped (v0.1) | Requires TUN/elevated networking privileges incompatible with unrooted Helper phones. |
| Veilid | Skipped (v0.1) | Duplicates libp2p/DHT with high RAM/binary footprint on budget phones. |

## 4. Signing, Updates & User Control

- Lists are stored separately from code in `core/data/instances.json`, signed with the pinned Ed25519 release key.
- Updated lists propagate across the P2P network without requiring a new APK.
- Users can add, remove, import, or export instances in **Settings -> Instance lists**.
- `.github/workflows/verify-instances.yml` runs weekly, re-tests every listed instance, opens a PR with updates, and fails loudly if any transport falls below its minimum live pool.
