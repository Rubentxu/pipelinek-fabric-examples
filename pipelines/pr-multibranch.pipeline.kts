// The pull-request pipeline: what a Jenkins multibranch job runs for a branch or a pull request.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `pr-multibranch.pipeline.yaml`. Nothing here names a registry,
// a cluster or a token.
//
// **What it shows.** A change under review is checked out by its ref (`refs/pull/<n>/head`, a
// branch, or the pinned commit), the files it touches are listed against the base it will merge
// into, the unit suite of the project runs on exactly that checkout, and the verdict goes back to
// the SCM as a commit status. The project is spring-projects/spring-petclinic.
//
// **The profile says which stages run.** `quick` checks out, lists the change and runs the unit
// suite; `developer` also packages; `real-ci` also builds the image. A stage the profile does not
// run is still declared and says `NOT_RUN` with the reason: a skipped stage that reported green
// would certify something that never ran.
//
// **Nothing leaves the worker unless the run declares it.** The commit status needs
// `PR_REPORT_STATUS=true` and the credential `pr-status-token`; the image needs `PR_PUBLISH=true`
// and its registry values. Without them the stage says NOT_RUN and its reason.
//
// **Product gap (declared, not simulated).** A multibranch job is a Jenkins job type that DISCOVERS
// branches and pull requests and creates one child job per head. PipelineK Fabric has no such job
// type: the pipeline below is what each child runs, and the ref is a parameter. Discovery and
// the per-branch jobs are not provided by the product.
//
// **The JUnit XML is published even when the suite fails**: surefire's reports are staged into
// `junit-reports/unit/junit.xml`, declared with `junitResults`, and a last step replays the verdict.
//
// Run: pipelinek run pr-multibranch.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "PR_PROFILE", "PR_WORK_DIR", "PR_SOURCE_URL", "PR_SOURCE_COMMIT", "PR_REF", "PR_BASE_COMMIT",
        "PR_NUMBER", "PR_REPORT_STATUS", "PR_STATUS_API", "PR_PUBLISH", "PR_PUSH_REGISTRY",
        "PR_REGISTRY_INSECURE", "PR_IMAGE_REPOSITORY", "PR_IMAGE_TAG", "PR_BASE_IMAGE",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "changes", "unit", "status"),
        "developer" to setOf("prepare", "changes", "unit", "package", "artifacts", "status"),
        "real-ci" to setOf("prepare", "changes", "unit", "package", "artifacts", "image", "status"),
    )

    /** The stages that reach outside the worker, and the variable that has to say `true` for each. */
    val declaredBy: Map<String, String> = mapOf("status" to "PR_REPORT_STATUS", "image" to "PR_PUBLISH")

    val activeProfile: String = System.getenv("PR_PROFILE") ?: ""
    val workDir: String = System.getenv("PR_WORK_DIR") ?: ""

    /** Why a stage does not run in this run, or nothing when it runs. */
    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        declaredBy[stage]?.let { System.getenv(it) != "true" } == true -> "not-declared-${declaredBy[stage]}-is-not-true"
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

    /**
     * Runs the maven goals of a suite, stages surefire's real XML under `junit-reports/<suite>`,
     * and records the verdict in a marker: publication first, failure second.
     */
    fun suiteScript(suite: String, mavenArgs: String): String = bash("""
        set -eu
        $loadEnv
        workspace="§PWD"
        mkdir -p "§workspace/junit-reports/$suite"
        cd "§PR_WORK_DIR/project"
        status=0
        ./mvnw -B -Dmaven.repo.local="§PR_WORK_DIR/m2" $mavenArgs > "§PR_WORK_DIR/$suite.log" 2>&1 || status=§?
        { echo '<testsuites>'
          for report in target/surefire-reports/TEST-*.xml; do
            [ -f "§report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "§report"
          done
          echo '</testsuites>'
        } > "§workspace/junit-reports/$suite/junit.xml"
        echo junit-report=junit-reports/$suite/junit.xml
        verdict=§status
        if [ "§status" != "0" ]; then
          tail -40 "§PR_WORK_DIR/$suite.log"
        else
          totals=§(grep -E '^\[INFO\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+§' "§PR_WORK_DIR/$suite.log" | tail -1 || true)
          echo "$suite-totals=§{totals:-none}"
          case "§totals" in *"Tests run: 0,"*|"") verdict=1 ;; esac
        fi
        echo "§verdict" > "§workspace/junit-reports/$suite/verdict"
    """)

    /** The last step of a suite's stage: the verdict the marker carries decides the stage. */
    fun replayVerdict(suite: String): String = bash("""
        set -eu
        verdict=§(cat "junit-reports/$suite/verdict" 2>/dev/null || echo no-verdict)
        [ "§verdict" != "no-verdict" ] || { echo "the $suite suite left no verdict" >&2; exit 1; }
        [ "§verdict" = "0" ] || { echo "the $suite suite failed: its XML is junit-reports/$suite/junit.xml" >&2; exit 1; }
        echo $suite=ok
    """)

    stages {
        stage("prepare") {
            // The export lines are interpolated after the template is trimmed: trimIndent would
            // otherwise indent the EXPORTS terminator and the heredoc would never close.
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§PR_WORK_DIR/home"
                export MAVEN_USER_HOME="§PR_WORK_DIR/home/.m2"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§PR_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§PR_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§PR_REPORT_STATUS§PR_PUBLISH" in truetrue|truefalse|falsetrue|falsefalse) ;; *) echo "refused: PR_REPORT_STATUS and PR_PUBLISH must be true or false" >&2; exit 2 ;; esac
                if [ "§PR_REPORT_STATUS" = true ] && [ -z "§PR_STATUS_API" ]; then
                  echo "refused: PR_REPORT_STATUS=true needs PR_STATUS_API (the statuses endpoint of the SCM)" >&2; exit 2
                fi
                if [ "§PR_PUBLISH" = true ] && [ "§PR_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "§PR_PUSH_REGISTRY" ] || missing="§missing PR_PUSH_REGISTRY"
                  [ -n "§PR_IMAGE_TAG" ] || missing="§missing PR_IMAGE_TAG"
                  [ -n "§PR_BASE_IMAGE" ] || missing="§missing PR_BASE_IMAGE"
                  [ -z "§missing" ] || { echo "refused: publication is enabled and the run does not declare:§missing" >&2; exit 2; }
                fi
                mkdir -p "§PR_WORK_DIR/home"
                cd "§PR_WORK_DIR"
                rm -rf project
                git clone --quiet "§PR_SOURCE_URL" project
                cd project
                # The change under review: a ref (refs/pull/<n>/head or a branch) when the run names
                # one, the pinned commit otherwise. The commit that is held is printed and checked.
                if [ -n "§PR_REF" ]; then
                  git fetch --quiet origin "§PR_REF"
                  git -c advice.detachedHead=false checkout --quiet FETCH_HEAD
                else
                  git -c advice.detachedHead=false checkout --quiet "§PR_SOURCE_COMMIT"
                  [ "§(git rev-parse HEAD)" = "§PR_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                fi
                echo reviewed-commit=§(git rev-parse HEAD) pr-number=§{PR_NUMBER:-none} profile=§PR_PROFILE
            """))
        }
        stage("changes") {
            sh(stageOrSkip("changes", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§PR_WORK_DIR/project"
                mkdir -p "§workspace/artifacts"
                # What the change touches is measured against the base it will merge into. Without a
                # declared base there is nothing to compare with, and the report says so.
                if [ -n "§PR_BASE_COMMIT" ]; then
                  git fetch --quiet origin "§PR_BASE_COMMIT" || true
                  git diff --name-only "§PR_BASE_COMMIT"...HEAD > "§workspace/artifacts/changed-files.txt"
                  echo changed-files=§(wc -l < "§workspace/artifacts/changed-files.txt")
                else
                  echo "no PR_BASE_COMMIT declared: the whole tree is the change" > "§workspace/artifacts/changed-files.txt"
                  echo changed-files=whole-tree
                fi
            """)))
        }
        stage("unit") {
            sh(stageOrSkip("unit", suiteScript("unit", "test -Dtest='!*IntegrationTests,!MySqlIntegrationTests,!PostgresIntegrationTests' -DfailIfNoTests=false")))
            if (reasonToSkip("unit") == null) junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
            sh(stageOrSkip("unit", replayVerdict("unit")))
        }
        stage("package") {
            sh(stageOrSkip("package", bash("""
                set -eu
                $loadEnv
                cd "§PR_WORK_DIR/project"
                ./mvnw -B -q -Dmaven.repo.local="§PR_WORK_DIR/m2" -DskipTests package > "§PR_WORK_DIR/package.log" 2>&1 || { tail -40 "§PR_WORK_DIR/package.log"; exit 1; }
                ls -l target/*.jar
            """)))
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", bash("""
                set -eu
                $loadEnv
                mkdir -p artifacts
                cp "§PR_WORK_DIR/project/target/"*.jar artifacts/
                echo artifact-jar=§(sha256sum artifacts/*.jar | cut -d' ' -f1)
            """)))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("image") {
            sh(stageOrSkip("image", bash("""
                set -eu
                $loadEnv
                insecure=""
                [ "§PR_REGISTRY_INSECURE" != true ] || insecure="--insecure"
                image="§PR_PUSH_REGISTRY/§PR_IMAGE_REPOSITORY:§PR_IMAGE_TAG"
                layer="§PR_WORK_DIR/layer"
                rm -rf "§layer"; mkdir -p "§layer/app"
                cp "§PR_WORK_DIR/project/target/"*.jar "§layer/app/app.jar"
                tar -cf "§layer/layer.tar" -C "§layer" app
                crane append §insecure -b "§PR_BASE_IMAGE" -f "§layer/layer.tar" -t "§image"
                echo pr-image-digest=§(crane digest §insecure "§image")
            """)))
        }
        stage("status") {
            val reason = reasonToSkip("status")
            if (reason != null) {
                sh("echo status=NOT_RUN reason=$reason")
            } else {
                // The token exists only inside this block and is never printed.
                withCredentials(dev.rubentxu.pipeline.v2.dsl.StepSpec.CredentialsBinding.string("pr-status-token", "SCM_TOKEN")) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        sha=§(git -C "§PR_WORK_DIR/project" rev-parse HEAD)
                        curl -fsS -X POST -H "Authorization: Bearer §SCM_TOKEN" -H "Accept: application/vnd.github+json" \
                          "§PR_STATUS_API/§sha" \
                          -d '{"state":"success","context":"pipelinek/pr","description":"unit suite passed"}' > /dev/null
                        echo status-reported=§sha
                    """))
                }
            }
        }
    }
}
