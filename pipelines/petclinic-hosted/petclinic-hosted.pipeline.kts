// Ejemplo alojado de PetClinic (Maven) para un job inline de Jenkins/Fabric.
//
// Es el script probado en vivo en fabric-dev (job ejemplo-pipeline-real,
// PKH-664, versionado en PKH-672) escrito para correr como inlineScript de
// un PipelineKFlowDefinition: a diferencia del canónico
// ../petclinic-maven.pipeline.kts, no lee System.getenv, no declara perfiles
// y no fija el commit de upstream (clona la rama main y registra el commit
// que midió). Para la vía `pipelinek run` local con manifiesto, usa el
// canónico; este es el ejemplo de las ocho etapas de Jenkins (checkout,
// compile, unit-tests, quality-gate en paralelo, package, stash-restore,
// report, summary) tal cual se usa en alojado.
//
// Requiere una plantilla de flota con toolchain Maven/JDK y git (en
// fabric-dev, worker-maven, con el entorno de plantilla vacío: este script
// no necesita variables) y salida a github.com y Maven Central. El jar es
// fino (-Dspring-boot.repackage.skip=true) y el repo local de Maven vive en
// /var/lib/pipelinek/spool/petclinic-hosted porque el scratch tmpfs del
// worker es de 256 MiB. Detalle y límites: README.md de este directorio y
// manifiesto gemelo petclinic-hosted.pipeline.yaml.

pipeline {
    stages {
        stage("checkout") {
            sh("""
                set -eu
                mkdir -p ejemplo-home ejemplo-work
                rm -rf ejemplo-work/project
                git clone --quiet https://github.com/spring-projects/spring-petclinic.git ejemplo-work/project
                cd ejemplo-work/project
                git rev-parse HEAD > ../commit.txt
                git branch --show-current > ../branch.txt
                date +%s > ../start.epoc
                echo source-commit=${'$'}(cat ../commit.txt)
                echo source-branch=${'$'}(cat ../branch.txt)
                ls mvnw pom.xml
            """.trimIndent())
        }
        stage("compile") {
            sh("""
                set -eu
                export HOME=${'$'}(pwd)/ejemplo-home
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR=/var/lib/pipelinek/spool/petclinic-hosted/tmp
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p ${'$'}HOME ${'$'}TMPDIR /var/lib/pipelinek/spool/petclinic-hosted/m2
                cd ejemplo-work/project
                if ! ./mvnw -B -ntp -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 compile > ../compile.log 2>&1; then
                  tail -60 ../compile.log
                  exit 1
                fi
                echo compile=ok
                grep -E "BUILD SUCCESS|Compiling [0-9]+ source" ../compile.log | tail -2
            """.trimIndent())
        }
        stage("unit-tests") {
            sh("""
                set -eu
                export HOME=${'$'}(pwd)/ejemplo-home
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR=/var/lib/pipelinek/spool/petclinic-hosted/tmp
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p ${'$'}HOME ${'$'}TMPDIR /var/lib/pipelinek/spool/petclinic-hosted/m2
                cd ejemplo-work/project
                if ! ./mvnw -B -ntp -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 test -Dtest='!MySqlIntegrationTests' -DfailIfNoTests=false > ../unit.log 2>&1; then
                  tail -60 ../unit.log
                  exit 1
                fi
                line=${'$'}(grep -E '^\[INFO\] Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+${'$'}' ../unit.log | tail -1)
                if [ -z "${'$'}line" ]; then
                  echo "no se encontro la linea de resumen de tests en el log" >&2
                  exit 1
                fi
                echo "unit-summary: ${'$'}line"
                printf '%s\n' "${'$'}line" > ../unit-summary.txt
                n=${'$'}(ls target/surefire-reports/TEST-*.xml | wc -l)
                echo informes-junit=${'$'}n
                printf 'informes=%s\n' "${'$'}n" >> ../unit-summary.txt
                echo "${'$'}line" | grep -q "Failures: 0, Errors: 0" || { echo "unit-tests fallaron: hay failures o errors" >&2; exit 1; }
                echo "${'$'}line" | grep -Eq 'Tests run: [1-9][0-9]*' || { echo "unit-tests: no se ejecuto ningun test" >&2; exit 1; }
            """.trimIndent())
            publishJUnitReports(artifacts = "ejemplo-work/project/target/surefire-reports/TEST-*.xml")
        }
        stage("quality-gate") {
            parallel {
                branch("sin-secretos") {
                    sh("""
                        set -eu
                        cd ejemplo-work/project
                        if grep -RInE --exclude-dir=.git --exclude-dir=target -e 'PRIVATE KEY-----' -e 'AKIA[0-9A-Z]{16}' . > ../secret-scan.txt 2>&1; then
                          echo "quality-gate=FAIL se encontraron posibles secretos en el fuente:"
                          cat ../secret-scan.txt
                          exit 1
                        fi
                        echo quality-gate-secretos=ok sin claves privadas ni claves de acceso AWS en el fuente
                    """.trimIndent())
                }
                branch("conteo-informes") {
                    sh("""
                        set -eu
                        cd ejemplo-work/project
                        n=${'$'}(ls target/surefire-reports/TEST-*.xml | wc -l)
                        echo quality-gate-informes-junit=${'$'}n
                        if [ "${'$'}n" = "0" ]; then
                          echo "quality-gate=FAIL no hay informes JUnit que publicar" >&2
                          exit 1
                        fi
                        grep -Eq 'Tests run: [0-9]+, Failures: 0, Errors: 0' ../unit-summary.txt || { echo "quality-gate=FAIL el resumen de tests no declara cero fallos ni errores" >&2; exit 1; }
                        grep -Eq 'Tests run: [1-9][0-9]*' ../unit-summary.txt || { echo "quality-gate=FAIL no se ejecuto ningun test" >&2; exit 1; }
                        echo quality-gate-conteo=ok
                    """.trimIndent())
                }
            }
        }
        stage("package") {
            sh("""
                set -eu
                export HOME=${'$'}(pwd)/ejemplo-home
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR=/var/lib/pipelinek/spool/petclinic-hosted/tmp
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p ${'$'}HOME ${'$'}TMPDIR /var/lib/pipelinek/spool/petclinic-hosted/m2
                cd ejemplo-work/project
                if ! ./mvnw -B -ntp -Djava.io.tmpdir=${'$'}TMPDIR -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 package -DskipTests -Dspring-boot.repackage.skip=true > ../package.log 2>&1; then
                  tail -60 ../package.log
                  exit 1
                fi
                echo package=ok
                grep -E "BUILD SUCCESS" ../package.log | tail -1
                mkdir -p ../dist
                cp target/*.jar ../dist/
                cd ../dist
                sha256sum *.jar > checksum.txt
                cat checksum.txt
                ls -lh
            """.trimIndent())
            archiveArtifacts("ejemplo-work/dist/*.jar")
            stash(name = "petclinic-hosted-dist", includes = "ejemplo-work/dist/**")
        }
        stage("stash-restore") {
            sh("set -eu; rm -rf ejemplo-work/dist; echo dist-borrado-antes-de-unstash; ls ejemplo-work")
            unstash(name = "petclinic-hosted-dist")
            sh("""
                set -eu
                cd ejemplo-work/dist
                sha256sum -c checksum.txt
                echo stash-unstash-checksum=ok
                ls -lh
            """.trimIndent())
        }
        stage("report") {
            sh("""
                set -eu
                mkdir -p ejemplo-work/report
                commit=${'$'}(cat ejemplo-work/commit.txt)
                branch=${'$'}(cat ejemplo-work/branch.txt)
                unit=${'$'}(head -1 ejemplo-work/unit-summary.txt)
                jar=${'$'}(ls ejemplo-work/dist/*.jar)
                jarname=${'$'}(basename "${'$'}jar")
                jarsha=${'$'}(cut -d' ' -f1 ejemplo-work/dist/checksum.txt)
                jarsize=${'$'}(wc -c < "${'$'}jar")
                start=${'$'}(cat ejemplo-work/start.epoc)
                now=${'$'}(date +%s)
                dur=${'$'}((${'$'}now - ${'$'}start))
                cat > ejemplo-work/report/index.html <<EOF
                <!DOCTYPE html>
                <html lang="es">
                <head><meta charset="utf-8"><title>PetClinic alojado - informe del build</title></head>
                <body>
                <h1>Pipeline de ejemplo alojado de PetClinic</h1>
                <ul>
                <li>Proyecto: spring-petclinic (https://github.com/spring-projects/spring-petclinic)</li>
                <li>Commit: ${'$'}commit (rama ${'$'}branch)</li>
                <li>Tests: ${'$'}unit</li>
                <li>Artefacto: ${'$'}jarname (${'$'}jarsize bytes)</li>
                <li>SHA-256 del artefacto: ${'$'}jarsha</li>
                <li>Quality gate: verde (sin secretos obvios; conteo de informes JUnit coherente)</li>
                <li>Stash/unstash: checksum verificado tras borrar dist y restaurar con unstash</li>
                <li>Nota: jar sin repackage fat de Spring Boot en este worker (limite de 256M del tmpfs de control); ver informe.</li>
                <li>Duracion hasta este informe: ${'$'}dur segundos</li>
                </ul>
                <p>Etapas: checkout, compile, unit-tests, quality-gate (parallel), package, stash-restore, report, summary.</p>
                </body>
                </html>
                EOF
                echo informe-report-ok duracion-seg=${'$'}dur
                ls -lh ejemplo-work/report/
            """.trimIndent())
            publishHTML(name = "petclinic-hosted", reportDir = "ejemplo-work/report", reportFiles = "index.html")
        }
        stage("summary") {
            echo("petclinic-hosted SUMMARY OK: checkout, compile, tests, quality-gate, package, stash-restore, report y summary en verde")
            sh("set -eu; ls -lh ejemplo-work/dist/; cat ejemplo-work/dist/checksum.txt; head -1 ejemplo-work/unit-summary.txt")
        }
    }
}
