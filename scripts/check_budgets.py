#!/usr/bin/env python3
"""Enforces WhineChat APK, native-lib, and Linux binary size budgets in CI."""
import pathlib
import sys

APK_ARM64_LIMIT = 35 * 1024 * 1024
# Raised from 20 MB -> 26 MB in v0.5.0 because libwhinechat_ffi.so now embeds
# openmls, libp2p, arti-client Tor, emissary-core I2P, str0m WebRTC, wtransport
# HTTP/3, and Reticulum (measured arm64-v8a: 21.33 MB; APK: 27.39 MB / 35 MB).
SO_LIMIT = 26 * 1024 * 1024
NODE_BIN_LIMIT = 25 * 1024 * 1024

def check_max(path: pathlib.Path, limit: int, label: str, errors: list[str]) -> None:
    size = path.stat().st_size
    status = "OK" if size <= limit else "OVER BUDGET"
    print(f"[{status}] {label} ({path.name}): {size / 1048576:.2f} MB / {limit / 1048576:.2f} MB")
    if size > limit:
        errors.append(f"{label} exceeded budget: {size} > {limit}")

def main() -> int:
    errors: list[str] = []
    checked = 0
    for apk in sorted(pathlib.Path("app/application/build/outputs/apk").rglob("*release*.apk")):
        check_max(apk, APK_ARM64_LIMIT, "Android release APK", errors)
        checked += 1
    for so in sorted(pathlib.Path("app/network/src/main/jniLibs").rglob("libwhinechat_ffi.so")):
        check_max(so, SO_LIMIT, f"Native lib ({so.parent.name})", errors)
        checked += 1
    for b in sorted(pathlib.Path(".").rglob("whinechat-node")):
        if "target" in b.parts and b.is_file() and b.stat().st_size > 100_000:
            check_max(b, NODE_BIN_LIMIT, "Linux node binary", errors)
            checked += 1
    if checked == 0:
        print("No built artifacts found yet to check.")
        return 0
    if errors:
        print("BUDGET GATE FAILED:", *errors, sep="\n  ", file=sys.stderr)
        return 1
    print(f"Budget check passed ({checked} artifacts).")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
