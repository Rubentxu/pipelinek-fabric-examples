// The canonical PetClinic Maven pipeline.

import dev.rubentxu.pipeline.v2.dsl.verifyCoverage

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
    val coverageMin: Int = parameterText(paramValue("PETCLINIC_COVERAGE_MIN"), env("PETCLINIC_COVERAGE_MIN"))?.toIntOrNull() ?: -1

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

    // Decides a required suite after the native JUnit publication has captured and judged its XML.
    fun requiredVerdictScript(suite: String): String = """
        set -eu
        . ${shellQuoted("$workDir/env.sh")}
        verdict_file="${'$'}PETCLINIC_WORK_DIR/verdicts/$suite.status"
        if [ ! -f "${'$'}verdict_file" ]; then
          echo "$suite-verdict=FAILED reason=missing-maven-status" >&2
          exit 1
        fi
        suite_status=""
        xml_present=""
        extra=""
        read -r suite_status xml_present extra < "${'$'}verdict_file" || true
        case "${'$'}suite_status" in
          ''|*[!0-9]*)
            echo "$suite-verdict=FAILED reason=invalid-verdict-state $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
            exit 1
            ;;
        esac
        if [ -n "${'$'}extra" ] || { [ "${'$'}xml_present" != "yes" ] && [ "${'$'}xml_present" != "no" ]; }; then
          echo "$suite-verdict=FAILED reason=invalid-verdict-state $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "yes" ] && [ "${'$'}suite_status" != "0" ]; then
          echo "$suite-verdict=FAILED reason=maven-exit-contradicts-xml $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}suite_status" != "0" ]; then
          echo "Maven failed. See the preceding output." >&2
          echo "$suite-verdict=FAILED reason=maven-failed-without-xml $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ]; then
          echo "$suite-verdict=FAILED reason=no-xml-report $suite-maven-status=${'$'}suite_status $suite-xml=${'$'}xml_present" >&2
          exit 1
        fi
        echo "$suite-verdict=JUDGED_BY_XML reason=none $suite-maven-status=0 $suite-xml=yes"
    """.trimIndent()

    // Decides containers after the optional native publication so present XML is judged before any NOT_RUN.
    fun containersVerdictScript(): String = """
        set -eu
        . ${shellQuoted("$workDir/env.sh")}
        verdict_file="${'$'}PETCLINIC_WORK_DIR/verdicts/containers.status"
        if [ ! -f "${'$'}verdict_file" ]; then
          echo "containers-verdict=FAILED reason=missing-verdict-state" >&2
          exit 1
        fi
        status=""
        xml_present=""
        containers_engine=""
        extra=""
        read -r status xml_present containers_engine extra < "${'$'}verdict_file" || true
        case "${'$'}status" in
          ''|*[!0-9]*)
            echo "containers-verdict=FAILED reason=invalid-verdict-state containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
            exit 1
            ;;
        esac
        if [ -n "${'$'}extra" ] || { [ "${'$'}xml_present" != "yes" ] && [ "${'$'}xml_present" != "no" ]; } || { [ "${'$'}containers_engine" != "present" ] && [ "${'$'}containers_engine" != "absent" ]; }; then
          echo "containers-verdict=FAILED reason=invalid-verdict-state containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "yes" ] && [ "${'$'}status" != "0" ]; then
          echo "containers-verdict=FAILED reason=maven-exit-contradicts-xml containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}status" != "0" ]; then
          echo "Maven failed. See the preceding output." >&2
          echo "containers-verdict=FAILED reason=maven-failed-without-xml containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}containers_engine" = "present" ]; then
          echo "the containers suite wrote no surefire XML" >&2
          echo "containers-verdict=FAILED reason=no-xml-report containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine" >&2
          exit 1
        fi
        if [ "${'$'}xml_present" = "no" ] && [ "${'$'}containers_engine" = "absent" ] && [ "${'$'}status" = "0" ]; then
          echo "containers=NOT_RUN reason=no-container-engine"
          echo "containers-verdict=NOT_RUN reason=no-container-engine containers-maven-status=0 containers-xml=no containers-engine=absent"
        else
          echo "containers-verdict=JUDGED_BY_XML reason=none containers-maven-status=0 containers-xml=yes containers-engine=${'$'}containers_engine"
        fi
    """.trimIndent()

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
                # TEST-*.xml would be published below as this suite's (the 1, 3, 4
                # reports for 1, 2, 1 tests). Move whatever an earlier suite or
                # attempt left there — never delete it: it stays under
                # stale-reports/ for inspection.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/unit"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                # (1) Run the suite directly and record its status and XML presence for the
                # combined verdict step after the native JUnit publication renders its verdict.
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/verdicts"
                rm -f "${'$'}PETCLINIC_WORK_DIR/verdicts/unit.status"
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="!*IntegrationTests" -DfailIfNoTests=false || suite_status=${'$'}?
                xml_present=no
                for report in target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then xml_present=yes; fi
                done
                printf '%s %s\n' "${'$'}suite_status" "${'$'}xml_present" > "${'$'}PETCLINIC_WORK_DIR/verdicts/unit.status"
                echo unit-maven-status=${'$'}suite_status unit-xml=${'$'}xml_present
                # (2) The JaCoCo HTML is rendered from the execution data the test JVM left, so a
                # red suite still has its coverage report. The native publication stays the judge:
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
            """.trimIndent()))
            if (reasonToSkip("unit") == null) {
                // Publish HTML first, then judge XML natively, then enforce the saved Maven exit status.
                publishHTML("JaCoCo unit", "jacoco-html/unit", "**", allowMissing = true)
                publishJUnitReports("$workDir/project/target/surefire-reports/TEST-*.xml", failOnFailure = true)
                sh(requiredVerdictScript("unit"))
            }
        }
        stage("integration") {
            sh(stageOrSkip("integration", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                workspace="${'$'}PWD"
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                # (0) Isolate this attempt before Maven runs, as in the unit suite:
                # move the previous suite's surefire reports aside — never delete
                # them — so only this run's XML can be published here.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/integration"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                # Run the suite directly and record its status and XML presence for the
                # combined verdict step after the native JUnit publication renders its verdict.
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/verdicts"
                rm -f "${'$'}PETCLINIC_WORK_DIR/verdicts/integration.status"
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="PetClinicIntegrationTests,CrashControllerIntegrationTests" -DfailIfNoTests=false || suite_status=${'$'}?
                xml_present=no
                for report in target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then xml_present=yes; fi
                done
                printf '%s %s\n' "${'$'}suite_status" "${'$'}xml_present" > "${'$'}PETCLINIC_WORK_DIR/verdicts/integration.status"
                echo integration-maven-status=${'$'}suite_status integration-xml=${'$'}xml_present
            """.trimIndent()))
            if (reasonToSkip("integration") == null) {
                publishJUnitReports("$workDir/project/target/surefire-reports/TEST-*.xml", failOnFailure = true)
                sh(requiredVerdictScript("integration"))
            }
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
                # engine) can be published here.
                stale_reports="${'$'}PETCLINIC_WORK_DIR/stale-reports/containers"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                mkdir -p "${'$'}PETCLINIC_WORK_DIR/verdicts"
                rm -f "${'$'}PETCLINIC_WORK_DIR/verdicts/containers.status"
                containers_engine=absent
                if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then containers_engine=present; fi
                if [ -n "${'$'}{DOCKER_HOST:-}" ]; then containers_engine=present; fi
                for socket in /var/run/docker.sock /run/docker.sock /run/podman/podman.sock; do
                  if [ -S "${'$'}socket" ]; then containers_engine=present; fi
                done
                echo containers-engine=${'$'}containers_engine
                status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" test -Dtest="MySqlIntegrationTests" -DfailIfNoTests=false || status=${'$'}?
                # Record facts only; never fail or declare NOT_RUN before the native
                # publication captures and judges any TEST-*.xml this attempt wrote.
                xml_present=no
                for report in target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then xml_present=yes; fi
                done
                printf '%s %s %s\n' "${'$'}status" "${'$'}xml_present" "${'$'}containers_engine" > "${'$'}PETCLINIC_WORK_DIR/verdicts/containers.status"
                echo containers-maven-status=${'$'}status containers-xml=${'$'}xml_present containers-engine=${'$'}containers_engine
            """.trimIndent()))
            if (reasonToSkip("containers") == null) {
                publishJUnitReports("$workDir/project/target/surefire-reports/TEST-*.xml", required = false, failOnFailure = true)
                sh(containersVerdictScript())
            }
        }
        stage("package") {
            sh(stageOrSkip("package", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}PETCLINIC_WORK_DIR/project"
                # No second test pass: the suites already ran above; the report bound to prepare-package renders from their jacoco.exec.
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}PETCLINIC_WORK_DIR/m2" package -DskipTests -DfailIfNoTests=false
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
                # verifyCoverage only reads a workspace-relative path, and the work
                # directory may be absolute or outside the workspace, so the report
                # package rendered is copied here byte-for-byte to judge that copy.
                mkdir -p coverage-report
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/site/jacoco/jacoco.xml" coverage-report/jacoco.xml
                echo coverage-report=coverage-report/jacoco.xml
            """.trimIndent()))
            if (reasonToSkip("coverage") == null) {
                verifyCoverage(report = "coverage-report/jacoco.xml", minPercent = coverageMin)
            }
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                mkdir -p artifacts
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/site/jacoco/jacoco.xml" artifacts/jacoco.xml
                cp "${'$'}PETCLINIC_WORK_DIR/project/target/bom.json" artifacts/bom.json
                echo artifact-jacoco=${'$'}(sha256sum artifacts/jacoco.xml | cut -d' ' -f1)
                echo artifact-sbom=${'$'}(sha256sum artifacts/bom.json | cut -d' ' -f1)
            """.trimIndent()))
 // Surefire XMLs are published per suite; this stage copies only jacoco.xml and bom.json.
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

}
