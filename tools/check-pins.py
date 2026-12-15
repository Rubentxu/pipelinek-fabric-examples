#!/usr/bin/env python3
"""Revalidate the upstream pins of the canonical examples, cheaply, with one receipt line each.

A canonical example fixes its upstream project at one commit: its manifest (`pipelines/<key>.pipeline.yaml`)
carries `<PREFIX>_SOURCE_URL` and `<PREFIX>_SOURCE_COMMIT` under `env:` (and the same commit as the
`upstream-commit` annotation). This tool checks, without building anything and without a full clone, that

  (a) the pinned SHA is still reachable in its repository: `git ls-remote` proves the repository
      answers, then a targeted, shallow, blob-filtered fetch of that one commit proves the object
      itself is served (a commit a force-push orphaned is refused here, before any build would be);
  (b) the lockfile at that commit still resolves in the cheap, honest sense of its ecosystem: the
      file is present and parses, its internal cross-references hold (every `go.mod` require is in
      `go.sum`, every `uv.lock` dependency is a locked package, every npm entry carries a version),
      and a bounded sample of the index hrefs it declares answers HEAD (Maven Central POMs, the
      files.pythonhosted.org wheels/sdists behind `uv.lock`, registry.npmjs.org tarballs, the Go
      module proxy `.info` documents). The sample size is `--max-heads` (default 8); the receipt
      always says how many hrefs were actually asked.

    check-pins.py [--root DIR] [--all] [--max-heads N] [--timeout S] [EXAMPLE ...]
    check-pins.py self-test

With no EXAMPLE the four language references with a lockfile pin are checked (`petclinic-maven`,
`fastapi`, `productcatalog-go`, `typescript`), and the hosted examples are reported as SKIP: they
carry no pin by design (`petclinic-hosted` clones `main`; `maquinaria-hosted` has no upstream), so
there is nothing to revalidate. `--all` widens the run to every pinned pipeline in `pipelines/`,
including the Rust and .NET canonical references and the Jenkins-pattern pipelines that share the
same upstream pins. Naming an EXAMPLE checks only those.

One receipt line per example on stdout: `OK <key>: ...`, `FAIL <key>: <concrete cause>`, or
`SKIP <key>: ...`. Exit 0 when every checked pin is OK, 1 when any check fails (naming the example),
2 on usage errors. Limits, stated plainly: this never runs a build, a restore or an install, never
downloads the dependency tree, and the HEAD sample proves the index hosts answer for those hrefs --
it does not prove a full `npm ci`, `uv sync --frozen`, `go mod verify` or Maven build would pass.

Standard library only: this runs on the machine of whoever tries the product.
"""

from __future__ import annotations

import argparse
import datetime
import json
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

try:
    import tomllib
except ModuleNotFoundError:  # Python < 3.11: the TOML locks fall back to a lighter scan.
    tomllib = None  # type: ignore[assignment]

DEFAULT_EXAMPLES = ("petclinic-maven", "fastapi", "productcatalog-go", "typescript")
SHA_RE = re.compile(r"^[0-9a-f]{40}$")
USER_AGENT = "pipelinek-check-pins/1"


@dataclass
class Example:
    key: str
    manifest: Path
    hosted: bool = False
    language: str = ""
    upstream: str = ""
    upstream_ref: str = ""
    slice_path: str = ""
    env: dict = field(default_factory=dict)

    @property
    def source_url(self) -> str:
        for name, value in sorted(self.env.items()):
            if name.endswith("_SOURCE_URL"):
                return value
        return ""

    @property
    def source_commit(self) -> str:
        for name, value in sorted(self.env.items()):
            if name.endswith("_SOURCE_COMMIT"):
                return value
        return ""

    @property
    def annotation_commit(self) -> str:
        return getattr(self, "_annotation_commit", "")

    @annotation_commit.setter
    def annotation_commit(self, value: str) -> None:
        self._annotation_commit = value


def _manifest_value(text: str, *headers: str) -> str:
    """The value of a `key: value` line under the given 2-space headers, read as text."""
    pattern = r"^    ([A-Za-z][\w-]*):\s*(.+?)\s*$"
    wanted = set(headers)
    current_header = None
    values = {}
    for line in text.splitlines():
        header = re.match(r"^  ([\w-]+):\s*$", line)
        if header:
            current_header = header.group(1)
            continue
        if re.match(r"^  \S", line):
            current_header = None
        if current_header not in wanted:
            continue
        match = re.match(pattern, line)
        if match:
            values[match.group(1)] = match.group(2).strip().strip('"')
    return values


def parse_manifest(path: Path, key: str, hosted: bool = False) -> Example:
    text = path.read_text(encoding="utf-8")
    example = Example(key=key, manifest=path, hosted=hosted)
    labels = _manifest_value(text, "labels")
    annotations = _manifest_value(text, "annotations")
    example.language = labels.get("language", "")
    example.upstream = annotations.get("upstream", "")
    example.upstream_ref = annotations.get("upstream-ref", "")
    example.annotation_commit = annotations.get("upstream-commit", "")
    example.slice_path = annotations.get("slice", "")
    in_env = False
    for line in text.splitlines():
        if re.match(r"^  env:\s*$", line):
            in_env = True
            continue
        if in_env and re.match(r"^  \S", line):
            in_env = False
        if not in_env:
            continue
        match = re.match(r"^    ([A-Z][A-Z0-9_]*):\s*(.+?)\s*$", line)
        if match:
            example.env[match.group(1)] = match.group(2).strip().strip('"')
    return example


def discover(root: Path) -> dict[str, Example]:
    examples: dict[str, Example] = {}
    for path in sorted((root / "pipelines").glob("*.pipeline.yaml")):
        key = path.name[: -len(".pipeline.yaml")]
        examples[key] = parse_manifest(path, key)
    for path in sorted((root / "pipelines").glob("*/*.pipeline.yaml")):
        examples[path.parent.name] = parse_manifest(path, path.parent.name, hosted=True)
    return examples


def manifest_problems(example: Example) -> list[str]:
    problems = []
    if not example.source_url and not example.source_commit:
        return problems
    if not example.source_url:
        problems.append("the manifest names a source commit with no source url")
    if not example.source_commit:
        problems.append("the manifest names a source url with no source commit")
    if example.source_commit and not SHA_RE.match(example.source_commit):
        problems.append(f"the pin {example.source_commit!r} is not a full 40-hex SHA")
    if (
        example.annotation_commit
        and example.source_commit
        and example.annotation_commit != example.source_commit
    ):
        problems.append(
            f"the annotation upstream-commit {example.annotation_commit} disagrees with the env pin {example.source_commit}"
        )
    return problems


def run_git(args: list[str], timeout: int) -> subprocess.CompletedProcess:
    return subprocess.run(["git", *args], capture_output=True, text=True, timeout=timeout)


def summarize(text: str) -> str:
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    summary = " | ".join(lines[-2:])
    return summary[:260] if len(summary) > 260 else summary


@dataclass
class PinState:
    ok: bool
    detail: str
    repo: Path | None = None


class PinFetcher:
    """Targeted fetch of one pinned commit per distinct (url, sha), reused within a run."""

    def __init__(self, scratch: Path, timeout: int):
        self.scratch = scratch
        self.timeout = timeout
        self.cache: dict[tuple[str, str], PinState] = {}
        self.counter = 0

    def fetch(self, url: str, sha: str) -> PinState:
        key = (url, sha)
        if key in self.cache:
            return self.cache[key]
        state = self._fetch(url, sha)
        self.cache[key] = state
        return state

    def _fetch(self, url: str, sha: str) -> PinState:
        try:
            remote = run_git(["ls-remote", url], self.timeout)
        except subprocess.TimeoutExpired:
            return PinState(False, f"SHA not reachable: `git ls-remote {url}` timed out after {self.timeout}s (host unreachable)")
        except OSError as exc:
            return PinState(False, f"SHA not reachable: cannot run git ({exc})")
        if remote.returncode != 0:
            return PinState(False, f"repository unreachable: `git ls-remote {url}` failed: {summarize(remote.stderr)}")
        refs: dict[str, str] = {}
        for line in remote.stdout.splitlines():
            parts = line.split("\t")
            if len(parts) == 2:
                refs.setdefault(parts[0], parts[1])
        tip_ref = refs.get(sha, "")
        self.counter += 1
        repo = self.scratch / f"pin-{self.counter}"
        repo.mkdir(parents=True, exist_ok=True)
        try:
            run_git(["init", "-q", str(repo)], self.timeout)
            target = tip_ref if tip_ref and not tip_ref.startswith("refs/pull/") else sha
            fetched = run_git(
                ["-C", str(repo), "fetch", "-q", "--depth", "1", "--filter=blob:none", url, target],
                self.timeout,
            )
            if fetched.returncode != 0:
                fetched = run_git(["-C", str(repo), "fetch", "-q", "--depth", "1", url, target], self.timeout)
        except subprocess.TimeoutExpired:
            return PinState(False, f"SHA not reachable: targeted fetch of {sha[:12]} from {url} timed out (host unreachable)")
        if fetched.returncode != 0:
            note = f"the repository answers ({len(refs)} refs) but does not serve this commit" if tip_ref == "" else "the repository does not serve this commit"
            return PinState(False, f"SHA not reachable: {note}: {summarize(fetched.stderr)}")
        head = run_git(["-C", str(repo), "rev-parse", "FETCH_HEAD"], self.timeout)
        if head.stdout.strip() != sha:
            return PinState(False, f"SHA not reachable: the targeted fetch landed on {head.stdout.strip()[:12]}, not the pin")
        where = f"tip of {tip_ref}" if tip_ref else "reachable object, not a ref tip"
        return PinState(True, f"SHA reachable by targeted fetch ({where}, FETCH_HEAD == pin)", repo)


def show_text(repo: Path, sha: str, path: str, timeout: int) -> str | None:
    """One blob from the targeted fetch, fetched lazily on demand; None when absent."""
    try:
        shown = run_git(["-C", str(repo), "show", f"{sha}:{path}"], timeout)
    except (subprocess.TimeoutExpired, OSError):
        return None
    if shown.returncode != 0:
        return None
    return shown.stdout


def head_once(url: str, timeout: int) -> str:
    """`200`, `HTTP 404`, or `no answer (<error>)` -- the third is a host that did not answer."""
    request = urllib.request.Request(url, method="HEAD", headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return str(response.status)
    except urllib.error.HTTPError as exc:
        return f"HTTP {exc.code}"
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        reason = getattr(exc, "reason", exc)
        return f"no answer ({str(reason)[:120]})"


def check_heads(targets: list[tuple[str, str]], budget: int, timeout: int) -> tuple[bool, str]:
    """HEAD a bounded, deterministic sample of the hrefs a lock declares."""
    sample = targets[: max(budget, 0)]
    failures = []
    for label, url in sample:
        result = head_once(url, timeout)
        if result != "200":
            failures.append(f"HEAD {label} {url} -> {result}")
    asked = f"{len(sample)} of {len(targets)} declared hrefs by HEAD"
    if failures:
        first = failures[0]
        kind = "host does not answer" if "no answer" in first else "declared href does not resolve"
        return False, f"lock resolves not: {kind}: {first} ({asked})"
    return True, f"HEAD {asked} all 200"


# ---- the lock parsers: presence, parse and internal coherence, plus the hrefs they declare ------


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _child(element, name: str):
    for child in element:
        if _local(child.tag) == name:
            return child
    return None


def _child_text(element, name: str) -> str:
    child = _child(element, name)
    return (child.text or "").strip() if child is not None else ""


def parse_maven_pom(text: str) -> tuple[list[str], list[tuple[str, str]], str]:
    try:
        project = ET.fromstring(text)
    except ET.ParseError as exc:
        return [f"pom.xml does not parse ({exc})"], [], ""
    properties = {}
    props_el = _child(project, "properties")
    if props_el is not None:
        for child in props_el:
            properties[_local(child.tag)] = (child.text or "").strip()

    def resolve(value: str) -> str:
        return re.sub(r"\$\{([^}]+)\}", lambda m: properties.get(m.group(1), m.group(0)), value)

    targets: list[tuple[str, str]] = []
    parent = _child(project, "parent")
    parent_gav = ""
    if parent is not None:
        group, artifact, version = (
            _child_text(parent, "groupId"),
            _child_text(parent, "artifactId"),
            resolve(_child_text(parent, "version")),
        )
        if group and artifact and version and "${" not in version:
            parent_gav = f"{group}:{artifact}:{version}"
            targets.append((parent_gav, _maven_url(group, artifact, version)))
    concrete = []
    skipped = 0
    dependencies = _child(project, "dependencies")
    if dependencies is not None:
        for dep in dependencies:
            if _local(dep.tag) != "dependency":
                continue
            group, artifact = _child_text(dep, "groupId"), _child_text(dep, "artifactId")
            version = resolve(_child_text(dep, "version"))
            if _child_text(dep, "scope") == "system":
                skipped += 1
                continue
            if group and artifact and version and "${" not in version:
                concrete.append((f"{group}:{artifact}:{version}", _maven_url(group, artifact, version)))
            else:
                skipped += 1
    for label, url in sorted(set(concrete)):
        targets.append((label, url))
    detail = (
        f"pom.xml parses (parent {parent_gav or 'none'}, {len(concrete)} concrete-version dependencies, "
        f"{skipped} without a declared version -- fixed by the parent/BOM, not HEAD-checked)"
    )
    return [], targets, detail


def _maven_url(group: str, artifact: str, version: str) -> str:
    return f"https://repo.maven.apache.org/maven2/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.pom"


def parse_uv_lock(text: str) -> tuple[list[str], list[tuple[str, str]], str]:
    if tomllib is None:
        urls = sorted(set(re.findall(r'url = "(https?://[^"]+)"', text)))
        targets = [(url.rsplit("/", 1)[-1], url) for url in urls]
        count = text.count("[[package]]")
        return [], targets, f"uv.lock present ({count} [[package]] blocks; scanned without a TOML parser)"
    try:
        data = tomllib.loads(text)
    except Exception as exc:  # TOMLDecodeError on a malformed lock.
        return [f"uv.lock does not parse ({exc})"], [], ""
    packages = data.get("package", [])
    names = {str(pkg.get("name", "")) for pkg in packages if pkg.get("name")}
    missing = []
    for pkg in packages:
        for dep in pkg.get("dependencies", []) or []:
            dep_name = str(dep.get("name", ""))
            if dep_name and dep_name not in names:
                missing.append(f"{pkg.get('name')} depends on {dep_name}, which is not a locked package")
    problems = missing[:3]
    targets = []
    registries = set()
    for pkg in sorted(packages, key=lambda p: str(p.get("name", ""))):
        source = pkg.get("source") or {}
        if isinstance(source, dict) and source.get("registry"):
            registries.add(str(source["registry"]))
        href = ""
        sdist = pkg.get("sdist") or {}
        if isinstance(sdist, dict):
            href = str(sdist.get("url", ""))
        if not href:
            for wheel in pkg.get("wheels", []) or []:
                if isinstance(wheel, dict) and wheel.get("url"):
                    href = str(wheel["url"])
                    break
        if href:
            targets.append((f"{pkg.get('name')}-{pkg.get('version')}", href))
    detail = (
        f"uv.lock parses ({len(packages)} packages, {len(targets)} file hrefs, "
        f"index {', '.join(sorted(registries)) or 'no registry declared'})"
    )
    return problems, targets, detail


def parse_npm_lock(text: str) -> tuple[list[str], list[tuple[str, str]], str]:
    try:
        data = json.loads(text)
    except json.JSONDecodeError as exc:
        return [f"package-lock.json does not parse ({exc})"], [], ""
    packages = data.get("packages")
    if not isinstance(packages, dict):
        return ["package-lock.json carries no packages map"], [], ""
    problems = []
    targets = []
    resolved = 0
    for path, entry in sorted(packages.items()):
        if path == "":
            continue
        if not isinstance(entry, dict) or not entry.get("version"):
            problems.append(f"entry {path} carries no version")
            continue
        if entry.get("resolved"):
            resolved += 1
            targets.append((f"{path}@{entry['version']}", str(entry["resolved"])))
    detail = (
        f"package-lock.json parses (lockfileVersion {data.get('lockfileVersion')}, "
        f"{len(packages)} entries, {resolved} with a resolved href)"
    )
    return problems[:3], targets, detail


def parse_go_mod(mod_text: str, sum_text: str) -> tuple[list[str], list[tuple[str, str]], str]:
    requires: list[tuple[str, str]] = []
    in_block = False
    for raw in mod_text.splitlines():
        line = raw.strip()
        if line.startswith("require ("):
            in_block = True
            continue
        if in_block and line == ")":
            in_block = False
            continue
        fields = line.split()
        if in_block and len(fields) >= 2 and fields[0] != "//":
            requires.append((fields[0], fields[1]))
        elif not in_block and len(fields) >= 3 and fields[0] == "require":
            requires.append((fields[1], fields[2]))
    summed = set()
    for raw in sum_text.splitlines():
        fields = raw.split()
        if len(fields) >= 2:
            summed.add((fields[0], fields[1].removesuffix("/go.mod")))
    problems = [
        f"go.mod requires {module} {version} with no go.sum entry"
        for module, version in requires
        if (module, version) not in summed
    ]
    targets = [
        (f"{module}@{version}", f"https://proxy.golang.org/{_go_escape(module)}/@v/{version}.info")
        for module, version in sorted(set(requires))
    ]
    detail = f"go.mod/go.sum parse ({len(requires)} requires, every one present in go.sum)"
    return problems[:3], targets, detail


def _go_escape(module: str) -> str:
    return "".join(f"!{ch.lower()}" if ch.isupper() else ch for ch in module)


def parse_cargo_lock(text: str) -> tuple[list[str], list[tuple[str, str]], str]:
    if tomllib is None:
        return [], [], "Cargo.lock present (scanned without a TOML parser; no href sample taken)"
    try:
        data = tomllib.loads(text)
    except Exception as exc:
        return [f"Cargo.lock does not parse ({exc})"], [], ""
    packages = data.get("package", [])
    problems = [
        f"package {pkg.get('name')} carries no version"
        for pkg in packages
        if pkg.get("name") and not pkg.get("version")
    ]
    targets = []
    for pkg in sorted(packages, key=lambda p: str(p.get("name", ""))):
        name, version = str(pkg.get("name", "")), str(pkg.get("version", ""))
        source = str(pkg.get("source", ""))
        if name and version and source.startswith("registry+https://github.com/rust-lang/crates.io-index"):
            targets.append((f"{name}@{version}", f"https://index.crates.io/{_cargo_index_path(name)}"))
    detail = f"Cargo.lock parses ({len(packages)} packages, {len(targets)} from the crates.io registry)"
    return problems[:3], targets, detail


def _cargo_index_path(name: str) -> str:
    lowered = name.lower()
    if len(lowered) == 1:
        prefix = "1"
    elif len(lowered) == 2:
        prefix = "2"
    elif len(lowered) == 3:
        prefix = f"3/{lowered[0]}"
    else:
        prefix = f"{lowered[:2]}/{lowered[2:4]}"
    return f"{prefix}/{lowered}"


def parse_dotnet_project(text: str, central_text: str = "") -> tuple[list[str], list[tuple[str, str]], str]:
    try:
        project = ET.fromstring(text)
    except ET.ParseError as exc:
        return [f"the project file does not parse ({exc})"], [], ""
    central_versions: dict[str, str] = {}
    if central_text:
        try:
            central = ET.fromstring(central_text)
        except ET.ParseError as exc:
            return [f"Directory.Packages.props does not parse ({exc})"], [], ""
        for element in central.iter():
            if _local(element.tag) == "PackageVersion" and element.get("Include") and element.get("Version"):
                central_versions[element.get("Include", "").lower()] = element.get("Version", "")
    targets = []
    declared = 0
    for element in project.iter():
        if _local(element.tag) != "PackageReference":
            continue
        declared += 1
        package_id = element.get("Include", "")
        version = element.get("Version", "") or central_versions.get(package_id.lower(), "")
        if package_id and version and "${" not in version:
            lowered = package_id.lower()
            targets.append(
                (
                    f"{package_id}@{version}",
                    f"https://api.nuget.org/v3-flatcontainer/{lowered}/{version.lower()}/{lowered}.{version.lower()}.nupkg",
                )
            )
    targets.sort()
    detail = (
        f"project file parses ({declared} PackageReference(s), {len(targets)} with a resolved NuGet version"
        f"{' from Directory.Packages.props' if central_versions else ''}; no packages.lock.json is declared, so no NuGet restore is implied)"
    )
    return [], targets, detail


def _env_value(example: Example, suffix: str) -> str:
    for name, value in sorted(example.env.items()):
        if name.endswith(suffix):
            return value
    return ""


def _join(prefix: str, path: str) -> str:
    prefix = prefix.strip("/")
    return f"{prefix}/{path}" if prefix and prefix != "." else path


def check_lock(example: Example, state: PinState, budget: int, timeout: int) -> tuple[bool, str]:
    """(ok, detail-or-cause) for the lock of one reachable pin; detail is a cause when not ok."""
    repo, sha = state.repo, example.source_commit
    assert repo is not None
    language = example.language.lower()
    parsed: tuple[list[str], list[tuple[str, str]], str] | None = None
    if language == "java":
        text = show_text(repo, sha, "pom.xml", timeout)
        if text is None:
            return False, "lock missing: pom.xml is not in the pinned tree"
        parsed = parse_maven_pom(text)
    elif language == "python":
        text = show_text(repo, sha, "uv.lock", timeout)
        if text is None:
            return False, "lock missing: uv.lock is not in the pinned tree"
        parsed = parse_uv_lock(text)
    elif language in ("typescript", "node", "javascript"):
        text = show_text(repo, sha, "package-lock.json", timeout)
        if text is None:
            return False, "lock missing: package-lock.json is not in the pinned tree"
        parsed = parse_npm_lock(text)
    elif language == "go":
        slice_path = example.slice_path or _env_value(example, "_SERVICE_DIR") or _env_value(example, "_WORKSPACE_DIR")
        mod_text = show_text(repo, sha, _join(slice_path, "go.mod"), timeout)
        if mod_text is None:
            return False, f"lock missing: {_join(slice_path, 'go.mod')} is not in the pinned tree"
        sum_text = show_text(repo, sha, _join(slice_path, "go.sum"), timeout)
        if sum_text is None:
            return False, f"lock missing: {_join(slice_path, 'go.sum')} is not in the pinned tree"
        parsed = parse_go_mod(mod_text, sum_text)
    elif language == "rust":
        workspace = _env_value(example, "_WORKSPACE_DIR") or example.slice_path or "."
        text = show_text(repo, sha, _join(workspace, "Cargo.lock"), timeout)
        if text is None:
            return False, f"lock missing: {_join(workspace, 'Cargo.lock')} is not in the pinned tree"
        parsed = parse_cargo_lock(text)
    elif language in ("dotnet", "csharp"):
        project_path = _env_value(example, "_TEST_PROJECT") or _env_value(example, "_APP_PROJECT")
        if not project_path:
            return True, "no lockfile of a recognised kind is declared for this ecosystem; only the SHA was checked"
        text = show_text(repo, sha, project_path, timeout)
        if text is None:
            return False, f"lock missing: {project_path} is not in the pinned tree"
        central_text = ""
        directory = str(Path(project_path).parent)
        while True:
            candidate = _join(directory, "Directory.Packages.props")
            central_text = show_text(repo, sha, candidate, timeout) or ""
            if central_text or directory in ("", "."):
                break
            directory = str(Path(directory).parent)
        parsed = parse_dotnet_project(text, central_text)
    else:
        return True, f"ecosystem {example.language or 'unknown'} has no recognised lockfile here; only the SHA was checked"
    problems, targets, detail = parsed
    if problems:
        return False, f"lock incoherent: {'; '.join(problems)}"
    heads_ok, heads_detail = check_heads(targets, budget, timeout)
    if not heads_ok:
        return False, heads_detail
    return True, f"{detail}; {heads_detail}"


def check_one(example: Example, fetcher: PinFetcher, budget: int, timeout: int) -> str:
    """The receipt line for one example: OK, FAIL with its cause, or SKIP when it carries no pin."""
    if not example.source_url and not example.source_commit:
        reason = example.upstream_ref or "no pin is declared"
        return f"SKIP {example.key}: no upstream pin ({reason}); hosted/no-pin example, out of scope for pin revalidation"
    problems = manifest_problems(example)
    short = example.source_commit[:12] or "?"
    if problems:
        return f"FAIL {example.key}: invalid pin in {example.manifest.name}: {'; '.join(problems)}"
    state = fetcher.fetch(example.source_url, example.source_commit)
    if not state.ok:
        return f"FAIL {example.key}: sha={short} {state.detail}"
    lock_ok, lock_detail = check_lock(example, state, budget, timeout)
    if not lock_ok:
        return f"FAIL {example.key}: sha={short} reachable ({state.detail}); {lock_detail}"
    return f"OK {example.key}: sha={short} {state.detail}; lock {lock_detail}"


# ---- the proof of the parsers and the manifest reading: a defect for each, and it has to be seen -


def self_test() -> int:
    source = Path(__file__).resolve().parent.parent
    failures = 0

    def expect(name: str, seen: bool, said) -> None:
        nonlocal failures
        if seen:
            print(f"PASS {name}")
        else:
            print(f"FAIL the proof of {name} did not see its defect (said: {said})")
            failures += 1

    examples = discover(source)
    hosted = [k for k, ex in sorted(examples.items()) if ex.hosted]
    expect(
        "hosted examples carry no pin",
        all(not examples[k].source_commit for k in hosted) and "petclinic-hosted" in hosted,
        hosted,
    )
    expect(
        "the four defaults carry a full-SHA pin",
        all(SHA_RE.match(examples[k].source_commit or "") for k in DEFAULT_EXAMPLES),
        [examples[k].source_commit for k in DEFAULT_EXAMPLES],
    )

    def mutated_manifest(key: str, old: str, new: str) -> list[str]:
        import shutil

        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__"))
            file = copy / "pipelines" / f"{key}.pipeline.yaml"
            text = file.read_text(encoding="utf-8")
            assert old in text, f"the mutant has nothing to change in {file}"
            file.write_text(text.replace(old, new, 1), encoding="utf-8")
            return manifest_problems(parse_manifest(file, key))

    petclinic_sha = examples["petclinic-maven"].source_commit
    problems = mutated_manifest(
        "petclinic-maven",
        f"PETCLINIC_SOURCE_COMMIT: {petclinic_sha}",
        f"PETCLINIC_SOURCE_COMMIT: {petclinic_sha[:12]}",
    )
    expect("a shortened pin is refused", any("not a full 40-hex SHA" in p for p in problems), problems)
    problems = mutated_manifest("petclinic-maven", f"PETCLINIC_SOURCE_COMMIT: {petclinic_sha}", "PETCLINIC_SOURCE_COMMIT: " + "0" * 40)
    expect("an annotation/env disagreement is refused", any("disagrees" in p for p in problems), problems)

    uv_problems, _, _ = parse_uv_lock(
        'version = 1\n[[package]]\nname = "app"\nversion = "0.1.0"\n'
        'dependencies = [{ name = "ghost" }]\n'
        '[[package]]\nname = "real"\nversion = "1.0.0"\n'
    )
    expect("a uv dependency outside the lock is refused", any("not a locked package" in p for p in uv_problems), uv_problems)

    go_problems, _, _ = parse_go_mod(
        "module example.com/m\n\ngo 1.25\n\nrequire example.com/absent v1.2.3\n",
        "example.com/other v0.1.0 h1:abc=\n",
    )
    expect("a go require with no go.sum entry is refused", any("no go.sum entry" in p for p in go_problems), go_problems)

    npm_problems, _, _ = parse_npm_lock('{"lockfileVersion": 3, "packages": {"": {}, "node_modules/x": {"resolved": "https://registry.npmjs.org/x/-/x-1.tgz"}}}')
    expect("an npm entry with no version is refused", any("carries no version" in p for p in npm_problems), npm_problems)

    maven_problems, _, _ = parse_maven_pom("<project><parent>")
    expect("an unparseable pom is refused", any("does not parse" in p for p in maven_problems), maven_problems)

    cargo_problems, _, _ = parse_cargo_lock('[[package]]\nname = "broken"\n')
    expect("a cargo package with no version is refused", any("carries no version" in p for p in cargo_problems), cargo_problems)

    print("the proof of the pin laws:", "every defect was seen" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("args", nargs="*", help="optional: `check`, `self-test`, or example names")
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent))
    parser.add_argument("--all", action="store_true", dest="all_examples", help="every pinned pipeline in pipelines/, not only the defaults")
    parser.add_argument("--max-heads", type=int, default=8, help="declared lock hrefs actually HEAD-checked per example (default 8)")
    parser.add_argument("--timeout", type=int, default=30, help="seconds per git/network operation (default 30)")
    args = parser.parse_args(argv)
    root = Path(args.root)

    names = list(args.args)
    if names and names[0] == "self-test":
        return self_test()
    if names and names[0] == "check":
        names = names[1:]
    if args.all_examples and names:
        print("FAIL --all cannot be combined with named examples", file=sys.stderr)
        return 2

    examples = discover(root)
    if names:
        unknown = [name for name in names if name not in examples]
        if unknown:
            for name in unknown:
                print(f"FAIL {name}: no such example in pipelines/ (known: {', '.join(sorted(examples))})", file=sys.stderr)
            return 2
        selected = list(dict.fromkeys(names))
    elif args.all_examples:
        selected = sorted(examples)
    else:
        selected = [k for k in DEFAULT_EXAMPLES if k in examples]
        selected += sorted(k for k, ex in examples.items() if ex.hosted and k not in selected)

    today = datetime.date.today().isoformat()
    print(f"check-pins {today}: upstream pin revalidation (targeted fetch + lock parse + bounded HEAD sample; no build)")
    ok = fail = skip = 0
    with tempfile.TemporaryDirectory(prefix="ej-pins-") as scratch:
        fetcher = PinFetcher(Path(scratch), args.timeout)
        for key in selected:
            line = check_one(examples[key], fetcher, args.max_heads, args.timeout)
            print(line)
            if line.startswith("OK "):
                ok += 1
            elif line.startswith("SKIP "):
                skip += 1
            else:
                fail += 1
    print(f"summary: {ok} OK, {fail} FAIL, {skip} SKIP")
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

