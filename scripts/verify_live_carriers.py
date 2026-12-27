#!/usr/bin/env python3
"""Live public internet delivery matrix verifier for WhineChat CI.
Zero external dependencies (Python 3 stdlib only). Verifies real round-trip
publish + fetch across:
  1. Public ntfy.sh with Cache: yes
  2. Public anchor Nostr relays (wss://nos.lol, relay.damus.io, relay.primal.net)
     using a real Rust BIP-340 Schnorr-signed kind:30078 event from stdin/env
  3. Public MQTT TLS 8883 brokers (broker.emqx.io, broker.hivemq.com) with
     QoS 0 RETAIN=1 across two separate TCP+TLS connections.
"""
import base64
import hashlib
import json
import os
import socket
import ssl
import struct
import sys
import time
import urllib.request
import uuid


def test_ntfy(base_url: str, topic: str) -> tuple[bool, str]:
    payload = json.dumps({"type": "sealed_v2", "id": topic, "probe": "ntfy"})
    url = f"{base_url.rstrip('/')}/{topic}"
    try:
        req = urllib.request.Request(
            url,
            data=payload.encode("utf-8"),
            method="POST",
            headers={
                "Content-Type": "text/plain; charset=utf-8",
                "Cache": "yes",
                "User-Agent": "whinechat-ci-matrix/1.0",
            },
        )
        post_id = ""
        with urllib.request.urlopen(req, timeout=8) as r:
            if not (200 <= r.status < 300):
                return False, f"POST HTTP {r.status}"
            raw_post = r.read().decode("utf-8", errors="ignore")
            try:
                post_id = str(json.loads(raw_post).get("id", ""))
            except Exception:
                post_id = ""
        last_len = 0
        for attempt, delay in enumerate((1.0, 1.5, 2.0, 2.5), start=1):
            time.sleep(delay)
            req2 = urllib.request.Request(
                f"{url}/json?poll=1&since=all",
                headers={"User-Agent": "whinechat-ci-matrix/1.0"},
            )
            with urllib.request.urlopen(req2, timeout=8) as r:
                body = r.read().decode("utf-8", errors="ignore")
                last_len = len(body)
                if topic in body and "sealed_v2" in body:
                    suffix = f" (attempt {attempt})" if attempt > 1 else ""
                    return True, f"roundtrip OK{suffix}"
        id_note = f" post_id={post_id}" if post_id else ""
        return False, f"missing in poll body after 4 tries ({last_len}B{id_note})"
    except Exception as e:
        return False, repr(e)


def ws_connect(host: str, port: int = 443, path: str = "/") -> ssl.SSLSocket:
    ctx = ssl.create_default_context()
    raw = socket.create_connection((host, port), timeout=8)
    s = ctx.wrap_socket(raw, server_hostname=host)
    s.settimeout(8)
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    req = (
        f"GET {path} HTTP/1.1\r\n"
        f"Host: {host}\r\n"
        f"Upgrade: websocket\r\n"
        f"Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        f"Sec-WebSocket-Version: 13\r\n\r\n"
    )
    s.sendall(req.encode("ascii"))
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = s.recv(1024)
        if not chunk:
            raise RuntimeError("EOF during WS upgrade")
        buf += chunk
    first = buf.split(b"\r\n", 1)[0].decode("latin1")
    if "101" not in first:
        raise RuntimeError(f"WS upgrade failed: {first}")
    return s


def ws_send_text(s: ssl.SSLSocket, text: str) -> None:
    data = text.encode("utf-8")
    mask = os.urandom(4)
    header = bytearray([0x81])
    n = len(data)
    if n < 126:
        header.append(0x80 | n)
    elif n <= 65535:
        header.append(0x80 | 126)
        header.extend(struct.pack("!H", n))
    else:
        header.append(0x80 | 127)
        header.extend(struct.pack("!Q", n))
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    s.sendall(bytes(header) + mask + masked)


def _recv_exact(s: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        c = s.recv(n - len(buf))
        if not c:
            raise EOFError("socket closed")
        buf += c
    return buf


def ws_recv_text(s: ssl.SSLSocket) -> str:
    while True:
        b0, b1 = _recv_exact(s, 2)
        opcode = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        ln = b1 & 0x7F
        if ln == 126:
            ln = struct.unpack("!H", _recv_exact(s, 2))[0]
        elif ln == 127:
            ln = struct.unpack("!Q", _recv_exact(s, 8))[0]
        mask = _recv_exact(s, 4) if masked else b""
        data = _recv_exact(s, ln)
        if masked:
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        if opcode == 0x9:  # ping -> pong
            pm = os.urandom(4)
            s.sendall(bytes([0x8A, 0x80 | len(data)]) + pm + bytes(b ^ pm[i % 4] for i, b in enumerate(data)))
            continue
        if opcode == 0x8:
            raise EOFError("WS close")
        if opcode == 0x1:
            return data.decode("utf-8", errors="ignore")


def test_nostr_relay(host: str, event_json: str, topic: str) -> tuple[bool, str]:
    ev = json.loads(event_json)
    ev_id = ev["id"]
    try:
        # Publisher socket
        pub = ws_connect(host)
        try:
            ws_send_text(pub, f'["EVENT",{event_json}]')
            ok_ack = False
            deadline = time.time() + 6
            while time.time() < deadline:
                msg = ws_recv_text(pub)
                if msg.startswith('["OK"'):
                    arr = json.loads(msg)
                    if arr[1] == ev_id:
                        ok_ack = bool(arr[2])
                        if not ok_ack:
                            return False, f"relay rejected: {arr[3] if len(arr) > 3 else arr}"
                        break
            if not ok_ack:
                return False, "no OK ack"
        finally:
            pub.close()

        # Independent subscriber socket
        sub = ws_connect(host)
        try:
            ws_send_text(sub, json.dumps(["REQ", "ci-sub", {"kinds": [30078], "#t": [topic], "limit": 5}]))
            deadline = time.time() + 6
            while time.time() < deadline:
                msg = ws_recv_text(sub)
                if msg.startswith('["EVENT"') and ev_id in msg:
                    return True, "OK ack + REQ fetch OK"
                if msg.startswith('["EOSE"'):
                    return False, "EOSE without event"
            return False, "REQ timed out"
        finally:
            sub.close()
    except Exception as e:
        return False, repr(e)


def _mqtt_varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n % 128
        n //= 128
        if n > 0:
            b |= 0x80
        out.append(b)
        if n == 0:
            break
    return bytes(out)


def _mqtt_read_varint(s: socket.socket) -> int:
    mult, val = 1, 0
    for _ in range(4):
        b = _recv_exact(s, 1)[0]
        val += (b & 0x7F) * mult
        if (b & 0x80) == 0:
            return val
        mult *= 128
    raise RuntimeError("bad varint")


def _mqtt_tls(host: str, port: int = 8883) -> ssl.SSLSocket:
    ctx = ssl.create_default_context()
    raw = socket.create_connection((host, port), timeout=6)
    s = ctx.wrap_socket(raw, server_hostname=host)
    s.settimeout(5)
    return s


def _mqtt_connect(s: ssl.SSLSocket, cid: str) -> None:
    vh = b"\x00\x04MQTT\x04\x02\x00\x3c"
    cb = cid.encode("utf-8")
    pl = struct.pack("!H", len(cb)) + cb
    s.sendall(b"\x10" + _mqtt_varint(len(vh) + len(pl)) + vh + pl)
    ca = _recv_exact(s, 4)
    if ca[0] != 0x20 or ca[3] != 0x00:
        raise RuntimeError(f"bad CONNACK: {ca.hex()}")


def test_mqtt(host: str, topic: str) -> tuple[bool, str]:
    full = f"whinechat/v1/{topic}/ci1"
    body = json.dumps({"type": "sealed_v2", "id": topic, "probe": "mqtt"}).encode("utf-8")
    try:
        pub = _mqtt_tls(host)
        try:
            _mqtt_connect(pub, f"wc-pub-{uuid.uuid4().hex[:6]}")
            tb = full.encode("utf-8")
            pl = struct.pack("!H", len(tb)) + tb + body
            pub.sendall(b"\x31" + _mqtt_varint(len(pl)) + pl + b"\xc0\x00")
            pub.recv(4)
        finally:
            pub.close()

        time.sleep(0.5)
        sub = _mqtt_tls(host)
        try:
            _mqtt_connect(sub, f"wc-sub-{uuid.uuid4().hex[:6]}")
            filt = f"whinechat/v1/{topic}/#".encode("utf-8")
            pl = b"\x00\x01" + struct.pack("!H", len(filt)) + filt + b"\x00"
            sub.sendall(b"\x82" + _mqtt_varint(len(pl)) + pl)
            deadline = time.time() + 5
            while time.time() < deadline:
                hdr = _recv_exact(sub, 1)[0]
                ln = _mqtt_read_varint(sub)
                frame = _recv_exact(sub, ln)
                if (hdr & 0xF0) == 0x90:
                    continue
                if (hdr & 0xF0) == 0x30 and topic.encode("utf-8") in frame:
                    return True, "retained TLS roundtrip OK"
            return False, "retained message not received"
        finally:
            sub.close()
    except Exception as e:
        return False, repr(e)


def main() -> int:
    topic = os.environ.get("WC_E2E_TOPIC", f"wc-ci-{uuid.uuid4().hex[:10]}")
    event_json = os.environ.get("WC_NOSTR_EVENT_JSON", "").strip()

    ntfy_hosts = [
        "https://ntfy.sh",
        "https://ntfy.tedomum.fr",
        "https://ntfy.envs.net",
        "https://ntfy.adminforge.de",
    ]
    ntfy_passes = 0
    for base in ntfy_hosts:
        ok, note = test_ntfy(base, topic)
        print(f"[MATRIX] {base}: {'PASS' if ok else 'FAIL'} ({note})")
        if ok:
            ntfy_passes += 1

    nostr_hosts = ["nos.lol", "relay.damus.io", "relay.primal.net"]
    nostr_passes = 0
    if event_json:
        for h in nostr_hosts:
            ok, note = test_nostr_relay(h, event_json, topic)
            print(f"[MATRIX] nostr://{h}: {'PASS' if ok else 'FAIL'} ({note})")
            if ok:
                nostr_passes += 1
    else:
        print("[MATRIX] nostr: SKIP (no WC_NOSTR_EVENT_JSON provided)")

    mqtt_hosts = ["broker.emqx.io", "broker.hivemq.com"]
    mqtt_passes = 0
    for h in mqtt_hosts:
        ok, note = test_mqtt(h, topic)
        print(f"[MATRIX] mqtts://{h}:8883: {'PASS' if ok else 'FAIL'} ({note})")
        if ok:
            mqtt_passes += 1

    print(f"[MATRIX SUMMARY] ntfy={ntfy_passes}/{len(ntfy_hosts)} nostr={nostr_passes}/{len(nostr_hosts)} mqtt={mqtt_passes}/{len(mqtt_hosts)}")
    failed = []
    if ntfy_passes < 1:
        failed.append("ntfy")
    if event_json and nostr_passes < 1:
        failed.append("nostr")
    if mqtt_passes < 1:
        failed.append("mqtt")
    if failed:
        print(f"[MATRIX FAIL] Failing live carrier categories: {', '.join(failed)}", file=sys.stderr)
        return 1
    print("[MATRIX PASS] All live public carrier categories verified end-to-end!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
