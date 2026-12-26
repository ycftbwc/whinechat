# Node Operator Guide (Android & Linux)

## 1. Choosing a Tier

- **Helper (default, zero setup):** Low-power mesh participant. No foreground service, no open ports, no mobile data relaying for strangers.
- **Full Node (Android, opt-in):** Only offered when your network actually accepts incoming connections (verified via AutoNAT dial-back from >= 2 unrelated peers + multi-STUN). Opens ports via UPnP/NAT-PMP/PCP, runs a battery-aware foreground service, enables DHT server, circuit relay, rendezvous, and personal/group mailbox storage. Downgrade back to Helper in one tap.
- **Always-on Full Node (Recommended):**
  - **Linux headless node (`whinechat-node`)** on a Raspberry Pi, home server, or VPS. Most reliable option.
  - **Spare Android phone** plugged into power on Wi-Fi using **"Use this device as a dedicated node"** during onboarding.

## 2. Linux Node Setup (x86_64 & ARM64 / Raspberry Pi)

1. Download the release archive (`whinechat-node-<arch>-linux-musl.tar.gz`), `SHA256SUMS.txt`, and `SHA256SUMS.txt.sig` from GitHub Releases.
2. Verify checksum and signature against the pinned project release key:
   ```sh
   sha256sum -c SHA256SUMS.txt --ignore-missing
   ```
3. Inspect `node/install.sh` before running it (manual steps are also provided inside the script):
   ```sh
   sudo sh node/install.sh --binary ./whinechat-node --config node/config.example.toml
   ```
   The installer creates an unprivileged `whinechat` user, copies the binary to `/usr/local/bin/whinechat-node`, installs `/etc/whinechat/config.toml`, and enables the hardened `systemd` unit (`node/systemd/whinechat-node.service`).
4. Check status in plain language:
   ```sh
   whinechat-node status
   ```
5. Pair with your Android app (offline on LAN or via QR):
   ```sh
   whinechat-node pair
   ```
   Scan the displayed QR code (or enter the short pairing code) inside **Settings -> Linked nodes -> Pair node**. You can then set this node as your **personal mailbox node** for long-retention offline messages.
6. Updates are verified against the pinned signing key. Automatic updates stay **off** unless explicitly enabled in `config.toml`; run `whinechat-node update` to update manually.

> **VPS / Operator Note:** Cloud hosting providers can suspend or remove relay nodes. Do not rely on any single provider; independent community operators across diverse networks keep the ecosystem resilient.

## 3. Android Full Node & Manual Port-Forward Helper

- Open **Network -> Network health**. If your router blocks automatic port mapping (UPnP/NAT-PMP/PCP), the wizard shows your gateway IP, exact TCP/UDP port, and IPv6 firewall guidance, with a **Test now** button that triggers real peer dial-back.
- One-tap **Downgrade to Helper** closes port mappings, stops the foreground service, and clears relay duties immediately.

## 4. OEM Battery / Background Limits (Android)

Android phones aggressively pause background BLE/Mesh and dedicated nodes. Honest best-effort tips:
- **Xiaomi (MIUI / HyperOS):** App info -> Battery saver -> *No restrictions*; enable *Autostart*; lock app in Recents.
- **Samsung (One UI):** Device care -> Battery -> Background usage limits -> add WhineChat to *Never sleeping apps*.
- **OnePlus / Oppo / Realme:** Battery -> App battery management -> allow background activity and auto-launch.
- **Huawei / Honor:** App launch -> switch to *Manage manually* (allow auto-launch, secondary launch, run in background).

Even with these settings, phones remain less reliable servers than a Linux machine or Raspberry Pi.

## 5. Disclosure & Legal Note

Running a Full Node or public bridge exposes your IP address to peers you serve, increases battery/power and data usage, and forwards end-to-end encrypted traffic you cannot read. In some jurisdictions, operating relays or circumvention bridges carries legal obligations or risks. You can keep **Never be a Full Node** enabled in Settings at any time.
