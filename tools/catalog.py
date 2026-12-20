#!/usr/bin/env python3
"""The catalog of example jobs: read it, list it, and check that it is whole.

The catalog is the folder `jobs/`: one `<key>.job.json` per example, next to the pipeline
(`pipelines/<key>.pipeline.kts`) and the manifest (`pipelines/<key>.pipeline.yaml`) it names.
Whoever creates the Jenkins jobs of the examples reads this folder and nothing else.

    catalog.py list [--root DIR]     one block per example: what it shows, what it needs, how long
                                     it takes, and whether it can run where the tour runs
    catalog.py keys [--root DIR]     the keys, one per line
    catalog.py check [--root DIR]    the laws of a whole catalog; exit 0 when they hold, 1 when not
    catalog.py self-test             plants a defect for each law and demands that `check` fails

Standard library only: this runs on the machine of whoever tries the product.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path

SCHEMA = "pipelinek.example-job/1"
TOUR_STATUSES = ("RUNNABLE", "NOT_RUN")
PROFILES = ("quick", "developer", "real-ci")
REQUIRED_FIELDS = (
    "schema", "key", "title", "pattern", "pipeline", "manifest", "defaultProfile",
    "demonstrates", "needs", "duration", "expect", "tour", "gaps",
)

# A manifest variable that, when true, publishes, deploys, applies or reports outside the worker.
# Its default has to be "false": nothing leaves the worker unless the run declares it.
DECLARATION_SWITCH = re.compile(r"_(PUBLISH|DEPLOY|APPLY|PUSH_TAG|REPORT_STATUS|PROD|CHECK)$")
# A manifest variable that names where something goes. Its default has to be empty: an example
# never ships with somebody's registry, namespace or webhook written in.
DESTINATION = re.compile(r"_(PUSH_REGISTRY|PULL_REGISTRY|IMAGE_TAG|BASE_IMAGE|NAMESPACE|PROD_NAMESPACE|TAG_REMOTE|STATUS_API|NOTIFY_URL)$")
SECRET_SHAPES = (
    re.compile(r"ghp_[A-Za-z0-9]{20,}"),
    re.compile(r"AKIA[0-9A-Z]{16}"),
    re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    re.compile(r"xox[baprs]-[A-Za-z0-9-]{10,}"),
)


def load_jobs(root: Path) -> dict[str, dict]:
    jobs = {}
    for path in sorted((root / "jobs").glob("*.job.json")):
        jobs[path.name[: -len(".job.json")]] = json.loads(path.read_text(encoding="utf-8"))
    return jobs


def manifest_variables(text: str) -> dict[str, str]:
    """The `overridable` variables of a manifest and their defaults, read as the text it is."""
    variables: dict[str, str] = {}
    in_overridable = False
    current = None
    for line in text.splitlines():
        if re.match(r"^  overridable:\s*$", line):
            in_overridable = True
            continue
        if in_overridable and re.match(r"^  \S", line):
            in_overridable = False
        if not in_overridable:
            continue
        name = re.match(r"^    ([A-Z][A-Z0-9_]*):\s*$", line)
        if name:
            current = name.group(1)
            continue
        default = re.match(r'^      default:\s*"?(.*?)"?\s*$', line)
        if default and current is not None:
            variables[current] = default.group(1)
    return variables


def check(root: Path) -> list[str]:
    """Every way this catalog is not whole, as sentences. Empty means the laws hold."""
    problems: list[str] = []
    jobs = load_jobs(root)
    pipelines = {p.name[: -len(".pipeline.kts")] for p in (root / "pipelines").glob("*.pipeline.kts")}

    for key in sorted(pipelines - set(jobs)):
        problems.append(f"{key}: a pipeline with no job in jobs/")
    for key in sorted(set(jobs) - pipelines):
        problems.append(f"{key}: a job in jobs/ with no pipeline")

    for key, job in sorted(jobs.items()):
        missing = [f for f in REQUIRED_FIELDS if f not in job]
        if missing:
            problems.append(f"{key}: the job lacks {', '.join(missing)}")
            continue
        if job["schema"] != SCHEMA:
            problems.append(f"{key}: schema is {job['schema']!r}, not {SCHEMA!r}")
        if job["key"] != key:
            problems.append(f"{key}: the key inside the job is {job['key']!r}")
        if job["defaultProfile"] != "quick":
            problems.append(f"{key}: the default profile is {job['defaultProfile']!r}, not quick")
        for field in ("pipeline", "manifest"):
            if not (root / job[field]).is_file():
                problems.append(f"{key}: {field} {job[field]!r} is not a file")
        if not job["needs"] or not all(isinstance(n, str) and n for n in job["needs"]):
            problems.append(f"{key}: needs is empty")
        if not job["demonstrates"].strip():
            problems.append(f"{key}: demonstrates is empty")
        # The job manifest is the only place a product gap is expressed: a comment in the
        # script, in any language and reformatted at will, must never decide the verdict.
        if not isinstance(job["gaps"], list) or not all(
            isinstance(gap, str) and gap.strip() for gap in job["gaps"]
        ):
            problems.append(f"{key}: gaps is not a list of non-empty limitations")
        duration = job["duration"]
        if not isinstance(duration, dict) or not duration.get("quick") or not duration.get("real-ci"):
            problems.append(f"{key}: duration names no time for quick and for real-ci")
        tour = job["tour"]
        if tour.get("status") not in TOUR_STATUSES:
            problems.append(f"{key}: tour status is {tour.get('status')!r}")
        elif tour["status"] == "NOT_RUN" and not str(tour.get("reason", "")).strip():
            problems.append(f"{key}: NOT_RUN with no reason")

        manifest_path = root / job["manifest"]
        if manifest_path.is_file():
            problems.extend(check_manifest(key, manifest_path.read_text(encoding="utf-8")))

    for path in list((root / "pipelines").glob("*")) + list((root / "jobs").glob("*")):
        if path.is_file():
            text = path.read_text(encoding="utf-8", errors="replace")
            for shape in SECRET_SHAPES:
                if shape.search(text):
                    problems.append(f"{path.relative_to(root)}: holds something shaped like a secret")
    return problems


def check_manifest(key: str, text: str) -> list[str]:
    problems = []
    variables = manifest_variables(text)
    profile = [n for n in variables if n.endswith("_PROFILE")]
    if len(profile) != 1:
        problems.append(f"{key}: the manifest declares {len(profile)} profile variables, not one")
    elif variables[profile[0]] != "quick":
        problems.append(f"{key}: {profile[0]} defaults to {variables[profile[0]]!r}, not quick")
    else:
        description = re.search(rf"{profile[0]}:\s*\n\s*default:.*\n\s*description:\s*\"(.*)\"", text)
        said = description.group(1) if description else ""
        for name in ("quick", "real-ci"):
            if name not in said:
                problems.append(f"{key}: the description of {profile[0]} does not say what {name} runs")
    for name, default in sorted(variables.items()):
        if DECLARATION_SWITCH.search(name) and default != "false":
            problems.append(f"{key}: {name} defaults to {default!r}: it must default to \"false\"")
        if DESTINATION.search(name) and default != "":
            problems.append(f"{key}: {name} defaults to {default!r}: a destination ships empty")
    return problems


def render_list(root: Path) -> str:
    out = []
    for key, job in sorted(load_jobs(root).items()):
        tour = job["tour"]
        status = tour["status"] if tour["status"] == "RUNNABLE" else f"NOT_RUN ({tour['reason']})"
        out.append(f"{key}  [{job['pattern']}]")
        out.append(f"    {job['title']}")
        out.append(f"    shows:    {job['demonstrates']}")
        out.append(f"    needs:    {'; '.join(job['needs'])}")
        out.append(f"    takes:    quick {job['duration']['quick']}; real-ci {job['duration']['real-ci']}")
        out.append(f"    ends as:  {job['expect']}")
        out.append(f"    tour:     {status}")
        if job["gaps"]:
            out.append("    product gaps (not simulated):")
            out.extend(f"      - {gap}" for gap in job["gaps"])
        out.append("")
    return "\n".join(out)


# ---- the proof of the laws: a defect for each, and `check` has to say it ---------------------

def self_test() -> int:
    source = Path(__file__).resolve().parent.parent
    failures = 0

    def expect_red(name: str, mutate, needle: str) -> None:
        nonlocal failures
        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__"))
            mutate(copy)
            said = check(copy)
            if not any(needle in line for line in said):
                print(f"FAIL the law of {name} did not see its defect (said: {said[:2]})")
                failures += 1

    def expect_green(name: str, mutate) -> None:
        nonlocal failures
        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__"))
            mutate(copy)
            said = check(copy)
            if said:
                print(f"FAIL the law of {name} turned a reformatted tree red (said: {said[:2]})")
                failures += 1

    def edit(path: str, old: str, new: str):
        def apply(root: Path) -> None:
            file = root / path
            text = file.read_text(encoding="utf-8")
            assert old in text, f"the mutant has nothing to change in {path}"
            file.write_text(text.replace(old, new, 1), encoding="utf-8")
        return apply

    if check(source):
        print(f"FAIL the catalog as it stands is not whole: {check(source)[:3]}")
        failures += 1
    expect_red("a manifest for every job", lambda r: (r / "pipelines/pr-multibranch.pipeline.yaml").unlink(), "is not a file")
    expect_red("a job for every pipeline", lambda r: (r / "jobs/matrix-jdk.job.json").unlink(), "a pipeline with no job")
    expect_red("a pipeline for every job", lambda r: (r / "pipelines/matrix-jdk.pipeline.kts").unlink(), "a job in jobs/ with no pipeline")
    expect_red("publication off by default", edit("pipelines/release-sbom.pipeline.yaml", 'REL_PUBLISH:\n      default: "false"', 'REL_PUBLISH:\n      default: "true"'), "must default")
    expect_red("a destination ships empty", edit("pipelines/matrix-jdk.pipeline.yaml", 'MATRIX_PUSH_REGISTRY:\n      default: ""', 'MATRIX_PUSH_REGISTRY:\n      default: "registry.example"'), "ships empty")
    expect_red("the quick profile is the default", edit("pipelines/nightly-scan.pipeline.yaml", 'NIGHT_PROFILE:\n      default: quick', 'NIGHT_PROFILE:\n      default: real-ci'), "not quick")
    expect_red("a NOT_RUN says why", _blank_reason, "NOT_RUN with no reason")
    expect_red("a gap is a non-empty limitation", _empty_gap, "gaps is not")
    expect_red("gaps is obligatory", _drop_gaps, "the job lacks gaps")
    expect_green("a comment rewritten in another language", _rewrite_comments)
    expect_red("no secret travels in the tree", edit("pipelines/README.md", "License:", "token ghp_" + "a" * 24 + "\nLicense:"), "secret")
    print("the proof of the catalog laws:", "every defect was seen and no reformat turned the tree red" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def _empty_gap(root: Path) -> None:
    file = root / "jobs/failure-handling.job.json"
    job = json.loads(file.read_text(encoding="utf-8"))
    job["gaps"] = [""]
    file.write_text(json.dumps(job), encoding="utf-8")


def _drop_gaps(root: Path) -> None:
    file = root / "jobs/failure-handling.job.json"
    job = json.loads(file.read_text(encoding="utf-8"))
    del job["gaps"]
    file.write_text(json.dumps(job), encoding="utf-8")


def _rewrite_comments(root: Path) -> None:
    script = root / "pipelines/failure-handling.pipeline.kts"
    _, _, rest = script.read_text(encoding="utf-8").partition("\n")
    script.write_text("// Limitación del producto (declarada, no simulada): reformateado.\n" + rest, encoding="utf-8")
    fastapi = root / "pipelines/fastapi.pipeline.kts"
    fastapi.write_text("// Product gap: a comment must not invent one here.\n" + fastapi.read_text(encoding="utf-8"), encoding="utf-8")


def _blank_reason(root: Path) -> None:
    file = root / "jobs/iac-plan-apply.job.json"
    job = json.loads(file.read_text(encoding="utf-8"))
    job["tour"]["reason"] = ""
    file.write_text(json.dumps(job), encoding="utf-8")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=("list", "keys", "check", "self-test"))
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent))
    args = parser.parse_args(argv)
    root = Path(args.root)
    if args.command == "self-test":
        return self_test()
    if args.command == "keys":
        print("\n".join(sorted(load_jobs(root))))
        return 0
    if args.command == "list":
        print(render_list(root))
        return 0
    problems = check(root)
    for line in problems:
        print(f"FAIL {line}")
    print(f"catalog: {len(load_jobs(root))} job(s), {len(problems)} problem(s)")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
