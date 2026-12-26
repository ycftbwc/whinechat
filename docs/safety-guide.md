# WhineChat Safety & Privacy Guide

WhineChat has **no central company, no server, and no moderators**. This guide explains in plain language how your safety and privacy work and where real limits exist.

## 1. Location & Physical Safety
- Location is **private by default**.
- When enabled, WhineChat shares only a **coarse region (geohash cell)** or a city you pick manually — never exact GPS coordinates.
- Bluetooth Mesh Presence uses **rotating anonymous identifiers** so a nearby scanner cannot track you persistently over time.
- **Ghost Mode** (Settings -> Safety) immediately stops Bluetooth advertising and public presence announcements. You can optionally keep passive forwarding off or on.

## 2. People, Requests & Local Moderation
- Unknown people cannot start a direct chat immediately; they send a **chat request** you can accept or decline.
- Use **Mute**, **Block**, or **Local filter rules** directly from any profile or message.
- You can opt into shareable **community blocklists** managed by groups you trust; none are forced.

## 3. What Public Interests & Relays Reveal
- Public tags are hashed and rotated daily, **but common tags (like "music" or "football") can still be guessed** by someone probing the same public topic. Keep sensitive tags set to *Nearby only*, *Friends only*, or *Private*.
- Direct messages use private pairwise mailboxes that third parties cannot link to your identity or tags.
- Public relays and Full Nodes see encrypted blobs and (unless routed through Tor) your IP address.
- **Never be a Full Node** is available in Settings (and recommended for high-risk situations).

## 4. Honest Message Delivery
WhineChat promises **eventual, best-effort delivery**, never guaranteed delivery:
- **Queued:** Saved safely on your device; waiting to send.
- **Handed to network:** Sent to one or more peers or transports.
- **Stored in mailbox:** Accepted by at least one mailbox carrier for your contact.
- **Delivered:** Your contact's device sent back a signed confirmation.
- **Read:** Optional read receipt (only if both sides enable it).

Messages can still be lost if: your phone is wiped before handoff, all mailboxes expire before your contact returns, or no network/radio path connects either side in time. For long absences, pair a **personal mailbox node** (a Linux node/Raspberry Pi or trusted friend's Full Node).

## 5. Account Recovery Tradeoff (No Server)
- Your identity is a local cryptographic keypair. Nobody can reset your password.
- You can create an **encrypted backup file** and/or write down a **recovery phrase**. Store it offline safely: anyone with both the backup and password (or the phrase) can impersonate your account, and losing both means permanent loss of that identity.
