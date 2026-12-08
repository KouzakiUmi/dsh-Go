#!/usr/bin/env python3
"""Prepare Android runtime assets from an installed/source APK for inherited-runtime builds.

This extracts only the manifest, base rootfs archive and JNI libraries declared by the
manifest. User data stays on-device and is migrated separately with the documented,
reversible rootfs copy procedure. The generated output is replaced only after every
member has passed size and SHA-256 verification.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent.parent
SHA256 = re.compile(r"[0-9a-f]{64}")
ARCHIVE_SUFFIXES = (".tar.xz", ".tar.gz")
REQUIRED_JNI = ("libproot.so", "libproot-loader.so", "libtalloc.so", "libandroid-shmem.so")


def digest(path: Path) -> str:
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
    return value.hexdigest()


def safe_archive_name(name: object, kind: str, abi: str) -> str:
    if not isinstance(name, str) or Path(name).name != name or "/" in name or "\\" in name or ".." in name:
        raise ValueError(f"invalid {kind} archive filename")
    allowed = {f"{kind}-{abi}{suffix}" for suffix in ARCHIVE_SUFFIXES}
    if name not in allowed:
        raise ValueError(f"unexpected {kind} archive filename for {abi}")
    return name


def safe_jni_name(name: object) -> str:
    if not isinstance(name, str) or Path(name).name != name or "/" in name or "\\" in name or ".." in name:
        raise ValueError("invalid JNI filename")
    if not name.startswith("lib") or not name.endswith(".so"):
        raise ValueError("invalid JNI filename")
    return name


def extract_verified(apk: zipfile.ZipFile, member: str, destination: Path, size: int, expected: str) -> None:
    if type(size) is not int or size <= 0 or not isinstance(expected, str) or not SHA256.fullmatch(expected):
        raise ValueError(f"invalid manifest record for {member}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_name(destination.name + ".partial")
    try:
        with apk.open(member) as source, temporary.open("wb") as target:
            shutil.copyfileobj(source, target, 1024 * 1024)
        if temporary.stat().st_size != size or digest(temporary) != expected:
            raise ValueError(f"size or sha256 mismatch for {member}")
        temporary.replace(destination)
    finally:
        temporary.unlink(missing_ok=True)


def validate_manifest(manifest: dict, abi: str) -> tuple[list[tuple[str, int, str]], dict]:
    if not isinstance(manifest.get("runtimeVersion"), str) or not manifest["runtimeVersion"].strip():
        raise ValueError("missing runtimeVersion")
    if manifest.get("abi") != abi:
        raise ValueError(f"APK manifest ABI {manifest.get('abi')!r} does not match {abi!r}")
    schema = manifest.get("schema", 1)
    if type(schema) is not int or schema not in (1, 2):
        raise ValueError(f"unsupported runtime schema {schema!r}")
    if schema == 1:
        if "layers" in manifest:
            raise ValueError("schema 1 must not contain layers")
        members = [(safe_archive_name(manifest.get("rootfs"), "rootfs", abi),
                    manifest.get("rootfsBytes"), manifest.get("rootfsSha256"))]
    else:
        if any(key in manifest for key in ("rootfs", "rootfsSha256", "rootfsFormat")):
            raise ValueError("schema 2 must not contain schema 1 rootfs fields")
        layers = manifest.get("layers")
        if not isinstance(layers, dict) or set(layers) != {"base", "engine"}:
            raise ValueError("schema 2 requires exactly base and engine layers")
        members = []
        for kind in ("base", "engine"):
            layer = layers[kind]
            if not isinstance(layer, dict):
                raise ValueError(f"invalid {kind} layer")
            if type(layer.get("bytes")) is not int or layer["bytes"] <= 0:
                raise ValueError(f"invalid {kind} byte count")
            if type(layer.get("tarBytes")) is not int or layer["tarBytes"] < 0:
                raise ValueError(f"invalid {kind} tar byte count")
            if type(layer.get("uncompressedBytes")) is not int or layer["uncompressedBytes"] < 0:
                raise ValueError(f"invalid {kind} uncompressed byte count")
            if not isinstance(layer.get("tarSha256"), str) or not SHA256.fullmatch(layer["tarSha256"]):
                raise ValueError(f"invalid {kind} tar sha256")
            members.append((safe_archive_name(layer.get("asset"), kind, abi),
                            layer.get("bytes"), layer.get("sha256")))
    jni = manifest.get("jniLibs")
    if not isinstance(jni, dict):
        raise ValueError("invalid jniLibs record")
    for name, record in jni.items():
        safe_jni_name(name)
        if not isinstance(record, dict):
            raise ValueError(f"invalid JNI record for {name}")
    missing = [name for name in REQUIRED_JNI if name not in jni]
    if missing:
        raise ValueError(f"missing required JNI libraries: {', '.join(missing)}")
    return members, jni


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path, help="official/source APK")
    parser.add_argument("--abi", default="arm64-v8a", choices=["arm64-v8a", "x86_64"])
    args = parser.parse_args()

    output = ROOT / "runtime" / "out" / args.abi
    output.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{args.abi}.inherit-", dir=output.parent))
    backup = output.with_name(f"{output.name}.old-{os.getpid()}")
    try:
        with zipfile.ZipFile(args.apk) as apk:
            manifest_member = "assets/runtime/manifest.json"
            manifest = json.loads(apk.read(manifest_member))
            members, jni = validate_manifest(manifest, args.abi)
            manifest_path = staging / "assets" / "runtime" / "manifest.json"
            manifest_path.parent.mkdir(parents=True, exist_ok=True)
            with apk.open(manifest_member) as source, manifest_path.open("wb") as target:
                shutil.copyfileobj(source, target, 1024 * 1024)
            for member in apk.namelist():
                prefix = "assets/runtime/licenses/"
                if not member.startswith(prefix) or member.endswith("/"):
                    continue
                name = member[len(prefix):]
                if Path(name).name != name or "/" in name or "\\" in name or ".." in name:
                    raise ValueError("invalid runtime license filename")
                destination = staging / "assets" / "runtime" / "licenses" / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                with apk.open(member) as source, destination.open("wb") as target:
                    shutil.copyfileobj(source, target, 1024 * 1024)
            for member, size, expected in members:
                extract_verified(apk, f"assets/runtime/{member}", staging / "assets" / "runtime" / member, size, expected)
            for name, record in jni.items():
                extract_verified(apk, f"lib/{args.abi}/{name}", staging / "jniLibs" / args.abi / name,
                                 record["bytes"], record["sha256"])

        if output.exists():
            os.replace(output, backup)
        try:
            os.replace(staging, output)
        except Exception:
            if backup.exists() and not output.exists():
                os.replace(backup, output)
            raise
        if backup.exists():
            shutil.rmtree(backup)
    finally:
        if staging.exists():
            shutil.rmtree(staging)

    print(f"prepared inherited runtime assets: {output}")
    print(f"runtimeVersion: {manifest['runtimeVersion']}")
    print("next: migrate user rootfs separately; keep the source environment untouched")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, KeyError, TypeError, ValueError, zipfile.BadZipFile) as error:
        print(f"prepare-runtime: {error}", file=sys.stderr)
        raise SystemExit(1)
