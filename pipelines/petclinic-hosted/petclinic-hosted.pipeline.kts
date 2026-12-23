// Ejemplo alojado de PetClinic (Maven) para un job inline de Jenkins/Fabric.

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
                workspace_root=${'$'}(pwd)
                export HOME="${'$'}workspace_root/ejemplo-home"
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR="${'$'}workspace_root/ejemplo-work/tmp"
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p "${'$'}HOME" "${'$'}TMPDIR" "${'$'}workspace_root/ejemplo-work/m2"
                cd ejemplo-work/project
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}workspace_root/ejemplo-work/m2" compile
                echo compile=ok
            """.trimIndent())
        }
        stage("unit-tests") {
            sh("""
                set -eu
                workspace_root=${'$'}(pwd)
                export HOME="${'$'}workspace_root/ejemplo-home"
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR="${'$'}workspace_root/ejemplo-work/tmp"
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p "${'$'}HOME" "${'$'}TMPDIR" "${'$'}workspace_root/ejemplo-work/m2"
                cd ejemplo-work/project
                # Isolate this attempt before Maven runs: surefire does not clear
                # target/surefire-reports between invocations, so a retry would
                # publish the previous attempt's XML as this one's. Move it aside
                # under stale-reports/ for inspection, never delete it.
                stale_reports="${'$'}workspace_root/ejemplo-work/stale-reports/unit-tests"
                mkdir -p "${'$'}stale_reports"
                stale_attempt=${'$'}(mktemp -d "${'$'}stale_reports/attempt.XXXXXXXX")
                if [ -d target/surefire-reports ]; then
                  mv target/surefire-reports "${'$'}stale_attempt/surefire-reports"
                fi
                # Maven runs direct, its status captured; the native publication
                # after this step publishes every TEST-*.xml and only after
                # publishing renders the verdict (failOnFailure), so nothing here
                # counts tests or writes a verdict file.
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local="${'$'}workspace_root/ejemplo-work/m2" test -Dtest='!MySqlIntegrationTests' -DfailIfNoTests=false || suite_status=${'$'}?
                echo unit-maven-status=${'$'}suite_status
            """.trimIndent())
            publishJUnitReports(artifacts = "ejemplo-work/project/target/surefire-reports/TEST-*.xml", failOnFailure = true)
        }
        stage("quality-gate") {
            // The report count that used to live here is retired: the native
            // publication in unit-tests already judged the reports (failOnFailure)
            // before this stage runs, so counting them again would only duplicate it.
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
        stage("package") {
            sh("""
                set -eu
                workspace_root=${'$'}(pwd)
                export HOME="${'$'}workspace_root/ejemplo-home"
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR="${'$'}workspace_root/ejemplo-work/tmp"
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p "${'$'}HOME" "${'$'}TMPDIR" "${'$'}workspace_root/ejemplo-work/m2"
                cd ejemplo-work/project
                ./mvnw -B -ntp -Djava.io.tmpdir=${'$'}TMPDIR -Dmaven.repo.local="${'$'}workspace_root/ejemplo-work/m2" package -DskipTests -Dspring-boot.repackage.skip=true
                echo package=ok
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
                <li>Tests: informes JUnit publicados en unit-tests (publicacion nativa con veredicto)</li>
                <li>Artefacto: ${'$'}jarname (${'$'}jarsize bytes)</li>
                <li>SHA-256 del artefacto: ${'$'}jarsha</li>
                <li>Quality gate: verde (sin secretos obvios en el fuente)</li>
                <li>Stash/unstash: checksum verificado tras borrar dist y restaurar con unstash</li>
                <li>Nota: jar sin repackage fat de Spring Boot en este worker (limite de 256M del tmpfs de control); ver informe.</li>
                <li>Duracion hasta este informe: ${'$'}dur segundos</li>
                </ul>
                <p>Etapas: checkout, compile, unit-tests, quality-gate, package, stash-restore, report, summary.</p>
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
            sh("""
                set -eu
                ls -lh ejemplo-work/dist/
                cat ejemplo-work/dist/checksum.txt
            """.trimIndent())
        }
    }
}
