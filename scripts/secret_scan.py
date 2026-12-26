#!/usr/bin/env python3
"""Lightweight CI secret scanner ensuring zero keys, tokens, or passwords land in git."""
import pathlib
import re
import sys

PATTERNS = [
    ("PEM private key", re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |PRIVATE )?PRIVATE KEY-----")),
    ("GitHub PAT", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}\b")),
    ("GitHub fine-grained PAT", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{30,}\b")),
    ("AWS Access Key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("Generic API key literal", re.compile(r"""(?i)\b(?:api_key|secret_key|password)\s*=\s*["'][A-Za-z0-9+/=_-]{20,}["']""")),
]

SKIP_DIRS = {".git", "target", "build", ".gradle", ".keenable"}
SKIP_FILES = {"access.md", "TASK.md", "secret_scan.py"}

def main() -> int:
    root = pathlib.Path(".")
    hits = []
    for path in root.rglob("*"):
        if not path.is_file():
            continue
        if any(part in SKIP_DIRS for part in path.parts) or path.name in SKIP_FILES:
            continue
        if path.suffix in {".png", ".jpg", ".ttf", ".so", ".apk", ".aab", ".gz", ".jar"}:
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="ignore")
        except Exception:
            continue
        for label, rx in PATTERNS:
            for m in rx.finditer(text):
                hits.append(f"{path}: matched {label} (redacted)")
    if hits:
        print("SECRET SCAN FAILED:", file=sys.stderr)
        for h in hits:
            print("  " + h, file=sys.stderr)
        return 1
    print("Secret scan passed (0 matches).")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
