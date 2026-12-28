# Public Infrastructure & Instance Lists

> Last live-verified in CI: **2026-12-28T12:45:34Z** (unsigned pending release signing key).

## Live Pool Summary

| Transport / Service | Live Verified Count | Source |
|---|---|---|
| BitTorrent Mainline DHT | 6 | Official canonical routers (DNS verified) |
| STUN (non-Google-first) | 30 | `pradt2/always-online-stun` (UDP Binding probed) |
| BitTorrent Trackers (UDP 20 / HTTPS 10 / HTTP 5 / WSS 3) | 38 | `ngosang/trackerslist` (live-probed UDP/HTTPS/HTTP/WSS) |
| Nostr Relays (WSS) | 30 | `nostr-relays.com` (TLS 443 probed) |
| libp2p / IPFS Bootstrap | 5 | `ipfs/kubo` `fallbacks.go` |
| Yggdrasil Public Peers | 25 | `yggdrasil-network/public-peers` (TCP probed) |
| Anonymous MQTT (TLS 8883) | 2 | Official public brokers (TLS probed) |
| Public ntfy Servers | 6 | `docs.ntfy.sh/integrations` (HTTPS probed) |
| Tor Default Bridges | 15 | Tor Project `pt_config.json` |
| I2P Reseed Servers | 6 | `PurpleI2P/i2pd` `Config.cpp` (HTTPS probed) |

## Carriers Audited & Skipped

- Matrix public homeservers: skipped (identifying signup/CAPTCHA on most hosts).
- XMPP public servers: skipped (registration/anti-abuse barriers on most hosts).
- IRC networks: skipped (SASL/email/throttling restrictions on mobile/anonymous peers).
- Reticulum / cjdns / Veilid: skipped in v0.1 (documented in `ARCHITECTURE.md`).
- Dead-drop paste hosts: skipped by default pending per-host ToS audit.
