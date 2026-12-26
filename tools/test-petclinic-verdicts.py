#!/usr/bin/env python3
"""Verify the XML-first combined verdict logic of pipelines/petclinic-maven.pipeline.kts.

This script extracts the real shell blocks, step order, and DSL declarations directly
from the canonical pipeline file (never from a copied script), runs the extracted shell
steps in isolated temp directories with fake `./mvnw` / `docker` binaries, and models
the native `publishJUnitReports` verdict contract (capture-first, red/zero/invalid fail,
optional no-match returns ABSENT). Standard library only, no network.
"""

from __future__ import annotations

import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PIPELINE_PATH = REPO_ROOT / "pipelines" / "petclinic-maven.pipeline.kts"


def read_pipeline() -> str:
    return PIPELINE_PATH.read_text(encoding="utf-8")


def extract_brace_block(text: str, marker: str) -> str:
    """Return the contents of the balanced `{ ... }` block starting at `marker`."""
    idx = text.find(marker)
    if idx < 0:
        raise AssertionError(f"marker not found in pipeline: {marker!r}")
    brace = text.find("{", idx + len(marker) - 1)
    if brace < 0:
        raise AssertionError(f"opening brace not found after: {marker!r}")
    depth = 0
    in_raw = False
    in_str = False
    in_comment = False
    i = brace
    n = len(text)
    while i < n:
        if in_comment:
            if text[i] == "\n":
                in_comment = False
            i += 1
            continue
        if in_raw:
            if text.startswith('"""', i):
                in_raw = False
                i += 3
                continue
            i += 1
            continue
        if in_str:
            if text[i] == "\\":
                i += 2
                continue
            if text[i] == '"':
                in_str = False
            i += 1
            continue
        if text.startswith("//", i):
            in_comment = True
            i += 2
            continue
        if text.startswith('"""', i):
            in_raw = True
            i += 3
            continue
        if text[i] == '"':
            in_str = True
            i += 1
            continue
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[brace + 1 : i]
        i += 1
    raise AssertionError(f"unbalanced braces for marker: {marker!r}")


def unquote_kotlin_raw(raw: str, replacements: dict[str, str]) -> str:
    """Evaluate a Kotlin raw string `\"\"\"...\"\"\".trimIndent()` with explicit substitutions."""
    body = textwrap.dedent(raw)
    if body.startswith("\n"):
        body = body[1:]
    body = body.replace("${'$'}", "$")
    for key, value in replacements.items():
        if re.fullmatch(r"\$[A-Za-z_][A-Za-z0-9_]*", key):
            body = re.sub(re.escape(key) + r"(?![A-Za-z0-9_])", value, body)
        else:
            body = body.replace(key, value)
    return body


def extract_first_raw_string(block: str) -> str:
    start = block.find('"""')
    if start < 0:
        raise AssertionError("raw string not found in block")
    end = block.find('"""', start + 3)
    if end < 0:
        raise AssertionError("unterminated raw string in block")
    return block[start + 3 : end]


def extract_function_script(text: str, signature: str, replacements: dict[str, str]) -> str:
    idx = text.find(signature)
    if idx < 0:
        raise AssertionError(f"function not found: {signature!r}")
    tail = text[idx:]
    raw = extract_first_raw_string(tail)
    return unquote_kotlin_raw(raw, replacements)


def extract_stage_execute_script(stage_block: str, work_dir: str) -> str:
    raw = extract_first_raw_string(stage_block)
    return unquote_kotlin_raw(
        raw,
        {
            '${shellQuoted("$workDir/env.sh")}': f"'{work_dir}/env.sh'",
        },
    )


def shell_quote(value: str) -> str:
    return "'" + value.replace("'", "'\\''") + "'"


def native_publish_junit(
    project_dir: Path,
    required: bool,
    fail_on_failure: bool,
) -> tuple[str, list[dict[str, int]]]:
    """Mirror CorePublishJUnitReportsStep's XML-first contract on captured TEST-*.xml files."""
    reports = sorted((project_dir / "target" / "surefire-reports").glob("TEST-*.xml"))
    if not reports:
        if required:
            return "FAIL_MISSING", []
        return "ABSENT", []

    parsed: list[dict[str, int]] = []
    for path in reports:
        raw = path.read_bytes()
        if not raw:
            return "FAIL_INVALID", []
        try:
            root = ET.fromstring(raw)
        except ET.ParseError:
            return "FAIL_INVALID", []
        tag = root.tag.rsplit("}", 1)[-1]
        if tag not in ("testsuite", "testsuites"):
            return "FAIL_INVALID", []
        suites = [root] if tag == "testsuite" else [el for el in root.iter() if el.tag.rsplit("}", 1)[-1] == "testsuite"]
        if not suites:
            suites = [root]
        tests = failures = errors = skipped = 0
        for suite in suites:
            try:
                tests += int(suite.attrib.get("tests", "0"))
                failures += int(suite.attrib.get("failures", "0"))
                errors += int(suite.attrib.get("errors", "0"))
                skipped += int(suite.attrib.get("skipped", "0"))
            except ValueError:
                return "FAIL_INVALID", []
        parsed.append({"tests": tests, "failures": failures, "errors": errors, "skipped": skipped})

    if fail_on_failure:
        total_tests = sum(item["tests"] for item in parsed)
        failed = sum(item["failures"] + item["errors"] for item in parsed)
        if failed > 0:
            return "FAIL_TESTS", parsed
        if total_tests == 0:
            return "FAIL_ZERO_TESTS", parsed
    return "PUBLISHED_OK", parsed


def write_executable(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def make_env(
    tmp: Path,
    maven_exit: int,
    xml_files: dict[str, str] | None,
    docker_present: bool,
    docker_host: str = "",
    stale_xml: bool = False,
    stale_status: str | None = None,
) -> tuple[Path, Path, Path, dict[str, str]]:
    workspace = tmp / "ws"
    work_dir = tmp / "work"
    project = work_dir / "project"
    fake_bin = tmp / "bin"
    workspace.mkdir(parents=True)
    project.mkdir(parents=True)
    fake_bin.mkdir(parents=True)

    # Provide only controlled utilities so host docker does not leak into the test.
    for cmd in ("sh", "mkdir", "mktemp", "mv", "rm", "cp", "printf", "readlink", "dirname", "basename", "cat"):
        found = shutil.which(cmd)
        if found:
            link = fake_bin / cmd
            if not link.exists():
                os.symlink(found, link)

    if docker_present:
        write_executable(fake_bin / "docker", "#!/bin/sh\nexit 0\n")

    if stale_xml:
        stale_dir = project / "target" / "surefire-reports"
        stale_dir.mkdir(parents=True)
        (stale_dir / "TEST-Stale.xml").write_text(
            '<testsuite name="Stale" tests="1" failures="1" errors="0" skipped="0"><testcase name="s"><failure/></testcase></testsuite>',
            encoding="utf-8",
        )

    if stale_status is not None:
        verdict_dir = work_dir / "verdicts"
        verdict_dir.mkdir(parents=True, exist_ok=True)
        for name in ("unit", "integration", "containers"):
            (verdict_dir / f"{name}.status").write_text(stale_status + "\n", encoding="utf-8")

    (work_dir / "env.sh").write_text(
        f"export PETCLINIC_WORK_DIR={shell_quote(str(work_dir))}\n",
        encoding="utf-8",
    )

    xml_writer_lines = []
    if xml_files:
        xml_writer_lines.append("mkdir -p target/surefire-reports")
        for filename, content in xml_files.items():
            xml_writer_lines.append(f"cat > target/surefire-reports/{filename} <<'XML'\n{content}\nXML")
    mvnw_body = "#!/bin/sh\n" + "\n".join(xml_writer_lines) + f"\nexit {maven_exit}\n"
    write_executable(project / "mvnw", mvnw_body)

    env = {
        "PATH": str(fake_bin),
        "HOME": str(tmp),
    }
    if docker_host:
        env["DOCKER_HOST"] = docker_host
    return workspace, work_dir, project, env


GREEN_XML = '<testsuite name="OkTest" tests="1" failures="0" errors="0" skipped="0"><testcase name="ok"/></testsuite>'
RED_XML = '<testsuite name="RedTest" tests="1" failures="1" errors="0" skipped="0"><testcase name="boom"><failure/></testcase></testsuite>'
SKIPPED_XML = '<testsuite name="SkipTest" tests="1" failures="0" errors="0" skipped="1"><testcase name="skip"><skipped/></testcase></testsuite>'
ZERO_XML = '<testsuite name="ZeroTest" tests="0" failures="0" errors="0" skipped="0"/>'
INVALID_XML = '<testsuite name="Broken"><unclosed>'


def run_sh(script: str, cwd: Path, env: dict[str, str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["sh", "-c", script],
        cwd=str(cwd),
        env=env,
        capture_output=True,
        text=True,
        timeout=15,
    )


def check_static_contracts(text: str) -> list[tuple[str, bool, str]]:
    results: list[tuple[str, bool, str]] = []

    def record(name: str, ok: bool, detail: str = "") -> None:
        results.append((name, ok, detail))

    # Guarantee: coverage reads the direct-child report LINE counter through native verifyCoverage.
    coverage_block = extract_brace_block(text, 'stage("coverage")')
    record(
        "coverage uses native verifyCoverage on report scope",
        'verifyCoverage(report = "coverage-report/jacoco.xml", minPercent = coverageMin)' in coverage_block
        and "scopeKind" not in coverage_block
        and "required = false" not in coverage_block,
        coverage_block,
    )

    # Guarantee: no manual XML parsing or legacy log summary parser exists in the pipeline.
    forbidden = [
        ("xml.etree", "ElementTree parser"),
        ("summary.sh", "legacy summary.sh"),
        ("junitResults", "legacy junitResults"),
        ("grep -o '<counter", "manual JaCoCo counter grep"),
        ("<testsuite[^>]*", "manual surefire sed/grep"),
    ]
    for needle, label in forbidden:
        record(f"no {label} in pipeline", needle not in text, needle)

    # Guarantee: each test stage runs execute -> publish -> combined verdict in strict order.
    unit_block = extract_brace_block(text, 'stage("unit")')
    i_html = unit_block.find("publishHTML(")
    i_pub = unit_block.find("publishJUnitReports(")
    i_ver = unit_block.find('requiredVerdictScript("unit")')
    record(
        "unit orders HTML, native publish, then combined verdict",
        0 < i_html < i_pub < i_ver,
        f"positions html={i_html} pub={i_pub} verdict={i_ver}",
    )

    integ_block = extract_brace_block(text, 'stage("integration")')
    i_pub = integ_block.find("publishJUnitReports(")
    i_ver = integ_block.find('requiredVerdictScript("integration")')
    record(
        "integration orders native publish then combined verdict",
        0 < i_pub < i_ver,
        f"positions pub={i_pub} verdict={i_ver}",
    )

    cont_block = extract_brace_block(text, 'stage("containers")')
    i_pub = cont_block.find("publishJUnitReports(")
    i_ver = cont_block.find("containersVerdictScript()")
    record(
        "containers orders optional native publish then combined verdict",
        0 < i_pub < i_ver and "required = false" in cont_block and "failOnFailure = true" in cont_block,
        f"positions pub={i_pub} verdict={i_ver}",
    )

    # Guarantee: execute scripts never declare NOT_RUN or exit before publication captures XML.
    for suite, block in (("unit", unit_block), ("integration", integ_block), ("containers", cont_block)):
        exec_script = extract_stage_execute_script(block, "/tmp/placeholder")
        # Ignore shell comments and the JaCoCo HTML NOT_RUN line in unit; focus on suite statements.
        statement_lines = [
            line for line in exec_script.splitlines()
            if not line.lstrip().startswith("#") and "jacoco-html=" not in line
        ]
        body_no_jacoco = "\n".join(statement_lines)
        record(
            f"{suite} execute script never declares NOT_RUN before publish",
            "NOT_RUN" not in body_no_jacoco,
            body_no_jacoco,
        )
        record(
            f"{suite} execute script never exits before publish",
            re.search(r"^\s*exit\s+[0-9]", body_no_jacoco, re.MULTILINE) is None,
            body_no_jacoco,
        )

    return results


def run_suite_matrix(text: str) -> list[tuple[str, bool, str]]:
    results: list[tuple[str, bool, str]] = []

    def record(name: str, ok: bool, detail: str = "") -> None:
        results.append((name, ok, detail))

    def run_required_case(
        name: str,
        suite: str,
        maven_exit: int,
        xml_files: dict[str, str] | None,
        want_pub: str,
        want_verdict_rc: int | None,
        want_stdout_or_stderr: str,
        stale_xml: bool = False,
        stale_status: str | None = None,
    ) -> None:
        block = extract_brace_block(text, f'stage("{suite}")')
        with tempfile.TemporaryDirectory(prefix=f"petclinic-{suite}-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, work_dir, project, env = make_env(
                tmp,
                maven_exit=maven_exit,
                xml_files=xml_files,
                docker_present=False,
                stale_xml=stale_xml,
                stale_status=stale_status,
            )
            exec_script = extract_stage_execute_script(block, str(work_dir))
            exec_res = run_sh(exec_script, ws, env)
            if exec_res.returncode != 0:
                record(name, False, f"execute failed unexpectedly: {exec_res.stderr}")
                return
            if stale_xml:
                moved = list((work_dir / "stale-reports" / suite).glob("attempt.*/surefire-reports/TEST-Stale.xml"))
                if not moved:
                    record(name, False, "stale report was not archived under stale-reports")
                    return
            pub_status, receipts = native_publish_junit(project, required=True, fail_on_failure=True)
            if pub_status != want_pub:
                record(name, False, f"publish status={pub_status}, want={want_pub}, receipts={receipts}")
                return
            if want_verdict_rc is None:
                ok = want_stdout_or_stderr in (exec_res.stdout + exec_res.stderr)
                record(name, ok, f"pub={pub_status} exec={exec_res.stdout.strip()}")
                return
            verdict_script = extract_function_script(
                text,
                "fun requiredVerdictScript(suite: String): String =",
                {
                    '${shellQuoted("$workDir/env.sh")}': f"'{work_dir}/env.sh'",
                    "$suite": suite,
                },
            )
            ver_res = run_sh(verdict_script, ws, env)
            combined = ver_res.stdout + ver_res.stderr
            ok = ver_res.returncode == want_verdict_rc and want_stdout_or_stderr in combined
            record(name, ok, f"pub={pub_status} verdict_rc={ver_res.returncode} out={combined.strip()}")

    for suite in ("unit", "integration"):
        run_required_case(
            f"{suite}: green XML + exit 0 passes",
            suite, 0, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 0, f"{suite}-verdict=JUDGED_BY_XML",
        )
        run_required_case(
            f"{suite}: red XML + exit 1 publishes first and fails",
            suite, 1, {"TEST-Red.xml": RED_XML}, "FAIL_TESTS", None, f"{suite}-maven-status=1 {suite}-xml=yes",
        )
        run_required_case(
            f"{suite}: red XML + exit 0 contradiction fails in publish",
            suite, 0, {"TEST-Red.xml": RED_XML}, "FAIL_TESTS", None, f"{suite}-maven-status=0 {suite}-xml=yes",
        )
        run_required_case(
            f"{suite}: green XML + exit 1 contradiction fails in verdict",
            suite, 1, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml",
        )
        run_required_case(
            f"{suite}: zero-test XML + exit 0 fails in publish",
            suite, 0, {"TEST-Zero.xml": ZERO_XML}, "FAIL_ZERO_TESTS", None, f"{suite}-maven-status=0 {suite}-xml=yes",
        )
        run_required_case(
            f"{suite}: invalid XML + exit 0 fails in publish",
            suite, 0, {"TEST-Bad.xml": INVALID_XML}, "FAIL_INVALID", None, f"{suite}-maven-status=0 {suite}-xml=yes",
        )
        run_required_case(
            f"{suite}: missing XML + exit 0 fails in required publish",
            suite, 0, None, "FAIL_MISSING", None, f"{suite}-maven-status=0 {suite}-xml=no",
        )
        run_required_case(
            f"{suite}: missing XML + exit 1 records status and fails in publish",
            suite, 1, None, "FAIL_MISSING", None, f"{suite}-maven-status=1 {suite}-xml=no",
        )
        run_required_case(
            f"{suite}: stale XML isolated and stale status cleared before run",
            suite, 1, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml",
            stale_xml=True, stale_status="0 yes",
        )

    # Fail-closed guard when the verdict status file is absent or tampered.
    for suite in ("unit", "integration"):
        with tempfile.TemporaryDirectory(prefix=f"petclinic-{suite}-badstate-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, work_dir, _, env = make_env(tmp, maven_exit=0, xml_files=None, docker_present=False)
            verdict_script = extract_function_script(
                text,
                "fun requiredVerdictScript(suite: String): String =",
                {
                    '${shellQuoted("$workDir/env.sh")}': f"'{work_dir}/env.sh'",
                    "$suite": suite,
                },
            )
            missing_res = run_sh(verdict_script, ws, env)
            record(
                f"{suite}: missing status file fails closed",
                missing_res.returncode == 1 and "reason=missing-maven-status" in missing_res.stderr,
                missing_res.stderr.strip(),
            )
            vfile = work_dir / "verdicts" / f"{suite}.status"
            vfile.parent.mkdir(parents=True, exist_ok=True)
            vfile.write_text("0 yes extra\n", encoding="utf-8")
            corrupt_res = run_sh(verdict_script, ws, env)
            record(
                f"{suite}: corrupt status file fails closed",
                corrupt_res.returncode == 1 and "reason=invalid-verdict-state" in corrupt_res.stderr,
                corrupt_res.stderr.strip(),
            )

    def run_containers_case(
        name: str,
        maven_exit: int,
        xml_files: dict[str, str] | None,
        docker_present: bool,
        want_pub: str,
        want_verdict_rc: int | None,
        want_needle: str,
        forbid_exec_not_run: bool = True,
        forbid_verdict_not_run: bool = False,
        docker_host: str = "",
        stale_xml: bool = False,
        stale_status: str | None = None,
    ) -> None:
        block = extract_brace_block(text, 'stage("containers")')
        with tempfile.TemporaryDirectory(prefix="petclinic-containers-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, work_dir, project, env = make_env(
                tmp,
                maven_exit=maven_exit,
                xml_files=xml_files,
                docker_present=docker_present,
                docker_host=docker_host,
                stale_xml=stale_xml,
                stale_status=stale_status,
            )
            exec_script = extract_stage_execute_script(block, str(work_dir))
            exec_res = run_sh(exec_script, ws, env)
            if exec_res.returncode != 0:
                record(name, False, f"execute failed unexpectedly: {exec_res.stderr}")
                return
            if forbid_exec_not_run and "NOT_RUN" in (exec_res.stdout + exec_res.stderr):
                record(name, False, f"execute declared NOT_RUN prematurely: {exec_res.stdout}")
                return
            if stale_xml:
                moved = list((work_dir / "stale-reports" / "containers").glob("attempt.*/surefire-reports/TEST-Stale.xml"))
                if not moved:
                    record(name, False, "stale report was not archived under stale-reports")
                    return
            pub_status, receipts = native_publish_junit(project, required=False, fail_on_failure=True)
            if pub_status != want_pub:
                record(name, False, f"publish status={pub_status}, want={want_pub}, receipts={receipts}")
                return
            if want_verdict_rc is None:
                ok = want_needle in (exec_res.stdout + exec_res.stderr)
                record(name, ok, f"pub={pub_status} exec={exec_res.stdout.strip()}")
                return
            verdict_script = extract_function_script(
                text,
                "fun containersVerdictScript(): String =",
                {'${shellQuoted("$workDir/env.sh")}': f"'{work_dir}/env.sh'"},
            )
            ver_res = run_sh(verdict_script, ws, env)
            combined = ver_res.stdout + ver_res.stderr
            if forbid_verdict_not_run and "NOT_RUN" in combined:
                record(name, False, f"verdict falsely declared NOT_RUN: {combined.strip()}")
                return
            ok = ver_res.returncode == want_verdict_rc and want_needle in combined
            record(name, ok, f"pub={pub_status} verdict_rc={ver_res.returncode} out={combined.strip()}")

    # Three prior controls.
    run_containers_case(
        "containers control 1a: no XML + exit 1 (engine absent) fails after optional publish",
        1, None, False, "ABSENT", 1, "reason=maven-failed-without-xml", forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers control 1b: no XML + exit 1 (engine present) fails after optional publish",
        1, None, True, "ABSENT", 1, "reason=maven-failed-without-xml", forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers control 2a: no XML + exit 0 + docker present fails",
        0, None, True, "ABSENT", 1, "reason=no-xml-report", forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers control 2b: no XML + exit 0 + DOCKER_HOST present fails",
        0, None, False, "ABSENT", 1, "reason=no-xml-report", forbid_verdict_not_run=True,
        docker_host="unix:///run/user/1000/podman/podman.sock",
    )
    run_containers_case(
        "containers control 3: no XML + exit 0 + engine absent emits NOT_RUN only after publish",
        0, None, False, "ABSENT", 0, "containers=NOT_RUN reason=no-container-engine",
    )

    # Five Surefire cases.
    run_containers_case(
        "containers surefire 1 (pass): green XML + exit 0 + engine present",
        0, {"TEST-MySql.xml": GREEN_XML}, True, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML",
        forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers surefire 2 (failure): red XML + exit 1 + engine present preserves XML",
        1, {"TEST-MySql.xml": RED_XML}, True, "FAIL_TESTS", None, "containers-maven-status=1 containers-xml=yes",
    )
    run_containers_case(
        "containers surefire 3 (failure-without-docker): red XML + exit 1 + engine absent preserves XML",
        1, {"TEST-MySql.xml": RED_XML}, False, "FAIL_TESTS", None, "containers-maven-status=1 containers-xml=yes containers-engine=absent",
    )
    run_containers_case(
        "containers surefire 4 (all-skipped): skipped XML + exit 0 + engine absent judges XML without premature NOT_RUN",
        0, {"TEST-MySql.xml": SKIPPED_XML}, False, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML",
        forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers surefire 5 (no-docker): no XML + exit 0 + engine absent reports NOT_RUN",
        0, None, False, "ABSENT", 0, "containers=NOT_RUN reason=no-container-engine",
    )

    # Contradictions and fail-closed boundaries.
    run_containers_case(
        "containers contradiction: green XML + exit 1 (engine present) fails",
        1, {"TEST-MySql.xml": GREEN_XML}, True, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml",
        forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers contradiction: green XML + exit 1 (engine absent) fails",
        1, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml",
        forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers contradiction: green XML + exit 0 (engine absent) never reports NOT_RUN",
        0, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML",
        forbid_verdict_not_run=True,
    )
    run_containers_case(
        "containers contradiction: red XML + exit 0 (engine absent) fails in publish",
        0, {"TEST-MySql.xml": RED_XML}, False, "FAIL_TESTS", None, "containers-maven-status=0 containers-xml=yes containers-engine=absent",
    )
    run_containers_case(
        "containers invalid: zero-test XML + exit 0 (engine absent) fails in publish",
        0, {"TEST-MySql.xml": ZERO_XML}, False, "FAIL_ZERO_TESTS", None, "containers-maven-status=0 containers-xml=yes containers-engine=absent",
    )
    run_containers_case(
        "containers invalid: malformed XML + exit 0 (engine absent) fails in publish",
        0, {"TEST-MySql.xml": INVALID_XML}, False, "FAIL_INVALID", None, "containers-maven-status=0 containers-xml=yes containers-engine=absent",
    )
    run_containers_case(
        "containers isolation: stale XML archived and stale status cleared",
        1, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml",
        forbid_verdict_not_run=True, stale_xml=True, stale_status="0 no absent",
    )

    with tempfile.TemporaryDirectory(prefix="petclinic-containers-badstate-") as raw_tmp:
        tmp = Path(raw_tmp)
        ws, work_dir, _, env = make_env(tmp, maven_exit=0, xml_files=None, docker_present=False)
        verdict_script = extract_function_script(
            text,
            "fun containersVerdictScript(): String =",
            {'${shellQuoted("$workDir/env.sh")}': f"'{work_dir}/env.sh'"},
        )
        missing_res = run_sh(verdict_script, ws, env)
        record(
            "containers: missing status file fails closed",
            missing_res.returncode == 1 and "reason=missing-verdict-state" in missing_res.stderr,
            missing_res.stderr.strip(),
        )
        vfile = work_dir / "verdicts" / "containers.status"
        vfile.parent.mkdir(parents=True, exist_ok=True)
        vfile.write_text("0 no maybe\n", encoding="utf-8")
        bad_engine = run_sh(verdict_script, ws, env)
        record(
            "containers: invalid engine token fails closed",
            bad_engine.returncode == 1 and "reason=invalid-verdict-state" in bad_engine.stderr,
            bad_engine.stderr.strip(),
        )

    return results


def main() -> int:
    text = read_pipeline()
    all_results = check_static_contracts(text) + run_suite_matrix(text)
    failures = 0
    for name, ok, detail in all_results:
        status = "PASS" if ok else "FAIL"
        print(f"{status}  {name}" + ("" if ok else f"  ({detail})"))
        if not ok:
            failures += 1
    print(f"petclinic-verdicts: {len(all_results)} check(s), {failures} failure(s)")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
