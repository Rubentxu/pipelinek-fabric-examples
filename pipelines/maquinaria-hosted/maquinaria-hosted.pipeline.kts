// Ejemplo alojado de maquinaria Jenkins (timeout, retry, post y parámetros tipados).

pipeline {
    parameters {
        string("MAQ_WHO", defaultValue = "mundo")
        boolean("MAQ_FAIL", defaultValue = false)
        choice("MAQ_MODE", listOf("fast", "safe"), defaultValue = "fast")
    }
    stages {
        stage("parametros") {
            // Los valores entregados en el formulario, leídos por el shell.
            sh("echo parametro-who=\$MAQ_WHO")
            sh("echo parametro-fail=\$MAQ_FAIL")
            sh("echo parametro-mode=\$MAQ_MODE")
        }
        stage("reintento") {
            // FIXTURE: falla en el intento 1 y pasa en el 2. El contador vive
            retry(3) {
                sh("""
                    n=0
                    [ -f attempts.txt ] && n=${'$'}(cat attempts.txt)
                    n=${'$'}(expr ${'$'}n + 1)
                    echo "${'$'}n" > attempts.txt
                    echo retry-attempt=${'$'}n
                    [ "${'$'}n" -ge 2 ] || { echo "flaky: fallo a proposito en intento ${'$'}n" >&2; exit 1; }
                    echo retry-passed-attempt=${'$'}n
                """.trimIndent())
            }
        }
        stage("timeout-cortado") {
            // FIXTURE: duerme 30 s con un timeout de 2 s. El timeout corta el
            catchError(buildResult = "SUCCESS") {
                timeout(2, "SECONDS") {
                    sh("echo timeout-fixture: durmiendo 30s con timeout de 2s; sleep 30")
                }
            }
            sh("echo timeout-fixture-continued")
        }
        stage("fallo-controlado") {
            // Con MAQ_FAIL=false no hace nada; con true sale con código 1 a
            sh("echo fallo-controlado-flag=\$MAQ_FAIL; if [ \"\$MAQ_FAIL\" = \"true\" ]; then echo fallo-controlado-on-purpose >&2; exit 1; fi; echo fallo-controlado=skipped-flag-false")
        }
    }
    post {
        always { sh("echo post-always-marker") }
        success { sh("echo post-success-marker") }
        failure { sh("echo post-failure-marker") }
        unstable { sh("echo post-unstable-marker") }
    }
}
