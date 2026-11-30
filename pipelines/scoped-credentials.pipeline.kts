// The credentials pipeline: a secret that exists only inside the block that needs it.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `scoped-credentials.pipeline.yaml`. A secret is never a value
// of the manifest: it is the ID of a credential the operator registered, and the run resolves it
// only inside `withCredentials`.
//
// **What it shows.** spring-petclinic is checked out at a pinned commit, a subset of its unit
// suite runs, and its jar is packaged. Then:
//   * `bind-check` binds a token and a registry login and proves, from inside the step, that (1)
//     they are present, (2) neither the token nor the password was written to the workspace (a
//     leak scan of the files this run produced), and (3) only their LENGTH is printed;
//   * the next step proves the binding is gone: the variables are not in its environment;
//   * `push` (declared, off by default) logs in to the registry with the login, appends the jar to a
//     base image and pushes it, with the password reaching `crane` on a pipe and never on a command line.
// The registry login is two secret texts, the user and the password, and not one user/password
// pair: the credential broker serves no pair kind, and a pair would refuse the run before it starts.
// Masking of a value that IS printed is the console's job and is measured where the console is read
// (the Jenkins build page), not asserted from inside the run that writes it.
//
// **The profile says which stages run.** `quick` builds and tests; `developer` adds the credential
// check (needs the three credentials registered); `real-ci` adds the push. A stage that does not
// run says `NOT_RUN` and why: `credential-check-not-declared` is not a pass.
//
// **Nothing leaves the worker unless the run declares it.** The credential check needs
// `CRED_CHECK=true`, the push needs `CRED_PUBLISH=true` and its registry values.
//
// **Product gap (declared, not simulated).** `post` blocks cannot bind a credential, so nothing
// that needs a secret can run in `post { always }`; and the DSL offers no step to ask whether a
// credential id is registered, so a missing credential is discovered when its binding is opened,
// as a failed step, not as a refusal before the build.
//
// Run: pipelinek run scoped-credentials.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "CRED_PROFILE", "CRED_WORK_DIR", "CRED_SOURCE_URL", "CRED_SOURCE_COMMIT", "CRED_CHECK",
        "CRED_PUBLISH", "CRED_PUSH_REGISTRY", "CRED_REGISTRY_INSECURE", "CRED_IMAGE_REPOSITORY",
        "CRED_IMAGE_TAG", "CRED_BASE_IMAGE",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "unit", "package"),
        "developer" to setOf("prepare", "unit", "package", "bind-check", "binding-gone"),
        "real-ci" to setOf("prepare", "unit", "package", "bind-check", "binding-gone", "push"),
    )

    /** The stages that need a registered credential, and the variable that has to say `true` for each. */
    val declaredBy: Map<String, String> = mapOf(
        "bind-check" to "CRED_CHECK", "binding-gone" to "CRED_CHECK", "push" to "CRED_PUBLISH",
    )

    val activeProfile: String = System.getenv("CRED_PROFILE") ?: ""
    val workDir: String = System.getenv("CRED_WORK_DIR") ?: ""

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

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§CRED_WORK_DIR/home"
                export MAVEN_USER_HOME="§CRED_WORK_DIR/home/.m2"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§CRED_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§CRED_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§CRED_CHECK§CRED_PUBLISH" in truetrue|truefalse|falsetrue|falsefalse) ;; *) echo "refused: CRED_CHECK and CRED_PUBLISH must be true or false" >&2; exit 2 ;; esac
                if [ "§CRED_PUBLISH" = true ] && [ "§CRED_PROFILE" = real-ci ]; then
                  missing=""
                  [ -n "§CRED_PUSH_REGISTRY" ] || missing="§missing CRED_PUSH_REGISTRY"
                  [ -n "§CRED_IMAGE_TAG" ] || missing="§missing CRED_IMAGE_TAG"
                  [ -n "§CRED_BASE_IMAGE" ] || missing="§missing CRED_BASE_IMAGE"
                  [ -z "§missing" ] || { echo "refused: publication is enabled and the run does not declare:§missing" >&2; exit 2; }
                fi
                mkdir -p "§CRED_WORK_DIR/home"
                cd "§CRED_WORK_DIR"
                rm -rf project
                git clone --quiet "§CRED_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§CRED_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§CRED_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                echo source-commit=§(git rev-parse HEAD) profile=§CRED_PROFILE
            """))
        }
        stage("unit") {
            sh(stageOrSkip("unit", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                mkdir -p "§workspace/junit-reports/unit"
                cd "§CRED_WORK_DIR/project"
                status=0
                ./mvnw -B -Dmaven.repo.local="§CRED_WORK_DIR/m2" test -Dtest='ValidatorTests,OwnerTests,VetTests,PetValidatorTests' -DfailIfNoTests=false > "§CRED_WORK_DIR/unit.log" 2>&1 || status=§?
                { echo '<testsuites>'
                  for report in target/surefire-reports/TEST-*.xml; do
                    [ -f "§report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "§report"
                  done
                  echo '</testsuites>'
                } > "§workspace/junit-reports/unit/junit.xml"
                [ "§status" = "0" ] || tail -40 "§CRED_WORK_DIR/unit.log"
                echo "§status" > "§workspace/junit-reports/unit/verdict"
            """)))
            if (reasonToSkip("unit") == null) junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
            sh(stageOrSkip("unit", bash("""
                set -eu
                [ "§(cat junit-reports/unit/verdict 2>/dev/null || echo none)" = "0" ] || { echo "the unit suite failed" >&2; exit 1; }
                echo unit=ok
            """)))
        }
        stage("package") {
            sh(stageOrSkip("package", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§CRED_WORK_DIR/project"
                ./mvnw -B -q -Dmaven.repo.local="§CRED_WORK_DIR/m2" -DskipTests package > "§CRED_WORK_DIR/package.log" 2>&1 || { tail -40 "§CRED_WORK_DIR/package.log"; exit 1; }
                mkdir -p "§workspace/artifacts"
                cp target/*.jar "§workspace/artifacts/"
                echo packaged=§(sha256sum "§workspace"/artifacts/*.jar | cut -d' ' -f1)
            """)))
            if (reasonToSkip("package") == null) archiveArtifacts("artifacts/**")
        }
        stage("bind-check") {
            val reason = reasonToSkip("bind-check")
            if (reason != null) sh("echo bind-check=NOT_RUN reason=$reason") else {
                withCredentials(
                    listOf(
                        StepSpec.CredentialsBinding.string("scoped-demo-token", "DEMO_TOKEN"),
                        StepSpec.CredentialsBinding.string("scoped-registry-user", "REG_USER"),
                        StepSpec.CredentialsBinding.string("scoped-registry-password", "REG_PASS"),
                    ),
                ) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        [ -n "§DEMO_TOKEN" ] && [ -n "§REG_USER" ] && [ -n "§REG_PASS" ] || { echo "a bound credential is empty" >&2; exit 1; }
                        # Only the shape of a secret is printed, never the value.
                        echo token-length=§{#DEMO_TOKEN} registry-user-length=§{#REG_USER} password-length=§{#REG_PASS}
                        # The leak scan: no file this run produced holds the token or the password.
                        if grep -rIlF -e "§DEMO_TOKEN" -e "§REG_PASS" . 2>/dev/null | grep -v '^./home/' | grep -q .; then
                          echo "a secret value was written to the workspace" >&2; exit 1
                        fi
                        echo leak-scan=clean
                    """))
                }
            }
        }
        stage("binding-gone") {
            sh(stageOrSkip("binding-gone", bash("""
                set -eu
                # Outside the block the bound variables do not exist.
                [ -z "§{DEMO_TOKEN+x}§{REG_USER+x}§{REG_PASS+x}" ] || { echo "a credential variable outlived its block" >&2; exit 1; }
                echo binding-gone=ok
            """)))
        }
        stage("push") {
            val reason = reasonToSkip("push")
            if (reason != null) sh("echo push=NOT_RUN reason=$reason") else {
                withCredentials(
                    listOf(
                        StepSpec.CredentialsBinding.string("scoped-registry-user", "REG_USER"),
                        StepSpec.CredentialsBinding.string("scoped-registry-password", "REG_PASS"),
                    ),
                ) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        insecure=""
                        [ "§CRED_REGISTRY_INSECURE" != true ] || insecure="--insecure"
                        # The password reaches crane on standard input, never on a command line.
                        printf '%s' "§REG_PASS" | crane auth login §insecure "§CRED_PUSH_REGISTRY" -u "§REG_USER" --password-stdin
                        image="§CRED_PUSH_REGISTRY/§CRED_IMAGE_REPOSITORY:§CRED_IMAGE_TAG"
                        layer="§CRED_WORK_DIR/layer"
                        rm -rf "§layer"; mkdir -p "§layer/app"
                        cp artifacts/*.jar "§layer/app/app.jar"
                        tar -cf "§layer/layer.tar" -C "§layer" app
                        crane append §insecure -b "§CRED_BASE_IMAGE" -f "§layer/layer.tar" -t "§image"
                        echo pushed-digest=§(crane digest §insecure "§image")
                    """))
                }
            }
        }
    }
}
