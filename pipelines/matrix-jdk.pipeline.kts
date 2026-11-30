// The matrix pipeline: the same suite on several Java release targets, one parallel branch each.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `matrix-jdk.pipeline.yaml`. Nothing here names a registry
// or a cluster.
//
// **What it shows.** The unit suite of spring-petclinic compiles and runs once per entry of
// `MATRIX_RELEASES` (default 17 and 21), each in a branch of its own over its own copy of the
// checkout, so no branch reads the other's `target/`. Every branch stages its real surefire XML
// under `junit-reports/<release>/`, each report is declared with `junitResults`, and the matrix
// report (`artifacts/matrix-report.md`) puts one row per release. A branch that fails does not
// hide the others: the stage ends red AFTER every branch has reported.
//
// **Product gap (declared, not simulated).** A Jenkins matrix selects a toolchain per cell (a JDK
// per axis value). A branch of this DSL cannot choose its agent or its toolchain image: every
// branch runs on the worker the pipeline got, with ONE JDK. The matrix below therefore varies the
// Java RELEASE the project compiles and tests for (`-Djava.version=<n>`, the language level and
// API surface), not the JDK that runs the build. A cell per installed JDK is not provided.
//
// **The profile says which stages run.** `quick` runs the matrix; `developer` adds the package of
// the highest release; `real-ci` adds the image. A stage that does not run says `NOT_RUN` and why;
// the image also needs `MATRIX_PUBLISH=true` and its registry values.
//
// Run: pipelinek run matrix-jdk.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "MATRIX_PROFILE", "MATRIX_WORK_DIR", "MATRIX_SOURCE_URL", "MATRIX_SOURCE_COMMIT",
        "MATRIX_RELEASES", "MATRIX_PUBLISH", "MATRIX_PUSH_REGISTRY", "MATRIX_REGISTRY_INSECURE",
        "MATRIX_IMAGE_REPOSITORY", "MATRIX_IMAGE_TAG", "MATRIX_BASE_IMAGE",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "matrix", "report"),
        "developer" to setOf("prepare", "matrix", "report", "package", "artifacts"),
        "real-ci" to setOf("prepare", "matrix", "report", "package", "artifacts", "image"),
    )

    val publishingStages = setOf("image")

    val activeProfile: String = System.getenv("MATRIX_PROFILE") ?: ""
    val publicationEnabled: Boolean = activeProfile == "real-ci" && System.getenv("MATRIX_PUBLISH") == "true"
    val workDir: String = System.getenv("MATRIX_WORK_DIR") ?: ""

    /** The release targets of the matrix: the declared list, and only whole numbers. */
    val releases: List<String> = (System.getenv("MATRIX_RELEASES") ?: "")
        .split(",").map { it.trim() }.filter { it.matches(Regex("[0-9]{1,2}")) }

    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        stage in publishingStages && !publicationEnabled -> "publication-not-enabled"
        else -> null
    }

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

    /** One cell of the matrix: its own copy of the checkout, its own XML, its own verdict marker. */
    fun cellScript(release: String): String = bash("""
        set -eu
        $loadEnv
        workspace="§PWD"
        mkdir -p "§workspace/junit-reports/jdk$release"
        rm -rf "§MATRIX_WORK_DIR/cell-$release"
        cp -R "§MATRIX_WORK_DIR/project" "§MATRIX_WORK_DIR/cell-$release"
        cd "§MATRIX_WORK_DIR/cell-$release"
        status=0
        ./mvnw -B -Dmaven.repo.local="§MATRIX_WORK_DIR/m2" -Djava.version=$release test \
          -Dtest='!*IntegrationTests,!MySqlIntegrationTests,!PostgresIntegrationTests' -DfailIfNoTests=false \
          > "§MATRIX_WORK_DIR/cell-$release.log" 2>&1 || status=§?
        { echo '<testsuites>'
          for report in target/surefire-reports/TEST-*.xml; do
            [ -f "§report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "§report"
          done
          echo '</testsuites>'
        } > "§workspace/junit-reports/jdk$release/junit.xml"
        totals=§(grep -E '^\[INFO\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+§' "§MATRIX_WORK_DIR/cell-$release.log" | tail -1 || true)
        echo "release=$release status=§status §{totals:-no-totals}"
        [ "§status" = "0" ] || tail -30 "§MATRIX_WORK_DIR/cell-$release.log"
        case "§totals" in ""|*"Tests run: 0,"*) status=1 ;; esac
        echo "§status" > "§workspace/junit-reports/jdk$release/verdict"
        echo "§totals" > "§workspace/junit-reports/jdk$release/totals"
    """)

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§MATRIX_WORK_DIR/home"
                export MAVEN_USER_HOME="§MATRIX_WORK_DIR/home/.m2"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§MATRIX_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§MATRIX_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§MATRIX_PUBLISH" in true|false) ;; *) echo "refused: MATRIX_PUBLISH must be true or false" >&2; exit 2 ;; esac
                [ -n "§MATRIX_RELEASES" ] || { echo "refused: MATRIX_RELEASES names no release" >&2; exit 2; }
                case "§MATRIX_RELEASES" in *[!0-9,\ ]*) echo "refused: MATRIX_RELEASES is a comma list of whole numbers" >&2; exit 2 ;; esac
                if [ "§MATRIX_PUBLISH" = true ] && [ "§MATRIX_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "§MATRIX_PUSH_REGISTRY" ] || missing="§missing MATRIX_PUSH_REGISTRY"
                  [ -n "§MATRIX_IMAGE_TAG" ] || missing="§missing MATRIX_IMAGE_TAG"
                  [ -n "§MATRIX_BASE_IMAGE" ] || missing="§missing MATRIX_BASE_IMAGE"
                  [ -z "§missing" ] || { echo "refused: publication is enabled and the run does not declare:§missing" >&2; exit 2; }
                fi
                mkdir -p "§MATRIX_WORK_DIR/home"
                cd "§MATRIX_WORK_DIR"
                rm -rf project
                git clone --quiet "§MATRIX_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§MATRIX_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§MATRIX_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                echo source-commit=§(git rev-parse HEAD) releases=§MATRIX_RELEASES profile=§MATRIX_PROFILE
            """))
        }
        // A stage holds either a parallel body or steps, never both: the cells are one stage and
        // the publication and the verdict of the cells are the next.
        stage("matrix") {
            val reason = reasonToSkip("matrix")
            if (reason != null) {
                sh("echo matrix=NOT_RUN reason=$reason")
            } else {
                parallel {
                    for (release in releases) {
                        branch("jdk$release") { sh(cellScript(release)) }
                    }
                }
            }
        }
        stage("verdict") {
            val reason = reasonToSkip("matrix")
            if (reason != null) {
                sh("echo verdict=NOT_RUN reason=$reason")
            } else {
                // Every report is declared before any verdict is replayed: publication first.
                for (release in releases) junitResults("junit-reports/jdk$release/junit.xml", ".", failOnFailure = false)
                sh(bash("""
                    set -eu
                    failed=""
                    for release in ${releases.joinToString(" ")}; do
                      verdict=§(cat "junit-reports/jdk§release/verdict" 2>/dev/null || echo no-verdict)
                      [ "§verdict" = "0" ] || failed="§failed §release"
                    done
                    [ -z "§failed" ] || { echo "the matrix is red for the release(s):§failed" >&2; exit 1; }
                    echo matrix=ok
                """))
            }
        }
        stage("report") {
            sh(stageOrSkip("report", bash("""
                set -eu
                mkdir -p artifacts
                { echo "| release | surefire totals |"; echo "|---|---|"
                  for release in ${releases.joinToString(" ")}; do
                    echo "| §release | §(cat "junit-reports/jdk§release/totals" 2>/dev/null || echo missing) |"
                  done
                } > artifacts/matrix-report.md
                cat artifacts/matrix-report.md
            """)))
            if (reasonToSkip("report") == null) archiveArtifacts("artifacts/**")
        }
        stage("package") {
            sh(stageOrSkip("package", bash("""
                set -eu
                $loadEnv
                top=${releases.maxOrNull() ?: ""}
                cd "§MATRIX_WORK_DIR/cell-§{top:-0}" 2>/dev/null || cd "§MATRIX_WORK_DIR/project"
                ./mvnw -B -q -Dmaven.repo.local="§MATRIX_WORK_DIR/m2" -Djava.version=§{top:-17} -DskipTests package > "§MATRIX_WORK_DIR/package.log" 2>&1 || { tail -40 "§MATRIX_WORK_DIR/package.log"; exit 1; }
                echo package-dir=§PWD
                ls -l target/*.jar
            """)))
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", bash("""
                set -eu
                $loadEnv
                top=${releases.maxOrNull() ?: ""}
                mkdir -p artifacts
                cp "§MATRIX_WORK_DIR/cell-§{top:-0}/target/"*.jar artifacts/ 2>/dev/null || cp "§MATRIX_WORK_DIR/project/target/"*.jar artifacts/
                echo artifact-jar=§(sha256sum artifacts/*.jar | cut -d' ' -f1)
            """)))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("image") {
            sh(stageOrSkip("image", bash("""
                set -eu
                $loadEnv
                insecure=""
                [ "§MATRIX_REGISTRY_INSECURE" != true ] || insecure="--insecure"
                image="§MATRIX_PUSH_REGISTRY/§MATRIX_IMAGE_REPOSITORY:§MATRIX_IMAGE_TAG"
                layer="§MATRIX_WORK_DIR/layer"
                rm -rf "§layer"; mkdir -p "§layer/app"
                cp artifacts/*.jar "§layer/app/app.jar"
                tar -cf "§layer/layer.tar" -C "§layer" app
                crane append §insecure -b "§MATRIX_BASE_IMAGE" -f "§layer/layer.tar" -t "§image"
                echo matrix-image-digest=§(crane digest §insecure "§image")
            """)))
        }
    }
}
