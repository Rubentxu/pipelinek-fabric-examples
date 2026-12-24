// The canonical TypeScript reference pipeline.

import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement
import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    // The parameters the pipeline declares it accepts: the name, the type and the closed set.
    parameters {
        choice("TS_PROFILE", listOf("quick", "developer", "real-ci"), required = false)
        string("TS_COVERAGE_MIN", required = false) { range(0, 100) }
        string("TS_WORK_DIR", required = false)
        boolean("TS_PUBLISH", required = false)
        boolean("TS_REGISTRY_INSECURE", required = false)
        string("TS_PUSH_REGISTRY", required = false)
        string("TS_PULL_REGISTRY", required = false)
        string("TS_IMAGE_REPOSITORY", required = false)
        string("TS_IMAGE_TAG", required = false)
        string("TS_BASE_IMAGE", required = false)
        string("TS_STAGING_NAMESPACE", required = false)
    }

    // The variables the shell stages read. They are written to `env.sh` by the first stage.
    val exportedVariables = listOf(
        "TS_PROFILE",
        "TS_WORK_DIR",
        "TS_SOURCE_URL",
        "TS_SOURCE_COMMIT",
        "TS_COVERAGE_MIN",
        "TS_PUBLISH",
        "TS_PUSH_REGISTRY",
        "TS_PULL_REGISTRY",
        "TS_REGISTRY_INSECURE",
        "TS_IMAGE_REPOSITORY",
        "TS_IMAGE_TAG",
        "TS_BASE_IMAGE",
        "TS_STAGING_NAMESPACE",
        "TS_STAGING_SERVICE",
        "TS_APP_PORT",
    )

    // The stages each profile runs. The names of the profiles are the laboratory's three, and no others.
    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "quality", "build", "unit"),
        "developer" to setOf("prepare", "quality", "build", "unit", "e2e", "coverage"),
        "real-ci" to setOf(
            "prepare", "quality", "build", "unit", "e2e", "coverage", "containers", "package",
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

    val activeProfile: String = parameterText(paramValue("TS_PROFILE"), env("TS_PROFILE")) ?: ""
    val publicationEnabled: Boolean = activeProfile == "real-ci" &&
        parameterText(paramValue("TS_PUBLISH"), env("TS_PUBLISH")) == "true"
    val workDir: String = parameterText(paramValue("TS_WORK_DIR"), env("TS_WORK_DIR")) ?: ""

    // Every toolchain arrives by identity from the Fabric tools catalogue on the universal base worker.
    val nodeTool = ToolRequirement("node", "22.23.5")
    val craneTool = ToolRequirement("crane", "0.22.1")
    val kubectlTool = ToolRequirement("kubectl", "1.34.0")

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
            // Export lines are interpolated after trimming, so trimIndent cannot reindent them.
            val envFile = exportLines() + "\n" + """
                case "${'$'}TS_WORK_DIR" in
                  ''|/*) ;;
                  *) TS_WORK_DIR="${'$'}PWD/${'$'}TS_WORK_DIR"; export TS_WORK_DIR ;;
                esac
                export HOME="${'$'}TS_WORK_DIR/home"
                export npm_config_cache="${'$'}TS_WORK_DIR/home/.npm"
            """.trimIndent()
            withTools(nodeTool) {
                sh("""
                    set -eu
                    mkdir -p ${shellQuoted(workDir)}
                    cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
                """.trimIndent() + "\n" + envFile + "\nEXPORTS\n" + """
                    . ${shellQuoted("$workDir/env.sh")}
                    case "${'$'}TS_PROFILE" in
                      quick|developer|real-ci) ;;
                      *) echo "refused: the profile '${'$'}TS_PROFILE' is not one of quick, developer, real-ci" >&2; exit 2 ;;
                    esac
                    case "${'$'}TS_COVERAGE_MIN" in
                      ''|*[!0-9]*) echo "refused: TS_COVERAGE_MIN must be a whole percent" >&2; exit 2 ;;
                    esac
                    case "${'$'}TS_PUBLISH" in
                      true|false) ;;
                      *) echo "refused: TS_PUBLISH must be true or false" >&2; exit 2 ;;
                    esac
                    if [ "${'$'}TS_PUBLISH" = true ] && [ "${'$'}TS_PROFILE" = real-ci ]; then
                      missing=""
                      [ -n "${'$'}TS_PUSH_REGISTRY" ] || missing="${'$'}missing TS_PUSH_REGISTRY"
                      [ -n "${'$'}TS_PULL_REGISTRY" ] || missing="${'$'}missing TS_PULL_REGISTRY"
                      [ -n "${'$'}TS_IMAGE_TAG" ] || missing="${'$'}missing TS_IMAGE_TAG"
                      [ -n "${'$'}TS_BASE_IMAGE" ] || missing="${'$'}missing TS_BASE_IMAGE"
                      [ -n "${'$'}TS_STAGING_NAMESPACE" ] || missing="${'$'}missing TS_STAGING_NAMESPACE"
                      if [ -n "${'$'}missing" ]; then
                        echo "refused: publication is enabled and the run does not declare:${'$'}missing" >&2
                        exit 2
                      fi
                    fi
                    mkdir -p "${'$'}TS_WORK_DIR/home"
                    cd "${'$'}TS_WORK_DIR"
                    rm -rf project
                    git clone --quiet "${'$'}TS_SOURCE_URL" project
                    cd project
                    git -c advice.detachedHead=false checkout --quiet "${'$'}TS_SOURCE_COMMIT"
                    if [ "${'$'}(git rev-parse HEAD)" != "${'$'}TS_SOURCE_COMMIT" ]; then
                      echo "the checkout holds ${'$'}(git rev-parse HEAD), not the commit the manifest names" >&2
                      exit 1
                    fi
                    echo source-commit=${'$'}(git rev-parse HEAD)
                    test -f package-lock.json
                    if ! npm ci --no-audit --no-fund > "${'$'}TS_WORK_DIR/install.log" 2>&1; then
                      tail -40 "${'$'}TS_WORK_DIR/install.log"
                      exit 1
                    fi
                    echo install=ok
                    echo node-version=${'$'}(node --version)
                    echo profile=${'$'}TS_PROFILE publication=${'$'}TS_PUBLISH
                """.trimIndent())
            }
        }
        stage("quality") {
            val reason = reasonToSkip("quality")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}TS_WORK_DIR/project"
                        if ! npm run lint > "${'$'}TS_WORK_DIR/quality.log" 2>&1; then
                          tail -40 "${'$'}TS_WORK_DIR/quality.log"
                          exit 1
                        fi
                        echo quality=ok
                    """.trimIndent())
                }
            } else {
                sh("echo quality=NOT_RUN reason=$reason")
            }
        }
        stage("build") {
            val reason = reasonToSkip("build")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}TS_WORK_DIR/project"
                        if ! npm run build > "${'$'}TS_WORK_DIR/build.log" 2>&1; then
                          tail -40 "${'$'}TS_WORK_DIR/build.log"
                          exit 1
                        fi
                        if [ ! -f dist/main.js ]; then
                          echo "the build wrote no dist/main.js: the artifact of the image does not exist" >&2
                          exit 1
                        fi
                        echo build=dist/main.js
                    """.trimIndent())
                }
            } else {
                sh("echo build=NOT_RUN reason=$reason")
            }
        }
        stage("unit") {
            val reason = reasonToSkip("unit")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        workspace="${'$'}PWD"
                        cd "${'$'}TS_WORK_DIR/project"
                        mkdir -p "${'$'}TS_WORK_DIR/reports/unit" "${'$'}workspace/junit-reports/unit"
                        # (1) The suite runs; a failing vitest still writes its junit reporter file.
                        suite_status=0
                        npm run test -- --reporter=default --reporter=junit --outputFile.junit="${'$'}TS_WORK_DIR/reports/unit/junit.xml" > "${'$'}TS_WORK_DIR/unit.log" 2>&1 || suite_status=${'$'}?
                        # (2) The real XML is staged before the verdict: publication first, result after.
                        if [ -f "${'$'}TS_WORK_DIR/reports/unit/junit.xml" ]; then
                          cp "${'$'}TS_WORK_DIR/reports/unit/junit.xml" "${'$'}workspace/junit-reports/unit/junit.xml"
                          echo junit-report=junit-reports/unit/junit.xml
                        fi
                        # (3) The verdict is the suite exit code, kept in a marker for the last step.
                        if [ "${'$'}suite_status" != "0" ]; then
                          tail -40 "${'$'}TS_WORK_DIR/unit.log"
                        fi
                        echo "${'$'}suite_status" > "${'$'}workspace/junit-reports/unit/verdict"
                    """.trimIndent())
                }
                junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
                sh("""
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
                """.trimIndent())
            } else {
                sh("echo unit=NOT_RUN reason=$reason")
            }
        }
        stage("e2e") {
            val reason = reasonToSkip("e2e")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        workspace="${'$'}PWD"
                        cd "${'$'}TS_WORK_DIR/project"
                        mkdir -p "${'$'}TS_WORK_DIR/reports/e2e" "${'$'}workspace/junit-reports/e2e"
                        suite_status=0
                        npm run test:e2e -- --reporter=default --reporter=junit --outputFile.junit="${'$'}TS_WORK_DIR/reports/e2e/junit.xml" > "${'$'}TS_WORK_DIR/e2e.log" 2>&1 || suite_status=${'$'}?
                        if [ -f "${'$'}TS_WORK_DIR/reports/e2e/junit.xml" ]; then
                          cp "${'$'}TS_WORK_DIR/reports/e2e/junit.xml" "${'$'}workspace/junit-reports/e2e/junit.xml"
                          echo junit-report=junit-reports/e2e/junit.xml
                        fi
                        if [ "${'$'}suite_status" != "0" ]; then
                          tail -40 "${'$'}TS_WORK_DIR/e2e.log"
                        fi
                        echo "${'$'}suite_status" > "${'$'}workspace/junit-reports/e2e/verdict"
                    """.trimIndent())
                }
                junitResults("junit-reports/e2e/junit.xml", ".", failOnFailure = false)
                sh("""
                    set -eu
                    verdict=${'$'}(cat "junit-reports/e2e/verdict" 2>/dev/null || echo no-verdict)
                    if [ "${'$'}verdict" = "no-verdict" ]; then
                      echo "the e2e suite left no verdict: the stage broke before publication" >&2
                      exit 1
                    fi
                    if [ "${'$'}verdict" != "0" ]; then
                      echo "the suite of e2e failed: its real XML is published at junit-reports/e2e/junit.xml" >&2
                      exit 1
                    fi
                    echo e2e=ok
                """.trimIndent())
            } else {
                sh("echo e2e=NOT_RUN reason=$reason")
            }
        }
        stage("coverage") {
            val reason = reasonToSkip("coverage")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}TS_WORK_DIR/project"
                        if ! npm run test:cov -- --coverage.reporter=lcov --coverage.reporter=text > "${'$'}TS_WORK_DIR/coverage-run.log" 2>&1; then
                          tail -40 "${'$'}TS_WORK_DIR/coverage-run.log"
                          exit 1
                        fi
                        lcov="${'$'}TS_WORK_DIR/project/coverage/lcov.info"
                        if [ ! -f "${'$'}lcov" ]; then
                          echo "the run of the coverage wrote no lcov report" >&2
                          exit 1
                        fi
                        counts=${'$'}(awk -F: '/^LF:/{found+=${'$'}2} /^LH:/{hit+=${'$'}2} END{if (found==0) {exit 1} print hit, found}' "${'$'}lcov")
                        if [ -z "${'$'}counts" ]; then
                          echo "the report of the coverage holds no line" >&2
                          exit 1
                        fi
                        set -- ${'$'}counts
                        percent=${'$'}(( ${'$'}1 * 100 / ${'$'}2 ))
                        echo coverage=${'$'}percent threshold=${'$'}TS_COVERAGE_MIN
                        if [ "${'$'}percent" -lt "${'$'}TS_COVERAGE_MIN" ]; then
                          echo "the coverage is under the floor the manifest declares" >&2
                          exit 1
                        fi
                    """.trimIndent())
                }
            } else {
                sh("echo coverage=NOT_RUN reason=$reason")
            }
        }
        stage("containers") {
            sh(stageOrSkip("containers", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                engine=""
                if command -v docker >/dev/null 2>&1; then
                  engine=docker
                elif command -v podman >/dev/null 2>&1; then
                  engine=podman
                fi
                if [ -z "${'$'}engine" ]; then
                  echo containers-suite=NOT_RUN reason=no-container-engine
                else
                  cd "${'$'}TS_WORK_DIR/project"
                  context="${'$'}TS_WORK_DIR/container-context"
                  rm -rf "${'$'}context"
                  mkdir -p "${'$'}context"
                  cp package.json package-lock.json "${'$'}context/"
                  cp -R dist "${'$'}context/dist"
                  cat > "${'$'}context/Containerfile" <<CONTAINER
                FROM ${'$'}{TS_BASE_IMAGE:-node:24-slim}
                WORKDIR /app
                COPY package.json package-lock.json ./
                RUN npm ci --omit=dev --no-audit --no-fund
                COPY dist ./dist
                ENV PORT=${'$'}{TS_APP_PORT:-3000}
                EXPOSE ${'$'}{TS_APP_PORT:-3000}
                USER node
                CMD ["node", "dist/main"]
                CONTAINER
                  image=${'$'}("${'$'}engine" build -q -f "${'$'}context/Containerfile" "${'$'}context")
                  cid=${'$'}("${'$'}engine" run -d -P "${'$'}image")
                  port=${'$'}("${'$'}engine" port "${'$'}cid" ${'$'}{TS_APP_PORT:-3000}/tcp | head -1 | sed -E 's/.*:([0-9]+)${'$'}/\1/')
                  waited=0
                  until wget -qO- "http://127.0.0.1:${'$'}port/" > "${'$'}TS_WORK_DIR/containers.response" 2>/dev/null; do
                    waited=${'$'}(( waited + 1 ))
                    if [ "${'$'}waited" -ge 30 ]; then break; fi
                    sleep 1
                  done
                  "${'$'}engine" rm -f "${'$'}cid" > /dev/null
                  case "${'$'}(cat "${'$'}TS_WORK_DIR/containers.response")" in
                    *"Hello World!"*) echo containers-suite=RAN ;;
                    *) echo "the container answered without the greeting of the application" >&2; exit 1 ;;
                  esac
                fi
            """.trimIndent()))
        }
        stage("package") {
            val reason = reasonToSkip("package")
            if (reason == null) {
                withTools(nodeTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}TS_WORK_DIR/project"
                        bundle="${'$'}TS_WORK_DIR/bundle"
                        rm -rf "${'$'}bundle"
                        mkdir -p "${'$'}bundle/app"
                        cp package.json package-lock.json "${'$'}bundle/app/"
                        cp -R dist "${'$'}bundle/app/dist"
                        if ! (cd "${'$'}bundle/app" && npm ci --omit=dev --no-audit --no-fund > "${'$'}TS_WORK_DIR/package.log" 2>&1); then
                          tail -40 "${'$'}TS_WORK_DIR/package.log"
                          exit 1
                        fi
                        tar -cf "${'$'}TS_WORK_DIR/app.tar" -C "${'$'}bundle" app
                        echo package-app=${'$'}(sha256sum "${'$'}TS_WORK_DIR/app.tar" | cut -d' ' -f1)
                    """.trimIndent())
                }
            } else {
                sh("echo package=NOT_RUN reason=$reason")
            }
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                mkdir -p artifacts
                cp "${'$'}TS_WORK_DIR/project/coverage/lcov.info" artifacts/lcov.info
                # The lockfile is the provenance of the dependencies: it says what npm ci installed.
                cp "${'$'}TS_WORK_DIR/project/package-lock.json" artifacts/package-lock.json
                for suite in unit e2e; do
                  mkdir -p "artifacts/vitest-reports/${'$'}suite"
                  cp "${'$'}TS_WORK_DIR/reports/${'$'}suite/"*.xml "artifacts/vitest-reports/${'$'}suite/"
                done
                echo artifact-lcov=${'$'}(sha256sum artifacts/lcov.info | cut -d' ' -f1)
                echo artifact-lockfile=${'$'}(sha256sum artifacts/package-lock.json | cut -d' ' -f1)
            """.trimIndent()))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("publish") {
            val reason = reasonToSkip("publish")
            if (reason == null) {
                withTools(craneTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        insecure=""
                        if [ "${'$'}TS_REGISTRY_INSECURE" = true ]; then insecure="--insecure"; fi
                        image="${'$'}TS_PUSH_REGISTRY/${'$'}TS_IMAGE_REPOSITORY:${'$'}TS_IMAGE_TAG"
                        crane append ${'$'}insecure -b "${'$'}TS_BASE_IMAGE" -f "${'$'}TS_WORK_DIR/app.tar" -t "${'$'}image"
                        echo published-digest=${'$'}(crane digest ${'$'}insecure "${'$'}image")
                    """.trimIndent())
                }
            } else {
                sh("echo publish=NOT_RUN reason=$reason")
            }
        }
        stage("manifests") {
            val reason = reasonToSkip("manifests")
            if (reason == null) {
                withTools(craneTool) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        insecure=""
                        if [ "${'$'}TS_REGISTRY_INSECURE" = true ]; then insecure="--insecure"; fi
                        DIGEST=${'$'}(crane digest ${'$'}insecure "${'$'}TS_PUSH_REGISTRY/${'$'}TS_IMAGE_REPOSITORY:${'$'}TS_IMAGE_TAG")
                        cat > "${'$'}TS_WORK_DIR/deployment.json" <<MANIFEST
                        {
                          "apiVersion": "apps/v1",
                          "kind": "Deployment",
                          "metadata": {
                            "name": "${'$'}TS_STAGING_SERVICE",
                            "namespace": "${'$'}TS_STAGING_NAMESPACE"
                          },
                          "spec": {
                            "replicas": 1,
                            "selector": { "matchLabels": { "app": "${'$'}TS_STAGING_SERVICE" } },
                            "template": {
                              "metadata": { "labels": { "app": "${'$'}TS_STAGING_SERVICE" } },
                              "spec": {
                                "automountServiceAccountToken": false,
                                "securityContext": {
                                  "runAsNonRoot": true,
                                  "runAsUser": 1000,
                                  "runAsGroup": 1000,
                                  "seccompProfile": { "type": "RuntimeDefault" }
                                },
                                "containers": [
                                  {
                                    "name": "${'$'}TS_STAGING_SERVICE",
                                    "image": "${'$'}TS_PULL_REGISTRY/${'$'}TS_IMAGE_REPOSITORY@${'$'}DIGEST",
                                    "command": ["/usr/local/bin/node", "dist/main"],
                                    "workingDir": "/app",
                                    "ports": [ { "containerPort": ${'$'}TS_APP_PORT } ],
                                    "env": [ { "name": "PORT", "value": "${'$'}TS_APP_PORT" } ],
                                    "resources": {
                                      "requests": { "memory": "128Mi" },
                                      "limits": { "memory": "256Mi" }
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
                        cat > "${'$'}TS_WORK_DIR/service.json" <<MANIFEST
                        {
                          "apiVersion": "v1",
                          "kind": "Service",
                          "metadata": {
                            "name": "${'$'}TS_STAGING_SERVICE",
                            "namespace": "${'$'}TS_STAGING_NAMESPACE"
                          },
                          "spec": {
                            "selector": { "app": "${'$'}TS_STAGING_SERVICE" },
                            "ports": [ { "port": ${'$'}TS_APP_PORT, "targetPort": ${'$'}TS_APP_PORT } ]
                          }
                        }
                        MANIFEST
                        echo manifests=written digest=${'$'}DIGEST
                    """.trimIndent())
                }
            } else {
                sh("echo manifests=NOT_RUN reason=$reason")
            }
        }
        stage("deliver") {
            val reason = reasonToSkip("deliver")
            if (reason != null) {
                sh("echo deliver=NOT_RUN reason=$reason")
            } else {
                withTools(kubectlTool) {
                    withCredentials(dev.rubentxu.pipeline.v2.dsl.StepSpec.CredentialsBinding.file("typescript-staging-kubeconfig", "E2E_KUBECONFIG")) {
                        sh("""
                            set -eu
                            . ${shellQuoted("$workDir/env.sh")}
                            export KUBECONFIG="${'$'}E2E_KUBECONFIG"
                            kubectl apply -f "${'$'}TS_WORK_DIR/deployment.json" -f "${'$'}TS_WORK_DIR/service.json"
                            kubectl rollout status deployment/"${'$'}TS_STAGING_SERVICE" --timeout=300s
                            echo ran-image=${'$'}(kubectl get pod -l app="${'$'}TS_STAGING_SERVICE" -o jsonpath='{.items[0].status.containerStatuses[0].imageID}')
                        """.trimIndent())
                        sh("""
                            set -eu
                            . ${shellQuoted("$workDir/env.sh")}
                            base="http://${'$'}TS_STAGING_SERVICE.${'$'}TS_STAGING_NAMESPACE.svc.cluster.local:${'$'}TS_APP_PORT"
                            greeting=${'$'}(wget -qO- "${'$'}base/")
                            echo greeting=${'$'}greeting
                            case "${'$'}greeting" in *"Hello World!"*) ;; *) echo "the application answered without its greeting" >&2; exit 1 ;; esac
                        """.trimIndent())
                        sh("""
                            set -eu
                            . ${shellQuoted("$workDir/env.sh")}
                            export KUBECONFIG="${'$'}E2E_KUBECONFIG"
                            kubectl delete deployment "${'$'}TS_STAGING_SERVICE" --ignore-not-found --wait=true
                            kubectl delete service "${'$'}TS_STAGING_SERVICE" --ignore-not-found
                        """.trimIndent())
                    }
                }
            }
        }
    }

    post {
        always {
            // The object-lane publication of the real JUnit reports.
            publishJUnitReports("junit-reports/*/junit.xml", required = false)
        }
    }
}
