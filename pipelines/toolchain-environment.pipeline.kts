// A tool pinned by identity and a reusable environment pinned by reference, with no image per combination.

import dev.rubentxu.pipeline.v2.domain.Digest
import dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference
import dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement

pipeline {
    val activeProfile: String = System.getenv("TOOLCHAIN_PROFILE") ?: "quick"

    fun shellQuoted(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun bash(text: String): String = text.trimIndent().replace('§', '$')

    stages {
        stage("prepare") {
            if (activeProfile !in setOf("quick", "developer", "real-ci")) {
                sh("echo ${shellQuoted("refused: the profile '$activeProfile' is not quick, developer or real-ci")} >&2; exit 2")
            } else {
                sh(
                    "echo profile=${shellQuoted(activeProfile)}" +
                        " distribution=fabric-0.10.0 pipelinek-0.108.0" +
                        " tool=yq version=4.53.3" +
                        " digest=sha256:d0fa928b36e407686192e0bc3cd686590b9244b0687ed39699650240955bee5e" +
                        " environment=toolchain-demo revision=1" +
                        " lock=sha256:0c9b47183c154e91a3f8ab7adac6a8d47c05d1d0f13fc12831ab5117c6eef476",
                )
            }
        }
        stage("tools") {
            withTools(ToolRequirement("yq", "4.53.3", Digest("sha256:d0fa928b36e407686192e0bc3cd686590b9244b0687ed39699650240955bee5e"))) {
                sh(bash("""
                    set -eu
                    yq --version
                    echo "yq-at=§(command -v yq)"
                    out=§(printf 'example: toolchain\nenabled: true\n' | yq '.example')
                    [ "§out" = "toolchain" ] || { echo "unexpected output: §out" >&2; exit 1; }
                    echo "tools-scope=ok output=§out"
                """))
            }
        }

        // Product gap: the Fabric 0.10.0 seal predates no-credential tool negotiation, so the worker run waits for its reseal.
        stage("environment") {
            withEnvironment(EnvironmentReference(name = "toolchain-demo", revision = "1", lock = Digest("sha256:0c9b47183c154e91a3f8ab7adac6a8d47c05d1d0f13fc12831ab5117c6eef476"))) {
                sh(bash("""
                    set -eu
                    yq --version
                    echo "reuse=§TOOLCHAIN_REUSE example-name=§TOOLCHAIN_EXAMPLE"
                    [ "§TOOLCHAIN_REUSE" = "pinned-environment" ] || { echo "the pinned environment did not publish its variables" >&2; exit 1; }
                    out=§(printf 'enabled: true\n' | yq '.enabled')
                    [ "§out" = "true" ] || { echo "unexpected output: §out" >&2; exit 1; }
                    echo "environment-scope=ok output=§out"
                """))
            }
        }
    }
}
