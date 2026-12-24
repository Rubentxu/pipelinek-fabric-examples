// The polyglot slice: two Online Boutique services, Go and C#, on the one base worker.

import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement

pipeline {
    // The parameters the pipeline declares it accepts: the name, the type and the closed set.
    parameters {
        choice("BOUTIQUE_PROFILE", listOf("quick", "developer", "real-ci"), required = false)
        string("BOUTIQUE_WORK_DIR", required = false)
        boolean("BOUTIQUE_PUBLISH", required = false)
        string("BOUTIQUE_PUSH_REGISTRY", required = false)
        string("BOUTIQUE_PULL_REGISTRY", required = false)
        string("BOUTIQUE_IMAGE_TAG", required = false)
        string("BOUTIQUE_STAGING_NAMESPACE", required = false)
        string("BOUTIQUE_APPROVAL_SECONDS", required = false)
    }

    // The variables the shell stages read. They are written to `env.sh` by the first stage.
    val exportedVariables = listOf(
        "BOUTIQUE_PROFILE",
        "BOUTIQUE_WORK_DIR",
        "BOUTIQUE_SOURCE_URL",
        "BOUTIQUE_SOURCE_COMMIT",
        "BOUTIQUE_PUBLISH",
        "BOUTIQUE_PUSH_REGISTRY",
        "BOUTIQUE_PULL_REGISTRY",
        "BOUTIQUE_IMAGE_TAG",
        "BOUTIQUE_STAGING_NAMESPACE",
    )

    // The stages each profile runs. The names of the profiles are the laboratory's three, and no others.
    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "go-quality", "go-unit", "dotnet-quality", "dotnet-unit"),
        "developer" to setOf(
            "prepare", "go-quality", "go-unit", "dotnet-quality", "dotnet-unit", "package",
        ),
        "real-ci" to setOf(
            "prepare", "go-quality", "go-unit", "dotnet-quality", "dotnet-unit", "package",
            "artifacts", "approve-promotion", "promote",
        ),
    )

    // The stages that ask a person and then change a registry: they run only when promotion is enabled.
    val publishingStages = setOf("approve-promotion", "promote")

    // The value of a declared parameter: the one the run carries, or the one the deployment left.
    fun parameterText(value: ParameterValue, fallback: String?): String? = when (value) {
        is ParameterValue.Text -> value.value
        is ParameterValue.Choice -> value.value
        is ParameterValue.Flag -> value.value.toString()
        ParameterValue.Absent -> fallback
        ParameterValue.Inactive -> null
    }

    val activeProfile: String = parameterText(paramValue("BOUTIQUE_PROFILE"), env("BOUTIQUE_PROFILE")) ?: ""
    val publicationEnabled: Boolean = activeProfile == "real-ci" &&
        parameterText(paramValue("BOUTIQUE_PUBLISH"), env("BOUTIQUE_PUBLISH")) == "true"
    val workDir: String = parameterText(paramValue("BOUTIQUE_WORK_DIR"), env("BOUTIQUE_WORK_DIR")) ?: ""
    val approvalSeconds: Int = (parameterText(paramValue("BOUTIQUE_APPROVAL_SECONDS"), env("BOUTIQUE_APPROVAL_SECONDS")) ?: "").toIntOrNull() ?: 3600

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
                case "${'$'}BOUTIQUE_WORK_DIR" in
                  ''|/*) ;;
                  *) BOUTIQUE_WORK_DIR="${'$'}PWD/${'$'}BOUTIQUE_WORK_DIR"; export BOUTIQUE_WORK_DIR ;;
                esac
                export HOME="${'$'}BOUTIQUE_WORK_DIR/home"
                export GOCACHE="${'$'}BOUTIQUE_WORK_DIR/gocache"
                export GOMODCACHE="${'$'}BOUTIQUE_WORK_DIR/gomodcache"
                export GOTOOLCHAIN=local
                export NUGET_PACKAGES="${'$'}BOUTIQUE_WORK_DIR/nuget"
                export DOTNET_CLI_HOME="${'$'}BOUTIQUE_WORK_DIR/clihome"
                export DOTNET_NOLOGO=1 DOTNET_CLI_TELEMETRY_OPTOUT=1
                export DOTNET_ROLL_FORWARD=LatestMajor
            """.trimIndent()
            sh("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """.trimIndent() + "\n" + envFile + "\nEXPORTS\n" + """
                . ${shellQuoted("$workDir/env.sh")}
                case "${'$'}BOUTIQUE_PROFILE" in
                  quick|developer|real-ci) ;;
                  *) echo "refused: the profile '${'$'}BOUTIQUE_PROFILE' is not one of quick, developer, real-ci" >&2; exit 2 ;;
                esac
                case "${'$'}BOUTIQUE_PUBLISH" in
                  true|false) ;;
                  *) echo "refused: BOUTIQUE_PUBLISH must be true or false" >&2; exit 2 ;;
                esac
                if [ "${'$'}BOUTIQUE_PUBLISH" = true ] && [ "${'$'}BOUTIQUE_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "${'$'}BOUTIQUE_PUSH_REGISTRY" ] || missing="${'$'}missing BOUTIQUE_PUSH_REGISTRY"
                  [ -n "${'$'}BOUTIQUE_PULL_REGISTRY" ] || missing="${'$'}missing BOUTIQUE_PULL_REGISTRY"
                  [ -n "${'$'}BOUTIQUE_IMAGE_TAG" ] || missing="${'$'}missing BOUTIQUE_IMAGE_TAG"
                  [ -n "${'$'}BOUTIQUE_STAGING_NAMESPACE" ] || missing="${'$'}missing BOUTIQUE_STAGING_NAMESPACE"
                  if [ -n "${'$'}missing" ]; then
                    echo "refused: promotion is enabled and the run does not declare:${'$'}missing" >&2
                    exit 2
                  fi
                fi
                mkdir -p "${'$'}BOUTIQUE_WORK_DIR/home" "${'$'}BOUTIQUE_WORK_DIR/gocache" \
                  "${'$'}BOUTIQUE_WORK_DIR/gomodcache" "${'$'}BOUTIQUE_WORK_DIR/nuget" \
                  "${'$'}BOUTIQUE_WORK_DIR/clihome"
                cd "${'$'}BOUTIQUE_WORK_DIR"
                rm -rf project
                git clone --quiet "${'$'}BOUTIQUE_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "${'$'}BOUTIQUE_SOURCE_COMMIT"
                if [ "${'$'}(git rev-parse HEAD)" != "${'$'}BOUTIQUE_SOURCE_COMMIT" ]; then
                  echo "the checkout holds ${'$'}(git rev-parse HEAD), not the commit the manifest names" >&2
                  exit 1
                fi
                echo source-commit=${'$'}(git rev-parse HEAD)
                test -f src/productcatalogservice/go.mod
                test -f src/cartservice/tests/cartservice.tests.csproj
                test -f src/cartservice/src/cartservice.csproj
                echo slice=src/productcatalogservice,src/cartservice
                cat > "${'$'}BOUTIQUE_WORK_DIR/summary.sh" <<'HELPER'
                #!/bin/sh
                log="${'$'}1"
                tests=${'$'}(grep -cE '^--- PASS:' "${'$'}log" || true)
                failures=${'$'}(grep -cE '^--- FAIL:' "${'$'}log" || true)
                skipped=${'$'}(grep -cE '^--- SKIP:' "${'$'}log" || true)
                errors=${'$'}(grep -cE '^FAIL.*\[.*failed\]' "${'$'}log" || true)
                if [ "${'$'}(( tests + failures + skipped + errors ))" = "0" ]; then
                  echo "the log says nothing about the tests" >&2
                  exit 1
                fi
                echo "${'$'}(( tests + failures + skipped )) ${'$'}failures ${'$'}errors ${'$'}skipped"
                HELPER
                chmod +x "${'$'}BOUTIQUE_WORK_DIR/summary.sh"
                echo profile=${'$'}BOUTIQUE_PROFILE publication=${'$'}BOUTIQUE_PUBLISH
            """.trimIndent())
        }
        stage("go-quality") {
            val reason = reasonToSkip("go-quality")
            if (reason != null) {
                sh("echo go-quality=NOT_RUN reason=$reason")
            } else {
                // Go arrives by identity on the base worker; no image carries it baked in.
                withTools(ToolRequirement("go", "1.27.4")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        if ! command -v go > /dev/null 2>&1; then
                          echo "refused: the activated go toolchain is not on the PATH" >&2
                          exit 2
                        fi
                        observed=${'$'}(go env GOVERSION)
                        if [ "${'$'}observed" != "go1.27.4" ]; then
                          echo "refused: the activated toolchain is ${'$'}observed and the slice pins go1.27.4" >&2
                          exit 2
                        fi
                        echo go-at=${'$'}(command -v go)
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/productcatalogservice"
                        if ! go build ./... > "${'$'}BOUTIQUE_WORK_DIR/go-quality.log" 2>&1; then
                          tail -40 "${'$'}BOUTIQUE_WORK_DIR/go-quality.log"
                          exit 1
                        fi
                        if ! go vet ./... >> "${'$'}BOUTIQUE_WORK_DIR/go-quality.log" 2>&1; then
                          tail -40 "${'$'}BOUTIQUE_WORK_DIR/go-quality.log"
                          exit 1
                        fi
                        echo go-quality=ok toolchain=${'$'}observed
                    """.trimIndent())
                }
            }
        }
        stage("go-unit") {
            val reason = reasonToSkip("go-unit")
            if (reason != null) {
                sh("echo go-unit=NOT_RUN reason=$reason")
            } else {
                // The verdict is the exit code of go test; the counts below are evidence, not the verdict.
                withTools(ToolRequirement("go", "1.27.4")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/productcatalogservice"
                        if ! go test -v ./... > "${'$'}BOUTIQUE_WORK_DIR/go-unit.log" 2>&1; then
                          tail -40 "${'$'}BOUTIQUE_WORK_DIR/go-unit.log"
                          exit 1
                        fi
                        summary=${'$'}(sh "${'$'}BOUTIQUE_WORK_DIR/summary.sh" "${'$'}BOUTIQUE_WORK_DIR/go-unit.log")
                        set -- ${'$'}summary
                        echo go-unit-tests=${'$'}1 go-unit-failures=${'$'}2 go-unit-errors=${'$'}3 go-unit-skipped=${'$'}4
                        if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ]; then
                          echo "the go unit suite failed" >&2
                          exit 1
                        fi
                        if [ "${'$'}1" = "0" ]; then
                          echo "the go unit suite ran no test at all" >&2
                          exit 1
                        fi
                    """.trimIndent())
                }
            }
        }
        stage("dotnet-quality") {
            val reason = reasonToSkip("dotnet-quality")
            if (reason != null) {
                sh("echo dotnet-quality=NOT_RUN reason=$reason")
            } else {
                // The .NET SDK arrives by identity; the slice pins the catalogued SDK version.
                withTools(ToolRequirement("dotnet", "11.0.100")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        if ! command -v dotnet > /dev/null 2>&1; then
                          echo "refused: the activated dotnet SDK is not on the PATH" >&2
                          exit 2
                        fi
                        echo "sdk=${'$'}(dotnet --version) requested=11.0.100"
                        unset REDIS_ADDR SPANNER_PROJECT SPANNER_CONNECTION_STRING ALLOYDB_PRIMARY_IP
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/cartservice"
                        dotnet build tests/cartservice.tests.csproj -c Release
                        echo dotnet-quality=ok
                    """.trimIndent())
                }
            }
        }
        stage("dotnet-unit") {
            val reason = reasonToSkip("dotnet-unit")
            if (reason != null) {
                sh("echo dotnet-unit=NOT_RUN reason=$reason")
            } else {
                // Without a store address the upstream Startup falls back to its in-memory store.
                withTools(ToolRequirement("dotnet", "11.0.100")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        unset REDIS_ADDR SPANNER_PROJECT SPANNER_CONNECTION_STRING ALLOYDB_PRIMARY_IP
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/cartservice"
                        status=0
                        dotnet test tests/cartservice.tests.csproj -c Release --logger trx || status=${'$'}?
                        mkdir -p "${'$'}BOUTIQUE_WORK_DIR/test-results"
                        found=""
                        for f in TestResults/*.trx; do
                          [ -f "${'$'}f" ] || continue
                          cp "${'$'}f" "${'$'}BOUTIQUE_WORK_DIR/test-results/"
                          found="${'$'}found ${'$'}(basename "${'$'}f")"
                        done
                        if [ -n "${'$'}found" ]; then
                          echo "dotnet-test-report=trx${'$'}found"
                        else
                          echo "dotnet-test-report=NOT_RUN reason=the-suite-writes-no-report-file"
                        fi
                        echo dotnet-unit-status=${'$'}status
                        exit "${'$'}status"
                    """.trimIndent())
                }
            }
        }
        stage("package") {
            val reason = reasonToSkip("package")
            if (reason != null) {
                sh("echo package=NOT_RUN reason=$reason")
            } else {
                // Each component packages with its own toolchain scope and names its artifact by digest.
                withTools(ToolRequirement("go", "1.27.4")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/productcatalogservice"
                        mkdir -p "${'$'}BOUTIQUE_WORK_DIR/bin"
                        go build -trimpath -o "${'$'}BOUTIQUE_WORK_DIR/bin/productcatalogservice" .
                        go version -m "${'$'}BOUTIQUE_WORK_DIR/bin/productcatalogservice" > "${'$'}BOUTIQUE_WORK_DIR/go-module-inventory.txt"
                        test -s "${'$'}BOUTIQUE_WORK_DIR/go-module-inventory.txt"
                        echo go-package=productcatalogservice sha256=${'$'}(sha256sum "${'$'}BOUTIQUE_WORK_DIR/bin/productcatalogservice" | cut -d' ' -f1)
                    """.trimIndent())
                }
                withTools(ToolRequirement("dotnet", "11.0.100")) {
                    sh("""
                        set -eu
                        . ${shellQuoted("$workDir/env.sh")}
                        unset REDIS_ADDR SPANNER_PROJECT SPANNER_CONNECTION_STRING ALLOYDB_PRIMARY_IP
                        cd "${'$'}BOUTIQUE_WORK_DIR/project/src/cartservice"
                        dotnet publish src/cartservice.csproj -c Release -o "${'$'}BOUTIQUE_WORK_DIR/publish/cartservice"
                        dotnet list src/cartservice.csproj package > "${'$'}BOUTIQUE_WORK_DIR/dotnet-dependency-inventory.txt"
                        test -f "${'$'}BOUTIQUE_WORK_DIR/publish/cartservice/cartservice.dll"
                        test -s "${'$'}BOUTIQUE_WORK_DIR/dotnet-dependency-inventory.txt"
                        tar -cf "${'$'}BOUTIQUE_WORK_DIR/cartservice-publish.tar" -C "${'$'}BOUTIQUE_WORK_DIR/publish" cartservice
                        echo dotnet-package=cartservice-publish.tar sha256=${'$'}(sha256sum "${'$'}BOUTIQUE_WORK_DIR/cartservice-publish.tar" | cut -d' ' -f1)
                    """.trimIndent())
                }
            }
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                mkdir -p artifacts
                for log in go-quality go-unit; do
                  if [ -f "${'$'}BOUTIQUE_WORK_DIR/${'$'}log.log" ]; then
                    cp "${'$'}BOUTIQUE_WORK_DIR/${'$'}log.log" "artifacts/${'$'}log.log"
                  fi
                done
                for extra in go-module-inventory.txt dotnet-dependency-inventory.txt \
                    bin/productcatalogservice cartservice-publish.tar; do
                  if [ -f "${'$'}BOUTIQUE_WORK_DIR/${'$'}extra" ]; then
                    cp "${'$'}BOUTIQUE_WORK_DIR/${'$'}extra" "artifacts/${'$'}(basename ${'$'}extra)"
                  fi
                done
                if [ -d "${'$'}BOUTIQUE_WORK_DIR/test-results" ]; then
                  cp "${'$'}BOUTIQUE_WORK_DIR/test-results"/*.trx artifacts/ 2>/dev/null || true
                fi
                for f in artifacts/*; do
                  [ -e "${'$'}f" ] || continue
                  echo "artifact-${'$'}(basename "${'$'}f")-sha256=${'$'}(sha256sum "${'$'}f" | cut -d' ' -f1)"
                done
            """.trimIndent()))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("approve-promotion") {
            val reason = reasonToSkip("approve-promotion")
            if (reason != null) {
                sh("echo approve-promotion=NOT_RUN reason=$reason")
            } else {
                // Promotion waits for a person; nothing downstream runs on a skipped approval.
                input("Promote the packaged boutique components to the declared destinations?", id = "promote-boutique", ok = "Promote", timeoutSeconds = approvalSeconds) {
                    sh("echo promotion-approved publish=${if (publicationEnabled) "yes" else "NOT_RUN-publication-not-enabled"}")
                }
            }
        }
        stage("promote") {
            sh(stageOrSkip("promote", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                if ! command -v docker > /dev/null 2>&1 && ! docker info > /dev/null 2>&1; then
                  echo promote-productcatalog=NOT_RUN reason=no-container-engine
                  echo promote-cartservice=NOT_RUN reason=no-container-engine
                  exit 0
                fi
                echo "refused: promotion is approved and declared but this slice builds no image without a declared engine path" >&2
                exit 1
            """.trimIndent()))
        }
    }
}
