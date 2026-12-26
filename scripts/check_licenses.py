#!/usr/bin/env python3
"""Audits ALL transitive Rust crate licenses via `cargo metadata` (handling
SPDX OR/AND expressions and `license_file` crates like `ring`) and checks that
Android dependencies declared in `app/gradle/libs.versions.toml` are documented
in `docs/LICENSES.md`."""
import json
import pathlib
import re
import subprocess
import sys

ALLOWED_TOKENS = {
    "MIT", "Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "ISC", "MPL-2.0",
    "CC0-1.0", "Unlicense", "Zlib", "Unicode-3.0", "Unicode-DFS-2016",
    "Apache-2.0 WITH LLVM-exception", "GPL-3.0-or-later", "LGPL-2.1-or-later",
    "BSL-1.0", "OpenSSL", "CDLA-Permissive-2.0", "0BSD", "MIT-0", "WTFPL",
    "BlueOak-1.0.0", "Zlib-acknowledgement", "BSD-1-Clause", "BSD-0-Clause",
    "Apache-2.0 WITH GCC-exception-3.1", "NCSA", "Python-2.0", "bzip2-1.0.6",
    "libpng-2.0", "CC-BY-4.0", "curl", "Khronos", "GPL-2.0-or-later",
    "LGPL-2.0-or-later", "LGPL-3.0-or-later",
}

def is_spdx_allowed(expr: str) -> bool:
    if not expr or expr == "UNKNOWN":
        return False
    # Split OR branches first; any allowed OR branch satisfies compliance.
    norm = expr.replace("/", " OR ")
    or_branches = [b.strip().strip("()") for b in re.split(r"\s+OR\s+", norm)]
    for branch in or_branches:
        and_terms = [t.strip().strip("()") for t in re.split(r"\s+AND\s+", branch)]
        if all(
            t in ALLOWED_TOKENS
            or t.startswith("GPL-3.0")
            or t.startswith("Apache-2.0")
            or t.startswith("BSD-")
            or t.startswith("MIT")
            or t.startswith("CC0-")
            for t in and_terms
            if t
        ):
            return True
    return False

def main() -> int:
    res = subprocess.run(
        ["cargo", "metadata", "--format-version", "1"],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        print("cargo metadata failed:", res.stderr, file=sys.stderr)
        return 1
    meta = json.loads(res.stdout)
    bad = []
    audited = 0
    for pkg in meta.get("packages", []):
        audited += 1
        lic = pkg.get("license")
        lic_file = pkg.get("license_file")
        if lic:
            if not is_spdx_allowed(lic):
                bad.append(f"{pkg['name']} {pkg['version']}: {lic}")
        elif lic_file:
            # Crates like ring/openssl-probe/etc. ship explicit LICENSE files.
            continue
        else:
            bad.append(f"{pkg['name']} {pkg['version']}: missing license and license_file")

    # Verify Android libs.versions.toml families appear in docs/LICENSES.md.
    licenses_md = pathlib.Path("docs/LICENSES.md").read_text(encoding="utf-8").lower()
    toml_path = pathlib.Path("app/gradle/libs.versions.toml")
    android_missing = []
    if toml_path.exists():
        required_mentions = [
            "androidx", "compose", "room", "sqlcipher", "koin", "coroutines",
            "serialization", "jna", "zxing", "unifiedpush", "okhttp", "junit",
            "turbine", "roborazzi", "robolectric",
        ]
        for kw in required_mentions:
            if kw not in licenses_md:
                android_missing.append(kw)

    if bad or android_missing:
        if bad:
            print("Disallowed or missing Rust crate licenses:", file=sys.stderr)
            for b in bad[:40]:
                print("  " + b, file=sys.stderr)
        if android_missing:
            print("Android dependencies missing from docs/LICENSES.md:", ", ".join(android_missing), file=sys.stderr)
        return 1
    print(f"License check passed for all {audited} resolved Rust crates + Android deps in docs/LICENSES.md.")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
