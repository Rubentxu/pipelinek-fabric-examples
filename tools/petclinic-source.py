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
A `divergente` entry may declare an optional `sourceCommit` when its unported body
still follows an earlier canonical commit than the top-level `examplesCommit`; a
`generated` entry always follows `examplesCommit`. Only line 1 (the generated header)
is replaced when stamping, so body notices such as the minimum DSL/engine version
stay intact.

    petclinic-source.py check [--root DIR]
    petclinic-source.py sync [--root DIR] [--force-hash SHA256]
    petclinic-source.py self-test

`check` recomputes the sha256 of every canonical file and compares it with
`tools/petclinic-source.pin.json`, then verifies each derived copy that is present:
header line and body sha256 against the pin. A sibling clone that is not present is
reported as SKIP with the paths that were tried; a missing sibling never fails the
check, and a present copy that does not match always does.

When this repository's git history is present, `check` also corroborates the pin's
provenance: `git show <examplesCommit>:<path>` must hash to the pinned canonical
sha256 for every canonical file, and any per-derived `sourceCommit` must exist and
contain the lab canonical file, so a pin commit that did not produce the pinned
bytes fails even when the working-tree files match the pin. An archived tree with
no git history (or a shallow clone without the pinned commit) reports the
provenance as SKIP instead; a full clone whose history lacks the pinned commit
fails, because the pin claims a provenance this repository does not hold.

Sibling clones are located, in order, by the environment variable named in each pin
entry (`PETCLINIC_SIBLING_E2E`, `PETCLINIC_SIBLING_PK`), then as `<repo>/../<clone>`
and `<repo>/../../<clone>` relative to this repository root.

`sync` regenerates `generated` copies from the canonical file and stamps the header
line on every derived copy that needs an update. It refuses a copy whose current body
sha256 is neither the pinned sha256 nor the sha256 of the body `sync` would write,
unless `--force-hash` names that current sha256; a refused copy is listed and the
exit code is 1. Every candidate output and provenance check is validated in memory
before any file is written, so any rejection leaves the pin and all derived copies
untouched. When the canonical files have changed since the pin was taken (commit the
canonical change first so HEAD holds those bytes), `sync` updates the pin (canonical
sha256 values, `examplesCommit`, and `generated` body hashes) together with the
copies it rewrites; an unported `divergente` copy keeps its tracked `sourceCommit`
until acknowledged with `--force-hash`. Metadata-only commits and unchanged files
are left untouched (no-op).

Standard library only, no network.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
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


def pin_json_bytes(pin: dict) -> bytes:
    return (json.dumps(pin, indent=2) + "\n").encode("utf-8")


def atomic_write_bytes(path: Path, data: bytes) -> None:
    """Replace `path` atomically while preserving its existing permission bits."""
    mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else None
    fd, tmp_name = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.", suffix=".tmp")
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        if mode is not None:
            os.chmod(tmp_path, mode)
        os.replace(tmp_path, path)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise


def derived_source_commit(entry: dict, pin: dict) -> str:
    return str(entry.get("sourceCommit") or pin["examplesCommit"])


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


def git_short_commit(root: Path, commit: str) -> str:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--short", commit],
            capture_output=True, text=True, timeout=15, check=True,
        )
    except (OSError, subprocess.SubprocessError):
        return commit[:7]
    short = result.stdout.strip()
    return short if len(short) >= 7 else commit[:7]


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
    commit = derived_source_commit(entry, pin)
    if not commit.startswith(header["commit"]):
        return f"header commit {header['commit']} is not the pinned examples commit {commit[:12]}"
    return ""


def validate_derived_bytes(data: bytes, entry: dict, pin: dict, canonical_rel: str,
                           canonical_sha: str) -> str:
    """Return an error description if `data` does not satisfy the pin for `entry`."""
    if entry["kind"] not in ("divergente", "generated"):
        return f"unknown pin kind {entry['kind']!r}"
    if entry["kind"] == "generated" and entry.get("sourceCommit") and entry["sourceCommit"] != pin["examplesCommit"]:
        return (
            f"generated copy declares sourceCommit {str(entry['sourceCommit'])[:12]} "
            f"but examplesCommit is {pin['examplesCommit'][:12]}"
        )
    first_line = data.split(b"\n", 1)[0]
    header, body = split_header(data)
    problem = header_problem(header, entry, pin, canonical_rel, first_line)
    if problem:
        return problem
    body_sha = sha256_hex(body)
    if body_sha != entry["sha256"]:
        return f"body sha256 {body_sha[:12]} does not match the pin {entry['sha256'][:12]}"
    if entry["kind"] == "generated" and body_sha != canonical_sha:
        return "generated body does not match the canonical sha256"
    return ""


def check_provenance(root: Path, pin: dict, canonical_rel: str) -> tuple[list[str], int]:
    """Verify git provenance for `examplesCommit` and any distinct derived `sourceCommit`."""
    messages: list[str] = []
    failures = 0
    pin_commit = str(pin.get("examplesCommit", ""))
    if not git_repository(root):
        messages.append(
            f"SKIP provenance: no git history at {root}; the pinned commit {pin_commit[:12]} "
            "cannot be corroborated with git show"
        )
        return messages, 0
    if git_commit_present(root, pin_commit):
        for entry in pin["canonical"]:
            blob = git_show_bytes(root, pin_commit, entry["path"])
            if blob is None:
                messages.append(
                    f"FAIL {entry['path']}: pinned commit {pin_commit[:12]} does not contain the canonical file"
                )
                failures += 1
                continue
            actual = sha256_hex(blob)
            if actual != entry["sha256"]:
                messages.append(
                    f"FAIL {entry['path']}: pinned commit {pin_commit[:12]} holds sha256 {actual[:12]} "
                    f"but the pin states {entry['sha256'][:12]}"
                )
                failures += 1
            else:
                messages.append(
                    f"OK {entry['path']}: pinned commit {pin_commit[:12]} holds the pinned bytes (git show)"
                )
    elif git_is_shallow(root):
        messages.append(
            f"SKIP provenance: shallow clone does not hold the pinned commit {pin_commit[:12]}; "
            "corroborate it with git show in a full clone"
        )
    else:
        messages.append(
            f"FAIL provenance: pinned commit {pin_commit[:12]} is not present in this repository"
        )
        failures += 1
    seen_derived: set[str] = set()
    for entry in pin["derived"]:
        if entry["kind"] == "generated" and entry.get("sourceCommit") and entry["sourceCommit"] != pin_commit:
            messages.append(
                f"FAIL {entry['repo']}/{entry['path']}: generated copy declares sourceCommit "
                f"{str(entry['sourceCommit'])[:12]} but examplesCommit is {pin_commit[:12]}"
            )
            failures += 1
            continue
        source_commit = derived_source_commit(entry, pin)
        if source_commit == pin_commit or source_commit in seen_derived:
            continue
        seen_derived.add(source_commit)
        if git_commit_present(root, source_commit):
            if git_show_bytes(root, source_commit, canonical_rel) is None:
                messages.append(
                    f"FAIL {entry['repo']}/{entry['path']}: sourceCommit {source_commit[:12]} "
                    f"does not contain {canonical_rel}"
                )
                failures += 1
            else:
                messages.append(
                    f"OK {entry['repo']}/{entry['path']}: sourceCommit {source_commit[:12]} "
                    f"contains {canonical_rel} (git show)"
                )
        elif git_is_shallow(root):
            messages.append(
                f"SKIP provenance: shallow clone does not hold derived sourceCommit {source_commit[:12]}"
            )
        else:
            messages.append(
                f"FAIL {entry['repo']}/{entry['path']}: sourceCommit {source_commit[:12]} "
                "is not present in this repository"
            )
            failures += 1
    return messages, failures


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
    canonical_rel = lab_canonical(pin)["path"]
    canonical_sha = canonical_shas.get(canonical_rel, "")
    prov_messages, prov_failures = check_provenance(root, pin, canonical_rel)
    for line in prov_messages:
        print(line)
    failures += prov_failures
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
        problem = validate_derived_bytes(path.read_bytes(), entry, pin, canonical_rel, canonical_sha)
        if problem:
            print(f"FAIL {label}: {problem}")
            failures += 1
            continue
        print(f"OK {label}: header and body sha256 match the pin ({entry['kind']})")
    return 1 if failures else 0


def run_sync(root: Path, force_hash: str) -> int:
    pin_path = root / "tools" / PIN_NAME
    if not pin_path.is_file():
        print(f"FAIL {PIN_NAME}: pin file is missing")
        return 1
    original_pin_bytes = pin_path.read_bytes()
    pin = json.loads(original_pin_bytes.decode("utf-8"))
    new_pin = copy.deepcopy(pin)
    old_examples_commit = str(pin["examplesCommit"])
    head = git_head(root)

    canonical_bytes: dict[str, bytes] = {}
    canonical_changed = False
    for entry in new_pin["canonical"]:
        path = root / entry["path"]
        if not path.is_file():
            print(f"FAIL {entry['path']}: canonical file is missing")
            return 1
        data = path.read_bytes()
        canonical_bytes[entry["path"]] = data
        actual = sha256_hex(data)
        if actual != entry["sha256"]:
            entry["sha256"] = actual
            canonical_changed = True

    if canonical_changed and head is not None:
        new_pin["examplesCommit"] = head[0]

    canonical_rel = lab_canonical(new_pin)["path"]
    canonical_body = canonical_bytes[canonical_rel]
    canonical_sha = sha256_hex(canonical_body)

    staged_writes: list[tuple[Path, bytes, bytes, str, str]] = []
    messages: list[str] = []
    refusals: list[str] = []

    for entry in new_pin["derived"]:
        label = f"{entry['repo']}/{entry['path']}"
        sibling, tried = sibling_root(entry, root)
        if sibling is None:
            where = ", ".join(str(p) for p in tried)
            messages.append(
                f"SKIP {label}: sibling clone not present (tried: {where}; set {entry.get('siblingEnv', '')} to point at it)"
            )
            continue
        path = sibling / entry["path"]
        if not path.is_file():
            messages.append(
                f"REFUSE {label}: sibling clone is present but the derived copy is missing; sync does not recreate it"
            )
            refusals.append(label)
            continue
        current_bytes = path.read_bytes()
        _header, body = split_header(current_bytes)
        body_sha = sha256_hex(body)
        if entry["kind"] == "divergente":
            if body_sha != entry["sha256"] and body_sha != force_hash:
                messages.append(
                    f"REFUSE {label}: body sha256 {body_sha[:12]} differs from the pin {entry['sha256'][:12]}; "
                    f"sync never rewrites a divergente body by hand (acknowledge it with --force-hash {body_sha})"
                )
                refusals.append(label)
                continue
            if body_sha != entry["sha256"]:
                entry["sha256"] = body_sha
                target_commit = head[0] if head is not None else str(new_pin["examplesCommit"])
                if target_commit == new_pin["examplesCommit"]:
                    entry.pop("sourceCommit", None)
                else:
                    entry["sourceCommit"] = target_commit
            elif canonical_changed and "sourceCommit" not in entry and old_examples_commit != new_pin["examplesCommit"]:
                entry["sourceCommit"] = old_examples_commit
            target_commit = derived_source_commit(entry, new_pin)
            if not validate_derived_bytes(current_bytes, entry, new_pin, canonical_rel, canonical_sha):
                messages.append(f"UNCHANGED {label}: already matches the pin (divergente)")
                continue
            commit_short = git_short_commit(root, target_commit)
            new_bytes = header_line("divergente", canonical_rel, commit_short) + body
            problem = validate_derived_bytes(new_bytes, entry, new_pin, canonical_rel, canonical_sha)
            if problem:
                messages.append(f"REFUSE {label}: staged output failed validation ({problem})")
                refusals.append(label)
                continue
            staged_writes.append((path, current_bytes, new_bytes, label, "divergente header stamped, body unchanged"))
        elif entry["kind"] == "generated":
            if body_sha not in (entry["sha256"], canonical_sha) and body_sha != force_hash:
                messages.append(
                    f"REFUSE {label}: body sha256 {body_sha[:12]} differs from both the pin {entry['sha256'][:12]} "
                    f"and the canonical body {canonical_sha[:12]} (acknowledge it with --force-hash {body_sha})"
                )
                refusals.append(label)
                continue
            if entry.get("sourceCommit") and entry["sourceCommit"] != new_pin["examplesCommit"]:
                messages.append(
                    f"REFUSE {label}: generated copy declares sourceCommit {str(entry['sourceCommit'])[:12]} "
                    f"but examplesCommit is {new_pin['examplesCommit'][:12]}"
                )
                refusals.append(label)
                continue
            if entry["sha256"] != canonical_sha:
                entry["sha256"] = canonical_sha
            if body == canonical_body and not validate_derived_bytes(
                current_bytes, entry, new_pin, canonical_rel, canonical_sha
            ):
                messages.append(f"UNCHANGED {label}: already matches the pin (generated)")
                continue
            commit_short = git_short_commit(root, str(new_pin["examplesCommit"]))
            new_bytes = header_line("generated", canonical_rel, commit_short) + canonical_body
            problem = validate_derived_bytes(new_bytes, entry, new_pin, canonical_rel, canonical_sha)
            if problem:
                messages.append(f"REFUSE {label}: staged output failed validation ({problem})")
                refusals.append(label)
                continue
            staged_writes.append((path, current_bytes, new_bytes, label, f"regenerated from {canonical_rel}"))
        else:
            messages.append(f"REFUSE {label}: unknown pin kind {entry['kind']!r}")
            refusals.append(label)

    # Validate provenance of the staged pin before writing a single byte.
    prov_messages, prov_failures = check_provenance(root, new_pin, canonical_rel)
    if prov_failures:
        for line in prov_messages:
            if line.startswith("FAIL"):
                messages.append(line.replace("FAIL ", "REFUSE ", 1))
        if canonical_changed:
            messages.append(
                "REFUSE provenance: commit the canonical change first so HEAD holds the pinned bytes before running sync"
            )
        refusals.append("provenance")

    new_pin_bytes = pin_json_bytes(new_pin)
    pin_changed = new_pin_bytes != original_pin_bytes

    if refusals:
        for line in messages:
            print(line)
        print("REFUSED: " + ", ".join(refusals))
        return 1

    written: list[tuple[Path, bytes]] = []
    try:
        for path, original_bytes, new_bytes, label, action in staged_writes:
            atomic_write_bytes(path, new_bytes)
            written.append((path, original_bytes))
            messages.append(f"SYNCED {label}: {action}")
        if pin_changed:
            atomic_write_bytes(pin_path, new_pin_bytes)
            written.append((pin_path, original_pin_bytes))
            messages.append(f"UPDATED {PIN_NAME}: canonical hashes and examples commit {new_pin['examplesCommit'][:12]}")
        elif not staged_writes:
            messages.append(f"UNCHANGED {PIN_NAME}: pin and derived copies already match")
    except OSError as exc:
        restored = 0
        rollback_errors: list[str] = []
        for path, original_bytes in reversed(written):
            try:
                atomic_write_bytes(path, original_bytes)
                restored += 1
            except OSError as rb_exc:
                rollback_errors.append(f"{path}: {rb_exc}")
        if rollback_errors:
            print(
                f"FAIL write error: {exc}; rolled back {restored} of {len(written)} file(s); "
                f"rollback failed for: {'; '.join(rollback_errors)}"
            )
        else:
            print(f"FAIL write error: {exc}; rolled back {restored} file(s)")
        return 1

    for line in messages:
        print(line)
    return 0


def _git_cmd(repo: Path, *args: str) -> str:
    env = {
        **os.environ,
        "GIT_AUTHOR_NAME": "Test",
        "GIT_AUTHOR_EMAIL": "test@example.com",
        "GIT_COMMITTER_NAME": "Test",
        "GIT_COMMITTER_EMAIL": "test@example.com",
    }
    return subprocess.run(
        ["git", *args],
        cwd=str(repo),
        check=True, capture_output=True, text=True, env=env,
    ).stdout.strip()


def self_test() -> int:
    """Verify check, provenance, mutation detection, idempotency, and atomic staging."""
    import contextlib
    import io

    failures = 0

    def capture(fn, *args) -> tuple[int, str]:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = fn(*args)
        return code, buf.getvalue()

    def expect(name: str, cond: bool, detail: str = "") -> None:
        nonlocal failures
        if not cond:
            print(f"FAIL self-test [{name}]: {detail}")
            failures += 1

    def make_fixture(with_generated: bool = False):
        tmp = Path(tempfile.mkdtemp(prefix="petclinic-source-test-"))
        try:
            return _populate_fixture(tmp, with_generated)
        except BaseException:
            shutil.rmtree(tmp, ignore_errors=True)
            raise

    def _populate_fixture(tmp: Path, with_generated: bool):
        root = tmp / "examples"
        (root / "tools").mkdir(parents=True)
        (root / "pipelines" / "petclinic-hosted").mkdir(parents=True)
        e2e = tmp / "e2e"
        (e2e / "pipelines").mkdir(parents=True)
        pk = tmp / "pk"
        (pk / "examples" / "ci-cd" / "petclinic").mkdir(parents=True)

        maven_v1 = b"// canonical maven v1\npipeline { }\n"
        hosted_v1 = b"// canonical hosted v1\npipeline { }\n"
        (root / "pipelines/petclinic-maven.pipeline.kts").write_bytes(maven_v1)
        (root / "pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts").write_bytes(hosted_v1)
        _git_cmd(root, "init", "-q")
        _git_cmd(root, "add", ".")
        _git_cmd(root, "commit", "-q", "-m", "chore: fixture v1")
        c1 = _git_cmd(root, "rev-parse", "HEAD")
        c1_short = _git_cmd(root, "rev-parse", "--short", c1)

        maven_v2 = b"// canonical maven v2\npipeline { }\n"
        (root / "pipelines/petclinic-maven.pipeline.kts").write_bytes(maven_v2)
        _git_cmd(root, "add", ".")
        _git_cmd(root, "commit", "-q", "-m", "chore: fixture v2")
        c2 = _git_cmd(root, "rev-parse", "HEAD")
        c2_short = _git_cmd(root, "rev-parse", "--short", c2)

        e2e_body = b"// e2e derived body\npipeline { }\n"
        dsl_notice = b"// Minimum engine: PipelineK main after the 0.109.0 release.\n"
        pk_body = b"// pk derived body\n" + dsl_notice + b"pipeline { }\n"
        e2e_path = e2e / "pipelines/petclinic.pipeline.kts"
        pk_path = pk / "examples/ci-cd/petclinic/petclinic.pipeline.kts"
        e2e_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c1_short) + e2e_body)
        pk_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c1_short) + pk_body)

        derived = [
            {
                "repo": "pipelinek-fabric-e2e",
                "siblingEnv": "PETCLINIC_SIBLING_E2E",
                "path": "pipelines/petclinic.pipeline.kts",
                "kind": "divergente",
                "sourceCommit": c1,
                "reason": "e2e fixture",
                "sha256": sha256_hex(e2e_body),
            },
            {
                "repo": "pipeline-kotlin",
                "siblingEnv": "PETCLINIC_SIBLING_PK",
                "path": "examples/ci-cd/petclinic/petclinic.pipeline.kts",
                "kind": "divergente",
                "sourceCommit": c1,
                "reason": "pk fixture",
                "sha256": sha256_hex(pk_body),
            },
        ]
        gen_path = None
        if with_generated:
            gen = tmp / "gen"
            (gen / "pipelines").mkdir(parents=True)
            gen_path = gen / "pipelines/petclinic.pipeline.kts"
            gen_path.write_bytes(header_line("generated", "pipelines/petclinic-maven.pipeline.kts", c2_short) + maven_v2)
            derived.append({
                "repo": "gen-sibling",
                "siblingEnv": "PETCLINIC_SIBLING_GEN",
                "path": "pipelines/petclinic.pipeline.kts",
                "kind": "generated",
                "reason": "gen fixture",
                "sha256": sha256_hex(maven_v2),
            })

        pin = {
            "schema": "pipelinek.petclinic-source/1",
            "examplesCommit": c2,
            "canonical": [
                {"path": "pipelines/petclinic-maven.pipeline.kts", "role": "lab-canonical", "sha256": sha256_hex(maven_v2)},
                {"path": "pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts", "role": "hosted-canonical", "sha256": sha256_hex(hosted_v1)},
            ],
            "derived": derived,
        }
        pin_path = root / "tools" / PIN_NAME
        pin_path.write_bytes(pin_json_bytes(pin))

        env = {
            "PETCLINIC_SIBLING_E2E": str(e2e),
            "PETCLINIC_SIBLING_PK": str(pk),
        }
        if with_generated:
            env["PETCLINIC_SIBLING_GEN"] = str(tmp / "gen")
        return tmp, root, pin_path, e2e_path, pk_path, gen_path, c1, c1_short, c2, c2_short, env

    def with_env(overrides: dict[str, str]):
        saved = {k: os.environ.get(k) for k in overrides}
        os.environ.update(overrides)
        return saved

    def restore_env(saved: dict[str, str | None]) -> None:
        for k, v in saved.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

    # 1. Baseline check passes with canonicals, provenance, and both divergente copies.
    tmp, root, pin_path, e2e_path, pk_path, gen_path, c1, c1_short, c2, c2_short, env = make_fixture(with_generated=True)
    saved = with_env(env)
    try:
        code, out = capture(run_check, root)
        expect("baseline check passes", code == 0, out)

        # 2. Every body mutation fails detection.
        orig_maven = (root / "pipelines/petclinic-maven.pipeline.kts").read_bytes()
        (root / "pipelines/petclinic-maven.pipeline.kts").write_bytes(orig_maven + b"// mutated\n")
        code, out = capture(run_check, root)
        expect(
            "maven canonical body mutation fails",
            code == 1 and "FAIL pipelines/petclinic-maven.pipeline.kts:" in out and "does not match the pin" in out,
            out,
        )
        (root / "pipelines/petclinic-maven.pipeline.kts").write_bytes(orig_maven)

        orig_hosted = (root / "pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts").read_bytes()
        (root / "pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts").write_bytes(orig_hosted + b"// mutated\n")
        code, out = capture(run_check, root)
        expect(
            "hosted canonical body mutation fails",
            code == 1 and "FAIL pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts:" in out and "does not match the pin" in out,
            out,
        )
        (root / "pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts").write_bytes(orig_hosted)

        for label, target in (("e2e", e2e_path), ("pk", pk_path), ("gen", gen_path)):
            orig = target.read_bytes()
            target.write_bytes(orig + b"// mutated\n")
            code, out = capture(run_check, root)
            expect(f"{label} derived body mutation fails", code == 1 and "body sha256" in out, out)
            target.write_bytes(orig)

        # 3. Header and provenance mutations fail detection.
        orig_e2e = e2e_path.read_bytes()
        _hdr, e2e_body = split_header(orig_e2e)
        e2e_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c2_short) + e2e_body)
        code, out = capture(run_check, root)
        expect("wrong header commit fails", code == 1 and "header commit" in out, out)
        e2e_path.write_bytes(header_line("generated", "pipelines/petclinic-maven.pipeline.kts", c1_short) + e2e_body)
        code, out = capture(run_check, root)
        expect("wrong header kind fails", code == 1 and "header kind" in out, out)
        e2e_path.write_bytes(e2e_body)
        code, out = capture(run_check, root)
        expect("missing header fails", code == 1 and "missing GENERATED header" in out, out)
        e2e_path.write_bytes(orig_e2e)

        orig_pin = pin_path.read_bytes()
        bad_pin = json.loads(orig_pin)
        bad_pin["examplesCommit"] = c1
        pin_path.write_bytes(pin_json_bytes(bad_pin))
        code, out = capture(run_check, root)
        expect("canonical provenance mismatch fails", code == 1 and "holds sha256" in out, out)
        bad_pin = json.loads(orig_pin)
        bad_pin["derived"][0]["sourceCommit"] = "deadbeef" * 5
        pin_path.write_bytes(pin_json_bytes(bad_pin))
        code, out = capture(run_check, root)
        expect("missing derived sourceCommit fails", code == 1 and "not present" in out, out)
        bad_pin = json.loads(orig_pin)
        bad_pin["derived"][2]["sourceCommit"] = c1
        pin_path.write_bytes(pin_json_bytes(bad_pin))
        code, out = capture(run_check, root)
        expect("generated mismatched sourceCommit fails", code == 1 and "generated copy declares sourceCommit" in out, out)
        saved_gen_env = os.environ.pop("PETCLINIC_SIBLING_GEN", None)
        try:
            code, out = capture(run_check, root)
            expect(
                "generated mismatched sourceCommit fails when sibling absent",
                code == 1 and "FAIL gen-sibling/pipelines/petclinic.pipeline.kts: generated copy declares sourceCommit" in out,
                out,
            )
        finally:
            if saved_gen_env is not None:
                os.environ["PETCLINIC_SIBLING_GEN"] = saved_gen_env
        pin_path.write_bytes(orig_pin)

        # 4. Metadata-only commit: sync is a strict no-op (no rewrites, same mtimes and commit).
        (root / "README.md").write_text("metadata only\n", encoding="utf-8")
        _git_cmd(root, "add", "README.md")
        _git_cmd(root, "commit", "-q", "-m", "docs: metadata only")
        old_ts = 1700000000
        for p in (pin_path, e2e_path, pk_path, gen_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, pk_path, gen_path)}
        code, out = capture(run_sync, root, "")
        expect("metadata-only sync exits 0", code == 0, out)
        for p, (b, mt) in before.items():
            expect(f"metadata-only sync leaves {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)

        # 5. Stale header on one derived file rewrites ONLY that file and preserves DSL notice.
        stale_pk = header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", "abcdef1") + split_header(pk_path.read_bytes())[1]
        pk_path.write_bytes(stale_pk)
        for p in (pin_path, e2e_path, pk_path, gen_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, gen_path)}
        code, out = capture(run_sync, root, "")
        expect("stale header repair exits 0", code == 0, out)
        expect("dsl notice preserved after header repair", b"Minimum engine: PipelineK main after the 0.109.0 release." in pk_path.read_bytes())
        expect("repaired header matches sourceCommit", pk_path.read_bytes().startswith(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c1_short)))
        for p, (b, mt) in before.items():
            expect(f"stale header repair leaves unchanged {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)
        code, out = capture(run_check, root)
        expect("check passes after header repair", code == 0, out)

        # 6. Rejection leaves pin and earlier derived copies completely untouched.
        stale_e2e = header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", "abcdef1") + split_header(e2e_path.read_bytes())[1]
        e2e_path.write_bytes(stale_e2e)
        pk_saved = pk_path.read_bytes()
        pk_path.write_bytes(pk_saved + b"// unauthorized edit\n")
        for p in (pin_path, e2e_path, pk_path, gen_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, pk_path, gen_path)}
        code, out = capture(run_sync, root, "")
        expect("sync refuses tampered second derived copy", code == 1 and "REFUSED" in out, out)
        for p, (b, mt) in before.items():
            expect(f"rejection leaves {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)
        pk_path.write_bytes(pk_saved)
        e2e_path.write_bytes(orig_e2e)

        # 7. Uncommitted canonical change is refused before touching any file.
        maven_v3 = b"// canonical maven v3\npipeline { }\n"
        (root / "pipelines/petclinic-maven.pipeline.kts").write_bytes(maven_v3)
        for p in (pin_path, e2e_path, pk_path, gen_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, pk_path, gen_path)}
        code, out = capture(run_sync, root, "")
        expect("uncommitted canonical change refused", code == 1 and "REFUSED" in out, out)
        for p, (b, mt) in before.items():
            expect(f"uncommitted refusal leaves {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)

        # 8. Committed canonical change updates pin + generated copy, preserves divergente sourceCommit.
        _git_cmd(root, "add", "pipelines/petclinic-maven.pipeline.kts")
        _git_cmd(root, "commit", "-q", "-m", "chore: fixture v3")
        c3 = _git_cmd(root, "rev-parse", "HEAD")
        c3_short = _git_cmd(root, "rev-parse", "--short", c3)
        for p in (e2e_path, pk_path):
            os.utime(p, (old_ts, old_ts))
        div_before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (e2e_path, pk_path)}
        code, out = capture(run_sync, root, "")
        expect("committed canonical sync exits 0", code == 0, out)
        expect("pin examplesCommit updated to c3", json.loads(pin_path.read_text())["examplesCommit"] == c3, out)
        expect("generated copy updated to c3", gen_path.read_bytes() == header_line("generated", "pipelines/petclinic-maven.pipeline.kts", c3_short) + maven_v3, out)
        for p, (b, mt) in div_before.items():
            expect(f"divergente {p.name} stays untouched on canonical bump", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)
        code, out = capture(run_check, root)
        expect("check passes after committed canonical sync", code == 0, out)

        # 9. Force-hash updates one divergente copy and keeps DSL notice intact.
        new_pk_body = split_header(pk_path.read_bytes())[1] + b"// ported note\n"
        pk_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c1_short) + new_pk_body)
        code, out = capture(run_sync, root, sha256_hex(new_pk_body))
        expect("force-hash sync exits 0", code == 0, out)
        expect("dsl notice preserved after force-hash", b"Minimum engine: PipelineK main after the 0.109.0 release." in pk_path.read_bytes())
        expect("force-hash stamps current HEAD", pk_path.read_bytes().startswith(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", c3_short)))
        code, out = capture(run_check, root)
        expect("check passes after force-hash sync", code == 0, out)

        # 10. Missing derived file and unknown kind refuse without modifying earlier files or pin.
        e2e_path.write_bytes(stale_e2e)
        gen_saved = gen_path.read_bytes()
        gen_path.unlink()
        for p in (pin_path, e2e_path, pk_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, pk_path)}
        code, out = capture(run_sync, root, "")
        expect("missing derived copy refused", code == 1 and "REFUSED" in out, out)
        for p, (b, mt) in before.items():
            expect(f"missing-file refusal leaves {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)
        gen_path.write_bytes(gen_saved)

        pin_saved = pin_path.read_bytes()
        bad_kind_pin = json.loads(pin_saved)
        bad_kind_pin["derived"][2]["kind"] = "mystery"
        pin_path.write_bytes(pin_json_bytes(bad_kind_pin))
        for p in (pin_path, e2e_path, pk_path, gen_path):
            os.utime(p, (old_ts, old_ts))
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (pin_path, e2e_path, pk_path, gen_path)}
        code, out = capture(run_sync, root, "")
        expect("unknown kind refused", code == 1 and "REFUSED" in out, out)
        for p, (b, mt) in before.items():
            expect(f"unknown-kind refusal leaves {p.name} untouched", p.read_bytes() == b and p.stat().st_mtime_ns == mt, out)
        pin_path.write_bytes(pin_saved)

        # 11. Rollback reports any OSError instead of swallowing it silently.
        e2e_saved = e2e_path.read_bytes()
        pk_saved = pk_path.read_bytes()
        e2e_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", "abcdef1") + split_header(e2e_saved)[1])
        pk_path.write_bytes(header_line("divergente", "pipelines/petclinic-maven.pipeline.kts", "abcdef1") + split_header(pk_saved)[1])
        real_atomic_write = globals()["atomic_write_bytes"]
        calls = 0

        def failing_atomic_write(path: Path, data: bytes) -> None:
            nonlocal calls
            calls += 1
            if calls == 1:
                real_atomic_write(path, data)
                return
            if calls == 2:
                raise OSError("disk full")
            raise OSError("read-only rollback")

        globals()["atomic_write_bytes"] = failing_atomic_write
        try:
            code, out = capture(run_sync, root, "")
        finally:
            globals()["atomic_write_bytes"] = real_atomic_write
            e2e_path.write_bytes(e2e_saved)
            pk_path.write_bytes(pk_saved)
        expect(
            "rollback error is reported",
            code == 1
            and "rolled back 0 of 1 file(s)" in out
            and "rollback failed for:" in out
            and "read-only rollback" in out,
            out,
        )
    finally:
        restore_env(saved)
        shutil.rmtree(tmp, ignore_errors=True)

    print("petclinic-source self-test:", "all checks passed" if failures == 0 else f"{failures} failure(s)")
    return 0 if failures == 0 else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent),
                        help="examples repository root (default: this tool's repository)")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("check", help="verify the canonical files and the derived copies against the pin")
    sync_parser = sub.add_parser("sync", help="regenerate the derived copies and stamp their headers")
    sync_parser.add_argument("--force-hash", default="",
                             help="acknowledge one derived body by its current sha256")
    sub.add_parser("self-test", help="verify check, provenance, mutation detection, idempotency, and atomic staging")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if args.command == "check":
        return run_check(root)
    if args.command == "self-test":
        return self_test()
    return run_sync(root, args.force_hash)


if __name__ == "__main__":
    sys.exit(main())
