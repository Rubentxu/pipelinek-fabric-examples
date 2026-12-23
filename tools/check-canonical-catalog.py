#!/usr/bin/env python3
"""Verify the canonical catalog pin: one source per case, consumers pin revision + hash.

The registry is `tools/canonical-catalog.pin.json` (PKH-958), in the shape of
`tools/petclinic-source.pin.json`:

  * `canonicalCases` — the 17 real cases that live in this repository. Every file
    (pipeline, manifest, job) is hashed here; a consumer fixes `examplesCommit`
    plus the sha256 of the file it runs and never edits the body.
  * `derivedCopies` — copies of a canonical file that live in a sibling clone,
    declared with repo, pinned commit and sha256 (`kind: exact-copy` today).
  * `externalCases` — cases owned by another repository pair (the release
    harness scenarios and their generated catalogue copy in `pipeline-kotlin`),
    declared with the canonical side, the derived side and their relation, so
    each case has exactly one identified source. Bodies are never rewritten
    from here; this tool only checks that both sides still hold the pinned bytes.

    check [--root DIR]   verify every record the pin declares
    self-test            plant a defect for each law and demand that `check` fails

A sibling clone that is not present is SKIP (never a failure); a present clone
whose pinned bytes do not match always fails. Sibling bytes are read with
`git show <pinnedCommit>:<path>` when the clone holds that commit, so a dirty
or moved working tree cannot turn the check green or red by accident; a full
clone that lacks the pinned commit fails, a shallow one falls back to the
working tree. Siblings are located by the entry's environment variable
(`CANONICAL_SIBLING_*`), then as `<root>/../<clone>` and `<root>/../../<clone>`.

Standard library only, no network.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

PIN_NAME = "canonical-catalog.pin.json"

CLONE_DIRS = {
    "pipelinek-fabric": ["PipelinekFabric", "pipelinek-fabric"],
    "pipeline-kotlin": ["pipeline-kotlin"],
    "pipelinek-release-harness": ["pipelinek-release-harness"],
}
SIBLING_ENVS = {
    "pipelinek-fabric": "CANONICAL_SIBLING_FABRIC",
    "pipeline-kotlin": "CANONICAL_SIBLING_PK",
    "pipelinek-release-harness": "CANONICAL_SIBLING_HARNESS",
}


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def load_pin(root: Path) -> dict:
    return json.loads((root / "tools" / PIN_NAME).read_text(encoding="utf-8"))


def git_ok(root: Path, *args: str) -> tuple[bool, bytes]:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), *args],
            capture_output=True, timeout=30,
        )
    except (OSError, subprocess.SubprocessError):
        return False, b""
    return result.returncode == 0, result.stdout


def sibling_root(repo: str, clone_dirs: list[str], sibling_env: str, repo_root: Path) -> tuple[Path | None, list[Path]]:
    tried: list[Path] = []
    override = os.environ.get(sibling_env, "") if sibling_env else ""
    if override:
        candidate = Path(override).expanduser()
        tried.append(candidate)
        if candidate.is_dir():
            return candidate, tried
    for parent in (repo_root.parent, repo_root.parent.parent):
        for name in clone_dirs:
            candidate = parent / name
            tried.append(candidate)
            if candidate.is_dir():
                return candidate, tried
    return None, tried


def check_sibling(lines: list[str], repo: str, clone_dirs: list[str], sibling_env: str,
                  commit: str, rel_path: str, want_sha: str, repo_root: Path) -> None:
    label = f"{repo}/{rel_path}"
    sibling, tried = sibling_root(repo, clone_dirs, sibling_env, repo_root)
    if sibling is None:
        where = ", ".join(str(p) for p in tried)
        lines.append(f"SKIP {label}: sibling clone not present (tried: {where}; set {sibling_env} to point at it)")
        return
    is_repo, _ = git_ok(sibling, "rev-parse", "--git-dir")
    if is_repo:
        present, _ = git_ok(sibling, "rev-parse", "--verify", f"{commit}^{{commit}}")
        if present:
            ok, blob = git_ok(sibling, "show", f"{commit}:{rel_path}")
            if not ok:
                lines.append(f"FAIL {label}: pinned commit {commit[:12]} does not contain the file")
                return
            actual = sha256_hex(blob)
            if actual != want_sha:
                lines.append(f"FAIL {label}: sha256 at pinned commit {commit[:12]} is {actual[:12]}, pin states {want_sha[:12]}")
            else:
                lines.append(f"OK {label}: sha256 at pinned commit {commit[:12]} matches the pin")
            return
        _, shallow_raw = git_ok(sibling, "rev-parse", "--is-shallow-repository")
        if shallow_raw.strip() != b"true":
            lines.append(f"FAIL {label}: pinned commit {commit[:12]} is not present in this clone")
            return
    path = sibling / rel_path
    if not path.is_file():
        lines.append(f"FAIL {label}: sibling clone is present but the file is missing")
        return
    actual = sha256_hex(path.read_bytes())
    if actual != want_sha:
        lines.append(f"FAIL {label}: sha256 {actual[:12]} does not match the pin {want_sha[:12]}")
    else:
        lines.append(f"OK {label}: sha256 matches the pin")


def verify(root: Path) -> list[str]:
    pin_path = root / "tools" / PIN_NAME
    if not pin_path.is_file():
        return [f"FAIL {PIN_NAME}: pin file is missing"]
    pin = load_pin(root)
    lines: list[str] = []
    for case in pin["canonicalCases"]:
        for field in ("pipeline", "manifest", "job"):
            entry = case.get(field)
            if entry is None:
                continue
            path = root / entry["path"]
            if not path.is_file():
                lines.append(f"FAIL {case['key']} {entry['path']}: canonical file is missing")
                continue
            actual = sha256_hex(path.read_bytes())
            if actual != entry["sha256"]:
                lines.append(f"FAIL {case['key']} {entry['path']}: sha256 {actual[:12]} does not match the pin {entry['sha256'][:12]}")
            else:
                lines.append(f"OK {case['key']} {entry['path']}: sha256 matches the pin")
    for entry in pin.get("derivedCopies", []):
        repo = entry["repo"]
        check_sibling(lines, repo, entry.get("cloneDirs") or CLONE_DIRS.get(repo, [repo]),
                      entry.get("siblingEnv") or SIBLING_ENVS.get(repo, ""), entry["pinnedCommit"],
                      entry["path"], entry["sha256"], root)
    for case in pin.get("externalCases", []):
        for side in ("canonical", "derived"):
            entry = case[side]
            repo = entry["repo"]
            check_sibling(lines, repo, CLONE_DIRS.get(repo, [repo]), SIBLING_ENVS.get(repo, ""),
                          entry["commit"], entry["path"], entry["sha256"], root)
    return lines


def failures_of(lines: list[str]) -> int:
    return sum(1 for line in lines if line.startswith("FAIL"))


def self_test() -> int:
    source = Path(__file__).resolve().parent.parent
    failures = 0
    saved_env = {name: os.environ.get(name) for name in SIBLING_ENVS.values()}
    for name in SIBLING_ENVS.values():
        os.environ.pop(name, None)

    def fresh_tree() -> Path:
        scratch = Path(tempfile.mkdtemp(prefix="canonical-catalog-selftest-"))
        tree = scratch / "tree"
        shutil.copytree(source, tree, ignore=shutil.ignore_patterns(".git", "__pycache__"))
        return tree

    def expect_red(name: str, mutate, needle: str) -> None:
        nonlocal failures
        tree = fresh_tree()
        try:
            mutate(tree)
            said = verify(tree)
            if not any(needle in line and line.startswith("FAIL") for line in said):
                print(f"FAIL the law of {name} did not see its defect (said: {[l for l in said if l.startswith('FAIL')][:2]})")
                failures += 1
        finally:
            shutil.rmtree(tree.parent, ignore_errors=True)

    try:
        base = fresh_tree()
        try:
            said = verify(base)
            if failures_of(said):
                print(f"FAIL the catalog as it stands is not whole: {[l for l in said if l.startswith('FAIL')][:2]}")
                failures += 1
        finally:
            shutil.rmtree(base.parent, ignore_errors=True)

        def tamper_canonical(tree: Path) -> None:
            manifest = tree / "pipelines/typescript.pipeline.yaml"
            manifest.write_bytes(manifest.read_bytes() + b"# tampered\n")

        expect_red("a canonical body is never edited silently", tamper_canonical, "typescript")

        def tamper_pin(tree: Path) -> None:
            pin_file = tree / "tools" / PIN_NAME
            pin = json.loads(pin_file.read_text(encoding="utf-8"))
            pin["canonicalCases"][0]["pipeline"]["sha256"] = "0" * 64
            pin_file.write_text(json.dumps(pin, indent=2) + "\n", encoding="utf-8")

        expect_red("the pin names the bytes it claims", tamper_pin, "axum-chat")

        def tamper_derived(tree: Path) -> None:
            fake = tree.parent / "fake-fabric"
            rel = "worker/pipelinek-runtime-adapter/src/test/resources/manifests/petclinic-maven.pipeline.yaml"
            target = fake / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"not the canonical manifest\n")
            os.environ["CANONICAL_SIBLING_FABRIC"] = str(fake)

        expect_red("a derived copy that drifts is named", tamper_derived, "petclinic-maven.pipeline.yaml")
    finally:
        for name, value in saved_env.items():
            if value is None:
                os.environ.pop(name, None)
            else:
                os.environ[name] = value
    print("the proof of the canonical catalog laws:", "every defect was seen" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent),
                        help="examples repository root (default: this tool's repository)")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("check", help="verify the canonical files and the declared copies against the pin")
    sub.add_parser("self-test", help="plant a defect for each law and demand that check fails")
    args = parser.parse_args(argv)
    if args.command == "self-test":
        return self_test()
    lines = verify(Path(args.root))
    for line in lines:
        print(line)
    skipped = sum(1 for line in lines if line.startswith("SKIP"))
    print(f"canonical-catalog: {len(lines)} record(s), {failures_of(lines)} failure(s), {skipped} skipped")
    return 1 if failures_of(lines) else 0


if __name__ == "__main__":
    sys.exit(main())
