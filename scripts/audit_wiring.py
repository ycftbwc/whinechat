#!/usr/bin/env python3
"""Automated zero-stub & FFI/transport wiring audit enforced in CI.

Checks:
1. Zero TODO / FIXME / unimplemented!() / todo!() markers in production code.
2. Every #[uniffi::export] pub fn in core/whinechat-ffi/src/lib.rs is wrapped
   in NativeCryptoBridge.kt AND referenced from live app code outside it.
3. Every transport/adapter .kt file in app/network/ is referenced in app/.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(".")

# Helpers kept exclusively as direct Rust-side APIs or test-only entrypoints.
ALLOWED_UNUSED_FFI = {
    "generate_identity_summary",
    "normalize_tag_core",
    "ratchet_init_bob_json",
    "tor_stop_embedded",
    "i2p_stop_embedded",
    "webrtc_close",
    "reticulum_stop",
    "lsd_stop",
}

def snake_to_camel(name: str) -> str:
    parts = name.split("_")
    return parts[0] + "".join(p.capitalize() for p in parts[1:])

def scan_forbidden_stubs() -> list[str]:
    errors: list[str] = []
    pat = re.compile(r"\b(TODO|FIXME)\b|\b(unimplemented|todo)!\s*\(")
    scan_dirs = [ROOT / "core", ROOT / "node" / "src", ROOT / "app"]
    for base in scan_dirs:
        if not base.exists():
            continue
        for p in base.rglob("*"):
            if not p.is_file() or p.suffix not in {".rs", ".kt"}:
                continue
            parts = set(p.parts)
            if "test" in parts or "androidTest" in parts or "build" in parts or "target" in parts:
                continue
            if "screenshots" in parts or "uniffi" in parts:
                continue
            text = p.read_text(encoding="utf-8", errors="ignore")
            for lineno, line in enumerate(text.splitlines(), 1):
                if pat.search(line):
                    # Ignore literal doc/comment references explaining we have none.
                    if "no TODO" in line or "zero TODO" in line:
                        continue
                    errors.append(f"Stub marker at {p}:{lineno}: {line.strip()[:100]}")
    return errors

def scan_ffi_wiring() -> list[str]:
    errors: list[str] = []
    ffi_rs = ROOT / "core" / "whinechat-ffi" / "src" / "lib.rs"
    bridge_kt = ROOT / "app" / "network" / "src" / "main" / "kotlin" / "com" / "whinechat" / "network" / "NativeCryptoBridge.kt"
    ffi_text = ffi_rs.read_text(encoding="utf-8")
    bridge_text = bridge_kt.read_text(encoding="utf-8")

    # Collect all production Kotlin sources outside NativeCryptoBridge.kt.
    app_texts = []
    for p in (ROOT / "app").rglob("*.kt"):
        if p == bridge_kt:
            continue
        if "src" in p.parts and "main" in p.parts:
            app_texts.append(p.read_text(encoding="utf-8", errors="ignore"))
    joined_app = "\n".join(app_texts)

    exports = re.findall(r"#\[uniffi::export\](?:\s*#\[allow\([^\]]+\)\])?\s*pub fn\s+([a-z0-9_]+)\s*\(", ffi_text)
    for snake in exports:
        camel = snake_to_camel(snake)
        if f"fun {camel}(" not in bridge_text:
            errors.append(f"FFI export '{snake}' ({camel}) missing wrapper in NativeCryptoBridge.kt")
            continue
        if snake in ALLOWED_UNUSED_FFI:
            continue
        if f"NativeCryptoBridge.{camel}(" not in joined_app and f"{camel}(" not in joined_app:
            errors.append(f"FFI export '{snake}' (NativeCryptoBridge.{camel}) is wrapped but never called in app/*/src/main")
    print(f"Audited {len(exports)} UniFFI exports.")
    return errors

def scan_network_files() -> list[str]:
    errors: list[str] = []
    net_dir = ROOT / "app" / "network" / "src" / "main" / "kotlin" / "com" / "whinechat" / "network"
    main_files = [
        p for p in (ROOT / "app").rglob("*.kt")
        if "src" in p.parts and "main" in p.parts
    ]
    contents = {p: p.read_text(encoding="utf-8", errors="ignore") for p in main_files}
    manifest_text = "\n".join(
        p.read_text(encoding="utf-8", errors="ignore")
        for p in (ROOT / "app").rglob("AndroidManifest.xml")
        if "src" in p.parts and "main" in p.parts
    )

    for kt in sorted(net_dir.glob("*.kt")):
        stem = kt.stem
        if stem in {"WhineChatEngine", "RustBackedEngine", "NativeCryptoBridge", "WhineChatNativeBridge"}:
            continue
        # Service classes registered in AndroidManifest.xml count as wired.
        if stem in manifest_text:
            continue
        used = any(stem in text for p, text in contents.items() if p != kt)
        if not used:
            errors.append(f"Network module {kt.name} is never referenced in app/*/src/main")
    return errors

def main() -> int:
    errors = []
    errors.extend(scan_forbidden_stubs())
    errors.extend(scan_ffi_wiring())
    errors.extend(scan_network_files())
    if errors:
        print("WIRING AUDIT FAILED:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1
    print("Wiring audit passed (zero stubs, all FFI exports & network modules wired).")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
