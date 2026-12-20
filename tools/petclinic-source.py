#!/usr/bin/env python3
"""Keep the PetClinic pipelines in the sibling clones tied to one pinned source in this repo.

The canonical PetClinic pipelines live here:

  * `pipelines/petclinic-maven.pipeline.kts` -- the local pipeline run with a manifest.
    It reads its values from the environment (`PETCLINIC_*`) and selects its stages by
    profile.
  * `pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts` -- the hosted inline
    example. It reads no environment and declares its own eight stages.

Sibling clones keep derived copies of the lab pipeline under their own environment
binding, so their bodies differ from the canonical ones: the laboratory harness sets
`E2E_*` variables and reads the stages the copy declares, and the CI/CD example in
`pipeline-kotlin` declares `LAB_DIR` and `APP_*` variables in its README. Those bodies
are therefore pinned as `divergente`: the pin records the sha256 of the body as it
stands (without the generated header line), and this tool never rewrites a divergente
body. A derived copy whose body is meant to be a byte copy of the canonical pipeline is
pinned as `generated` instead: `sync` rewrites it from the canonical file.

Every derived copy carries a first line that says where it comes from and at which
commit of this repository the pin was taken. Editing a body by hand changes its sha256
and makes `check` fail; a divergente body changed by hand also makes `sync` refuse.

    petclinic-source.py check [--root DIR]
    petclinic-source.py sync [--root DIR] [--force-hash SHA256]

`check` recomputes the sha256 of every canonical file and compares it with
`tools/petclinic-source.pin.json`, then verifies each derived copy that is present:
header line and body sha256 against the pin. A sibling clone that is not present is
reported as SKIP with the paths that were tried; a missing sibling never fails the
check, and a present copy that does not match always does.

When this repository's git history is present, `check` also corroborates the pin's
provenance: `git show <examplesCommit>:<path>` must hash to the pinned canonical
sha256 for every canonical file, so a pin commit that did not produce the pinned
bytes fails even when the working-tree files match the pin. An archived tree with
no git history (or a shallow clone without the pinned commit) reports the
provenance as SKIP instead; a full clone whose history lacks the pinned commit
fails, because the pin claims a provenance this repository does not hold.

Sibling clones are located, in order, by the environment variable named in each pin
entry (`PETCLINIC_SIBLING_E2E`, `PETCLINIC_SIBLING_PK`), then as `<repo>/../<clone>`
and `<repo>/../../<clone>` relative to this repository root.

`sync` regenerates `generated` copies from the canonical file and stamps the header
line on every derived copy it writes. It refuses a copy whose current body sha256 is
neither the pinned sha256 nor the sha256 of the body `sync` would write, unless
`--force-hash` names that current sha256; a refused copy is listed and the exit code
is 1. When the canonical files have changed since the pin was taken, `sync` updates
the pin (canonical sha256 values, the examples commit, and `generated` body hashes)
together with the copies it rewrites.

Standard library only, no network.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

PIN_NAME = "petclinic-source.pin.json"
HEADER_RE = re.compile(
    r"^(?://|#) GENERATED(-DIVERGENTE)? from (\S+) at ([0-9a-f]{7,40}) — "
)


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def split_header(data: bytes) -> tuple[dict | None, bytes]:
    """Split a derived file into its generated header (if any) and the body bytes."""
    first, sep, rest = data.partition(b"\n")
    if not sep:
        return None, data
    match = HEADER_RE.match(first.decode("utf-8", errors="replace"))
    if not match:
        return None, data
    return (
        {
            "divergente": match.group(1) is not None,
            "source": match.group(2),
            "commit": match.group(3),
        },
        rest,
    )


def header_line(kind: str, canonical_rel: str, commit_short: str) -> bytes:
    if kind == "divergente":
        text = (
            f"// GENERATED-DIVERGENTE from pipelinek-fabric-examples/{canonical_rel} "
            f"at {commit_short} — do not edit the body by hand; regenerate with "
            "tools/petclinic-source.py sync (body pinned divergente in "
            "tools/petclinic-source.pin.json)\n"
        )
    else:
        text = (
            f"// GENERATED from pipelinek-fabric-examples/{canonical_rel} "
            f"at {commit_short} — do not edit by hand; regenerate with "
            "tools/petclinic-source.py sync\n"
        )
    return text.encode("utf-8")


def load_pin(root: Path) -> dict:
    return json.loads((root / "tools" / PIN_NAME).read_text(encoding="utf-8"))


def save_pin(root: Path, pin: dict) -> None:
    path = root / "tools" / PIN_NAME
    path.write_text(json.dumps(pin, indent=2) + "\n", encoding="utf-8")


def lab_canonical(pin: dict) -> dict:
    for entry in pin["canonical"]:
        if entry.get("role") == "lab-canonical":
            return entry
    return pin["canonical"][0]


def git_head(root: Path) -> tuple[str, str] | None:
    try:
        full = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "HEAD"],
            capture_output=True, text=True, timeout=15, check=True,
        ).stdout.strip()
        short = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--short", "HEAD"],
            capture_output=True, text=True, timeout=15, check=True,
        ).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None
    if not full or not short:
        return None
    return full, short


def git_repository(root: Path) -> bool:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--git-dir"],
            capture_output=True, timeout=15,
        )
    except (OSError, subprocess.SubprocessError):
        return False
    return result.returncode == 0


def git_is_shallow(root: Path) -> bool:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--is-shallow-repository"],
            capture_output=True, text=True, timeout=15, check=True,
        )
    except (OSError, subprocess.SubprocessError):
        return False
    return result.stdout.strip() == "true"


def git_commit_present(root: Path, commit: str) -> bool:
    if not commit:
        return False
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--verify", f"{commit}^{{commit}}"],
            capture_output=True, timeout=15,
        )
    except (OSError, subprocess.SubprocessError):
        return False
    return result.returncode == 0


def git_show_bytes(root: Path, commit: str, rel_path: str) -> bytes | None:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "show", f"{commit}:{rel_path}"],
            capture_output=True, timeout=15,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return result.stdout if result.returncode == 0 else None


def sibling_root(entry: dict, repo_root: Path) -> tuple[Path | None, list[Path]]:
    tried: list[Path] = []
    env_name = entry.get("siblingEnv", "")
    override = os.environ.get(env_name, "") if env_name else ""
    if override:
        candidate = Path(override).expanduser()
        tried.append(candidate)
        if candidate.is_dir():
            return candidate, tried
    for parent in (repo_root.parent, repo_root.parent.parent):
        candidate = parent / entry["repo"]
        tried.append(candidate)
        if candidate.is_dir():
            return candidate, tried
    return None, tried


def header_problem(header: dict | None, entry: dict, pin: dict, canonical_rel: str,
                   first_line: bytes) -> str:
    if header is None:
        return f"missing GENERATED header line (first line is: {first_line[:80]!r})"
    want_divergente = entry["kind"] == "divergente"
    if header["divergente"] != want_divergente:
        kind = "GENERATED-DIVERGENTE" if want_divergente else "GENERATED"
        return f"header kind does not match the pin kind {entry['kind']} (want {kind})"
    if header["source"] != f"pipelinek-fabric-examples/{canonical_rel}":
        return f"header source is {header['source']}, want pipelinek-fabric-examples/{canonical_rel}"
    commit = pin["examplesCommit"]
    if not commit.startswith(header["commit"]):
        return f"header commit {header['commit']} is not the pinned examples commit {commit[:12]}"
    return ""


def run_check(root: Path) -> int:
    pin_path = root / "tools" / PIN_NAME
    if not pin_path.is_file():
        print(f"FAIL {PIN_NAME}: pin file is missing")
        return 1
    pin = load_pin(root)
    failures = 0
    canonical_shas: dict[str, str] = {}
    for entry in pin["canonical"]:
        path = root / entry["path"]
        if not path.is_file():
            print(f"FAIL {entry['path']}: canonical file is missing")
            failures += 1
            continue
        actual = sha256_hex(path.read_bytes())
        canonical_shas[entry["path"]] = actual
        if actual != entry["sha256"]:
            print(f"FAIL {entry['path']}: sha256 {actual[:12]} does not match the pin {entry['sha256'][:12]}")
            failures += 1
        else:
            print(f"OK {entry['path']}: sha256 matches the pin")
    pin_commit = str(pin.get("examplesCommit", ""))
    if not git_repository(root):
        print(f"SKIP provenance: no git history at {root}; the pinned commit {pin_commit[:12]} cannot be corroborated with git show")
    elif git_commit_present(root, pin_commit):
        for entry in pin["canonical"]:
            blob = git_show_bytes(root, pin_commit, entry["path"])
            if blob is None:
                print(f"FAIL {entry['path']}: pinned commit {pin_commit[:12]} does not contain the canonical file")
                failures += 1
                continue
            actual = sha256_hex(blob)
            if actual != entry["sha256"]:
                print(f"FAIL {entry['path']}: pinned commit {pin_commit[:12]} holds sha256 {actual[:12]} but the pin states {entry['sha256'][:12]}")
                failures += 1
            else:
                print(f"OK {entry['path']}: pinned commit {pin_commit[:12]} holds the pinned bytes (git show)")
    elif git_is_shallow(root):
        print(f"SKIP provenance: shallow clone does not hold the pinned commit {pin_commit[:12]}; corroborate it with git show in a full clone")
    else:
        print(f"FAIL provenance: pinned commit {pin_commit[:12]} is not present in this repository")
        failures += 1
    canonical_rel = lab_canonical(pin)["path"]
    for entry in pin["derived"]:
        label = f"{entry['repo']}/{entry['path']}"
        sibling, tried = sibling_root(entry, root)
        if sibling is None:
            where = ", ".join(str(p) for p in tried)
            print(f"SKIP {label}: sibling clone not present (tried: {where}; set {entry.get('siblingEnv', '')} to point at it)")
            continue
        path = sibling / entry["path"]
        if not path.is_file():
            print(f"FAIL {label}: sibling clone is present but the derived copy is missing")
            failures += 1
            continue
        data = path.read_bytes()
        first_line = data.split(b"\n", 1)[0]
        header, body = split_header(data)
        problem = header_problem(header, entry, pin, canonical_rel, first_line)
        if problem:
            print(f"FAIL {label}: {problem}")
            failures += 1
            continue
        body_sha = sha256_hex(body)
        if body_sha != entry["sha256"]:
            print(f"FAIL {label}: body sha256 {body_sha[:12]} does not match the pin {entry['sha256'][:12]}")
            failures += 1
            continue
        if entry["kind"] == "generated" and body_sha != canonical_shas.get(canonical_rel, ""):
            print(f"FAIL {label}: generated body does not match the canonical sha256")
            failures += 1
            continue
        print(f"OK {label}: header and body sha256 match the pin ({entry['kind']})")
    return 1 if failures else 0


def run_sync(root: Path, force_hash: str) -> int:
    pin_path = root / "tools" / PIN_NAME
    if not pin_path.is_file():
        print(f"FAIL {PIN_NAME}: pin file is missing")
        return 1
    pin = load_pin(root)
    pin_changed = False
    head = git_head(root)
    commit_full = head[0] if head else pin["examplesCommit"]
    commit_short = head[1] if head else pin["examplesCommit"][:7]
    canonical_bytes: dict[str, bytes] = {}
    for entry in pin["canonical"]:
        path = root / entry["path"]
        if not path.is_file():
            print(f"FAIL {entry['path']}: canonical file is missing")
            return 1
        data = path.read_bytes()
        canonical_bytes[entry["path"]] = data
        actual = sha256_hex(data)
        if actual != entry["sha256"] or commit_full != pin["examplesCommit"]:
            entry["sha256"] = actual
            pin_changed = True
    if commit_full != pin["examplesCommit"]:
        pin["examplesCommit"] = commit_full
    canonical_rel = lab_canonical(pin)["path"]
    canonical_body = canonical_bytes[canonical_rel]
    canonical_sha = sha256_hex(canonical_body)
    refusals: list[str] = []
    for entry in pin["derived"]:
        label = f"{entry['repo']}/{entry['path']}"
        sibling, tried = sibling_root(entry, root)
        if sibling is None:
            where = ", ".join(str(p) for p in tried)
            print(f"SKIP {label}: sibling clone not present (tried: {where}; set {entry.get('siblingEnv', '')} to point at it)")
            continue
        path = sibling / entry["path"]
        if not path.is_file():
            print(f"REFUSE {label}: sibling clone is present but the derived copy is missing; sync does not recreate it")
            refusals.append(label)
            continue
        _header, body = split_header(path.read_bytes())
        body_sha = sha256_hex(body)
        if entry["kind"] == "divergente":
            if body_sha != entry["sha256"] and body_sha != force_hash:
                print(f"REFUSE {label}: body sha256 {body_sha[:12]} differs from the pin {entry['sha256'][:12]}; sync never rewrites a divergente body by hand (acknowledge it with --force-hash {body_sha})")
                refusals.append(label)
                continue
            if body_sha != entry["sha256"]:
                entry["sha256"] = body_sha
                pin_changed = True
            path.write_bytes(header_line("divergente", canonical_rel, commit_short) + body)
            print(f"SYNCED {label}: divergente header stamped, body unchanged")
        elif entry["kind"] == "generated":
            if body_sha not in (entry["sha256"], canonical_sha) and body_sha != force_hash:
                print(f"REFUSE {label}: body sha256 {body_sha[:12]} differs from both the pin {entry['sha256'][:12]} and the canonical body {canonical_sha[:12]} (acknowledge it with --force-hash {body_sha})")
                refusals.append(label)
                continue
            path.write_bytes(header_line("generated", canonical_rel, commit_short) + canonical_body)
            if entry["sha256"] != canonical_sha:
                entry["sha256"] = canonical_sha
                pin_changed = True
            print(f"SYNCED {label}: regenerated from {canonical_rel}")
        else:
            print(f"REFUSE {label}: unknown pin kind {entry['kind']!r}")
            refusals.append(label)
    if pin_changed:
        save_pin(root, pin)
        print(f"UPDATED {PIN_NAME}: canonical hashes and examples commit {commit_full[:12]}")
    if refusals:
        print("REFUSED: " + ", ".join(refusals))
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent),
                        help="examples repository root (default: this tool's repository)")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("check", help="verify the canonical files and the derived copies against the pin")
    sync_parser = sub.add_parser("sync", help="regenerate the derived copies and stamp their headers")
    sync_parser.add_argument("--force-hash", default="",
                             help="acknowledge one derived body by its current sha256")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if args.command == "check":
        return run_check(root)
    return run_sync(root, args.force_hash)


if __name__ == "__main__":
    sys.exit(main())
