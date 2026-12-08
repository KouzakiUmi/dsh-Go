#!/usr/bin/env python3
"""Repack a clean inherited rootfs into an Android runtime bundle.

The input must be an offline base image, not a live/user rootfs. The tool never
writes to the input tree. It normalizes the archive, refreshes the direct native
addon inventory, validates metadata/JNI, and replaces the output bundle only after
every check passes.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import posixpath
import re
import shutil
import stat
import sys
import tempfile
from types import SimpleNamespace
import zipfile


ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "runtime" / "lib"))
import rtbuild  # noqa: E402

REQUIRED_JNI = ("libproot.so", "libproot-loader.so", "libtalloc.so", "libandroid-shmem.so")
ENGINE_PATHS = [
    "opt/dsh", "opt/node", "opt/dsh-go", "etc/dsh-app",
    "etc/profile.d/dsh-app.sh", "usr/local/lib/node_modules/pnpm",
    "usr/local/bin/dsh", "usr/local/bin/node", "usr/local/bin/npm", "usr/local/bin/npx",
    "usr/local/bin/corepack", "usr/local/bin/pnpm", "usr/local/bin/pnpx", "usr/local/bin/pn", "usr/local/bin/pnx",
]


def sha256(path: Path) -> str:
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
    return value.hexdigest()


def collect_entries(root: Path) -> dict[str, rtbuild.Entry]:
    entries: dict[str, rtbuild.Entry] = {}

    def visit(path: Path, relative: str) -> None:
        info = path.lstat()
        mode = stat.S_IMODE(info.st_mode) & ~0o6000
        if stat.S_ISLNK(info.st_mode):
            entries[relative] = rtbuild.Entry("symlink", mode, link=os.readlink(path))
        elif stat.S_ISDIR(info.st_mode):
            entries[relative] = rtbuild.Entry("dir", mode)
            for child in sorted(path.iterdir(), key=lambda item: item.name):
                visit(child, f"{relative}/{child.name}" if relative else child.name)
        elif stat.S_ISREG(info.st_mode):
            entries[relative] = rtbuild.Entry("file", mode, path=str(path))

    for child in sorted(root.iterdir(), key=lambda item: item.name):
        visit(child, child.name)
    return entries


def normalize_entries(entries: dict[str, rtbuild.Entry]) -> None:
    for path in list(entries):
        parent = posixpath.dirname(path)
        while parent and parent not in entries:
            entries[parent] = rtbuild.Entry("dir", 0o755)
            parent = posixpath.dirname(parent)
    symlinks = {path for path, entry in entries.items() if entry.kind == "symlink"}
    for path in entries:
        ancestor = posixpath.dirname(path)
        while ancestor:
            if ancestor in symlinks:
                raise ValueError(f"member lies under symlink: {path} -> {ancestor}")
            if entries[ancestor].kind != "dir":
                raise ValueError(f"member lies under non-directory: {path} -> {ancestor}")
            ancestor = posixpath.dirname(ancestor)
    for path in symlinks:
        entry = entries[path]
        target = entry.link
        here = posixpath.dirname(path)
        if target.startswith("/"):
            resolved = posixpath.normpath(target.lstrip("/")) if target.strip("/") else "."
        else:
            stack = here.split("/") if here else []
            for part in target.split("/"):
                if part in ("", "."):
                    continue
                if part == "..":
                    if stack:
                        stack.pop()
                else:
                    stack.append(part)
            resolved = "/".join(stack) or "."
        relative = posixpath.relpath(resolved, here or ".")
        entry.link = relative
        if posixpath.normpath(posixpath.join(here, relative)).startswith(".."):
            raise ValueError(f"symlink escapes root: {path} -> {relative}")
    for entry in entries.values():
        if entry.kind == "dir":
            entry.mode = (entry.mode & 0o1777) | 0o700
        elif entry.kind == "file":
            entry.mode = (entry.mode & 0o777) | 0o600


def validate_clean_base(rootfs: Path) -> None:
    mount_points = []
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        fields = line.split()
        if len(fields) > 5:
            mount_points.append(Path(fields[4].replace("\\040", " ")))
    for mount in mount_points:
        if mount == rootfs or rootfs in mount.parents:
            raise ValueError(f"live mount in base image: {mount}")
    allowed_home = {".bashrc", ".profile", ".dsh", ".l2s", "workspace"}
    home = rootfs / "root"
    if home.is_dir():
        for child in home.iterdir():
            if child.name not in allowed_home:
                raise ValueError(f"unexpected user home entry in base image: root/{child.name}")
    for relative in ("root/.dsh", "root/workspace"):
        path = rootfs / relative
        if path.is_dir() and any(path.iterdir()):
            raise ValueError(f"refusing non-empty user directory in base image: {relative}")


def validate_runtime_metadata(rootfs: Path, abi: str, version: str, dsh_version: str, node_version: str) -> dict:
    path = rootfs / "etc" / "dsh-app" / "runtime.json"
    data = json.loads(path.read_text())
    if data.get("abi") != abi:
        raise ValueError("runtime.json ABI mismatch")
    if data.get("runtimeVersion") != version:
        raise ValueError("runtime.json runtimeVersion mismatch")
    if data.get("dshVersion") != dsh_version or data.get("nodeVersion") != node_version:
        raise ValueError("runtime.json engine version mismatch")
    upgrade = data.get("upgrade")
    if upgrade is not None:
        if (upgrade.get("paths") != ENGINE_PATHS or upgrade.get("schema") != 1 or
                not isinstance(upgrade.get("baseId"), str) or not re.fullmatch(r"[a-f0-9]{64}", upgrade["baseId"]) or
                not isinstance(upgrade.get("ubuntuVersion"), str) or not upgrade["ubuntuVersion"]):
            raise ValueError("runtime.json upgrade metadata is not canonical")
    return data


def validate_existing_bundle(output: Path, abi: str) -> None:
    if output.is_symlink():
        raise ValueError("output must not be a symlink")
    allowed = {
        Path("assets/runtime/manifest.json"),
        Path(f"assets/runtime/rootfs-{abi}.tar.xz"),
        *(Path(f"jniLibs/{abi}/{name}") for name in REQUIRED_JNI),
    }
    allowed_dirs = {
        Path("assets"), Path("assets/runtime"), Path("assets/runtime/licenses"),
        Path("jniLibs"), Path(f"jniLibs/{abi}"),
    }
    for path in output.rglob("*"):
        relative = path.relative_to(output)
        if path.is_symlink():
            raise ValueError(f"symlink in existing output: {relative}")
        if path.is_dir():
            if relative in allowed_dirs or (relative.parts[:3] == ("assets", "runtime", "licenses")):
                continue
            raise ValueError(f"unmanaged directory in existing output: {relative}")
        if relative not in allowed and relative.parts[:3] != ("assets", "runtime", "licenses"):
            raise ValueError(f"unmanaged file in existing output: {relative}")
    if not (output / "assets" / "runtime" / "manifest.json").is_file():
        raise ValueError("existing output is not a runtime bundle")


def copy_jni(source: Path, destination: Path, abi: str) -> dict[str, dict[str, object]]:
    destination.mkdir(parents=True, exist_ok=True)
    records: dict[str, dict[str, object]] = {}
    for name in REQUIRED_JNI:
        if source.is_dir():
            candidate = source / abi / name
            if not candidate.is_file():
                candidate = source / name
            if not candidate.is_file():
                raise FileNotFoundError(candidate)
            shutil.copyfile(candidate, destination / name)
        else:
            with zipfile.ZipFile(source) as apk:
                (destination / name).write_bytes(apk.read(f"lib/{abi}/{name}"))
        target = destination / name
        if target.stat().st_size <= 0:
            raise ValueError(f"empty JNI library: {name}")
        with target.open("rb") as stream:
            header = stream.read(20)
        if len(header) < 20 or header[:4] != b"\x7fELF" or header[4] != 2 or header[5] != 1:
            raise ValueError(f"invalid ELF header: {name}")
        machine = int.from_bytes(header[18:20], "little")
        expected_machine = 183 if abi == "arm64-v8a" else 62
        if machine != expected_machine:
            raise ValueError(f"JNI ABI mismatch: {name}")
        records[name] = {"bytes": target.stat().st_size, "sha256": sha256(target)}
    return records


def copy_licenses(source: Path, destination: Path) -> bool:
    copied = False
    if source.is_dir():
        for candidate in (source / "licenses", source / "assets" / "runtime" / "licenses"):
            if not candidate.is_dir():
                continue
            for path in candidate.iterdir():
                if path.is_file() and Path(path.name).name == path.name:
                    destination.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(path, destination / path.name)
                    copied = True
        return copied
    with zipfile.ZipFile(source) as apk:
        for member in apk.namelist():
            prefix = "assets/runtime/licenses/"
            if member.startswith(prefix) and not member.endswith("/"):
                name = member[len(prefix):]
                if Path(name).name != name:
                    raise ValueError("invalid runtime license filename")
                destination.mkdir(parents=True, exist_ok=True)
                (destination / name).write_bytes(apk.read(member))
                copied = True
    return copied


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rootfs", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="runtime/out/<abi> directory")
    parser.add_argument("--abi", default="arm64-v8a", choices=["arm64-v8a", "x86_64"])
    parser.add_argument("--runtime-version", required=True)
    parser.add_argument("--dsh-version", required=True)
    parser.add_argument("--node-version", required=True)
    parser.add_argument("--patches", default="", help="comma-separated applied patch filenames")
    parser.add_argument("--template", type=Path, help="existing manifest.json; defaults to --output")
    parser.add_argument("--jni-source", type=Path, help="APK or directory containing proot JNI libraries")
    parser.add_argument("--clean-base", action="store_true", help="attest that the input is an offline base image")
    args = parser.parse_args()

    if args.rootfs.is_symlink() or args.output.is_symlink():
        raise ValueError("rootfs and output must not be symlinks")
    rootfs = args.rootfs.resolve()
    output = args.output.resolve()
    if not rootfs.is_dir():
        raise ValueError(f"rootfs is not a directory: {rootfs}")
    if rootfs == output or rootfs in output.parents or output in rootfs.parents:
        raise ValueError("rootfs and output must not overlap")
    if not args.clean_base:
        raise ValueError("--clean-base is required; live/user rootfs images are refused")
    validate_clean_base(rootfs)
    metadata = validate_runtime_metadata(rootfs, args.abi, args.runtime_version, args.dsh_version, args.node_version)
    if output.exists():
        validate_existing_bundle(output, args.abi)

    template = args.template or (output / "assets" / "runtime" / "manifest.json")
    manifest = json.loads(template.read_text())
    if manifest.get("abi") != args.abi:
        raise ValueError("template manifest ABI mismatch")
    if not args.jni_source:
        raise ValueError("--jni-source is required")

    output.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{output.name}.repack-", dir=output.parent))
    backup = output.with_name(f"{output.name}.old-{os.getpid()}")
    try:
        entries = collect_entries(rootfs)
        inventory = rtbuild.direct_native_inventory(entries)
        entries["opt/dsh-go/direct/native-addons.json"] = rtbuild.Entry(
            "file", 0o644, data=(json.dumps(inventory, indent=2, sort_keys=True) + "\n").encode()
        )
        normalize_entries(entries)
        assets = staging / "assets" / "runtime"
        assets.mkdir(parents=True, exist_ok=True)
        archive = assets / f"rootfs-{args.abi}.tar.xz"
        report = rtbuild.write_archive(
            entries,
            str(archive),
            SimpleNamespace(compress="xz", threads=2, xz_preset=6, gzip_level=6, epoch=0),
        )
        jni = copy_jni(args.jni_source, staging / "jniLibs" / args.abi, args.abi)
        licenses = staging / "assets" / "runtime" / "licenses"
        if not copy_licenses(args.jni_source, licenses) and output.exists():
            previous = output / "assets" / "runtime" / "licenses"
            if previous.is_dir():
                shutil.copytree(previous, licenses)
        manifest.update(
            schema=1,
            runtimeVersion=args.runtime_version,
            rootfs=archive.name,
            rootfsFormat="tar.xz",
            rootfsSha256=report["archiveSha256"],
            rootfsBytes=report["archiveBytes"],
            tarBytes=report["tarBytes"],
            tarSha256=report["tarSha256"],
            uncompressedBytes=report["uncompressedBytes"],
            entries=report["counts"],
            dshVersion=args.dsh_version,
            nodeVersion=args.node_version,
            dshPatches=[name for name in args.patches.split(",") if name],
            jniLibs=jni,
        )
        manifest.pop("layers", None)
        manifest.pop("baseCompatibility", None)
        manifest.pop("inheritedTestOnly", None)
        if metadata.get("upgrade") is not None:
            manifest["upgrade"] = metadata["upgrade"]
        (assets / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n")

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

    print(f"repacked: {output / 'assets' / 'runtime' / archive.name}")
    print(f"runtimeVersion: {args.runtime_version}")
    print(f"archiveBytes: {report['archiveBytes']}")
    print(f"sha256: {report['archiveSha256']}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, KeyError, TypeError, ValueError, zipfile.BadZipFile) as error:
        print(f"repack-runtime: {error}", file=sys.stderr)
        raise SystemExit(1)
