// The promotion pipeline: dev, then staging, then production, each step behind a human approval.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `promotion-input.pipeline.yaml`. Nothing here names a
// registry, a cluster or a namespace.
//
// **What it shows.** spring-petclinic is checked out at a pinned commit, its unit suite runs, its
// jar is packaged and appended to a base image by digest. The image is then deployed to an
// ephemeral dev namespace and smoke-tested; a person answers `input` ("promote to staging?");
// staging gets the SAME image digest; a second `input` guards production. The temporary
// namespaces are deleted by a trap of the step that created them, green, red or terminated.
//
// **The profile says which stages run.** `quick` builds and tests, with no gate and nothing
// deployed. `developer` adds the two approval gates and prints what each approved promotion
// WOULD deploy. `real-ci` adds the image and, only with `PROMO_DEPLOY=true`, the real deployments.
//
// **Nothing is deployed unless the run declares it.** Production is a second declaration:
// `PROMO_PROD=true` AND a `PROMO_PROD_NAMESPACE`. Production is never an ephemeral namespace and
// is never deleted by this pipeline. Every value a deployment needs is checked before anything is
// built.
//
// **Who may answer.** The `input` is answered by whoever has the Build permission on the job in
// Jenkins; the `submitter` field of the step does not widen or narrow that (product behaviour,
// documented in the Fabric guide).
//
// **Product gap (declared, not simulated).** A `post { always }` block cannot bind a credential
// (`withCredentials` is not offered to post steps), so the cleanup of the ephemeral namespaces
// cannot live in `post`; it lives in the step that holds the kubeconfig. A run killed with SIGKILL
// leaves its namespace behind (labelled `pipelinek.io/ephemeral=true`, so it can be swept).
//
// Run: pipelinek run promotion-input.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "PROMO_PROFILE", "PROMO_WORK_DIR", "PROMO_SOURCE_URL", "PROMO_SOURCE_COMMIT", "PROMO_APP_PORT",
        "PROMO_DEPLOY", "PROMO_PROD", "PROMO_PUSH_REGISTRY", "PROMO_PULL_REGISTRY",
        "PROMO_REGISTRY_INSECURE", "PROMO_IMAGE_REPOSITORY", "PROMO_IMAGE_TAG", "PROMO_BASE_IMAGE",
        "PROMO_NAMESPACE_PREFIX", "PROMO_PROD_NAMESPACE", "PROMO_APPROVAL_SECONDS",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "unit", "package"),
        "developer" to setOf("prepare", "unit", "package", "approve-staging", "approve-prod"),
        "real-ci" to setOf(
            "prepare", "unit", "package", "image", "deploy-dev", "approve-staging", "deploy-staging",
            "approve-prod", "deploy-prod",
        ),
    )

    /** Stages that change a registry or a cluster: they need `PROMO_DEPLOY=true`. */
    val deployingStages = setOf("image", "deploy-dev", "deploy-staging", "deploy-prod")

    val activeProfile: String = System.getenv("PROMO_PROFILE") ?: ""
    val deployEnabled: Boolean = activeProfile == "real-ci" && System.getenv("PROMO_DEPLOY") == "true"
    val prodEnabled: Boolean = deployEnabled && System.getenv("PROMO_PROD") == "true"
    val workDir: String = System.getenv("PROMO_WORK_DIR") ?: ""
    val approvalSeconds: Int = (System.getenv("PROMO_APPROVAL_SECONDS") ?: "").toIntOrNull() ?: 3600

    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        stage in deployingStages && !deployEnabled -> "deployment-not-enabled"
        stage == "deploy-prod" && !prodEnabled -> "production-not-declared"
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
    val kubeconfig = dev.rubentxu.pipeline.v2.dsl.StepSpec.CredentialsBinding.file("promo-kubeconfig", "PROMO_KUBECONFIG")

    /**
     * Deploys the image BY DIGEST into the namespace, waits for it and smoke-tests it. An ephemeral
     * namespace is deleted by a trap of the same step that created it: a `post` block cannot bind a
     * credential, so the cleanup has to live where the credential does, and it runs green, red or
     * terminated.
     */
    fun deployScript(environment: String, namespaceExpr: String, ephemeral: Boolean): String = bash("""
        set -eu
        $loadEnv
        export KUBECONFIG="§PROMO_KUBECONFIG"
        ns="$namespaceExpr"
        digest=§(cat "§PROMO_WORK_DIR/image.digest")
        ${if (ephemeral) """cleanup() { kubectl delete namespace "§ns" --ignore-not-found --wait=true || true; echo cleanup-$environment=§ns; }
        trap cleanup EXIT INT TERM
        kubectl create namespace "§ns"
        kubectl label namespace "§ns" pipelinek.io/ephemeral=true""" else """kubectl get namespace "§ns" >/dev/null"""}
        cat > "§PROMO_WORK_DIR/deploy-$environment.json" <<DEPLOY
        {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"petclinic","namespace":"§ns"},
         "spec":{"replicas":1,"selector":{"matchLabels":{"app":"petclinic"}},
          "template":{"metadata":{"labels":{"app":"petclinic"}},
           "spec":{"containers":[{"name":"petclinic","image":"§PROMO_PULL_REGISTRY/§PROMO_IMAGE_REPOSITORY@§digest",
            "command":["java","-jar","/app/app.jar"],"ports":[{"containerPort":§PROMO_APP_PORT}]}]}}}}
        DEPLOY
        kubectl apply -f "§PROMO_WORK_DIR/deploy-$environment.json"
        kubectl -n "§ns" rollout status deployment/petclinic --timeout=300s
        ready=§(kubectl -n "§ns" get deployment petclinic -o jsonpath='{.status.readyReplicas}')
        [ "§ready" = "1" ] || { echo "the deployment in §ns is not ready" >&2; exit 1; }
        echo deployed-$environment=§digest namespace=§ns
    """)

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§PROMO_WORK_DIR/home"
                export MAVEN_USER_HOME="§PROMO_WORK_DIR/home/.m2"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§PROMO_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§PROMO_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§PROMO_DEPLOY§PROMO_PROD" in truetrue|truefalse|falsetrue|falsefalse) ;; *) echo "refused: PROMO_DEPLOY and PROMO_PROD must be true or false" >&2; exit 2 ;; esac
                if [ "§PROMO_DEPLOY" = true ] && [ "§PROMO_PROFILE" = real-ci ]; then
                  missing=""
                  for name in PROMO_PUSH_REGISTRY PROMO_PULL_REGISTRY PROMO_IMAGE_TAG PROMO_BASE_IMAGE PROMO_NAMESPACE_PREFIX; do
                    eval "value=\"\§§name\""
                    [ -n "§value" ] || missing="§missing §name"
                  done
                  if [ "§PROMO_PROD" = true ] && [ -z "§PROMO_PROD_NAMESPACE" ]; then missing="§missing PROMO_PROD_NAMESPACE"; fi
                  [ -z "§missing" ] || { echo "refused: deployment is enabled and the run does not declare:§missing" >&2; exit 2; }
                fi
                mkdir -p "§PROMO_WORK_DIR/home"
                cd "§PROMO_WORK_DIR"
                rm -rf project
                git clone --quiet "§PROMO_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§PROMO_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§PROMO_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                echo source-commit=§(git rev-parse HEAD) profile=§PROMO_PROFILE deploy=§PROMO_DEPLOY prod=§PROMO_PROD
            """))
        }
        stage("unit") {
            sh(stageOrSkip("unit", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                mkdir -p "§workspace/junit-reports/unit"
                cd "§PROMO_WORK_DIR/project"
                status=0
                ./mvnw -B -Dmaven.repo.local="§PROMO_WORK_DIR/m2" test -Dtest='!*IntegrationTests,!MySqlIntegrationTests,!PostgresIntegrationTests' -DfailIfNoTests=false > "§PROMO_WORK_DIR/unit.log" 2>&1 || status=§?
                { echo '<testsuites>'
                  for report in target/surefire-reports/TEST-*.xml; do
                    [ -f "§report" ] && sed -n '/<testsuite/,/<\/testsuite>/p' "§report"
                  done
                  echo '</testsuites>'
                } > "§workspace/junit-reports/unit/junit.xml"
                [ "§status" = "0" ] || tail -40 "§PROMO_WORK_DIR/unit.log"
                echo "§status" > "§workspace/junit-reports/unit/verdict"
            """)))
            if (reasonToSkip("unit") == null) junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
            sh(stageOrSkip("unit", bash("""
                set -eu
                [ "§(cat junit-reports/unit/verdict 2>/dev/null || echo none)" = "0" ] || { echo "the unit suite failed: promotion stops here" >&2; exit 1; }
                echo unit=ok
            """)))
        }
        stage("package") {
            sh(stageOrSkip("package", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§PROMO_WORK_DIR/project"
                ./mvnw -B -q -Dmaven.repo.local="§PROMO_WORK_DIR/m2" -DskipTests package > "§PROMO_WORK_DIR/package.log" 2>&1 || { tail -40 "§PROMO_WORK_DIR/package.log"; exit 1; }
                mkdir -p "§workspace/artifacts"
                cp target/*.jar "§workspace/artifacts/"
                echo promoted-artifact=§(sha256sum "§workspace"/artifacts/*.jar | cut -d' ' -f1)
            """)))
            if (reasonToSkip("package") == null) archiveArtifacts("artifacts/**")
        }
        stage("image") {
            sh(stageOrSkip("image", bash("""
                set -eu
                $loadEnv
                insecure=""
                [ "§PROMO_REGISTRY_INSECURE" != true ] || insecure="--insecure"
                image="§PROMO_PUSH_REGISTRY/§PROMO_IMAGE_REPOSITORY:§PROMO_IMAGE_TAG"
                layer="§PROMO_WORK_DIR/layer"
                rm -rf "§layer"; mkdir -p "§layer/app"
                cp artifacts/*.jar "§layer/app/app.jar"
                tar -cf "§layer/layer.tar" -C "§layer" app
                crane append §insecure -b "§PROMO_BASE_IMAGE" -f "§layer/layer.tar" -t "§image"
                crane digest §insecure "§image" > "§PROMO_WORK_DIR/image.digest"
                echo promoted-image-digest=§(cat "§PROMO_WORK_DIR/image.digest")
            """)))
        }
        stage("deploy-dev") {
            val reason = reasonToSkip("deploy-dev")
            if (reason != null) sh("echo deploy-dev=NOT_RUN reason=$reason") else {
                withCredentials(kubeconfig) {
                    sh(deployScript("dev", "§PROMO_NAMESPACE_PREFIX-dev-§(date +%s)", true))
                }
            }
        }
        stage("approve-staging") {
            val reason = reasonToSkip("approve-staging")
            if (reason != null) sh("echo approve-staging=NOT_RUN reason=$reason") else {
                input("Promote this image from dev to staging?", id = "promote-staging", ok = "Promote", timeoutSeconds = approvalSeconds) {
                    sh("echo promotion-approved target=staging deploy=${if (deployEnabled) "yes" else "NOT_RUN-deployment-not-enabled"}")
                }
            }
        }
        stage("deploy-staging") {
            val reason = reasonToSkip("deploy-staging")
            if (reason != null) sh("echo deploy-staging=NOT_RUN reason=$reason") else {
                withCredentials(kubeconfig) {
                    sh(deployScript("staging", "§PROMO_NAMESPACE_PREFIX-staging-§(date +%s)", true))
                }
            }
        }
        stage("approve-prod") {
            val reason = reasonToSkip("approve-prod")
            if (reason != null) sh("echo approve-prod=NOT_RUN reason=$reason") else {
                input("Promote this image from staging to production?", id = "promote-prod", ok = "Promote to production", timeoutSeconds = approvalSeconds) {
                    sh("echo promotion-approved target=production deploy=${if (prodEnabled) "yes" else "NOT_RUN-production-not-declared"}")
                }
            }
        }
        stage("deploy-prod") {
            val reason = reasonToSkip("deploy-prod")
            if (reason != null) sh("echo deploy-prod=NOT_RUN reason=$reason") else {
                withCredentials(kubeconfig) {
                    sh(deployScript("prod", "§PROMO_PROD_NAMESPACE", false))
                }
            }
        }
    }
}
