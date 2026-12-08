#!/usr/bin/env python3
"""Plan a DSH runtime upgrade without changing the source tree.

The tool deliberately treats every non-clean patch as a stop condition. It is
a reusable preflight for forks that carry runtime/patches/*.diff; it is not an
automatic rebaser and does not replace the device runtime upgrader.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import re
import sys
from pathlib import Path


STATUS_RANK = {"clean": 0, "upstream-absorbed": 1, "obsolete": 2, "conflict": 3}


def parse_version(value: str) -> tuple[int, int, int]:
    match = re.fullmatch(r"\s*v?(\d+)\.(\d+)\.(\d+)\s*", value)
    if match is None:
        raise ValueError(f"invalid Node version: {value!r}")
    return tuple(int(part) for part in match.groups())


def _compare(left: tuple[int, int, int], right: tuple[int, int, int]) -> int:
    return (left > right) - (left < right)


def node_satisfies(version: str, requirement: str) -> bool:
    """Evaluate the small semver subset used by Node engine declarations."""
    current = parse_version(version)
    for alternative in requirement.split("||"):
        alternative = alternative.strip()
        if not alternative:
            continue
        match = re.fullmatch(r"(>=|~|\^)?\s*v?(\d+)\.(\d+)\.(\d+)", alternative)
        if match is None:
            raise ValueError(f"unsupported Node engine range: {requirement!r}")
        operator = match.group(1) or "="
        wanted = tuple(int(part) for part in match.groups()[1:])
        comparison = _compare(current, wanted)
        if operator == ">=" and comparison >= 0:
            return True
        if operator == "=" and comparison == 0:
            return True
        if operator == "~" and comparison >= 0 and current[:2] == wanted[:2]:
            return True
        if operator == "^":
            if wanted[0] > 0:
                upper = (wanted[0] + 1, 0, 0)
            elif wanted[1] > 0:
                upper = (0, wanted[1] + 1, 0)
            else:
                upper = (0, 0, wanted[2] + 1)
            if comparison >= 0 and _compare(current, upper) < 0:
                return True
    return False


def read_build_pins(repo: Path) -> dict[str, str]:
    script = repo / "runtime" / "build-runtime.sh"
    text = script.read_text(encoding="utf-8")
    pins: dict[str, str] = {}
    for name in ("DSH_VERSION", "NODE_VERSION"):
        match = re.search(rf'^{name}="\$\{{{name}:-([^}}]+)\}}"', text, re.MULTILINE)
        if match is None:
            raise ValueError(f"cannot read {name} from {script}")
        pins[name] = match.group(1)
    return pins


def load_rtbuild(repo: Path):
    path = repo / "runtime" / "lib" / "rtbuild.py"
    spec = importlib.util.spec_from_file_location("dsh_go_rtbuild", path)
    if spec is None or spec.loader is None:
        raise ValueError(f"cannot load {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def target_package(target_prefix: Path) -> dict:
    manifest = target_prefix / "node_modules" / "@deepseek-ai" / "dsh" / "package.json"
    if not manifest.is_file():
        raise ValueError(f"target DSH package not found: {manifest}")
    return json.loads(manifest.read_text(encoding="utf-8"))


def classify_patch(
    rtbuild,
    patch_path: Path,
    version_pin: dict[str, dict[str, str]],
    target_prefix: Path,
) -> dict:
    parsed = rtbuild.parse_unified_diff(patch_path.read_text(encoding="utf-8"))
    files = []
    for relative, hunks in parsed:
        target = target_prefix / relative
        if not target.is_file():
            files.append({"path": relative, "status": "obsolete", "detail": "target file missing"})
            continue
        data = target.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        pin = version_pin.get(relative)
        if pin is not None and digest == pin.get("after"):
            files.append({"path": relative, "status": "upstream-absorbed", "detail": "target already equals patched input"})
            continue
        try:
            output = rtbuild.apply_hunks(data.decode("utf-8"), hunks, f"{patch_path.name} {relative}")
        except (Exception, SystemExit) as error:
            files.append({"path": relative, "status": "conflict", "detail": str(error)})
            continue
        files.append(
            {
                "path": relative,
                "status": "clean",
                "detail": hashlib.sha256(output.encode("utf-8")).hexdigest(),
            }
        )
    if not files:
        status = "obsolete"
    else:
        status = max((item["status"] for item in files), key=lambda item: STATUS_RANK[item])
    return {"patch": patch_path.name, "status": status, "files": files}


def plan_hash(plan: dict) -> str:
    payload = {key: value for key, value in plan.items() if key != "planHash"}
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def write_json(path: Path, value: dict) -> None:
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def build_plan(repo: Path, target_prefix: Path, target: str, current_prefix: Path | None) -> dict:
    pins = read_build_pins(repo)
    package = target_package(target_prefix)
    if package.get("version") is None:
        raise ValueError("target package has no version")
    required_node = package.get("engines", {}).get("node")
    if required_node is None:
        raise ValueError("target package has no engines.node requirement")
    node_ok = node_satisfies(pins["NODE_VERSION"], required_node)

    pin_path = repo / "runtime" / "patches" / "pins.json"
    pin_data = json.loads(pin_path.read_text(encoding="utf-8"))
    names = [name for name in pin_data.get("targetSets", {}).get(target, []) if name in pin_data.get("patches", {})]
    rtbuild = load_rtbuild(repo)
    patches = []
    for name in names:
        version_pin = pin_data["patches"][name].get(pins["DSH_VERSION"], {})
        patches.append(classify_patch(rtbuild, repo / "runtime" / "patches" / name, version_pin, target_prefix))

    counts = {status: 0 for status in STATUS_RANK}
    for patch in patches:
        counts[patch["status"]] += 1
    plan = {
        "schema": 1,
        "repo": str(repo.resolve()),
        "from": pins["DSH_VERSION"],
        "to": package["version"],
        "target": target,
        "currentPrefix": str(current_prefix.resolve()) if current_prefix is not None else None,
        "targetPrefix": str(target_prefix.resolve()),
        "node": {"current": pins["NODE_VERSION"], "required": required_node, "satisfied": node_ok},
        "counts": counts,
        "ready": node_ok and counts["conflict"] == 0 and counts["obsolete"] == 0,
        "patches": patches,
    }
    plan["planHash"] = plan_hash(plan)
    return plan


def render_report(plan: dict) -> str:
    lines = [
        "# DSH runtime upgrade plan",
        "",
        f"- From: `{plan['from']}`",
        f"- To: `{plan['to']}`",
        f"- Target: `{plan['target']}`",
        f"- Node: `{plan['node']['current']}` vs `{plan['node']['required']}` ({'ok' if plan['node']['satisfied'] else 'blocked'})",
        f"- Ready: `{str(plan['ready']).lower()}`",
        f"- Plan hash: `{plan['planHash']}`",
        "",
        "## Counts",
        "",
    ]
    lines.extend(f"- `{status}`: {count}" for status, count in plan["counts"].items())
    lines.extend(["", "## Non-clean patches", ""])
    for patch in plan["patches"]:
        if patch["status"] == "clean":
            continue
        lines.append(f"### `{patch['patch']}` — {patch['status']}")
        for item in patch["files"]:
            if item["status"] != "clean":
                lines.append(f"- `{item['path']}`: {item['detail']}")
        lines.append("")
    return "\n".join(lines)


def cmd_plan(args: argparse.Namespace) -> int:
    repo = Path(args.repo).resolve()
    target_prefix = Path(args.target_prefix).resolve()
    current_prefix = Path(args.current_prefix).resolve() if args.current_prefix else None
    out = Path(args.out).resolve()
    plan = build_plan(repo, target_prefix, args.target, current_prefix)
    out.mkdir(parents=True, exist_ok=True)
    write_json(out / "plan.json", plan)
    write_json(out / "conflicts.json", {"planHash": plan["planHash"], "patches": [p for p in plan["patches"] if p["status"] != "clean"]})
    (out / "report.md").write_text(render_report(plan), encoding="utf-8")
    print(f"plan: {out / 'plan.json'}")
    print(f"counts: {plan['counts']}")
    print(f"ready: {str(plan['ready']).lower()}")
    return 0 if plan["ready"] else 2


def cmd_verify(args: argparse.Namespace) -> int:
    repo = Path(args.repo).resolve()
    target_prefix = Path(args.target_prefix).resolve()
    pins = read_build_pins(repo)
    package = target_package(target_prefix)
    required = package.get("engines", {}).get("node")
    if required is None:
        raise ValueError("target package has no engines.node requirement")
    ok = node_satisfies(pins["NODE_VERSION"], required)
    print(f"dsh={package.get('version')} node={pins['NODE_VERSION']} required={required} satisfied={str(ok).lower()}")
    return 0 if ok else 2


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    plan = subparsers.add_parser("plan", help="classify runtime patches without modifying the repo")
    plan.add_argument("--repo", default=".")
    plan.add_argument("--to", required=True, help="expected target DSH version")
    plan.add_argument("--target", choices=("android", "ohos"), default="android")
    plan.add_argument("--target-prefix", required=True, help="pristine npm prefix for the target version")
    plan.add_argument("--current-prefix", help="optional pristine npm prefix for the current version")
    plan.add_argument("--out", required=True)
    plan.add_argument("--dry-run", action="store_true", help="accepted for clarity; plan never modifies the repo")
    plan.set_defaults(func=cmd_plan)

    verify = subparsers.add_parser("verify", help="verify target package and Node requirement")
    verify.add_argument("--repo", default=".")
    verify.add_argument("--target-prefix", required=True)
    verify.set_defaults(func=cmd_verify)

    args = parser.parse_args(argv)
    try:
        if args.command == "plan" and args.to:
            expected = target_package(Path(args.target_prefix).resolve()).get("version")
            if expected != args.to:
                raise ValueError(f"target prefix has DSH {expected!r}, expected {args.to!r}")
        return args.func(args)
    except (ValueError, OSError, json.JSONDecodeError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
