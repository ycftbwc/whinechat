#!/usr/bin/env python3
"""Checks Cargo metadata licenses against the FOSS allowlist when cargo is present."""
import json
import subprocess
import sys

ALLOWED_TOKENS = {
    "MIT", "Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "ISC", "MPL-2.0",
    "CC0-1.0", "Unlicense", "Zlib", "Unicode-3.0", "Unicode-DFS-2016",
    "Apache-2.0 WITH LLVM-exception", "GPL-3.0-or-later", "LGPL-2.1-or-later",
    "BSL-1.0", "OpenSSL", "CDLA-Permissive-2.0", "0BSD", "MIT-0",
}

def main() -> int:
    res = subprocess.run(
        ["cargo", "metadata", "--format-version", "1", "--no-deps"],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        print("cargo metadata failed:", res.stderr, file=sys.stderr)
        return 1
    meta = json.loads(res.stdout)
    bad = []
    for pkg in meta.get("packages", []):
        lic = pkg.get("license") or "UNKNOWN"
        # Check OR expressions leniently: pass if at least one branch is allowed.
        parts = [p.strip().strip("()") for p in lic.replace("/", " OR ").split(" OR ")]
        if not any(p in ALLOWED_TOKENS or p.startswith("GPL-3.0") for p in parts):
            bad.append(f"{pkg['name']} {pkg['version']}: {lic}")
    if bad:
        print("Disallowed or missing workspace licenses:", file=sys.stderr)
        for b in bad:
            print("  " + b, file=sys.stderr)
        return 1
    print(f"License check passed for {len(meta.get('packages', []))} workspace crates.")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
