// The canonical PetClinic Maven pipeline.

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    // The parameters the pipeline declares it accepts: the name, the type and the closed set.
    parameters {
        choice("PETCLINIC_PROFILE", listOf("quick", "developer", "real-ci"), required = false)
        string("PETCLINIC_COVERAGE_MIN", required = false) { range(0, 100) }
        string("PETCLINIC_WORK_DIR", required = false)
        boolean("PETCLINIC_PUBLISH", required = false)
        boolean("PETCLINIC_REGISTRY_INSECURE", required = false)
        string("PETCLINIC_PUSH_REGISTRY", required = false)
        string("PETCLINIC_PULL_REGISTRY", required = false)
        string("PETCLINIC_IMAGE_REPOSITORY", required = false)
        string("PETCLINIC_IMAGE_TAG", required = false)
        string("PETCLINIC_BASE_IMAGE", required = false)
        string("PETCLINIC_STAGING_NAMESPACE", required = false)
    }

    // The variables the shell stages read. They are written to `env.sh` by the first stage.
    val exportedVariables = listOf(
        "PETCLINIC_PROFILE",
        "PETCLINIC_WORK_DIR",
        "PETCLINIC_SOURCE_URL",
        "PETCLINIC_SOURCE_COMMIT",
        "PETCLINIC_COVERAGE_MIN",
        "PETCLINIC_PUBLISH",
        "PETCLINIC_PUSH_REGISTRY",
        "PETCLINIC_PULL_REGISTRY",
        "PETCLINIC_REGISTRY_INSECURE",
        "PETCLINIC_IMAGE_REPOSITORY",
        "PETCLINIC_IMAGE_TAG",
        "PETCLINIC_BASE_IMAGE",
        "PETCLINIC_STAGING_NAMESPACE",
        "PETCLINIC_STAGING_SERVICE",
        "PETCLINIC_APP_PORT",
    )

    // The stages each profile runs. The names of the profiles are the laboratory's three, and no others.
    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "quality", "unit"),
        "developer" to setOf("prepare", "quality", "unit", "integration"),
        "real-ci" to setOf(
            "prepare", "quality", "unit", "integration", "containers", "package", "coverage",
            "artifacts", "publish", "manifests", "deliver",
        ),
    )

    // The stages that change a registry or a cluster. They run only when the publication is enabled.
    val publishingStages = setOf("publish", "manifests", "deliver")

    // The value of a declared parameter: the one the run carries, or the one the deployment left.
    fun parameterText(value: ParameterValue, fallback: String?): String? = when (value) {
        is ParameterValue.Text -> value.value
        is ParameterValue.Choice -> value.value
        is ParameterValue.Flag -> value.value.toString()
        ParameterValue.Absent -> fallback
        ParameterValue.Inactive -> null
    }

    val activeProfile: String = parameterText(paramValue("PETCLINIC_PROFILE"), env("PETCLINIC_PROFILE")) ?: ""
    val publicationEnabled: Boolean = activeProfile == "real-ci" &&
        parameterText(paramValue("PETCLINIC_PUBLISH"), env("PETCLINIC_PUBLISH")) == "true"
    val workDir: String = parameterText(paramValue("PETCLINIC_WORK_DIR"), env("PETCLINIC_WORK_DIR")) ?: ""

    // Why a stage does not run in this profile, or nothing when it runs.
    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        stage in publishingStages && !publicationEnabled -> "publication-not-enabled"
        else -> null
    }

    // The script of a stage, or the line that says it did not run and why.
    fun stageOrSkip(stage: String, script: String): String {
        val reason = reasonToSkip(stage) ?: return script
        return "echo $stage=NOT_RUN reason=$reason"
    }

    // Quotes a value for the shell, so a value that holds a quote is still one word.
    fun shellQuoted(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // The `export` lines the first stage writes: the values of the run, as the shell reads them.
    fun exportLines(): String = exportedVariables.joinToString("\n") { name ->
        "export $name=${shellQuoted(env(name) ?: "")}"
    }

    stages {
        stage("prepare") {
            // The export lines are interpolated after the template is trimmed: trimIndent would
            val envFile = exportLines() + "\n" + """
                # A relative work directory is anchored at the workspace root, where env.sh is
                # sourced: anchored only there, the stages that cd into the project still find
                # the files prepare wrote instead of looking under the checkout.
                case "${'$'}PETCLINIC_WORK_DIR" in
                  ''|/*) ;;
                  *) PETCLINIC_WORK_DIR="${'$'}PWD/${'$'}PETCLINIC_WORK_DIR"; export PETCLINIC_WORK_DIR ;;
                esac
                # The build keeps its home in the work directory: the root of the image is read-only,
                # and a Maven that wrote its distribution under the home of the user would fail there.
                export HOME="${'$'}PETCLINIC_WORK_DIR/home"
                export MAVEN_USER_HOME="${'$'}PETCLINIC_WORK_DIR/home/.m2"
            """.trimIndent()
            sh("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """.trimIndent() + "\n" + envFile + "\nEXPORTS\n" + """
                . ${shellQuoted("$workDir/env.sh")}
                case "${'$'}PETCLINIC_PROFILE" in
                  quick|developer|real-ci) ;;
                  *) echo "refused: the profile '${'$'}PETCLINIC_PROFILE' is not one of quick, developer, real-ci" >&2; exit 2 ;;
                esac
                case "${'$'}PETCLINIC_COVERAGE_MIN" in
                  ''|*[!0-9]*) echo "refused: PETCLINIC_COVERAGE_MIN must be a whole percent" >&2; exit 2 ;;
                esac
                case "${'$'}PETCLINIC_PUBLISH" in
                  true|false) ;;
                  *) echo "refused: PETCLINIC_PUBLISH must be true or false" >&2; exit 2 ;;
                esac
                if [ "${'$'}PETCLINIC_PUBLISH" = true ] && [ "${'$'}PETCLINIC_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "${'$'}PETCLINIC_PUSH_REGISTRY" ] || missing="${'$'}missing PETCLINIC_PUSH_REGISTRY"
                  [ -n "${'$'}PETCLINIC_PULL_REGISTRY" ] || missing="${'$'}missing PETCLINIC_PULL_REGISTRY"
                  [ -n "${'$'}PETCLINIC_IMAGE_TAG" ] || missing="${'$'}missing PETCLINIC_IMAGE_TAG"
                  [ -n "${'$'}PETCLINIC_BASE_IMAGE" ] || missing="${'$'}missing PETCLINIC_BASE_IMAGE"
                  [ -n "${'$'}PETCLINIC_STAGING_NAMESPACE" ] || missing="${'$'}missing PETCLINIC_STAGING_NAMESPACE"
                  if [ -n "${'$'}missing" ]; then
                    echo "refused: publication is enabled and the run does not declare:${'$'}missing" >&2
                    exit 2
                  fi
                fi
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/home"
                cd "${'$'}PETCLINIC_WORK_DIR"
                rm -rf project
                git clone --quiet "${'$'}PETCLINIC_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "${'$'}PETCLINIC_SOURCE_COMMIT"
                if [ "${'$'}(git rev-parse HEAD)" != "${'$'}PETCLINIC_SOURCE_COMMIT" ]; then
                  echo "the checkout holds ${'$'}(git rev-parse HEAD), not the commit the manifest names" >&2
                  exit 1
                fi
                echo source-commit=${'$'}(git rev-parse HEAD)
                cat > "${'$'}PETCLINIC_WORK_DIR/summary.sh" <<'HELPER'
                #!/bin/sh
                # The counts of a surefire log: the tests, the failures, the errors and the skipped.
                # The totals line is the one without a time: the line of every class carries one.
                log="${'$'}1"
                line=${'$'}(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+${'$'}' "${'$'}log" | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "the log says nothing about the tests" >&2
                  exit 1
                fi
                echo "${'$'}line" | sed -E 's/^\[(INFO|WARNING|ERROR)\] Tests run: ([0-9]+), Failures: ([0-9]+), Errors: ([0-9]+), Skipped: ([0-9]+)${'$'}/\2 \3 \4 \5/'
                HELPER
                chmod +x "${'$'}PETCLINIC_WORK_DIR/summary.sh"
                echo profile=${'$'}PETCLINIC_PROFILE publication=${'$'}PETCLINIC_PUBLISH
            """.trimIndent())
        }
        stage("quality") {
            sh(stageOrSkip("quality", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" validate
                echo quality=ok
            """.trimIndent()))
        }
        stage("unit") {
            sh(stageOrSkip("unit", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                workspace="${'$'}PWD"
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                # (0) Isolate this attempt before Maven runs. Surefire does not clear
                # target/surefire-reports between invocations, so the previous suite's
                # TEST-*.xml would be copied below and counted as this suite's (the
                # 1, 3, 4 reports for 1, 2, 1 tests). Move whatever an earlier suite
                # or attempt left in the source directory or in the destinations —
                # never delete it: it stays under stale-reports/ for inspection.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/unit"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}PETCLINIC_WORK_DIR/reports/unit" "${'$'}workspace/junit-reports/unit"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/reports/unit" "${'$'}workspace/junit-reports/unit"
                # (1) The suite runs; surefire leaves its TEST-*.xml reports even when tests fail.
                suite_status=0
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || suite_status=${'$'}?
                # (2) The real XML is staged before the verdict is read: publication first. The
                # per-class surefire files are aggregated into the one report the stage declares,
                # so any file surefire wrote — however named — is covered by the declaration.
                for report in "${'$'}PETCLINIC_WORK_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}PETCLINIC_WORK_DIR/reports/unit/"
                    cp "${'$'}report" "${'$'}workspace/junit-reports/unit/"
                  fi
                done
                { echo '<testsuites>'
                  for report in "${'$'}workspace/junit-reports/unit"/TEST-*.xml; do
                    [ -f "${'$'}report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "${'$'}report"
                  done
                  echo '</testsuites>'
                } > "${'$'}workspace/junit-reports/unit/junit.xml"
                echo junit-report=junit-reports/unit/junit.xml
                # (2b) The JaCoCo HTML is rendered from the execution data the test JVM left, so a
                # red suite still has its coverage report. The surefire verdict stays the judge:
                # a report that cannot be rendered is said, not hidden, and never turns red green.
                rm -rf "${'$'}workspace/jacoco-html/unit"
                if ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" jacoco:report \
                    && [ -f target/site/jacoco/index.html ]; then
                  mkdir -p "${'$'}workspace/jacoco-html"
                  cp -r target/site/jacoco "${'$'}workspace/jacoco-html/unit"
                  echo jacoco-html=jacoco-html/unit/index.html
                else
                  echo jacoco-html=NOT_RUN reason=no-execution-data
                fi
                # (3) The verdict goes to a marker; the last step of the stage replays it.
                verdict=${'$'}suite_status
                if [ "${'$'}suite_status" != "0" ]; then
                  echo "Maven failed. See the preceding output." >&2
                elif summary=${'$'}(sh "${'$'}PETCLINIC_WORK_DIR/summary.sh" "${'$'}maven_log" 2>/dev/null); then
                  set -- ${'$'}summary
                  echo unit-tests=${'$'}1 unit-failures=${'$'}2 unit-errors=${'$'}3 unit-skipped=${'$'}4
                  if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}1" = "0" ] || [ "${'$'}4" = "${'$'}1" ]; then
                    verdict=1
                  fi
                else
                  verdict=1
                fi
                echo "${'$'}verdict" > "${'$'}workspace/junit-reports/unit/verdict"
            """.trimIndent()))
            if (reasonToSkip("unit") == null) {
                junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
                // The controller counts the suite from the archived TEST-*.xml; `junit.results` alone is not counted.
                archiveArtifacts("junit-reports/unit/TEST-*.xml", allowEmptyArchive = true)
                publishHTML("JaCoCo unit", "jacoco-html/unit", "**", allowMissing = true)
            }
            sh(stageOrSkip("unit", """
                set -eu
                verdict=${'$'}(cat "junit-reports/unit/verdict" 2>/dev/null || echo no-verdict)
                if [ "${'$'}verdict" = "no-verdict" ]; then
                  echo "the unit suite left no verdict: the stage broke before publication" >&2
                  exit 1
                fi
                if [ "${'$'}verdict" != "0" ]; then
                  echo "the unit suite failed: its real XML is published at junit-reports/unit/junit.xml" >&2
                  exit 1
                fi
                echo unit=ok
            """.trimIndent()))
        }
        stage("integration") {
            sh(stageOrSkip("integration", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                workspace="${'$'}PWD"
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the previous suite's surefire reports aside — never delete
                # them — so only this run's XML can be staged and counted here.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/integration"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}PETCLINIC_WORK_DIR/reports/integration" "${'$'}workspace/junit-reports/integration"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/reports/integration" "${'$'}workspace/junit-reports/integration"
                suite_status=0
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || suite_status=${'$'}?
                for report in "${'$'}PETCLINIC_WORK_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}PETCLINIC_WORK_DIR/reports/integration/"
                    cp "${'$'}report" "${'$'}workspace/junit-reports/integration/"
                  fi
                done
                { echo '<testsuites>'
                  for report in "${'$'}workspace/junit-reports/integration"/TEST-*.xml; do
                    [ -f "${'$'}report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "${'$'}report"
                  done
                  echo '</testsuites>'
                } > "${'$'}workspace/junit-reports/integration/junit.xml"
                echo junit-report=junit-reports/integration/junit.xml
                verdict=${'$'}suite_status
                if [ "${'$'}suite_status" != "0" ]; then
                  echo "Maven failed. See the preceding output." >&2
                elif summary=${'$'}(sh "${'$'}PETCLINIC_WORK_DIR/summary.sh" "${'$'}maven_log" 2>/dev/null); then
                  set -- ${'$'}summary
                  echo integration-tests=${'$'}1 integration-failures=${'$'}2 integration-errors=${'$'}3 integration-skipped=${'$'}4
                  if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}1" = "0" ] || [ "${'$'}4" = "${'$'}1" ]; then
                    verdict=1
                  fi
                else
                  verdict=1
                fi
                echo "${'$'}verdict" > "${'$'}workspace/junit-reports/integration/verdict"
            """.trimIndent()))
            if (reasonToSkip("integration") == null) {
                junitResults("junit-reports/integration/junit.xml", ".", failOnFailure = false)
                archiveArtifacts("junit-reports/integration/TEST-*.xml", allowEmptyArchive = true)
            }
            sh(stageOrSkip("integration", """
                set -eu
                verdict=${'$'}(cat "junit-reports/integration/verdict" 2>/dev/null || echo no-verdict)
                if [ "${'$'}verdict" = "no-verdict" ]; then
                  echo "the integration suite left no verdict: the stage broke before publication" >&2
                  exit 1
                fi
                if [ "${'$'}verdict" != "0" ]; then
                  echo "the integration suite failed: its real XML is published at junit-reports/integration/junit.xml" >&2
                  exit 1
                fi
                echo integration=ok
            """.trimIndent()))
        }
        stage("containers") {
            sh(stageOrSkip("containers", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                workspace="${'$'}PWD"
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the previous suites' surefire reports aside — never delete
                # them — so only this run's XML (possibly none, without a container
                # engine) can be staged and counted here.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/containers"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                destination_index=0
                for staged in "${'$'}PETCLINIC_WORK_DIR/reports/containers" "${'$'}workspace/junit-reports/containers"; do
                  destination_index=${'$'}((destination_index + 1))
                  if [ -d "${'$'}staged" ] && [ -n "${'$'}(ls -A "${'$'}staged")" ]; then
                    mv "${'$'}staged" "${'$'}stale_attempt/destination-${'$'}destination_index"
                  fi
                done
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/reports/containers" "${'$'}workspace/junit-reports/containers"
                status=0
                maven_log=${'$'}(mktemp "${'$'}{TMPDIR:-/tmp}/pk-mvn.XXXXXXXX")
                trap 'rm -f -- "${'$'}maven_log"' EXIT
                (set -o pipefail; ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false 2>&1 | tee "${'$'}maven_log") || status=${'$'}?
                # The real XML surefire wrote is staged before any verdict, green or red alike.
                # With no container engine surefire may write nothing: the declared report then
                # aggregates zero suites, and the replay below still says NOT_RUN with its reason.
                for report in "${'$'}PETCLINIC_WORK_DIR/project"/target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then
                    cp "${'$'}report" "${'$'}PETCLINIC_WORK_DIR/reports/containers/"
                    cp "${'$'}report" "${'$'}workspace/junit-reports/containers/"
                  fi
                done
                { echo '<testsuites>'
                  for report in "${'$'}workspace/junit-reports/containers"/TEST-*.xml; do
                    [ -f "${'$'}report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "${'$'}report"
                  done
                  echo '</testsuites>'
                } > "${'$'}workspace/junit-reports/containers/junit.xml"
                echo junit-report=junit-reports/containers/junit.xml
                # (3) The verdict table of this suite (PKH-942; the single results
                # table the canonical, motor and e2e recipes implement). First match
                # wins:
                #   1. Maven exit != 0 ..................... FAILED  suite-failed
                #        (no-summary-in-log when the log holds no summary line)
                #   2. XML present but unreadable .......... FAILED  unparseable-xml-report
                #   3. Valid XML: failures/errors > 0 ...... FAILED  suite-failed
                #        tests = 0 ......................... FAILED  no-tests-in-report
                #        skipped = tests ................... NOT_RUN the-suite-skipped-its-tests
                #        (no-container-engine when the Docker phrase is in the log)
                #        otherwise ......................... RAN     none
                #   4. No XML, summary present: failures/errors > 0 or tests = 0
                #        .................................... FAILED  suite-failed
                #        skipped = tests ................... NOT_RUN as row 3
                #        otherwise (green without XML) ..... FAILED  no-xml-report
                #   5. No XML, no summary, Docker phrase ... NOT_RUN no-container-engine
                #   6. No XML, no summary, no phrase ....... FAILED  no-summary-in-log
                # A red XML or a red summary outranks the Docker phrase (rows 3-4
                # before row 5); an accredited omission (rows 3, 4, 5) is not a
                # lack of evidence (rows 2, 6). The XML is read by structure
                # (python3 standard library), so whitespace, line breaks,
                # attribute order and quote style never change the state. Both
                # channels stay visible: the Maven log above (stdout and stderr)
                # and the junit.xml archived before this verdict. The Maven code,
                # the report presence and validity and the verdict are echoed apart.
                verdict=0
                suite=FAILED
                reason=no-xml-report
                xml_present=no
                xml_valid=yes
                xml_tests=0; xml_failures=0; xml_errors=0; xml_skipped=0
                for report in "${'$'}PETCLINIC_WORK_DIR/reports/containers"/TEST-*.xml; do
                  [ -f "${'$'}report" ] || continue
                  xml_present=yes
                  if counts=${'$'}(python3 - "${'$'}report" <<'PY'
                import sys
                from xml.etree import ElementTree as ET
                try:
                    root = ET.parse(sys.argv[1]).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                        raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                except Exception as exc:
                    print('unparseable surefire report ' + sys.argv[1] + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                print(*counts)
                PY
                  ); then
                    set -- ${'$'}counts
                    xml_tests=${'$'}((xml_tests + ${'$'}1)); xml_failures=${'$'}((xml_failures + ${'$'}2))
                    xml_errors=${'$'}((xml_errors + ${'$'}3)); xml_skipped=${'$'}((xml_skipped + ${'$'}4))
                  else
                    xml_valid=no
                  fi
                done
                docker_absent=no
                grep -q "Could not find a valid Docker environment" "${'$'}maven_log" && docker_absent=yes
                summary_line=${'$'}(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run: ' "${'$'}maven_log" | tail -1)
                if [ "${'$'}status" != "0" ]; then
                  echo "Maven failed. See the preceding output." >&2
                  verdict=1; suite=FAILED
                  if [ -z "${'$'}summary_line" ]; then reason=no-summary-in-log; else reason=suite-failed; fi
                elif [ "${'$'}xml_present" = yes ] && [ "${'$'}xml_valid" = no ]; then
                  verdict=1; suite=FAILED; reason=unparseable-xml-report
                elif [ "${'$'}xml_present" = yes ]; then
                  echo containers-tests=${'$'}xml_tests containers-failures=${'$'}xml_failures containers-errors=${'$'}xml_errors containers-skipped=${'$'}xml_skipped
                  if [ "${'$'}xml_failures" != "0" ] || [ "${'$'}xml_errors" != "0" ]; then
                    verdict=1; suite=FAILED; reason=suite-failed
                  elif [ "${'$'}xml_tests" = "0" ]; then
                    verdict=1; suite=FAILED; reason=no-tests-in-report
                  elif [ "${'$'}xml_skipped" = "${'$'}xml_tests" ]; then
                    suite=NOT_RUN; reason=the-suite-skipped-its-tests
                    if [ "${'$'}docker_absent" = yes ]; then reason=no-container-engine; fi
                  else
                    suite=RAN; reason=none
                  fi
                elif summary=${'$'}(sh "${'$'}PETCLINIC_WORK_DIR/summary.sh" "${'$'}maven_log" 2>/dev/null); then
                  set -- ${'$'}summary
                  echo containers-tests=${'$'}1 containers-failures=${'$'}2 containers-errors=${'$'}3 containers-skipped=${'$'}4
                  if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}1" = "0" ]; then
                    verdict=1; suite=FAILED; reason=suite-failed
                  elif [ "${'$'}4" = "${'$'}1" ]; then
                    suite=NOT_RUN; reason=the-suite-skipped-its-tests
                    if [ "${'$'}docker_absent" = yes ]; then reason=no-container-engine; fi
                  else
                    verdict=1; suite=FAILED; reason=no-xml-report
                  fi
                elif [ "${'$'}docker_absent" = yes ]; then
                  suite=NOT_RUN; reason=no-container-engine
                else
                  verdict=1; suite=FAILED
                  if [ -z "${'$'}summary_line" ]; then reason=no-summary-in-log; fi
                fi
                echo containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-xml-valid=${'$'}xml_valid containers-suite="${'$'}suite" containers-reason="${'$'}reason"
                echo "${'$'}verdict" > "${'$'}workspace/junit-reports/containers/verdict"
            """.trimIndent()))
            if (reasonToSkip("containers") == null) {
                junitResults("junit-reports/containers/junit.xml", ".", failOnFailure = false)
                archiveArtifacts("junit-reports/containers/TEST-*.xml", allowEmptyArchive = true)
            }
            sh(stageOrSkip("containers", """
                set -eu
                verdict=${'$'}(cat "junit-reports/containers/verdict" 2>/dev/null || echo no-verdict)
                if [ "${'$'}verdict" = "no-verdict" ]; then
                  echo "the containers suite left no verdict: the stage broke before publication" >&2
                  exit 1
                fi
                if [ "${'$'}verdict" != "0" ]; then
                  echo "the suite of the containers failed: its real XML is published at junit-reports/containers/junit.xml" >&2
                  exit 1
                fi
                echo containers=ok
            """.trimIndent()))
        }
        stage("package") {
            sh(stageOrSkip("package", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" verify -Dtest="!MySqlIntegrationTests" -DfailIfNoTests=false
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom
                test -f target/site/jacoco/jacoco.xml
                test -f target/bom.json
                ls -l target/*.jar
            """.trimIndent()))
        }
        stage("coverage") {
            sh(stageOrSkip("coverage", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                report="${'$'}PETCLINIC_WORK_DIR/project/target/site/jacoco/jacoco.xml"
                line=${'$'}(grep -o '<counter type="LINE" missed="[0-9]*" covered="[0-9]*"/>' "${'$'}report" | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "the report of the coverage holds no line" >&2
                  exit 1
                fi
                missed=${'$'}(echo "${'$'}line" | sed -E 's/.*missed="([0-9]+)".*/\1/')
                covered=${'$'}(echo "${'$'}line" | sed -E 's/.*covered="([0-9]+)".*/\1/')
                total=${'$'}(( missed + covered ))
                if [ "${'$'}total" = "0" ]; then
                  echo "the report of the coverage holds no line" >&2
                  exit 1
                fi
                percent=${'$'}((( covered * 100 ) / total ))
                echo coverage=${'$'}percent threshold=${'$'}PETCLINIC_COVERAGE_MIN
                if [ "${'$'}percent" -lt "${'$'}PETCLINIC_COVERAGE_MIN" ]; then
                  echo "the coverage is under the floor the manifest declares" >&2
                  exit 1
                fi
            """.trimIndent()))
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                mkdir -p artifacts
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/site/jacoco/jacoco.xml" artifacts/jacoco.xml
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/bom.json" artifacts/bom.json
                for suite in unit integration containers; do
                  mkdir -p "artifacts/surefire-reports/${'$'}suite"
                  # A suite that wrote no XML (containers without an engine) copies
                  # nothing here instead of failing on the unmatched glob.
                  for report in "${'$'}PETCLINIC_WORK_DIR/reports/${'$'}suite/"*.xml; do
                    [ -f "${'$'}report" ] && cp "${'$'}report" "artifacts/surefire-reports/${'$'}suite/"
                  done
                done
                echo artifact-jacoco=${'$'}(sha256sum artifacts/jacoco.xml | cut -d' ' -f1)
                echo artifact-sbom=${'$'}(sha256sum artifacts/bom.json | cut -d' ' -f1)
            """.trimIndent()))
 // No `archiveArtifacts` here: the surefire XMLs the stage copies are published
        }
        stage("publish") {
            sh(stageOrSkip("publish", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                insecure=""
                if [ "${'$'}PETCLINIC_REGISTRY_INSECURE" = true ]; then insecure="--insecure"; fi
                image="${'$'}PETCLINIC_PUSH_REGISTRY/${'$'}PETCLINIC_IMAGE_REPOSITORY:${'$'}PETCLINIC_IMAGE_TAG"
                publish="${'$'}PETCLINIC_WORK_DIR/publish"
                rm -rf "${'$'}publish"
                mkdir -p "${'$'}publish/app"
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/"*.jar "${'$'}publish/app/app.jar"
                tar -cf "${'$'}publish/layer.tar" -C "${'$'}publish" app
                crane append ${'$'}insecure -b "${'$'}PETCLINIC_BASE_IMAGE" -f "${'$'}publish/layer.tar" -t "${'$'}image"
                echo published-digest=${'$'}(crane digest ${'$'}insecure "${'$'}image")
            """.trimIndent()))
        }
        stage("manifests") {
            sh(stageOrSkip("manifests", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                insecure=""
                if [ "${'$'}PETCLINIC_REGISTRY_INSECURE" = true ]; then insecure="--insecure"; fi
                DIGEST=${'$'}(crane digest ${'$'}insecure "${'$'}PETCLINIC_PUSH_REGISTRY/${'$'}PETCLINIC_IMAGE_REPOSITORY:${'$'}PETCLINIC_IMAGE_TAG")
                cat > "${'$'}PETCLINIC_WORK_DIR/deployment.json" <<MANIFEST
                {
                  "apiVersion": "apps/v1",
                  "kind": "Deployment",
                  "metadata": {
                    "name": "${'$'}PETCLINIC_STAGING_SERVICE",
                    "namespace": "${'$'}PETCLINIC_STAGING_NAMESPACE"
                  },
                  "spec": {
                    "replicas": 1,
                    "selector": { "matchLabels": { "app": "${'$'}PETCLINIC_STAGING_SERVICE" } },
                    "template": {
                      "metadata": { "labels": { "app": "${'$'}PETCLINIC_STAGING_SERVICE" } },
                      "spec": {
                        "automountServiceAccountToken": false,
                        "securityContext": {
                          "runAsNonRoot": true,
                          "runAsUser": 10001,
                          "runAsGroup": 10001,
                          "seccompProfile": { "type": "RuntimeDefault" }
                        },
                        "containers": [
                          {
                            "name": "${'$'}PETCLINIC_STAGING_SERVICE",
                            "image": "${'$'}PETCLINIC_PULL_REGISTRY/${'$'}PETCLINIC_IMAGE_REPOSITORY@${'$'}DIGEST",
                            "command": ["/opt/java/openjdk/bin/java", "-XX:MaxRAMPercentage=60.0", "-jar", "/app/app.jar"],
                            "ports": [ { "containerPort": ${'$'}PETCLINIC_APP_PORT } ],
                            "resources": {
                              "requests": { "memory": "384Mi" },
                              "limits": { "memory": "768Mi" }
                            },
                            "securityContext": {
                              "allowPrivilegeEscalation": false,
                              "readOnlyRootFilesystem": true,
                              "capabilities": { "drop": ["ALL"] }
                            },
                            "volumeMounts": [ { "name": "tmp", "mountPath": "/tmp" } ]
                          }
                        ],
                        "volumes": [ { "name": "tmp", "emptyDir": {} } ]
                      }
                    }
                  }
                }
                MANIFEST
                cat > "${'$'}PETCLINIC_WORK_DIR/service.json" <<MANIFEST
                {
                  "apiVersion": "v1",
                  "kind": "Service",
                  "metadata": {
                    "name": "${'$'}PETCLINIC_STAGING_SERVICE",
                    "namespace": "${'$'}PETCLINIC_STAGING_NAMESPACE"
                  },
                  "spec": {
                    "selector": { "app": "${'$'}PETCLINIC_STAGING_SERVICE" },
                    "ports": [ { "port": ${'$'}PETCLINIC_APP_PORT, "targetPort": ${'$'}PETCLINIC_APP_PORT } ]
                  }
                }
                MANIFEST
                echo manifests=written digest=${'$'}DIGEST
            """.trimIndent()))
        }
        stage("deliver") {
            val reason = reasonToSkip("deliver")
            if (reason != null) {
                sh("echo deliver=NOT_RUN reason=$reason")
            } else {
                withCredentials(dev.rubentxu.pipeline.v2.dsl.StepSpec.CredentialsBinding.file("petclinic-staging-kubeconfig", "E2E_KUBECONFIG")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        export KUBECONFIG="${'$'}E2E_KUBECONFIG"
                        kubectl apply -f "${'$'}PETCLINIC_WORK_DIR/deployment.json" -f "${'$'}PETCLINIC_WORK_DIR/service.json"
                        kubectl rollout status deployment/"${'$'}PETCLINIC_STAGING_SERVICE" --timeout=300s
                        echo ran-image=${'$'}(kubectl get pod -l app="${'$'}PETCLINIC_STAGING_SERVICE" -o jsonpath='{.items[0].status.containerStatuses[0].imageID}')
                    """.trimIndent())
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        base="http://${'$'}PETCLINIC_STAGING_SERVICE.${'$'}PETCLINIC_STAGING_NAMESPACE.svc.cluster.local:${'$'}PETCLINIC_APP_PORT"
                        health=${'$'}(wget -qO- "${'$'}base/actuator/health")
                        echo health=${'$'}health
                        case "${'$'}health" in *'"UP"'*) ;; *) echo "the application is not healthy" >&2; exit 1 ;; esac
                        vets=${'$'}(wget -qO- "${'$'}base/vets")
                        echo vets=${'$'}vets
                        case "${'$'}vets" in *Carter*) ;; *) echo "the vets endpoint answered without the seeded data" >&2; exit 1 ;; esac
                    """.trimIndent())
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        export KUBECONFIG="${'$'}E2E_KUBECONFIG"
                        kubectl delete deployment "${'$'}PETCLINIC_STAGING_SERVICE" --ignore-not-found --wait=true
                        kubectl delete service "${'$'}PETCLINIC_STAGING_SERVICE" --ignore-not-found
                    """.trimIndent())
                }
            }
        }
    }

    post {
        always {
 // The object-lane publication of the real JUnit reports. The step is
            publishJUnitReports("junit-reports/*/junit.xml", required = false)
        }
    }
}
