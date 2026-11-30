// The failure-handling pipeline: retry, timeout, a handled failure, and what `post` does about it.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `failure-handling.pipeline.yaml`. Nothing here names a
// registry, a cluster or a token.
//
// **What it shows.** The backend of fastapi/full-stack-fastapi-template is checked out at a pinned
// commit and its no-database tests run inside `retry`. Three FIXTURES then exercise the failure
// machinery on purpose, each one named as a fixture in its own stage and in the log:
//   * `flaky-fixture`: a step that fails on its first two attempts and passes on the third, inside
//     `retry(3)`: the run is green and the log says how many attempts it took;
//   * `timeout-fixture`: a step that sleeps longer than its `timeout`: the timeout kills it, and
//     `catchError` turns that failure into an UNSTABLE run instead of a red one;
//   * `post`: `always` writes the closing summary, `failure`, `unstable` and `aborted` each say
//     what happened, and the notification (a webhook POST) fires from `post` when it is declared.
// The tests are real; the fixtures exist only because a pipeline that never fails cannot show what
// it does when it fails.
//
// **The profile says which stages run.** `quick` runs the tests and the flaky fixture and ends
// SUCCESS; `developer` and `real-ci` add the timeout fixture, so the run ends UNSTABLE by design.
// A stage that does not run says `NOT_RUN` and why.
//
// **Nothing leaves the worker unless the run declares it.** The notification needs
// `FAIL_NOTIFY_URL`; without it the post steps print `notify=NOT_RUN reason=no-url-declared`.
//
// **Product gap (declared, not simulated).** `post` steps are `sh` and `echo` only (no
// credential binding, no step plugins), so a notification that needs a token cannot be sent from
// `post`; the webhook of this example carries none.
//
// Run: pipelinek run failure-handling.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "FAIL_PROFILE", "FAIL_WORK_DIR", "FAIL_SOURCE_URL", "FAIL_SOURCE_COMMIT", "FAIL_NOTIFY_URL",
        "FAIL_TIMEOUT_SECONDS",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "tests", "flaky-fixture"),
        "developer" to setOf("prepare", "tests", "flaky-fixture", "timeout-fixture"),
        "real-ci" to setOf("prepare", "tests", "flaky-fixture", "timeout-fixture"),
    )

    val activeProfile: String = System.getenv("FAIL_PROFILE") ?: ""
    val workDir: String = System.getenv("FAIL_WORK_DIR") ?: ""
    val notifyUrl: String = System.getenv("FAIL_NOTIFY_URL") ?: ""
    val timeoutSeconds: Long = (System.getenv("FAIL_TIMEOUT_SECONDS") ?: "").toLongOrNull()?.takeIf { it in 1..600 } ?: 5L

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

    /** What `post` says and, when a webhook is declared, sends: the outcome, and nothing secret. */
    fun closing(outcome: String): String {
        val notify = if (notifyUrl.isBlank()) {
            "echo notify=NOT_RUN reason=no-url-declared"
        } else {
            "curl -fsS --max-time 10 -X POST -H 'Content-Type: application/json' -d '{\"example\":\"failure-handling\",\"outcome\":\"$outcome\"}' ${shellQuoted(notifyUrl)} > /dev/null && echo notify=sent outcome=$outcome || echo notify=FAILED outcome=$outcome"
        }
        return "echo run-outcome=$outcome; $notify"
    }

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§FAIL_WORK_DIR/home"
                export UV_CACHE_DIR="§FAIL_WORK_DIR/home/.uv-cache"
                export UV_PYTHON_INSTALL_DIR="§FAIL_WORK_DIR/home/.uv-python"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§FAIL_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§FAIL_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§FAIL_NOTIFY_URL" in ''|https://*|http://*) ;; *) echo "refused: FAIL_NOTIFY_URL is an http(s) URL" >&2; exit 2 ;; esac
                mkdir -p "§FAIL_WORK_DIR/home"
                cd "§FAIL_WORK_DIR"
                rm -rf project attempts-tests attempts-flaky
                git clone --quiet "§FAIL_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§FAIL_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§FAIL_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                uv sync --frozen > "§FAIL_WORK_DIR/sync.log" 2>&1 || { tail -40 "§FAIL_WORK_DIR/sync.log"; exit 1; }
                echo source-commit=§(git rev-parse HEAD) profile=§FAIL_PROFILE
            """))
        }
        stage("tests") {
            val reason = reasonToSkip("tests")
            if (reason != null) sh("echo tests=NOT_RUN reason=$reason") else {
                retry(2) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        workspace="§PWD"
                        mkdir -p "§workspace/junit-reports/tests" "§FAIL_WORK_DIR/nodb-tests"
                        cat > "§FAIL_WORK_DIR/nodb-tests/test_failure_contract.py" <<'TESTS'
                        import jwt
                        from datetime import timedelta

                        from app.core import security
                        from app.core.config import settings


                        def test_password_hash_roundtrip() -> None:
                            ok, _ = security.verify_password("a-test-password", security.get_password_hash("a-test-password"))
                            assert ok


                        def test_access_token_carries_the_subject() -> None:
                            token = security.create_access_token("user-42", expires_delta=timedelta(minutes=5))
                            assert jwt.decode(token, settings.SECRET_KEY, algorithms=[security.ALGORITHM])["sub"] == "user-42"
                        TESTS
                        echo attempt >> "§FAIL_WORK_DIR/attempts-tests"
                        cd "§FAIL_WORK_DIR/project/backend"
                        # Test scaffolding only: placeholders the settings need to import, never a secret.
                        export PROJECT_NAME=failure-example SECRET_KEY=test-only-not-a-secret FIRST_SUPERUSER=admin@example.com
                        export FIRST_SUPERUSER_PASSWORD=test-only-not-a-secret POSTGRES_SERVER=localhost POSTGRES_USER=test POSTGRES_PASSWORD=test-only POSTGRES_DB=test
                        uv run python -m pytest -p no:cacheprovider --junitxml="§workspace/junit-reports/tests/junit.xml" "§FAIL_WORK_DIR/nodb-tests"
                    """))
                }
                junitResults("junit-reports/tests/junit.xml", ".", failOnFailure = false)
            }
        }
        stage("flaky-fixture") {
            val reason = reasonToSkip("flaky-fixture")
            if (reason != null) sh("echo flaky-fixture=NOT_RUN reason=$reason") else {
                retry(3) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        # FIXTURE: fails on its first two attempts and passes on the third.
                        echo attempt >> "§FAIL_WORK_DIR/attempts-flaky"
                        n=§(wc -l < "§FAIL_WORK_DIR/attempts-flaky")
                        echo flaky-fixture attempt=§n
                        [ "§n" -ge 3 ] || { echo "fixture: failing on purpose (attempt §n of 3)" >&2; exit 1; }
                        echo flaky-fixture=passed-after-§n-attempts
                    """))
                }
            }
        }
        stage("timeout-fixture") {
            val reason = reasonToSkip("timeout-fixture")
            if (reason != null) sh("echo timeout-fixture=NOT_RUN reason=$reason") else {
                // FIXTURE: the step sleeps for ten times its timeout. The timeout kills it and
                // catchError turns that failure into an UNSTABLE run: the stage is handled, the run is not green.
                catchError {
                    timeout(timeoutSeconds, "SECONDS") {
                        sh("echo timeout-fixture: sleeping past the timeout of ${timeoutSeconds}s; sleep ${timeoutSeconds * 10}")
                    }
                }
            }
        }
    }
    post {
        always { sh("echo ${shellQuoted("post-always: the run is over, the work directory is $workDir")}") }
        failure { sh(closing("FAILURE")) }
        unstable { sh(closing("UNSTABLE")) }
        aborted { sh(closing("ABORTED")) }
        success { sh(closing("SUCCESS")) }
    }
}
