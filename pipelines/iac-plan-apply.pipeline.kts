// The infrastructure-as-code pipeline: validate, plan, policy check, human approval, apply.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `iac-plan-apply.pipeline.yaml`. Nothing here names a cloud, a
// cluster or a credential.
//
// **What it shows.** A Terraform module is formatted-checked and validated, planned into a saved
// plan file, and the plan is read back as JSON: a plan that would DESTROY anything is refused by
// the policy stage before a person is asked. The saved plan, its text and its JSON are archived.
// Then `input` asks a person to approve THAT plan, and `apply` applies exactly the saved plan file
// (never a fresh plan): what was approved is what is applied. A last stage checks the effect.
//
// **The module is a minimal replica, written by the pipeline.** It uses only Terraform's built-in
// `terraform_data` resource and a `local-exec` provisioner that writes a marker file: no provider
// is downloaded, no cloud is touched, and the run is the same on every machine that has the
// `terraform` binary. There is no upstream project to clone; the replica is the module text in the
// prepare stage. There is also no image: an infrastructure change builds none.
//
// **The profile says which stages run.** `quick` validates and plans; `developer` adds the policy
// check and the archived plan; `real-ci` adds the approval and the apply. A worker without
// `terraform` says `NOT_RUN` with `terraform-not-installed` for each stage: nothing is simulated.
//
// **Nothing is applied unless the run declares it.** `IAC_APPLY=true` is required, and the state is
// local to the work directory of the run (a remote backend is the operator's choice, not this
// example's).
//
// **Product gap (declared, not simulated).** `input` can ask a yes or no; it cannot show the plan
// as a diff in the question or carry a value back: the approver reads the archived plan text and
// the stage log. A Kubernetes-manifests variant needs a cluster and is not part of this example.
//
// Run: pipelinek run iac-plan-apply.pipeline.kts (with the manifest's values in the environment)

pipeline {
    val exportedVariables = listOf(
        "IAC_PROFILE", "IAC_WORK_DIR", "IAC_APPLY", "IAC_ENVIRONMENT", "IAC_APPROVAL_SECONDS",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "validate", "plan"),
        "developer" to setOf("prepare", "validate", "plan", "policy", "archive"),
        "real-ci" to setOf("prepare", "validate", "plan", "policy", "archive", "approve", "apply", "verify"),
    )

    val applyingStages = setOf("apply", "verify")

    val activeProfile: String = System.getenv("IAC_PROFILE") ?: ""
    val applyEnabled: Boolean = activeProfile == "real-ci" && System.getenv("IAC_APPLY") == "true"
    val workDir: String = System.getenv("IAC_WORK_DIR") ?: ""
    val approvalSeconds: Int = (System.getenv("IAC_APPROVAL_SECONDS") ?: "").toIntOrNull() ?: 3600

    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        stage in applyingStages && !applyEnabled -> "apply-not-declared"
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

    /** The line every terraform stage starts with: no binary, no stage, and the reason is said. */
    fun needsTerraform(stage: String): String =
        "command -v terraform >/dev/null 2>&1 || { echo $stage=NOT_RUN reason=terraform-not-installed; exit 0; }"

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§IAC_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§IAC_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§IAC_APPLY" in true|false) ;; *) echo "refused: IAC_APPLY must be true or false" >&2; exit 2 ;; esac
                case "§IAC_ENVIRONMENT" in ''|*[!a-z0-9-]*) echo "refused: IAC_ENVIRONMENT is lowercase letters, digits and dashes" >&2; exit 2 ;; esac
                rm -rf "§IAC_WORK_DIR/module"
                mkdir -p "§IAC_WORK_DIR/module"
                cat > "§IAC_WORK_DIR/module/main.tf" <<'MODULE'
                variable "environment" {
                  type = string
                }

                resource "terraform_data" "release_marker" {
                  input = "release-marker-${'$'}{var.environment}"

                  provisioner "local-exec" {
                    command = "echo ${'$'}{self.input} > applied.txt"
                  }
                }

                output "marker" {
                  value = terraform_data.release_marker.input
                }
                MODULE
                echo module-written=§(sha256sum "§IAC_WORK_DIR/module/main.tf" | cut -d' ' -f1) environment=§IAC_ENVIRONMENT apply=§IAC_APPLY
            """))
        }
        stage("validate") {
            sh(stageOrSkip("validate", bash("""
                set -eu
                $loadEnv
                ${needsTerraform("validate")}
                cd "§IAC_WORK_DIR/module"
                terraform fmt -check -diff > "§IAC_WORK_DIR/fmt.log" 2>&1 || { cat "§IAC_WORK_DIR/fmt.log"; echo "the module is not formatted" >&2; exit 1; }
                terraform init -input=false -no-color > "§IAC_WORK_DIR/init.log" 2>&1 || { tail -40 "§IAC_WORK_DIR/init.log"; exit 1; }
                terraform validate -no-color
            """)))
        }
        stage("plan") {
            sh(stageOrSkip("plan", bash("""
                set -eu
                $loadEnv
                ${needsTerraform("plan")}
                cd "§IAC_WORK_DIR/module"
                status=0
                terraform plan -input=false -no-color -detailed-exitcode -var "environment=§IAC_ENVIRONMENT" -out=plan.tfplan > "§IAC_WORK_DIR/plan.txt" 2>&1 || status=§?
                tail -12 "§IAC_WORK_DIR/plan.txt"
                # 0 means no change, 2 means a change to apply; anything else is a failed plan.
                case "§status" in 0|2) echo plan-exit=§status ;; *) echo "the plan failed" >&2; exit 1 ;; esac
                terraform show -json plan.tfplan > "§IAC_WORK_DIR/plan.json"
            """)))
        }
        stage("policy") {
            sh(stageOrSkip("policy", bash("""
                set -eu
                $loadEnv
                [ -f "§IAC_WORK_DIR/plan.json" ] || { echo policy=NOT_RUN reason=no-plan-was-made; exit 0; }
                # The plan is data: a destroy action in it is a decision no pipeline takes alone.
                if grep -Eq '"actions": ?\["(delete|delete","create|create","delete)"\]' "§IAC_WORK_DIR/plan.json"; then
                  echo "refused: the plan would destroy a resource" >&2; exit 1
                fi
                echo policy=ok no-destroy-in-plan
            """)))
        }
        stage("archive") {
            sh(stageOrSkip("archive", bash("""
                set -eu
                $loadEnv
                [ -f "§IAC_WORK_DIR/plan.json" ] || { echo archive=NOT_RUN reason=no-plan-was-made; exit 0; }
                mkdir -p artifacts
                cp "§IAC_WORK_DIR/plan.txt" "§IAC_WORK_DIR/plan.json" "§IAC_WORK_DIR/module/main.tf" artifacts/
                cp "§IAC_WORK_DIR/module/plan.tfplan" artifacts/
                ( cd artifacts && sha256sum * > SHA256SUMS && cat SHA256SUMS )
            """)))
            if (reasonToSkip("archive") == null) archiveArtifacts("artifacts/**", allowEmptyArchive = true)
        }
        stage("approve") {
            val reason = reasonToSkip("approve")
            if (reason != null) sh("echo approve=NOT_RUN reason=$reason") else {
                // The approver reads artifacts/plan.txt and the plan stage log; the answer is a yes or a no.
                input("Apply the saved plan (artifacts/plan.txt) to ${System.getenv("IAC_ENVIRONMENT") ?: ""}?", id = "approve-apply", ok = "Apply", timeoutSeconds = approvalSeconds) {
                    sh("echo plan-approved environment=${System.getenv("IAC_ENVIRONMENT") ?: ""}")
                }
            }
        }
        stage("apply") {
            sh(stageOrSkip("apply", bash("""
                set -eu
                $loadEnv
                ${needsTerraform("apply")}
                cd "§IAC_WORK_DIR/module"
                # Exactly the plan that was approved, never a new one.
                terraform apply -input=false -no-color plan.tfplan
            """)))
        }
        stage("verify") {
            sh(stageOrSkip("verify", bash("""
                set -eu
                $loadEnv
                ${needsTerraform("verify")}
                cd "§IAC_WORK_DIR/module"
                [ "§(cat applied.txt)" = "release-marker-§IAC_ENVIRONMENT" ] || { echo "the effect of the apply is not there" >&2; exit 1; }
                echo applied-marker=§(cat applied.txt) state-resources=§(terraform state list | wc -l)
            """)))
        }
    }
}
