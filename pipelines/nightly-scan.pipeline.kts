// The nightly pipeline: dependency audit, optional filesystem scan, flaky-test retry and a report.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `nightly-scan.pipeline.yaml`. Nothing here names a registry,
// a cluster or a token.
//
// **What it shows.** The backend of fastapi/full-stack-fastapi-template is checked out at a pinned
// commit and its locked environment is synced. The no-database test suite runs inside `retry`, so
// a test that fails once is retried and the number of attempts is part of the report. The LOCKED
// production dependencies are audited with `pip-audit` against the public advisory databases, and,
// when `trivy` is on the worker, the tree is scanned with it. One run writes one row of
// `scan-history.tsv` and one `scan-report.md`, archived with the raw scanner output.
//
// **The profile says which stages run.** `quick` runs the tests and the dependency audit;
// `developer` adds the filesystem scan and the archived report; `real-ci` is the same set (a
// nightly has no image of its own to publish). A scanner that is not installed says `NOT_RUN`
// with `scanner-not-installed`: a scan that did not run never reports clean.
//
// **The audit reports unless told to enforce.** `NIGHT_AUDIT_MODE=report` (default) writes the
// findings and ends green: advisories change every day for reasons that are not in the commit.
// `enforce` ends red when a finding exists.
//
// **Product gaps (declared, not simulated).**
//   * The nightly TIMING is a property of the Jenkins job (a cron trigger), not of this script:
//     the DSL has no `triggers { cron(...) }`. The job that runs this file is scheduled where the
//     job is configured.
//   * A step cannot read the artifacts of the PREVIOUS build, so `scan-history.tsv` holds the row
//     of this run only; the historical series is the sequence of archived files per build.
//
// Run: pipelinek run nightly-scan.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "NIGHT_PROFILE", "NIGHT_WORK_DIR", "NIGHT_SOURCE_URL", "NIGHT_SOURCE_COMMIT", "NIGHT_AUDIT_MODE",
        "NIGHT_AUDIT_TOOL", "NIGHT_RETRIES",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "tests", "audit"),
        "developer" to setOf("prepare", "tests", "audit", "scan", "report"),
        "real-ci" to setOf("prepare", "tests", "audit", "scan", "report"),
    )

    val activeProfile: String = System.getenv("NIGHT_PROFILE") ?: ""
    val workDir: String = System.getenv("NIGHT_WORK_DIR") ?: ""
    val retries: Int = (System.getenv("NIGHT_RETRIES") ?: "").toIntOrNull()?.takeIf { it in 1..5 } ?: 3

    fun reasonToSkip(stage: String): String? =
        if (stagesOfProfile[activeProfile]?.contains(stage) != true) "profile-$activeProfile-does-not-run-it" else null

    fun stageOrSkip(stage: String, script: String): String {
        val reason = reasonToSkip(stage) ?: return script
        return "echo $stage=NOT_RUN reason=$reason"
    }

    fun shellQuoted(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Shell text: `§` stands for the shell's dollar, so no template escape hides the script. */
    fun bash(text: String): String = text.trimIndent().replace('§', '$')

    fun exportLines(): String = exportedVariables.joinToString("\n") { name ->
        "export $name=${shellQuoted(System.getenv(name) ?: "")}"
    }

    val loadEnv = ". ${shellQuoted("$workDir/env.sh")}"

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§NIGHT_WORK_DIR/home"
                export UV_CACHE_DIR="§NIGHT_WORK_DIR/home/.uv-cache"
                export UV_PYTHON_INSTALL_DIR="§NIGHT_WORK_DIR/home/.uv-python"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§NIGHT_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§NIGHT_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§NIGHT_AUDIT_MODE" in report|enforce) ;; *) echo "refused: NIGHT_AUDIT_MODE is report or enforce" >&2; exit 2 ;; esac
                mkdir -p "§NIGHT_WORK_DIR/home"
                cd "§NIGHT_WORK_DIR"
                rm -rf project attempts
                git clone --quiet "§NIGHT_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§NIGHT_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§NIGHT_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                uv sync --frozen > "§NIGHT_WORK_DIR/sync.log" 2>&1 || { tail -40 "§NIGHT_WORK_DIR/sync.log"; exit 1; }
                echo source-commit=§(git rev-parse HEAD) profile=§NIGHT_PROFILE audit-mode=§NIGHT_AUDIT_MODE
            """))
        }
        stage("tests") {
            // The suite runs inside `retry`: an attempt that fails is run again, and every attempt
            // leaves a line in `attempts`, so the report can say HOW MANY it took. Only the last
            // attempt's XML is published.
            val reason = reasonToSkip("tests")
            if (reason != null) {
                sh("echo tests=NOT_RUN reason=$reason")
            } else {
                retry(retries) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        workspace="§PWD"
                        mkdir -p "§workspace/junit-reports/tests" "§NIGHT_WORK_DIR/nodb-tests"
                        cat > "§NIGHT_WORK_DIR/nodb-tests/test_nightly_contract.py" <<'TESTS'
                        import jwt
                        from datetime import timedelta

                        from app.core import security
                        from app.core.config import settings
                        from app.utils import generate_password_reset_token, verify_password_reset_token


                        def test_password_hash_roundtrip() -> None:
                            ok, _ = security.verify_password("a-test-password", security.get_password_hash("a-test-password"))
                            assert ok


                        def test_access_token_carries_the_subject() -> None:
                            token = security.create_access_token("user-42", expires_delta=timedelta(minutes=5))
                            assert jwt.decode(token, settings.SECRET_KEY, algorithms=[security.ALGORITHM])["sub"] == "user-42"


                        def test_password_reset_token_roundtrip() -> None:
                            assert verify_password_reset_token(generate_password_reset_token("someone@example.com")) == "someone@example.com"
                        TESTS
                        echo attempt >> "§NIGHT_WORK_DIR/attempts"
                        cd "§NIGHT_WORK_DIR/project/backend"
                        # Test scaffolding only: placeholders the settings need to import, never a secret.
                        export PROJECT_NAME=nightly-example SECRET_KEY=test-only-not-a-secret FIRST_SUPERUSER=admin@example.com
                        export FIRST_SUPERUSER_PASSWORD=test-only-not-a-secret POSTGRES_SERVER=localhost POSTGRES_USER=test POSTGRES_PASSWORD=test-only POSTGRES_DB=test
                        uv run python -m pytest -p no:cacheprovider --junitxml="§workspace/junit-reports/tests/junit.xml" "§NIGHT_WORK_DIR/nodb-tests"
                    """))
                }
                junitResults("junit-reports/tests/junit.xml", ".", failOnFailure = false)
                sh(bash("""
                    set -eu
                    $loadEnv
                    echo test-attempts=§(wc -l < "§NIGHT_WORK_DIR/attempts")
                """))
            }
        }
        stage("audit") {
            sh(stageOrSkip("audit", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                mkdir -p "§workspace/artifacts"
                cd "§NIGHT_WORK_DIR/project"
                uv export --frozen --no-dev --no-emit-project --no-hashes --package app > "§NIGHT_WORK_DIR/requirements.lock.txt" 2> "§NIGHT_WORK_DIR/audit.log" || { tail -40 "§NIGHT_WORK_DIR/audit.log"; exit 1; }
                status=0
                # --disable-pip and --no-deps: the lock is already the full, resolved list.
                uvx --from "§NIGHT_AUDIT_TOOL" pip-audit -r "§NIGHT_WORK_DIR/requirements.lock.txt" --no-deps --disable-pip -f json -o "§workspace/artifacts/pip-audit.json" >> "§NIGHT_WORK_DIR/audit.log" 2>&1 || status=§?
                [ -s "§workspace/artifacts/pip-audit.json" ] || { tail -40 "§NIGHT_WORK_DIR/audit.log"; echo "the audit left no report" >&2; exit 1; }
                findings=§(grep -o '"vulns": \[[^]]' "§workspace/artifacts/pip-audit.json" | wc -l || true)
                echo audit-exit=§status audit-packages-with-findings=§findings mode=§NIGHT_AUDIT_MODE
                echo "§findings" > "§NIGHT_WORK_DIR/audit.findings"
                if [ "§NIGHT_AUDIT_MODE" = enforce ] && [ "§findings" != "0" ]; then
                  echo "the audit found known vulnerabilities and the mode is enforce" >&2; exit 1
                fi
            """)))
        }
        stage("scan") {
            sh(stageOrSkip("scan", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                if ! command -v trivy >/dev/null 2>&1; then
                  echo scan=NOT_RUN reason=scanner-not-installed
                  echo not-run > "§NIGHT_WORK_DIR/scan.result"
                  exit 0
                fi
                mkdir -p "§workspace/artifacts"
                trivy fs --quiet --scanners vuln --format json -o "§workspace/artifacts/trivy.json" "§NIGHT_WORK_DIR/project" || { echo "trivy failed" >&2; exit 1; }
                echo "§(grep -c '"VulnerabilityID"' "§workspace/artifacts/trivy.json" || true)" > "§NIGHT_WORK_DIR/scan.result"
                echo scan-vulnerabilities=§(cat "§NIGHT_WORK_DIR/scan.result")
            """)))
        }
        stage("report") {
            sh(stageOrSkip("report", bash("""
                set -eu
                $loadEnv
                mkdir -p artifacts
                when_run=§(date -u +%Y-%m-%dT%H:%MZ)
                commit=§(git -C "§NIGHT_WORK_DIR/project" rev-parse --short HEAD)
                attempts=§(wc -l < "§NIGHT_WORK_DIR/attempts" 2>/dev/null || echo 0)
                audit=§(cat "§NIGHT_WORK_DIR/audit.findings" 2>/dev/null || echo not-run)
                scan=§(cat "§NIGHT_WORK_DIR/scan.result" 2>/dev/null || echo not-run)
                printf 'date\tcommit\ttest-attempts\taudit-packages-with-findings\tscan-vulnerabilities\n%s\t%s\t%s\t%s\t%s\n' \
                  "§when_run" "§commit" "§attempts" "§audit" "§scan" > artifacts/scan-history.tsv
                { echo "# Nightly scan"; echo
                  echo "| field | value |"; echo "|---|---|"
                  echo "| date | §when_run |"; echo "| commit | §commit |"; echo "| test attempts | §attempts |"
                  echo "| audit: packages with findings | §audit |"; echo "| scan: vulnerabilities | §scan |"
                } > artifacts/scan-report.md
                cat artifacts/scan-history.tsv
            """)))
            if (reasonToSkip("report") == null) archiveArtifacts("artifacts/**")
        }
    }
}
