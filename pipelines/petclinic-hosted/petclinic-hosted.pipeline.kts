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
                export HOME=${'$'}(pwd)/ejemplo-home
                export MAVEN_USER_HOME=${'$'}HOME/.m2
                export TMPDIR=/var/lib/pipelinek/spool/petclinic-hosted/tmp
                export MAVEN_OPTS="-Duser.home=${'$'}HOME -Djava.io.tmpdir=${'$'}TMPDIR"
                mkdir -p ${'$'}HOME ${'$'}TMPDIR /var/lib/pipelinek/spool/petclinic-hosted/m2
                cd ejemplo-work/project
                ./mvnw -B -ntp -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 compile
                echo compile=ok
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
                suite_status=0
                ./mvnw -B -ntp -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 test -Dtest='!MySqlIntegrationTests' -DfailIfNoTests=false || suite_status=${'$'}?
                xml_present=no; xml_files=0
                for report in target/surefire-reports/TEST-*.xml; do
                  if [ -f "${'$'}report" ]; then xml_present=yes; xml_files=${'$'}((xml_files + 1)); fi
                done
                xml_counts=$(python3 - target/surefire-reports <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  try:
                    root = ET.parse(path).getroot()
                    if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                      raise ValueError('root is not testsuite: ' + root.tag)
                    counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  except Exception as exc:
                    print('unparseable surefire report ' + path + ': ' + str(exc), file=sys.stderr)
                    sys.exit(1)
                  for i, count in enumerate(counts):
                    totals[i] += count
                print(*totals)
                PY
                ) || xml_counts=invalid
                verdict=0
                if [ "${'$'}suite_status" != "0" ]; then
                  echo "Maven failed. See the preceding output." >&2
                  verdict=1
                elif [ "${'$'}xml_counts" = "invalid" ]; then
                  echo "the unit report is not readable XML" >&2
                  verdict=1
                elif [ "${'$'}xml_present" = "no" ]; then
                  echo "the unit suite wrote no surefire XML" >&2
                  verdict=1
                else
                  set -- ${'$'}xml_counts
                  echo unit-tests=${'$'}1 unit-failures=${'$'}2 unit-errors=${'$'}3 unit-skipped=${'$'}4
                  if [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ] || [ "${'$'}1" = "0" ] || [ "${'$'}4" = "${'$'}1" ]; then
                    verdict=1
                  fi
                fi
                echo informes-junit=${'$'}xml_files
                printf '%s\n' "${'$'}verdict" > target/surefire-reports/verdict
            """.trimIndent())
            publishJUnitReports(artifacts = "ejemplo-work/project/target/surefire-reports/TEST-*.xml")
            sh("""
                set -eu
                verdict=${'$'}(cat ejemplo-work/project/target/surefire-reports/verdict 2>/dev/null || echo no-verdict)
                if [ "${'$'}verdict" = "no-verdict" ]; then
                  echo "unit-tests left no verdict: the stage broke before publication" >&2
                  exit 1
                fi
                if [ "${'$'}verdict" != "0" ]; then
                  echo "unit-tests failed: its real XML is published above" >&2
                  exit 1
                fi
                echo unit-tests=ok
            """.trimIndent())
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
                        counts=$(python3 - target/surefire-reports <<'PY'
                        import glob, os, sys
                        from xml.etree import ElementTree as ET
                        totals = [0, 0, 0, 0]
                        files = sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml')))
                        for path in files:
                          try:
                            root = ET.parse(path).getroot()
                            if root.tag.rsplit('}', 1)[-1] != 'testsuite':
                              raise ValueError('root is not testsuite: ' + root.tag)
                            counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                          except Exception as exc:
                            print('unparseable surefire report ' + path + ': ' + str(exc), file=sys.stderr)
                            sys.exit(1)
                          for i, count in enumerate(counts):
                            totals[i] += count
                        print(*totals, len(files))
                        PY
                        ) || { echo "quality-gate=FAIL informes JUnit ilegibles" >&2; exit 1; }
                        set -- ${'$'}counts
                        echo quality-gate-informes-junit=${'$'}5
                        if [ "${'$'}5" = "0" ]; then
                          echo "quality-gate=FAIL no hay informes JUnit que publicar" >&2
                          exit 1
                        fi
                        if [ "${'$'}1" = "0" ] || [ "${'$'}2" != "0" ] || [ "${'$'}3" != "0" ]; then
                          echo "quality-gate=FAIL el XML de tests no declara tests ejecutados sin fallos ni errores" >&2
                          exit 1
                        fi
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
                ./mvnw -B -ntp -Djava.io.tmpdir=${'$'}TMPDIR -Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2 package -DskipTests -Dspring-boot.repackage.skip=true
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
                unit=$(python3 - ejemplo-work/project/target/surefire-reports <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  root = ET.parse(path).getroot()
                  counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  for i, count in enumerate(counts):
                    totals[i] += count
                print('Tests run: %d, Failures: %d, Errors: %d, Skipped: %d' % tuple(totals))
                PY
                )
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
            sh("""
                set -eu
                ls -lh ejemplo-work/dist/
                cat ejemplo-work/dist/checksum.txt
                python3 - ejemplo-work/project/target/surefire-reports <<'PY'
                import glob, os, sys
                from xml.etree import ElementTree as ET
                totals = [0, 0, 0, 0]
                for path in sorted(glob.glob(os.path.join(sys.argv[1], 'TEST-*.xml'))):
                  root = ET.parse(path).getroot()
                  counts = [int(root.attrib.get(name, '0') or '0') for name in ('tests', 'failures', 'errors', 'skipped')]
                  for i, count in enumerate(counts):
                    totals[i] += count
                print('Tests run: %d, Failures: %d, Errors: %d, Skipped: %d' % tuple(totals))
                PY
            """.trimIndent())
        }
    }
}
