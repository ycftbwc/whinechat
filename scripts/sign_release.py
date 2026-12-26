#!/usr/bin/env python3
"""Signs WhineChat release assets (`SHA256SUMS.txt`, Linux node tarballs,
`instances.json`, and generates a signed `update-manifest.json`) using an
Ed25519 PEM private key supplied via `RELEASE_ED25519_PEM_BASE64`.
Never prints private keys. Exits 0 cleanly when no signing secret is configured."""
import base64
import datetime
import hashlib
import json
import os
import pathlib
import subprocess
import sys
import tempfile

def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()

def sign_raw_ed25519(priv_pem: pathlib.Path, data_path: pathlib.Path) -> bytes:
    with tempfile.NamedTemporaryFile(delete=False) as tmp:
        sig_path = pathlib.Path(tmp.name)
    try:
        subprocess.run(
            ["openssl", "pkeyutl", "-sign", "-inkey", str(priv_pem), "-rawin", "-in", str(data_path), "-out", str(sig_path)],
            check=True,
        )
        return sig_path.read_bytes()
    finally:
        sig_path.unlink(missing_ok=True)

def main() -> int:
    dist = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "dist")
    version = os.environ.get("RELEASE_TAG", "v0.4.0").lstrip("v")
    key_b64 = os.environ.get("RELEASE_ED25519_PEM_BASE64", "").strip()
    if not key_b64:
        print("No RELEASE_ED25519_PEM_BASE64 configured; release assets remain unsigned (checksums only).")
        return 0

    with tempfile.TemporaryDirectory() as td:
        priv = pathlib.Path(td) / "release-ed25519.pem"
        priv.write_bytes(base64.b64decode("".join(key_b64.split())))
        os.chmod(priv, 0o600)
        der_pub = subprocess.check_output(
            ["openssl", "pkey", "-in", str(priv), "-pubout", "-outform", "DER"]
        )
        raw_pub = der_pub[-32:]
        pub_hex = raw_pub.hex()
        print(f"Signing release {version} with Ed25519 pubkey: {pub_hex}")

        # Sign instances.json in place.
        inst_path = dist / "instances.json"
        if inst_path.exists():
            obj = json.loads(inst_path.read_text(encoding="utf-8"))
            obj["release_signer_pubkey_hex"] = pub_hex
            payload_str = json.dumps(obj.get("instances", []), separators=(",", ":"))
            epoch = int(datetime.datetime.now(datetime.timezone.utc).timestamp())
            msg = b"whinechat-instances-v1" + (1).to_bytes(4, "little") + epoch.to_bytes(8, "little") + payload_str.encode("utf-8")
            msg_file = pathlib.Path(td) / "inst_msg.bin"
            msg_file.write_bytes(msg)
            sig = sign_raw_ed25519(priv, msg_file)
            obj["signed_epoch_sec"] = epoch
            obj["signature_hex"] = sig.hex()
            inst_path.write_text(json.dumps(obj, indent=2) + "\n", encoding="utf-8")

        # Sign Linux node tarballs & generate UpdateManifest JSON.
        for tar_name in ("whinechat-node-x86_64-linux-musl.tar.gz", "whinechat-node-aarch64-linux-musl.tar.gz"):
            tar_path = dist / tar_name
            if tar_path.exists():
                sig = sign_raw_ed25519(priv, tar_path)
                (dist / f"{tar_name}.sig").write_bytes(sig)

        apk_path = dist / "application-arm64-v8a-release.apk"
        if apk_path.exists():
            digest = sha256_file(apk_path)
            epoch = int(datetime.datetime.now(datetime.timezone.utc).timestamp())
            target = "android-arm64-v8a"
            cid = f"https://github.com/ycftbwc/whinechat/releases/tag/v{version}"
            msg = (
                b"whinechat-update-v1"
                + version.encode()
                + target.encode()
                + digest.encode()
                + cid.encode()
                + epoch.to_bytes(8, "little")
            )
            mf = pathlib.Path(td) / "upd_msg.bin"
            mf.write_bytes(msg)
            sig = sign_raw_ed25519(priv, mf)
            manifest = {
                "version": version,
                "target": target,
                "sha256_hex": digest,
                "magnet_or_cid": cid,
                "released_epoch_sec": epoch,
                "signer_pubkey": list(raw_pub),
                "signature": list(sig),
            }
            (dist / "update-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

        # Recompute SHA256SUMS.txt covering everything except itself and its signature, then sign it.
        sums_path = dist / "SHA256SUMS.txt"
        lines = []
        for f in sorted(dist.iterdir()):
            if f.is_file() and f.name not in ("SHA256SUMS.txt", "SHA256SUMS.txt.sig"):
                lines.append(f"{sha256_file(f)}  {f.name}")
        sums_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        (dist / "SHA256SUMS.txt.sig").write_bytes(sign_raw_ed25519(priv, sums_path))
        print("Release signatures written successfully.")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
