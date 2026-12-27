#!/usr/bin/env python3
"""Verifies built Android APKs contain native Rust libraries and UniFFI bindings."""
import pathlib
import sys
import zipfile


def check_apk(apk_path: pathlib.Path, required_abis: list[str]) -> list[str]:
    errors: list[str] = []
    if not apk_path.is_file():
        return [f"Missing APK: {apk_path}"]

    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        for abi in required_abis:
            for lib in ("libwhinechat_ffi.so", "libjnidispatch.so", "libsqlcipher.so"):
                entry = f"lib/{abi}/{lib}"
                if entry not in names:
                    errors.append(f"{apk_path.name}: missing {entry}")

        dex_files = sorted(n for n in names if n.startswith("classes") and n.endswith(".dex"))
        if not dex_files:
            errors.append(f"{apk_path.name}: no classes*.dex found")
            return errors

        has_uniffi_cls = False
        has_uniffi_lib = False
        has_native_fn = False
        for dex_name in dex_files:
            data = zf.read(dex_name)
            if b"Luniffi/whinechat_ffi/Whinechat_ffiKt;" in data:
                has_uniffi_cls = True
            if b"UniffiLib" in data:
                has_uniffi_lib = True
            if b"uniffi_whinechat_ffi_fn_func_" in data:
                has_native_fn = True

        if not has_uniffi_cls:
            errors.append(f"{apk_path.name}: classes*.dex missing Luniffi/whinechat_ffi/Whinechat_ffiKt;")
        if not has_uniffi_lib:
            errors.append(f"{apk_path.name}: classes*.dex missing UniffiLib")
        if not has_native_fn:
            errors.append(f"{apk_path.name}: classes*.dex missing uniffi_whinechat_ffi_fn_func_")

    if not errors:
        print(f"[OK] {apk_path.name}: ABIs={required_abis}, UniFFI classes & native bindings verified.")
    return errors


def infer_abis(apk_name: str) -> list[str]:
    lower = apk_name.lower()
    if "universal" in lower:
        return ["arm64-v8a", "armeabi-v7a", "x86_64"]
    if "arm64-v8a" in lower or "arm64" in lower:
        return ["arm64-v8a"]
    if "armeabi-v7a" in lower or "armeabi" in lower:
        return ["armeabi-v7a"]
    if "x86_64" in lower:
        return ["x86_64"]
    # Fallback: detect whichever ABIs exist under lib/ inside the APK.
    return []


def main() -> int:
    targets = [pathlib.Path(arg) for arg in sys.argv[1:]]
    if not targets:
        targets = sorted(pathlib.Path("app/application/build/outputs/apk").rglob("*.apk"))
    if not targets:
        print("ERROR: No APKs found to verify.", file=sys.stderr)
        return 1

    all_errors: list[str] = []
    for apk in targets:
        abis = infer_abis(apk.name)
        if not abis:
            with zipfile.ZipFile(apk, "r") as zf:
                found = sorted({n.split("/")[1] for n in zf.namelist() if n.startswith("lib/") and n.endswith("libwhinechat_ffi.so")})
            abis = found if found else ["arm64-v8a"]
        all_errors.extend(check_apk(apk, abis))

    if all_errors:
        print("APK VERIFICATION FAILED:", file=sys.stderr)
        for err in all_errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print(f"APK verification passed ({len(targets)} APK(s)).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
