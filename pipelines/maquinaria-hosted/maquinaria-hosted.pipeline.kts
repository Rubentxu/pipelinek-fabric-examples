// Ejemplo alojado de maquinaria Jenkins (timeout, retry, post y parámetros tipados).
//
// Es un inlineScript de un job PipelineKFlowDefinition de Jenkins/Fabric: corre
// etapas cortas y deterministas que demuestran solo lo medido en vivo en
// fabric-dev (sonda PKH-677, corridas run-0091 a run-0095) y en la verificación
// desde este mismo fichero. Sin red, sin toolchain y sin secretos: cada etapa
// dura segundos y cada primitiva deja su oráculo en la consola.
//
// Las cuatro primitivas, tal cual se escriben aquí:
//   * parámetros tipados (`parameters {}`): string, boolean y choice. En
//     alojado los declara también el formulario del job (mismos nombres y
//     defectos) y el valor llega al entorno de los pasos `sh` como variable
//     con el mismo nombre. Ojo: `System.getenv` del script NO los ve (medido:
//     NULL); la lectura soportada en alojado es la del shell.
//   * `retry(n) { }`: repite el bloque si falla. El paso flaky lleva un
//     contador en el workspace (persiste entre intentos, medido): falla en el
//     intento 1 y pasa en el 2.
//   * `timeout(t, "SECONDS") { }`: corta el paso a los t segundos. Aquí duerme
//     30 s con timeout de 2 s: la consola nombra el corte
//     (`failed [RESOURCE]: durable shell timed out`) y `catchError` con
//     `buildResult = "SUCCESS"` pliega ese fallo para que la corrida siga y
//     cierre SUCCESS con la etapa degradada a la vista. Sin `catchError`, el
//     mismo timeout tumba la etapa y la corrida (medido en sonda).
//   * `post { }` de pipeline: `always` corre siempre; `success` solo si la
//     corrida cierra SUCCESS y `failure` solo si cierra FAILURE. Cada bloque
//     deja su marcador en la consola, que es el oráculo de este ejemplo.
//
// Dos corridas (el formulario manda): con MAQ_FAIL=false la corrida termina
// SUCCESS y con MAQ_FAIL=true la etapa fallo-controlado sale con código 1 y la
// corrida termina FAILURE, con post/always presente en ambas.
//
// Requiere una plantilla de flota cualquiera con shell (en fabric-dev, la base
// `worker`: su entorno de plantilla va vacío, este script no lee
// System.getenv para configurar nada). Detalle y límites: README.md de este
// directorio y manifiesto gemelo maquinaria-hosted.pipeline.yaml.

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
            // en el workspace: si no persistiera entre intentos, retry(3)
            // agotaría los intentos y la etapa saldría FAILURE.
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
            // paso y lo nombra en la consola; catchError pliega el fallo a
            // SUCCESS de corrida (la etapa queda en SUCCESS en el resumen de
            // Jenkins, pero el paso FAILED por timeout se ve en la consola).
            catchError(buildResult = "SUCCESS") {
                timeout(2, "SECONDS") {
                    sh("echo timeout-fixture: durmiendo 30s con timeout de 2s; sleep 30")
                }
            }
            sh("echo timeout-fixture-continued")
        }
        stage("fallo-controlado") {
            // Con MAQ_FAIL=false no hace nada; con true sale con código 1 a
            // propósito, para mostrar post/failure en la segunda corrida.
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
