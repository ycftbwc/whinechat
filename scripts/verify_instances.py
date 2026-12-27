#!/usr/bin/env python3
"""Fetches official public carrier directories, live-probes reachability,
enforces anonymous-only minimums, and updates core/data/instances.json and
docs/instances.md. Run in CI (Phase F and weekly scheduled workflow)."""
import concurrent.futures
import datetime
import json
import pathlib
import re
import socket
import ssl
import sys
import time
import urllib.request

TIMEOUT = 4.0

SOURCES = {
    "trackers_udp": "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt",
    "trackers_udp_all": "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_udp.txt",
    "trackers_https": "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_https.txt",
    "trackers_http": "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_http.txt",
    "trackers_ws": "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_all_ws.txt",
    "stun": "https://raw.githubusercontent.com/pradt2/always-online-stun/master/valid_hosts.txt",
    "nostr_api": "https://nostr-relays.com/download?set=directory&format=txt&status=online",
    "ygg_us": "https://raw.githubusercontent.com/yggdrasil-network/public-peers/master/north-america/united-states.md",
    "ygg_de": "https://raw.githubusercontent.com/yggdrasil-network/public-peers/master/europe/germany.md",
    "kubo_autoconf": "https://conf.ipfs-mainnet.org/autoconf.json",
    "boxo_fallbacks": "https://raw.githubusercontent.com/ipfs/boxo/main/autoconf/fallbacks.go",
    "tor_pt": "https://gitlab.torproject.org/tpo/applications/tor-browser-build/-/raw/main/projects/tor-expert-bundle/pt_config.json",
    "tor_pt_mirror": "https://raw.githubusercontent.com/center2055/OnionHop/master/OnionHop/tor/pluggable_transports/pt_config.json",
    "i2pd_cfg": "https://raw.githubusercontent.com/PurpleI2P/i2pd/openssl/libi2pd/Config.cpp",
    "ntfy_docs": "https://docs.ntfy.sh/integrations/",
}

def fetch_text(url: str) -> str:
    candidates = [url]
    m = re.match(r"^https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$", url)
    if m:
        org, repo, ref, path = m.groups()
        candidates.append(f"https://cdn.jsdelivr.net/gh/{org}/{repo}@{ref}/{path}")
    last_err = None
    for cand in candidates:
        for attempt in range(2):
            try:
                req = urllib.request.Request(cand, headers={"User-Agent": "whinechat-instance-verifier/1.0"})
                with urllib.request.urlopen(req, timeout=10) as r:
                    return r.read().decode("utf-8", errors="ignore")
            except Exception as e:
                last_err = e
                if attempt == 0:
                    time.sleep(1.0)
    raise last_err if last_err is not None else RuntimeError(f"Failed to fetch {url}")

def probe_tcp(host: str, port: int) -> bool:
    try:
        with socket.create_connection((host, port), timeout=TIMEOUT):
            return True
    except Exception:
        return False

def probe_tls(host: str, port: int = 443) -> bool:
    try:
        ctx = ssl.create_default_context()
        with socket.create_connection((host, port), timeout=TIMEOUT) as sock:
            with ctx.wrap_socket(sock, server_hostname=host):
                return True
    except Exception:
        return False

def probe_https(url: str) -> bool:
    for method in ("HEAD", "GET"):
        try:
            req = urllib.request.Request(url, method=method, headers={"User-Agent": "whinechat-instance-verifier/1.0"})
            with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
                return 200 <= r.status < 500
        except urllib.error.HTTPError as e:
            return 200 <= e.code < 500
        except Exception:
            if method == "HEAD":
                continue
            return False
    return False

def probe_udp_tracker(url: str) -> bool:
    try:
        hp = url.split("://", 1)[1].split("/", 1)[0]
        host, port_s = hp.rsplit(":", 1)
        tx = b"\x00\x00\x03\x09"
        pkt = b"\x00\x00\x04\x17\x27\x10\x19\x80\x00\x00\x00\x00" + tx
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(TIMEOUT)
        s.sendto(pkt, (host, int(port_s)))
        data, _ = s.recvfrom(64)
        s.close()
        return len(data) >= 16 and data[:8] == b"\x00\x00\x00\x00" + tx
    except Exception:
        return False

def probe_udp_stun(host_port: str) -> bool:
    try:
        host, port_s = host_port.rsplit(":", 1)
        port = int(port_s)
        tx = b"\x01\x02\x03\x04\x05\x06\x07\x08\x09\x0a\x0b\x0c"
        pkt = b"\x00\x01\x00\x00\x21\x12\xa4\x42" + tx
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(TIMEOUT)
        s.sendto(pkt, (host, port))
        data, _ = s.recvfrom(512)
        s.close()
        return len(data) >= 20 and data[:2] == b"\x01\x01"
    except Exception:
        return False

def main() -> int:
    strict = "--strict" in sys.argv
    now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    entries = []
    counts = {}

    # 1. Mainline DHT canonical routers (verified DNS resolve).
    dht_routers = [
        "router.bittorrent.com:6881",
        "router.utorrent.com:6881",
        "dht.transmissionbt.com:6881",
        "dht.libtorrent.org:25401",
        "dht.aelitis.com:6881",
        "router.silotis.us:6881",
    ]
    live_dht = []
    for r in dht_routers:
        host = r.split(":")[0]
        try:
            socket.getaddrinfo(host, None)
            live_dht.append(r)
            entries.append({"id": f"dht:{host}", "kind": "mainline_dht", "address": r, "operator": host, "country": "GLOBAL"})
        except Exception:
            pass
    counts["mainline_dht"] = len(live_dht)

    # 2. STUN servers (non-Google-first).
    try:
        raw_stun = [l.strip() for l in fetch_text(SOURCES["stun"]).splitlines() if ":" in l and "google" not in l.lower()][:50]
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as ex:
            live_stun = [hp for hp, ok in zip(raw_stun, ex.map(probe_udp_stun, raw_stun)) if ok][:30]
        for hp in live_stun:
            host = hp.split(":")[0]
            entries.append({"id": f"stun:{host}", "kind": "stun", "address": hp, "operator": host, "country": "GLOBAL"})
        counts["stun"] = len(live_stun)
    except Exception as e:
        print("STUN fetch failed:", e, file=sys.stderr)
        counts["stun"] = 0

    # 3. BitTorrent Trackers across all 4 schemes (ngosang/trackerslist, live-probed).
    tracker_counts = {"udp": 0, "https": 0, "http": 0, "wss": 0}
    seen_tr = set()

    def add_trackers(urls, scheme_key, limit):
        for t in urls:
            if t in seen_tr or tracker_counts[scheme_key] >= limit:
                continue
            seen_tr.add(t)
            host = t.split("://", 1)[1].split("/", 1)[0].split(":")[0]
            entries.append({"id": f"tracker:{host}:{scheme_key}", "kind": "bt_tracker", "address": t, "operator": host, "country": "GLOBAL"})
            tracker_counts[scheme_key] += 1

    try:
        raw_udp = []
        for k in ("trackers_udp", "trackers_udp_all"):
            try:
                raw_udp.extend(l.strip() for l in fetch_text(SOURCES[k]).splitlines() if l.strip().startswith("udp://"))
            except Exception as inner:
                print(f"UDP tracker source {k} note:", inner, file=sys.stderr)
        raw_udp = list(dict.fromkeys(raw_udp))[:40]
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
            live_udp = [u for u, ok in zip(raw_udp, ex.map(probe_udp_tracker, raw_udp)) if ok]
        add_trackers(live_udp, "udp", 20)
    except Exception as e:
        print("UDP tracker note:", e, file=sys.stderr)

    try:
        raw_https = [l.strip() for l in fetch_text(SOURCES["trackers_https"]).splitlines() if l.strip().startswith("https://")][:25]
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
            live_https = [u for u, ok in zip(raw_https, ex.map(probe_https, raw_https)) if ok]
        add_trackers(live_https, "https", 10)
    except Exception as e:
        print("HTTPS tracker note:", e, file=sys.stderr)

    try:
        raw_http = [l.strip() for l in fetch_text(SOURCES["trackers_http"]).splitlines() if l.strip().startswith("http://")][:20]
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
            live_http = [u for u, ok in zip(raw_http, ex.map(probe_https, raw_http)) if ok]
        add_trackers(live_http, "http", 5)
    except Exception as e:
        print("HTTP tracker note:", e, file=sys.stderr)

    try:
        raw_ws = [l.strip() for l in fetch_text(SOURCES["trackers_ws"]).splitlines() if l.strip().startswith("wss://")][:20]
        def check_ws(u: str) -> bool:
            host_port = u[6:].split("/", 1)[0]
            if ":" in host_port and not host_port.startswith("["):
                h, ps = host_port.rsplit(":", 1)
                return probe_tls(h, int(ps))
            return probe_tls(host_port, 443)
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
            live_ws = [u for u, ok in zip(raw_ws, ex.map(check_ws, raw_ws)) if ok]
        add_trackers(live_ws, "wss", 5)
    except Exception as e:
        print("WSS tracker note:", e, file=sys.stderr)

    counts["bt_tracker"] = sum(tracker_counts.values())
    counts["bt_tracker_schemes"] = tracker_counts

    # 4. Nostr WSS relays (live TLS 443 probe).
    try:
        raw_nostr = [l.strip() for l in fetch_text(SOURCES["nostr_api"]).splitlines() if l.strip().startswith("wss://")][:50]
        def check_wss(u: str) -> bool:
            host = u[6:].split("/", 1)[0].split(":")[0]
            return probe_tls(host, 443)
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as ex:
            live_nostr = [u for u, ok in zip(raw_nostr, ex.map(check_wss, raw_nostr)) if ok][:30]
        for u in live_nostr:
            host = u[6:].split("/", 1)[0].split(":")[0]
            entries.append({"id": f"nostr:{host}", "kind": "nostr", "address": u, "operator": host, "country": "GLOBAL"})
        counts["nostr"] = len(live_nostr)
    except Exception as e:
        print("Nostr fetch failed:", e, file=sys.stderr)
        counts["nostr"] = 0

    # 5. libp2p / IPFS official autoconf + boxo fallbacks.
    try:
        maddrs = set()
        for src_key in ("kubo_autoconf", "boxo_fallbacks"):
            try:
                body = fetch_text(SOURCES[src_key])
                maddrs.update(re.findall(r'/dnsaddr/[^"\'\s]+', body))
            except Exception as inner:
                print(f"IPFS {src_key} note:", inner, file=sys.stderr)
        for idx, m in enumerate(sorted(maddrs)):
            entries.append({"id": f"libp2p:{idx}", "kind": "libp2p", "address": m, "operator": "ipfs/libp2p", "country": "GLOBAL"})
        counts["libp2p"] = len(maddrs)
    except Exception as e:
        print("IPFS fetch failed:", e, file=sys.stderr)
        counts["libp2p"] = 0

    # 6. Yggdrasil peers (US + DE sample).
    try:
        raw_ygg = []
        for k in ("ygg_us", "ygg_de"):
            raw_ygg += re.findall(r"`((?:tcp|tls)://[^`\s]+)`", fetch_text(SOURCES[k]))
        raw_ygg = list(dict.fromkeys(raw_ygg))[:45]
        def check_ygg(u: str) -> bool:
            rest = u.split("://", 1)[1].split("?", 1)[0]
            if rest.startswith("["):
                return False
            host, port_s = rest.rsplit(":", 1)
            return probe_tcp(host, int(port_s))
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as ex:
            ygg_live = [u for u, ok in zip(raw_ygg, ex.map(check_ygg, raw_ygg)) if ok][:25]
        for u in ygg_live:
            host = u.split("://", 1)[1].split(":")[0]
            entries.append({"id": f"ygg:{host}", "kind": "yggdrasil", "address": u, "operator": host, "country": "GLOBAL"})
        counts["yggdrasil"] = len(ygg_live)
    except Exception as e:
        print("Yggdrasil fetch failed:", e, file=sys.stderr)
        counts["yggdrasil"] = 0

    # 7. Anonymous public MQTT brokers (TLS 8883 probed).
    mqtt_candidates = [
        ("test.mosquitto.org", 8883, "Eclipse Foundation"),
        ("broker.emqx.io", 8883, "EMQX"),
        ("broker.hivemq.com", 8883, "HiveMQ"),
    ]
    live_mqtt = []
    for host, port, op in mqtt_candidates:
        if probe_tls(host, port):
            addr = f"tls://{host}:{port}"
            live_mqtt.append(addr)
            entries.append({"id": f"mqtt:{host}", "kind": "mqtt", "address": addr, "operator": op, "country": "GLOBAL"})
    counts["mqtt"] = len(live_mqtt)

    # 8. Public ntfy servers (official + community entries from docs.ntfy.sh/integrations).
    ntfy_urls = {"https://ntfy.sh"}
    try:
        html = fetch_text(SOURCES["ntfy_docs"])
        for u in re.findall(r'https://[a-zA-Z0-9.-]*ntfy[a-zA-Z0-9.-]*/?', html):
            clean = u.rstrip("/")
            if clean.startswith("https://") and "docs." not in clean and "github." not in clean:
                ntfy_urls.add(clean)
    except Exception as e:
        print("ntfy docs fetch note:", e, file=sys.stderr)
    ntfy_list = sorted(ntfy_urls)[:15]
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        live_ntfy = [u for u, ok in zip(ntfy_list, ex.map(probe_https, ntfy_list)) if ok]
    for u in live_ntfy:
        host = u.split("://", 1)[1].split("/", 1)[0]
        entries.append({"id": f"ntfy:{host}", "kind": "ntfy", "address": u, "operator": host, "country": "GLOBAL"})
    counts["ntfy"] = len(live_ntfy)

    # 9. Tor default built-in bridge lines from Tor Project pt_config.json (or mirror when GitLab 403s).
    tor_count = 0
    for src_key in ("tor_pt", "tor_pt_mirror"):
        try:
            pt = json.loads(fetch_text(SOURCES[src_key]))
            bridges = pt.get("bridges", {})
            for kind, lines in bridges.items():
                for idx, line in enumerate(lines[:10]):
                    entries.append({"id": f"tor:{kind}:{idx}", "kind": f"tor_{kind}", "address": line, "operator": f"tor-{src_key}", "country": "GLOBAL"})
                    tor_count += 1
            if tor_count > 0:
                break
        except Exception as e:
            print(f"Tor {src_key} note:", e, file=sys.stderr)
    counts["tor_bridges"] = tor_count

    # 10. I2P reseed HTTPS endpoints from PurpleI2P/i2pd Config.cpp.
    try:
        cfg_src = fetch_text(SOURCES["i2pd_cfg"])
        reseed_urls = sorted(set(re.findall(r'https://[a-zA-Z0-9.:-]+(?:reseed|i2pseed|i2p)[a-zA-Z0-9.:/-]*/', cfg_src)))[:20]
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
            live_reseed = [u for u, ok in zip(reseed_urls, ex.map(probe_https, reseed_urls)) if ok]
        for u in live_reseed:
            host = u.split("://", 1)[1].split("/", 1)[0]
            entries.append({"id": f"i2p:{host}", "kind": "i2p_reseed", "address": u, "operator": host, "country": "GLOBAL"})
        counts["i2p_reseed"] = len(live_reseed)
    except Exception as e:
        print("I2P reseed fetch failed:", e, file=sys.stderr)
        counts["i2p_reseed"] = 0

    out_json = {
        "schema_version": 1,
        "generated_at": now_iso,
        "release_signer_pubkey_hex": "",
        "signature_hex": "",
        "counts": counts,
        "instances": entries,
    }
    pathlib.Path("core/data/instances.json").write_text(json.dumps(out_json, indent=2) + "\n", encoding="utf-8")

    tr_sc = counts.get("bt_tracker_schemes", {})
    tr_label = f"UDP {tr_sc.get('udp',0)} / HTTPS {tr_sc.get('https',0)} / HTTP {tr_sc.get('http',0)} / WSS {tr_sc.get('wss',0)}"
    md = [
        "# Public Infrastructure & Instance Lists",
        "",
        f"> Last live-verified in CI: **{now_iso}** (unsigned pending release signing key).",
        "",
        "## Live Pool Summary",
        "",
        "| Transport / Service | Live Verified Count | Source |",
        "|---|---|---|",
        f"| BitTorrent Mainline DHT | {counts.get('mainline_dht', 0)} | Official canonical routers (DNS verified) |",
        f"| STUN (non-Google-first) | {counts.get('stun', 0)} | `pradt2/always-online-stun` (UDP Binding probed) |",
        f"| BitTorrent Trackers ({tr_label}) | {counts.get('bt_tracker', 0)} | `ngosang/trackerslist` (live-probed UDP/HTTPS/HTTP/WSS) |",
        f"| Nostr Relays (WSS) | {counts.get('nostr', 0)} | `nostr-relays.com` (TLS 443 probed) |",
        f"| libp2p / IPFS Bootstrap | {counts.get('libp2p', 0)} | `ipfs/kubo` `fallbacks.go` |",
        f"| Yggdrasil Public Peers | {counts.get('yggdrasil', 0)} | `yggdrasil-network/public-peers` (TCP probed) |",
        f"| Anonymous MQTT (TLS 8883) | {counts.get('mqtt', 0)} | Official public brokers (TLS probed) |",
        f"| Public ntfy Servers | {counts.get('ntfy', 0)} | `docs.ntfy.sh/integrations` (HTTPS probed) |",
        f"| Tor Default Bridges | {counts.get('tor_bridges', 0)} | Tor Project `pt_config.json` |",
        f"| I2P Reseed Servers | {counts.get('i2p_reseed', 0)} | `PurpleI2P/i2pd` `Config.cpp` (HTTPS probed) |",
        "",
        "## Carriers Audited & Skipped",
        "",
        "- Matrix public homeservers: skipped (identifying signup/CAPTCHA on most hosts).",
        "- XMPP public servers: skipped (registration/anti-abuse barriers on most hosts).",
        "- IRC networks: skipped (SASL/email/throttling restrictions on mobile/anonymous peers).",
        "- Reticulum / cjdns / Veilid: skipped in v0.1 (documented in `ARCHITECTURE.md`).",
        "- Dead-drop paste hosts: skipped by default pending per-host ToS audit.",
        "",
    ]
    pathlib.Path("docs/instances.md").write_text("\n".join(md), encoding="utf-8")
    print("Verified counts:", json.dumps(counts))

    if strict:
        mins = {"stun": 15, "nostr": 15, "bt_tracker": 15, "mainline_dht": 4, "libp2p": 4}
        failed = [f"{k}={counts.get(k,0)}<{v}" for k, v in mins.items() if counts.get(k, 0) < v]
        if failed:
            print("POOL BELOW MINIMUM:", ", ".join(failed), file=sys.stderr)
            return 1
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
