// The canonical .NET pipeline: Basket.UnitTests from dotnet/eShop on the universal worker.

import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement

pipeline {
    // The variables the shell stages read. They are written to `env.sh` by the first stage.
    val exportedVariables = listOf(
        "DOTNET_PROFILE",
        "DOTNET_WORK_DIR",
        "DOTNET_SOURCE_URL",
        "DOTNET_SOURCE_COMMIT",
        "DOTNET_TEST_PROJECT",
        "DOTNET_APP_PROJECT",
        "DOTNET_SDK_VERSION",
        "DOTNET_FORMAT_GATE",
        "DOTNET_PUBLISH",
        "DOTNET_PUSH_REGISTRY",
        "DOTNET_IMAGE_REPOSITORY",
        "DOTNET_IMAGE_TAG",
        "DOTNET_BASE_IMAGE",
    )

    // The stages each profile runs. The names of the profiles are the laboratory's three, and no others.
    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "quality", "unit"),
        "developer" to setOf("prepare", "quality", "unit", "format"),
        "real-ci" to setOf(
            "prepare", "quality", "unit", "format", "package", "containers", "artifacts", "publish",
        ),
    )

    // The stage that changes a registry. It runs only when the publication is enabled.
    val publishingStages = setOf("publish")

    val activeProfile: String = System.getenv("DOTNET_PROFILE") ?: ""
    val publicationEnabled: Boolean = activeProfile == "real-ci" && System.getenv("DOTNET_PUBLISH") == "true"
    val workDir: String = System.getenv("DOTNET_WORK_DIR") ?: ""

    // The SDK the upstream global.json pins; the withTools requirement asks for exactly it.
    val sdkVersion: String = System.getenv("DOTNET_SDK_VERSION")?.takeIf { it.isNotBlank() } ?: "11.0.100"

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
        "export $name=${shellQuoted(System.getenv(name) ?: "")}"
    }

    stages {
        stage("prepare") {
            // Export lines are interpolated after trimming, so trimIndent cannot reindent them.
            val envFile = exportLines() + "\n" + """
                DOTNET_WORK_DIR="$(cd "$(dirname ${shellQuoted("$workDir/env.sh")})" && pwd)"
                export DOTNET_WORK_DIR
                HOME="${'$'}DOTNET_WORK_DIR/home"
                NUGET_PACKAGES="${'$'}DOTNET_WORK_DIR/nuget"
                DOTNET_CLI_HOME="${'$'}DOTNET_WORK_DIR/clihome"
                export HOME NUGET_PACKAGES DOTNET_CLI_HOME
                export DOTNET_NOLOGO=1 DOTNET_CLI_TELEMETRY_OPTOUT=1
            """.trimIndent()
            sh("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """.trimIndent() + "\n" + envFile + "\nEXPORTS\n" + """
                . ${shellQuoted("$workDir/env.sh")}
                case "${'$'}DOTNET_PROFILE" in
                  quick|developer|real-ci) ;;
                  *) echo "refused: the profile '${'$'}DOTNET_PROFILE' is not one of quick, developer, real-ci" >&2; exit 2 ;;
                esac
                case "${'$'}DOTNET_FORMAT_GATE" in
                  true|false) ;;
                  *) echo "refused: DOTNET_FORMAT_GATE must be true or false" >&2; exit 2 ;;
                esac
                case "${'$'}DOTNET_PUBLISH" in
                  true|false) ;;
                  *) echo "refused: DOTNET_PUBLISH must be true or false" >&2; exit 2 ;;
                esac
                if [ -z "${'$'}DOTNET_SDK_VERSION" ]; then
                  echo "refused: DOTNET_SDK_VERSION names the SDK the withTools requirement asks for" >&2; exit 2
                fi
                if [ "${'$'}DOTNET_PUBLISH" = true ] && [ "${'$'}DOTNET_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "${'$'}DOTNET_PUSH_REGISTRY" ] || missing="${'$'}missing DOTNET_PUSH_REGISTRY"
                  [ -n "${'$'}DOTNET_IMAGE_TAG" ] || missing="${'$'}missing DOTNET_IMAGE_TAG"
                  [ -n "${'$'}DOTNET_BASE_IMAGE" ] || missing="${'$'}missing DOTNET_BASE_IMAGE"
                  if [ -n "${'$'}missing" ]; then
                    echo "refused: publication is enabled and the run does not declare:${'$'}missing" >&2
                    exit 2
                  fi
                fi
                mkdir -p "${'$'}DOTNET_WORK_DIR/home" "${'$'}DOTNET_WORK_DIR/clihome" "${'$'}DOTNET_WORK_DIR/nuget"
                cd "${'$'}DOTNET_WORK_DIR"
                rm -rf project
                git clone --quiet "${'$'}DOTNET_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "${'$'}DOTNET_SOURCE_COMMIT"
                if [ "${'$'}(git rev-parse HEAD)" != "${'$'}DOTNET_SOURCE_COMMIT" ]; then
                  echo "the checkout holds ${'$'}(git rev-parse HEAD), not the commit the manifest names" >&2
                  exit 1
                fi
                echo source-commit=${'$'}(git rev-parse HEAD)
                test -f global.json
                test -f "${'$'}DOTNET_TEST_PROJECT"
                test -f "${'$'}DOTNET_APP_PROJECT"
                echo slice=${'$'}DOTNET_TEST_PROJECT sdk=${'$'}DOTNET_SDK_VERSION
                echo profile=${'$'}DOTNET_PROFILE publication=${'$'}DOTNET_PUBLISH format-gate=${'$'}DOTNET_FORMAT_GATE
            """.trimIndent())
        }
        stage("quality") {
            val script = stageOrSkip("quality", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}DOTNET_WORK_DIR/project"
                echo "sdk=${'$'}(dotnet --version) requested=${'$'}DOTNET_SDK_VERSION"
                dotnet build "${'$'}DOTNET_TEST_PROJECT" -c Release
                echo quality=ok
            """.trimIndent())
            if (reasonToSkip("quality") == null) {
                withTools(ToolRequirement("dotnet", sdkVersion)) {
                    sh(script)
                }
            } else {
                sh(script)
            }
        }
        stage("unit") {
            val script = stageOrSkip("unit", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}DOTNET_WORK_DIR/project"
                status=0
                dotnet test "${'$'}DOTNET_TEST_PROJECT" -c Release || status=${'$'}?
                mkdir -p "${'$'}DOTNET_WORK_DIR/test-results"
                found=""
                for f in TestResults/*.trx; do
                  [ -f "${'$'}f" ] || continue
                  cp "${'$'}f" "${'$'}DOTNET_WORK_DIR/test-results/"
                  found="${'$'}found ${'$'}(basename "${'$'}f")"
                done
                if [ -n "${'$'}found" ]; then
                  echo "test-report=trx${'$'}found"
                else
                  echo "test-report=NOT_RUN reason=the-suite-writes-no-report-file"
                fi
                exit "${'$'}status"
            """.trimIndent())
            if (reasonToSkip("unit") == null) {
                withTools(ToolRequirement("dotnet", sdkVersion)) {
                    sh(script)
                }
            } else {
                sh(script)
            }
        }
        stage("format") {
            val gated = """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}DOTNET_WORK_DIR/project"
                dotnet format "${'$'}DOTNET_TEST_PROJECT" --verify-no-changes
                dotnet format "${'$'}DOTNET_APP_PROJECT" --verify-no-changes
                echo format=clean
            """.trimIndent()
            val script = stageOrSkip("format", gated)
            // The gate-off line needs no toolchain; only the gated check enters the tool scope.
            if (reasonToSkip("format") == null && System.getenv("DOTNET_FORMAT_GATE") == "true") {
                withTools(ToolRequirement("dotnet", sdkVersion)) {
                    sh(script)
                }
            } else if (reasonToSkip("format") == null) {
                sh("echo format=NOT_RUN reason=the-pinned-source-is-not-format-gated-upstream-dotnet-format-gate-is-the-override")
            } else {
                sh(script)
            }
        }
        stage("package") {
            val script = stageOrSkip("package", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                cd "${'$'}DOTNET_WORK_DIR/project"
                dotnet publish "${'$'}DOTNET_APP_PROJECT" -c Release -o publish/app
                dotnet list "${'$'}DOTNET_APP_PROJECT" package > dependency-inventory.txt
                cp -r "${'$'}DOTNET_WORK_DIR/project/publish/app" "${'$'}DOTNET_WORK_DIR/publish"
                cp "${'$'}DOTNET_WORK_DIR/project/dependency-inventory.txt" "${'$'}DOTNET_WORK_DIR/dependency-inventory.txt"
                test -f "${'$'}DOTNET_WORK_DIR/publish/Basket.API.dll"
                test -s "${'$'}DOTNET_WORK_DIR/dependency-inventory.txt"
                echo package=publish-folder dll-sha256=${'$'}(sha256sum "${'$'}DOTNET_WORK_DIR/publish/Basket.API.dll" | cut -d' ' -f1)
            """.trimIndent())
            if (reasonToSkip("package") == null) {
                withTools(ToolRequirement("dotnet", sdkVersion)) {
                    sh(script)
                }
            } else {
                sh(script)
            }
        }
        stage("containers") {
            sh(stageOrSkip("containers", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                status=0
                docker info > "${'$'}DOTNET_WORK_DIR/containers.log" 2>&1 || status=${'$'}?
                if [ "${'$'}status" != "0" ]; then
                  echo containers=NOT_RUN reason=no-container-engine
                  exit 0
                fi
                if [ -z "${'$'}DOTNET_BASE_IMAGE" ]; then
                  echo containers=NOT_RUN reason=runtime-base-image-not-declared
                  exit 0
                fi
                case "${'$'}DOTNET_BASE_IMAGE" in
                  *@sha256:*) ;;
                  *) echo containers=NOT_RUN reason=runtime-base-image-not-pinned-by-digest; exit 0 ;;
                esac
                if [ -z "${'$'}DOTNET_IMAGE_TAG" ]; then
                  echo containers=NOT_RUN reason=image-tag-not-declared
                  exit 0
                fi
                cat > "${'$'}DOTNET_WORK_DIR/app.Dockerfile" <<APPIMAGE
                FROM ${'$'}DOTNET_BASE_IMAGE
                COPY app/ /app/
                WORKDIR /app
                ENTRYPOINT ["dotnet", "Basket.API.dll"]
                APPIMAGE
                mv "${'$'}DOTNET_WORK_DIR/publish" "${'$'}DOTNET_WORK_DIR/publish-root" \
                  && mkdir -p "${'$'}DOTNET_WORK_DIR/publish" \
                  && mv "${'$'}DOTNET_WORK_DIR/publish-root" "${'$'}DOTNET_WORK_DIR/publish/app"
                if ! docker build --tag "${'$'}DOTNET_IMAGE_REPOSITORY:${'$'}DOTNET_IMAGE_TAG" \
                    -f "${'$'}DOTNET_WORK_DIR/app.Dockerfile" "${'$'}DOTNET_WORK_DIR/publish" \
                    >> "${'$'}DOTNET_WORK_DIR/containers.log" 2>&1; then
                  tail -40 "${'$'}DOTNET_WORK_DIR/containers.log"
                  echo "the image build failed" >&2
                  exit 1
                fi
                echo containers=local-image repository=${'$'}DOTNET_IMAGE_REPOSITORY tag=${'$'}DOTNET_IMAGE_TAG
            """.trimIndent()))
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                mkdir -p artifacts
                if [ -f "${'$'}DOTNET_WORK_DIR/dependency-inventory.txt" ]; then
                  cp "${'$'}DOTNET_WORK_DIR/dependency-inventory.txt" artifacts/dependency-inventory.txt
                fi
                if [ -d "${'$'}DOTNET_WORK_DIR/test-results" ]; then
                  cp "${'$'}DOTNET_WORK_DIR/test-results"/*.trx artifacts/ 2>/dev/null || true
                fi
                for f in artifacts/*; do
                  [ -e "${'$'}f" ] || continue
                  echo "artifact-${'$'}(basename "${'$'}f")-sha256=${'$'}(sha256sum "${'$'}f" | cut -d' ' -f1)"
                done
            """.trimIndent()))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("publish") {
            sh(stageOrSkip("publish", """
                set -eu
                . ${shellQuoted("$workDir/env.sh")}
                if ! docker info > "${'$'}DOTNET_WORK_DIR/publish.log" 2>&1; then
                  echo publish=NOT_RUN reason=no-container-engine
                  exit 0
                fi
                image="${'$'}DOTNET_PUSH_REGISTRY/${'$'}DOTNET_IMAGE_REPOSITORY:${'$'}DOTNET_IMAGE_TAG"
                docker tag "${'$'}DOTNET_IMAGE_REPOSITORY:${'$'}DOTNET_IMAGE_TAG" "${'$'}image" \
                  >> "${'$'}DOTNET_WORK_DIR/publish.log" 2>&1
                if ! docker push "${'$'}image" >> "${'$'}DOTNET_WORK_DIR/publish.log" 2>&1; then
                  tail -40 "${'$'}DOTNET_WORK_DIR/publish.log"
                  echo "the push failed" >&2
                  exit 1
                fi
                echo published-digest=${'$'}(docker image inspect --format='{{index .RepoDigests 0}}' "${'$'}image")
            """.trimIndent()))
        }
    }
}
