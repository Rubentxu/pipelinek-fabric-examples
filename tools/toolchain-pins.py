#!/usr/bin/env python3
"""Generate and check the pins of the toolchain-environment example from its descriptors.

The example pins a tool by its tree digest and an environment by its lock. Both values are
computed here from the artifacts they describe -- the approved distribution descriptors and the
tool binary -- never copied by hand: `generate` rewrites the pin file and the literals in the
pipeline script, and `check` recomputes every value from the pin file and refuses any drift
between the pin file, the script, the job and the guide.

    toolchain-pins.py generate --pipelinek-manifest MANIFEST.json \
        (--fabric-release RELEASE.json | --fabric-provenance-lock LOCK --fabric-revision COMMIT) \
        --yq-binary PATH [--sha256sums SHA256SUMS] [--emit-demo DIR] [--root DIR]

The Fabric half comes from a published Fabric release descriptor, or from the platform
Fabric declares in its provenance lock at a named revision (a candidate until Fabric
publishes it); the generator refuses when the two halves name different runtimes.
    toolchain-pins.py check [--root DIR]
    toolchain-pins.py self-test

Three fingerprints stay distinct, as the runtime distinguishes them: the file fingerprint is
the sha256 of the tool binary bytes, the tree fingerprint is the sha256 of the canonical
`path|hash|executable|size` lines of the installed tree, and the environment lock is the
sha256 of the canonical definition material. The tree fingerprint reads the relative path, so
the same binary installed as `yq` or as `bin/yq` is two different trees.

Standard library only: this runs on the machine of whoever prepares the example.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path

SCHEMA = "pipelinek-fabric-examples/toolchain-environment-pin/1"
TOOL_NAME = "yq"
TOOL_VERSION = "4.53.3"
TOOL_PLATFORM = "linux-x64"
TOOL_LAYOUT = "bin/yq"
ENV_NAME = "toolchain-demo"
ENV_REVISION = "1"
ENV_VARIABLES = {"TOOLCHAIN_EXAMPLE": "toolchain-environment", "TOOLCHAIN_REUSE": "pinned-environment"}
PIN_REL = Path("tools/toolchain-environment.pin.json")
SCRIPT_REL = Path("pipelines/toolchain-environment.pipeline.kts")
JOB_REL = Path("jobs/toolchain-environment.job.json")
README_REL = Path("pipelines/README.md")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def tree_digest_of(files: list[dict]) -> str:
    canonical = "\n".join(
        f"{entry['path']}|{entry['sha256']}|{'x' if entry['executable'] else '-'}|{entry['size']}"
        for entry in sorted(files, key=lambda e: e["path"])
    )
    return "sha256:" + sha256_hex(canonical.encode("utf-8"))


def environment_lock(name: str, revision: str, tools: list[dict], variables: dict, credentials: list[dict]) -> str:
    tools_part = ";".join(f"{t['name']}@{t['version']}#{t.get('digest') or ''}" for t in tools)
    vars_part = ";".join(f"{k}={variables[k]}" for k in sorted(variables))
    creds_part = ";".join(f"{c['kind']}:{c['credentialsId']}:{c.get('variable') or ''}" for c in credentials)
    material = f"{name}\n{revision}\n{tools_part}\n{vars_part}\n{creds_part}"
    return "sha256:" + sha256_hex(material.encode("utf-8"))


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def fabric_label(distribution: dict) -> str:
    fabric = distribution.get("fabric", {})
    if fabric.get("status") == "candidate":
        return f"fabric-candidate@{str(fabric.get('revision', ''))[:12]}"
    return f"fabric-{fabric.get('version', '')}"


def declared_platform_pins(lock_path: Path, revision: str) -> dict:
    if len(revision) != 40 or any(c not in "0123456789abcdef" for c in revision.lower()):
        raise SystemExit(f"refused: the declared Fabric revision {revision!r} is not a full commit id")
    facts = {}
    for line in lock_path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            facts[key.strip()] = value.strip()
    required = ("upstream.productVersion", "upstream.commit", "runtime.gitSha", "runtime.distributionSha256")
    missing = [key for key in required if not facts.get(key)]
    if missing:
        raise SystemExit(f"refused: the provenance lock does not state {missing}")
    if facts["runtime.gitSha"] != facts["upstream.commit"]:
        raise SystemExit("refused: the provenance lock names two different sealed commits")
    return {
        "fabric": {"status": "candidate", "source": "provenance-lock", "revision": revision},
        "pipelinekSealedInFabric": {
            "sdkVersion": facts["upstream.productVersion"],
            "upstreamCommit": facts["upstream.commit"],
            "distributionSha256": facts["runtime.distributionSha256"],
        },
    }


def with_published(distribution: dict, pipelinek_manifest: Path, sha256sums: Path | None) -> dict:
    published = read_json(pipelinek_manifest)
    version = published["version"]
    sealed = distribution["pipelinekSealedInFabric"]
    if sealed["sdkVersion"] != version:
        raise SystemExit(f"refused: the descriptors disagree on the PipelineK version ({sealed['sdkVersion']} != {version})")
    if sealed["upstreamCommit"] != published["tag_commit"]:
        raise SystemExit(
            f"refused: the sealed runtime commit {sealed['upstreamCommit']} is not the published "
            f"tag commit {published['tag_commit']}"
        )
    zip_name = f"pipelinek-{version}.zip"
    pins = {
        "fabric": distribution["fabric"],
        "pipelinekPublished": {
            "version": version,
            "tag": published["release_tag"],
            "tagCommit": published["tag_commit"],
            "asset": zip_name,
            "assetSha256": published["contents"][zip_name]["sha256"],
        },
        "pipelinekSealedInFabric": sealed,
    }
    if sha256sums is not None:
        wanted = {f"pipelinek-{version}.sdk.zip", f"pipelinek-{version}.sbom.json", f"pipelinek-bom-{version}.json"}
        found = {}
        for line in sha256sums.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) == 2 and parts[1] in wanted:
                found[parts[1]] = parts[0]
        missing = wanted - set(found)
        if missing:
            raise SystemExit(f"refused: SHA256SUMS does not list {sorted(missing)}")
        pins["pipelinekPublished"]["sdkZipSha256"] = found[f"pipelinek-{version}.sdk.zip"]
        pins["pipelinekPublished"]["sbomSha256"] = found[f"pipelinek-{version}.sbom.json"]
        pins["pipelinekPublished"]["bomSha256"] = found[f"pipelinek-bom-{version}.json"]
    return pins


def distribution_pins(pipelinek_manifest: Path, fabric_release: Path, sha256sums: Path | None) -> dict:
    fabric = read_json(fabric_release)
    runtime = fabric["compatibility"]["runtime"]
    distribution = {
        "fabric": {
            "version": fabric["release"]["tag"].removeprefix("v"),
            "tag": fabric["release"]["tag"],
            "commit": fabric["release"]["commit"],
            "hpiSha256": fabric["artifacts"]["hpi"]["checksums"]["sha256"],
        },
        "pipelinekSealedInFabric": {
            "sdkVersion": runtime["sdkVersion"],
            "upstreamCommit": runtime["upstreamCommit"],
            "distributionSha256": runtime["distributionSha256"],
        },
    }
    return with_published(distribution, pipelinek_manifest, sha256sums)


def build_pins(distribution: dict, binary: Path) -> dict:
    data = binary.read_bytes()
    file_entry = {"path": TOOL_LAYOUT, "sha256": sha256_hex(data), "executable": True, "size": len(data)}
    tree = tree_digest_of([file_entry])
    tools = [{"name": TOOL_NAME, "version": TOOL_VERSION, "digest": tree}]
    lock = environment_lock(ENV_NAME, ENV_REVISION, tools, ENV_VARIABLES, [])
    return {
        "schema": SCHEMA,
        "distribution": distribution,
        "tool": {
            "name": TOOL_NAME,
            "version": TOOL_VERSION,
            "platform": TOOL_PLATFORM,
            "file": {
                "path": TOOL_LAYOUT,
                "sha256": file_entry["sha256"],
                "size": file_entry["size"],
                "executable": True,
            },
            "treeDigest": tree,
            "files": [file_entry],
        },
        "environment": {
            "name": ENV_NAME,
            "revision": ENV_REVISION,
            "tools": tools,
            "variables": dict(sorted(ENV_VARIABLES.items())),
            "credentials": [],
            "lock": lock,
        },
    }


def patch_script(text: str, pins: dict) -> str:
    tree_hex = pins["tool"]["treeDigest"].removeprefix("sha256:")
    lock_hex = pins["environment"]["lock"].removeprefix("sha256:")
    fabric_what = fabric_label(pins["distribution"]).removeprefix("fabric-")
    pipelinek_version = pins["distribution"]["pipelinekPublished"]["version"]
    out, counts = re.subn(r"(digest=sha256:)[0-9a-f]{64}", rf"\g<1>{tree_hex}", text)
    out, n = re.subn(r"(lock=sha256:)[0-9a-f]{64}", rf"\g<1>{lock_hex}", out)
    counts += n
    out, n = re.subn(r'Digest\("sha256:[0-9a-f]{64}"\)\)\) \{\n', "Digest(\"sha256:" + tree_hex + "\"))) {\n", out, count=0)
    counts += n
    out, n = re.subn(r'(lock = Digest\("sha256:)[0-9a-f]{64}(")', rf"\g<1>{lock_hex}\g<2>", out)
    counts += n
    out, n = re.subn(r"(distribution=fabric-)[0-9A-Za-z.@-]+( pipelinek-)[0-9.]+", rf"\g<1>{fabric_what}\g<2>{pipelinek_version}", out)
    counts += n
    if counts < 5:
        raise SystemExit("refused: the pipeline script does not carry the five literals this generator rewrites")
    return out


def emit_demo(pins: dict, binary: Path, demo: Path) -> None:
    inst = demo / "tools-root" / TOOL_NAME / TOOL_VERSION
    bindir = inst / "bin"
    bindir.mkdir(parents=True, exist_ok=True)
    target = bindir / TOOL_NAME
    shutil.copyfile(binary, target)
    target.chmod(0o755)
    tree = pins["tool"]["treeDigest"]
    (inst / "tool.json").write_text(json.dumps(
        {"name": TOOL_NAME, "version": TOOL_VERSION, "digest": tree, "binDirs": ["bin"], "exports": {}}, indent=2) + "\n", encoding="utf-8")
    (inst / "manifest.json").write_text(json.dumps(
        {"schema": 1, "name": TOOL_NAME, "version": TOOL_VERSION, "platform": TOOL_PLATFORM,
         "digest": tree, "files": pins["tool"]["files"]}, indent=2) + "\n", encoding="utf-8")
    env = pins["environment"]
    catalogue = {"schema": 1, "environments": [{
        "name": env["name"], "revision": env["revision"], "tools": env["tools"],
        "variables": env["variables"], "credentials": env["credentials"], "lock": env["lock"]}]}
    (demo / "environments.json").write_text(json.dumps(catalogue, indent=2) + "\n", encoding="utf-8")


def cmd_generate(args) -> int:
    sums = Path(args.sha256sums) if args.sha256sums else None
    if args.fabric_release:
        distribution = distribution_pins(Path(args.pipelinek_manifest), Path(args.fabric_release), sums)
    else:
        if not args.fabric_revision:
            raise SystemExit("refused: --fabric-provenance-lock needs --fabric-revision, the tree revision that carries the lock")
        distribution = with_published(
            declared_platform_pins(Path(args.fabric_provenance_lock), args.fabric_revision),
            Path(args.pipelinek_manifest),
            sums,
        )
    pins = build_pins(distribution, Path(args.yq_binary))
    root = Path(args.root)
    script_path = root / SCRIPT_REL
    patched = patch_script(script_path.read_text(encoding="utf-8"), pins)
    (root / PIN_REL).write_text(json.dumps(pins, indent=2) + "\n", encoding="utf-8")
    script_path.write_text(patched, encoding="utf-8")
    if args.emit_demo:
        emit_demo(pins, Path(args.yq_binary), Path(args.emit_demo))
    print(f"generated {PIN_REL}: tool tree {pins['tool']['treeDigest']}")
    print(f"generated {PIN_REL}: environment lock {pins['environment']['lock']}")
    print(f"patched {SCRIPT_REL} literals; distribution {fabric_label(distribution)} pipelinek {distribution['pipelinekPublished']['version']}")
    return 0


def toolchain_section(readme: str) -> str:
    start = readme.find("## Toolchain por identidad")
    end = readme.find("## Revalidación", start)
    return readme[start:end] if start >= 0 and end > start else ""


def check_pins(root: Path) -> list[str]:
    problems: list[str] = []
    pin_path = root / PIN_REL
    if not pin_path.is_file():
        return [f"{PIN_REL} is missing"]
    pins = read_json(pin_path)
    tool, env = pins.get("tool", {}), pins.get("environment", {})
    if pins.get("schema") != SCHEMA:
        problems.append(f"the pin file schema is {pins.get('schema')!r}, not {SCHEMA!r}")
    recomputed_tree = tree_digest_of(tool.get("files", []))
    if recomputed_tree != tool.get("treeDigest"):
        problems.append(f"the tree digest {tool.get('treeDigest')} does not reproduce from its files ({recomputed_tree})")
    entry = (tool.get("files") or [{}])[0]
    if entry.get("sha256") != tool.get("file", {}).get("sha256") or entry.get("size") != tool.get("file", {}).get("size"):
        problems.append("the file fingerprint does not match the file the tree digest was taken over")
    env_tools = env.get("tools") or []
    if not env_tools or env_tools[0].get("digest") != tool.get("treeDigest"):
        problems.append("the environment does not ask for the tool by the tree digest the pin file states")
    if env_tools and (env_tools[0].get("name") != tool.get("name") or env_tools[0].get("version") != tool.get("version")):
        problems.append("the environment definition asks for a different tool than the pin file installs")
    recomputed_lock = environment_lock(env.get("name", ""), str(env.get("revision", "")), env_tools, env.get("variables", {}), env.get("credentials", []))
    if recomputed_lock != env.get("lock"):
        problems.append(f"the environment lock {env.get('lock')} does not reproduce from its definition ({recomputed_lock})")
    dist = pins.get("distribution", {})
    label = fabric_label(dist)
    fabric_needles = [label]
    if dist.get("fabric", {}).get("status") == "candidate":
        if not dist.get("fabric", {}).get("revision"):
            problems.append("the candidate platform names no tree revision")
        fabric_needles.append(str(dist.get("fabric", {}).get("revision", "")))
    pipelinek_v = dist.get("pipelinekPublished", {}).get("version", "")
    if dist.get("pipelinekSealedInFabric", {}).get("sdkVersion") != pipelinek_v:
        problems.append("the sealed runtime version and the published version disagree inside the pin file")
    if dist.get("pipelinekSealedInFabric", {}).get("upstreamCommit") != dist.get("pipelinekPublished", {}).get("tagCommit"):
        problems.append("the sealed runtime commit and the published tag commit disagree inside the pin file")
    script = (root / SCRIPT_REL).read_text(encoding="utf-8") if (root / SCRIPT_REL).is_file() else ""
    for label, pattern, wanted in (
        ("the tool requirement digest", r'ToolRequirement\("yq", "4\.53\.3", Digest\("(sha256:[0-9a-f]{64})"\)', tool.get("treeDigest")),
        ("the environment lock", r'EnvironmentReference\(name = "toolchain-demo", revision = "1", lock = Digest\("(sha256:[0-9a-f]{64})"\)', env.get("lock")),
        ("the printed tool digest", r"digest=(sha256:[0-9a-f]{64})", tool.get("treeDigest")),
        ("the printed environment lock", r"lock=(sha256:[0-9a-f]{64})", env.get("lock")),
        ("the printed distribution", r"(distribution=fabric-[0-9A-Za-z.@-]+ pipelinek-[0-9.]+)", f"distribution={label} pipelinek-{pipelinek_v}"),
    ):
        found = re.search(pattern, script)
        if not found or found.group(1) != wanted:
            problems.append(f"{label} in the script is not the generated pin {wanted}")
    job_text = (root / JOB_REL).read_text(encoding="utf-8") if (root / JOB_REL).is_file() else ""
    for needle in (tool.get("treeDigest", ""), env.get("lock", ""), pipelinek_v, *fabric_needles):
        if needle and needle not in job_text:
            problems.append(f"the job does not state the generated value {needle}")
    if "0.106.0" in job_text:
        problems.append("the job still describes the superseded runtime 0.106.0")
    section = toolchain_section((root / README_REL).read_text(encoding="utf-8") if (root / README_REL).is_file() else "")
    if not section:
        problems.append("the guide has no toolchain-environment section")
    else:
        for needle in (tool.get("treeDigest", ""), env.get("lock", ""), tool.get("file", {}).get("sha256", ""), pipelinek_v, *fabric_needles):
            if needle and needle not in section:
                problems.append(f"the guide does not state the generated value {needle}")
        if "0.106.0" in section:
            problems.append("the guide still describes the superseded runtime 0.106.0")
    return problems


def cmd_check(args) -> int:
    problems = check_pins(Path(args.root))
    for problem in problems:
        print(f"FAIL {problem}")
    print(f"toolchain pins: {len(problems)} problem(s)")
    return 1 if problems else 0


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

    expect("the pins as they stand are whole", check_pins(source) == [], check_pins(source)[:3])

    def mutated(rel: Path, old: str, new: str) -> list[str]:
        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__", "tools-demo"))
            file = copy / rel
            text = file.read_text(encoding="utf-8")
            assert old in text, f"the mutant has nothing to change in {file}"
            file.write_text(text.replace(old, new, 1), encoding="utf-8")
            return check_pins(copy)

    pins = read_json(source / PIN_REL)
    tree = pins["tool"]["treeDigest"]
    lock = pins["environment"]["lock"]
    problems = mutated(SCRIPT_REL, f'Digest("{tree}")', 'Digest("sha256:' + "0" * 64 + '")')
    expect("a hand-edited tool digest in the script is refused", any("tool requirement digest" in p for p in problems), problems)
    problems = mutated(PIN_REL, lock, "sha256:" + "0" * 64)
    expect("a lock that does not reproduce from its definition is refused", any("does not reproduce from its definition" in p for p in problems), problems)
    problems = mutated(JOB_REL, pins["distribution"]["pipelinekPublished"]["version"], "0.106.0")
    expect("a superseded runtime in the job is refused", any("superseded runtime" in p for p in problems), problems)
    problems = mutated(PIN_REL, pins["tool"]["file"]["sha256"], "0" * 64)
    expect("a file fingerprint that is not the tree's file is refused", any("file fingerprint" in p for p in problems), problems)
    problems = mutated(PIN_REL, tree, "sha256:" + "0" * 64)
    expect("a tree digest that does not reproduce from its files is refused", any("does not reproduce from its files" in p for p in problems), problems)
    problems = mutated(PIN_REL, '"pinned-environment"', '"tampered-environment"')
    expect("a definition drift past its lock is refused", any("does not reproduce from its definition" in p for p in problems), problems)
    problems = mutated(PIN_REL, '"sdkVersion": "0.109.0"', '"sdkVersion": "0.108.0"')
    expect("a sealed runtime that is not the published one is refused", any("disagree inside the pin file" in p for p in problems), problems)
    problems = mutated(README_REL, pins["distribution"]["fabric"]["revision"], "a8d21d7d62ba")
    expect("a guide that only shortens the fabric revision is refused", any("guide does not state" in p for p in problems), problems)

    with tempfile.TemporaryDirectory() as scratch:
        binary = Path(scratch) / "yq"
        binary.write_bytes(b"probe-tool-bytes\n")
        dist = {"fabric": {"status": "candidate", "source": "provenance-lock", "revision": "a8d21d7d62ba8f0e32f1022087855f727bfd6820"}, "pipelinekPublished": {"version": "0.109.0"}, "pipelinekSealedInFabric": {"sdkVersion": "0.109.0"}}
        made = build_pins(dist, binary)
        file_hex = hashlib.sha256(b"probe-tool-bytes\n").hexdigest()
        expected_tree = "sha256:" + hashlib.sha256(f"bin/yq|{file_hex}|x|17".encode()).hexdigest()
        expect("the tree digest is taken over the relative path", made["tool"]["treeDigest"] == expected_tree, made["tool"]["treeDigest"])
        root_layout = tree_digest_of([{"path": "yq", "sha256": file_hex, "executable": True, "size": 17}])
        expect("the same bytes at another relative path are another tree", root_layout != expected_tree, root_layout)
    print("the proof of the pin laws:", "every defect was seen" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    gen = sub.add_parser("generate", help="compute the pins from the descriptors and rewrite the script literals")
    gen.add_argument("--pipelinek-manifest", required=True)
    fabric_source = gen.add_mutually_exclusive_group(required=True)
    fabric_source.add_argument("--fabric-release")
    fabric_source.add_argument("--fabric-provenance-lock")
    gen.add_argument("--fabric-revision")
    gen.add_argument("--sha256sums")
    gen.add_argument("--yq-binary", required=True)
    gen.add_argument("--emit-demo")
    gen.add_argument("--root", default=str(Path(__file__).resolve().parent.parent))
    gen.set_defaults(func=cmd_generate)
    chk = sub.add_parser("check", help="recompute the pins and refuse any drift")
    chk.add_argument("--root", default=str(Path(__file__).resolve().parent.parent))
    chk.set_defaults(func=cmd_check)
    slf = sub.add_parser("self-test", help="plant a defect for each law and demand the check says it")
    slf.set_defaults(func=lambda _a: self_test())
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
