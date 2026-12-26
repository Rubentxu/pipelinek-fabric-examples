# pipelinek-fabric-examples

Canonical PipelineK Fabric examples. Pipelines live under `pipelines/`.

License: Apache-2.0 (see LICENSE).

## Publicación explícita de informes JUnit (PKH-355, migrada a `junit.results` en PKH-403)

The three JVM/JS/Python references (`petclinic-maven`, `typescript`, `fastapi`) publish the **real**
JUnit XML of every suite they run, **even when that suite fails**, as an explicit publication:

**PetClinic left this pattern in PKH-974 (U05).** `petclinic-maven` and `petclinic-hosted` no longer
stage or aggregate surefire XML, declare no `junit.results`, write no verdict marker and count nothing
in shell: each suite publishes its real `target/surefire-reports/TEST-*.xml` in its own stage with
`publishJUnitReports(..., failOnFailure = true)` (containers: `required = false`), which publishes
first and renders the verdict after (pipeline-kotlin PKH-973). The steps below still describe
`typescript` and `fastapi`.

1. The tool writes its own report at its real path — the suite's exit code never gates the write:
   - **Maven surefire** (petclinic): `target/surefire-reports/TEST-*.xml` (one file per test class);
   - **Vitest/Jest junit reporter** (typescript): `--reporter=junit --outputFile.junit=$TS_WORK_DIR/reports/<suite>/junit.xml`;
   - **pytest** (fastapi): `--junitxml=$FASTAPI_WORK_DIR/reports/<suite>/junit.xml`.
2. The test stage stages those files into the workspace under the ONE declared path
   `junit-reports/<suite>/junit.xml` — surefire's per-class XMLs are aggregated into it (a nested
   `<testsuite>` per class inside a `<testsuites>` root) — and records the verdict in
   `junit-reports/<suite>/verdict`; the stage step itself exits green.
3. The DSL declares `junitResults("junit-reports/<suite>/junit.xml", ".", failOnFailure = false)`
   inside the same stage, before the verdict is replayed. The SDK's official `junit` plugin
   (`junit.results`, shipped with pipeline-kotlin 0.97.0) reads THE declared path — no `*.xml`
   name-glob decides coverage — verifies it parses as junit-xml, and records the declared totals as
   a typed receipt. A report that is missing or is not junit-xml never passes.
4. A last step replays the verdict from the marker and fails the stage if the suite failed. The run
   stays red for the suite failure; only its *order* changed: publish first, fail second.

A suite the profile does not run stages no XML and archives nothing: publication never invents a
result. A suite the *environment* did not run (integration under no reachable database, containers
under no container engine) stages an explicit **zero-test** report — the receipt says nothing ran
while the log says `NOT_RUN` with the reason. The JARs and wheels remain ordinary artifacts of the
`package`/`publish` stages, unaffected.

**Why `junit.results` and not `publishJUnitReports` — for the verdict.** PR #474 was tracked under
the working name `core.junit.publishReports` over an Ant-style pattern; the per-suite step that
shipped is `junit.results`: a single explicitly declared report file per suite, fail-closed on
absence and on non-junit-xml. The coverage the pattern was meant to give comes from staging
everything into the declared path (step 2) — an XML at an unconventional path is covered by the
declaration, not by a name heuristic. `publishJUnitReports` plays a different role here, and one
that no `junit.results` call covers: it is the **object-lane publication of the bytes** — see the
next section.

## El carril de objetos: publicar sin `archiveArtifacts` (PKH-378)

**Migrated:** `petclinic-maven`, `fastapi` and `typescript`. **Pending (declared debt):**
`axum-chat`, `eshop-dotnet`, `productcatalog-go` — their `artifacts` stage still calls
`archiveArtifacts`.

Since PKH-974 `petclinic-maven` no longer publishes through the one final `post` declaration below:
it publishes per suite inside each stage with `failOnFailure = true`, so the verdict travels with
the publication of that suite. The final-`post` form below remains the `fastapi` one.

The migrated examples publish their real JUnit reports **end to end over the object lane** — worker
publication plus verified download — and no longer call `archiveArtifacts`:

1. **Declaration (the script).** One `post { always { publishJUnitReports("junit-reports/*/junit.xml",
   required = false) } }` per pipeline — the single contact point, mirroring the unique
   `archiveArtifacts` line it replaced. The step is `core.junit.publishReports` (pipeline-kotlin
   0.97.0+; the sealed runtime used here is 0.99.1).
2. **Immutable capture (the engine).** The step hands the declared selection to the run's archive
   port FIRST: the capture seals the bytes write-once at their digest address and answers with
   receipts whose **digest and size are read back from the store**, never re-computed from the
   workspace. The parse then reads *the capture*: a report rewritten after its capture cannot alter
   what the publication declares. With `required = false` a selection that matched nothing is an
   ABSENT verdict — publication never invents a result.
3. **Worker publication (the lane).** The captured files reach the Fabric Core through the worker:
   the archive facts are staged into the worker's `ArtifactSpool`, the `ArtifactPublisher` uploads
   each object over the worker channel (`WorkerUploads`, one stream per ticket, resuming from the
   offset the ticket names), and the Core takes **custody** of the sealed object. The identity of
   the capture is the receipt (PKH-402), not the live disk.
4. **Verified download (the port).** A reader asks the controller for the run's artifacts and gets,
   per file, its name, size and `sha256:` digest. The bytes are served **only when they hash to the
   declared digest** (`ArtifactBytes.readVerified`: size and digest checked at the port before a
   byte is seen); tampered or digest-less artifacts come back refused, never served. The same
   verified bytes are what the native test-results pages count.

### How to see the new journey

Run a migrated example on a Fabric deployment (the laboratory of `pipelinek-fabric-e2e` is the
reference) and then ask the controller, not the workspace:

```bash
# what the run published to the lane: name + size + digest, per file
curl -s "$JENKINS/job/<job>/workflow-stage/stages/artifacts?build=$BUILD"
# the bytes of one of them: served only because they hash to the listed digest
curl -s "$JENKINS/job/<job>/workflow-stage/stages/download?build=$BUILD&artifact=$ID" \
  | sha256sum
# the counts the controller read from the published reports (case-counted, not declared)
curl -s "$JENKINS/job/<job>/workflow-stage/stages/tests?build=$BUILD"
```

A `download` that returns bytes hashing to something other than the listed digest is a product
failure, not an operator one: the port refuses that answer and the pages do not count it. The
`package` stage's JARs, the SBOM and the coverage report are **not** on the lane: 0.99.1 has no
generic capture step — `core.junit.publishReports` speaks junit-xml only — so those files stay
workspace evidence whose digests the console names (`artifact-jacoco=`, `artifact-sbom=`). A
generic object-lane publication step is recorded as a product finding by PKH-378, not hacked here.


## FastAPI sobre el worker universal (PKH-975)

El mismo cuerpo corre en local y en Fabric sobre la imagen base del worker, sin plantilla toolchain enlazada a la key `fastapi`: `python` 3.14.11 y `uv` 0.9.30 llegan por identidad (`withTools`) desde el catálogo de tooling de Fabric (`worker/process/tooling/tools-catalogue.json` en `PipelinekFabric@f2f1f9de87`, plataforma `linux-x64`), y en `real-ci` también `crane` 0.22.1 (etapa `manifests`) y `kubectl` 1.34.0 (etapa `deliver`). `git` lo aporta la imagen base; `docker` no está en el catálogo y las etapas `containers`/`publish` lo sondean como antes (`NOT_RUN` sin motor). La digest de worker es la de la plataforma, la misma familia que el canónico Maven: lo que cambia entre lenguajes es la herramienta activada por ámbito, nunca la imagen.

**Upstream fijado y comprobado.** `fastapi/full-stack-fastapi-template` en `aabb90126964a164e02aff39e7c385bb0598236d`, licencia **MIT** (el manifiesto lo declara en `annotations.license`), `requires-python = ">=3.14,<4.0"` y `uv.lock` en la raíz del workspace (el paquete `app` vive en `backend/`). `python3 tools/check-pins.py fastapi` revalida el pin sin construir: el SHA se sirve y el lock parsea (80 paquetes; muestra HEAD 8 de 79 hrefs, todos 200, corrida del 2026-12-23). Los comandos son los naturales del proyecto: `uv sync --frozen` en la raíz, la puerta de lint del backend (`ruff check`, `ruff format --check`, `mypy app`; el `ty` de `scripts/lint.sh` queda fuera, declarado), `pytest tests/` en `integration`/`coverage` y `uv build --package app` más `uv export --frozen` en `package`. El upstream no se modifica para que nada pase.

**Veredicto sin parseo compensatorio.** Cada suite publica su `junit.xml` real (lo escribe `--junitxml` de pytest) antes de reproducir el veredicto, y el veredicto es el código de salida de pytest guardado en el marcador: pytest sale con 5 si no recoge ningún test, así que ya no se parsea el resumen terminal del log (el `summary.sh` anterior desaparece). Los totales los declara el recibo tipado de `junitResults`, no un conteo reconstruido. Una suite que el entorno no corre no inventa resultado: `integration` sin PostgreSQL alcanzable declara un informe de cero tests y la consola dice `integration=NOT_RUN reason=no-database-reachable`; `quick` solo corre los tests sin BD que el propio pipeline escribe en su workdir contra los módulos del upstream fijado (la suite propia `tests/` necesita BD por su `conftest`), y eso queda dicho en el manifiesto.

**Ejercicio formativo (el mismo pipeline).** 1) Corre `quick` y comprueba que `junit-reports/unit/junit.xml` es el que escribió pytest y que el recibo cuenta lo que el log contó. 2) Corre `developer` sin PostgreSQL alcanzable: `integration` y `migrations` deben decir `NOT_RUN` con su motivo y el recibo de integración declarar 0 tests; un verde aquí nunca significa «tests pasados». 3) En una **copia** del pipeline, cambia la versión de `uv` por una que el catálogo no tenga: la etapa `quality` se niega por nombre antes de ejecutar `uv` — un fallo de aprovisionamiento, distinguible del fallo de la aplicación — y ninguna etapa cae en silencio a otra imagen ni a una descarga no autorizada.

**Límite vivo, declarado.** El primer publish de cada toolchain de lenguaje en hodei-lab agota la slice de 20 s del Core (`provider-timeout`): `python` run-0049 y `uv` run-0051 en PKH-971. El remedio (resellar el SDK con `renewToolAcquire`) es PKH-984 y sigue en curso: hasta que aterrice, el tramo en vivo sobre el worker universal es `NOT_RUN` con esta evidencia, no un PASS. El job lo declara en su `tour`.

## Slice políglota sobre el worker universal (PKH-983)

`online-boutique-slice` compone dos servicios de lenguajes distintos en **una** pipeline sobre la imagen base única: `productcatalogservice` (Go) y `cartservice` (C#) de Online Boutique. Ninguna etapa nace de una imagen worker por lenguaje: `go` 1.27.4 y `dotnet` 11.0.100 llegan por identidad (`withTools`) desde el catálogo de tooling de Fabric (`worker/process/tooling/tools-catalogue.json` en `PipelinekFabric@5798fdb16e`, plataforma `linux-x64`), cada uno solo dentro de las etapas de su componente. Un `prepare` común clona el upstream una vez, fija la revisión y escribe el `env.sh`; lo demás es CI por componente con su toolchain natural.

**Upstream fijado y comprobado.** `GoogleCloudPlatform/microservices-demo` en `c7cb6d5bfd6ea3aed768634ebbcb98cb7a523712` —el mismo pin que ya usa `productcatalog-go`—, licencia **Apache-2.0** (fichero `LICENSE` de esa revisión). Los comandos son los naturales de cada proyecto, sin tocar el upstream: `go build ./...`, `go vet ./...` y `go test -v ./...` en el servicio Go; `dotnet build`, `dotnet test` y `dotnet publish` sobre `tests/cartservice.tests.csproj` y `src/cartservice.csproj` en el C#. Dos hechos del upstream mandan en el despliegue y quedan dichos en el manifiesto: sin `REDIS_ADDR` (ni Spanner ni AlloyDB) el `Startup` de cartservice cae a su almacén en memoria —la suite corre sin infraestructura, con las cuatro variables explícitamente desexportadas— y el proyecto apunta a `net10.0` mientras el SDK catalogado (11.0.100) trae solo el runtime 11.0, así que la slice fija `DOTNET_ROLL_FORWARD=LatestMajor` como ajuste de despliegue; sin él, el host de pruebas se niega a arrancar. Los servicios de Online Boutique sin tests propios en esta revisión (email, recommendation, payment, currency) quedan fuera de la slice por esa razón, no por falta de ganas.

**Veredicto y artefactos.** En Go el veredicto es el código de salida de `go test` y los conteos del log son evidencia. En .NET el veredicto es la salida de `dotnet test`, que escribe su `.trx` nativo (sin convertirlo a JUnit: nada aquí lo consume); si la suite no escribiera informe, la etapa lo diría `NOT_RUN` en vez de inventarlo. `package` (perfil `developer`) nombra cada artefacto por su sha256 —el binario Go con su inventario de módulos (`go version -m`) y el `publish` de cartservice tarificado con su inventario de paquetes— y `artifacts` los archiva con su línea `artifact-<nombre>-sha256=`. La promoción es controlada y jamás fabrica un verde: todos los destinos (registro, tag, namespace) nacen vacíos, `prepare` se niega por nombre si se pide promocionar sin declararlos, la aprobación es un `input` de una persona y `promote`, sin motor de contenedores en el worker base, dice `promote-<componente>=NOT_RUN reason=no-container-engine` por componente. Esta slice no despliega a producción real ni simula haberlo hecho; la publicación de imágenes vive en las canónicas de cada lenguaje.

**Vivo en hodei-lab (rev44, PKH-983).** El job temporal `pkh983-slice` (perfil `developer`, commit `4726417`) ordenó run-0110 (FAILURE en `prepare`, 21 s), run-0111 (FAILURE, 19,5 s) y run-0112 **SUCCESS en 1105 s**: `source-commit=c7cb6d5b…`, `go-quality=ok toolchain=go1.27.4`, `go-unit-tests=4 go-unit-failures=0`, `sdk=11.0.100`, `dotnet-quality=ok`, `dotnet-unit-status=0` —el `.trx` no se escribió en esa tirada y la etapa lo dijo `NOT_RUN reason=the-suite-writes-no-report-file`, sin inventarlo— y artefactos por digest `go-package … sha256=3f461316…`, `dotnet-package … sha256=8ab73930…`.

**Ejercicio formativo (el mismo pin, no otra copia).** El consumidor fija revisión y hash sin editar el cuerpo (`docs/canonical-catalog.md`): descarga la revisión fijada en `tools/canonical-catalog.pin.json`, comprueba `git show <examplesCommit>:pipelines/online-boutique-slice.pipeline.kts | sha256sum` contra el pin y corre ese fichero. 1) Corre `quick`: `go-unit-tests=4` con cero fallos y la suite de cartservice en verde sobre su almacén en memoria son el recibo. 2) Corre `real-ci` con `BOUTIQUE_PUBLISH=true` y los destinos vacíos: `prepare` se niega nombrando lo que falta —un fallo de declaración, no de la aplicación—; repítelo con `BOUTIQUE_PUBLISH=false` y `approve-promotion`/`promote` deben decir `NOT_RUN reason=publication-not-enabled`. 3) En una **copia** del pipeline, cambia la versión de `go` pedida a una que el catálogo no tenga: la etapa `go-quality` se niega por nombre antes de ejecutar `go` —aprovisionamiento, no fallo de aplicación— y ninguna etapa cae en silencio a otra imagen.

## Reports of the PetClinic unit suite, also when it fails

`petclinic-maven` publishes two things from the `unit` stage (any profile that runs it): the HTML
goes out first, then the JUnit publication renders the verdict over the published XML:

| What | Where it lands | How |
|---|---|---|
| JaCoCo HTML | the HTML report `JaCoCo unit`, with its own `index.html`, `jacoco-resources/` and package pages | `jacoco:report` from the execution data the test JVM left, then `publishHTML("JaCoCo unit", "jacoco-html/unit")`, before the JUnit verdict so a red suite keeps its HTML |
| JUnit publication + verdict | the `publishJUnitReports` step output: one receipt per `TEST-*.xml` (relPath, sha256, tests/failures/errors/skipped) | `publishJUnitReports("$PETCLINIC_WORK_DIR/project/target/surefire-reports/TEST-*.xml", failOnFailure = true)` after `sh` captured the Maven status; no aggregation file, no `junit.results`, no duplicate archive of the same XML |

`integration` publishes the same way. `containers` publishes optionally (`required = false`,
`failOnFailure = true`) so an accredited no-engine omission stays ABSENT/`NOT_RUN` instead of
failing; see the PKH-925 section below.

Run it locally with the sealed runtime (the `pipelinek` of the PATH may be older):

```
export PETCLINIC_PROFILE=quick PETCLINIC_WORK_DIR=$PWD/petclinic-work PETCLINIC_PUBLISH=false \
       PETCLINIC_REGISTRY_INSECURE=false PETCLINIC_IMAGE_REPOSITORY=petclinic PETCLINIC_COVERAGE_MIN=60 \
       PETCLINIC_SOURCE_URL=https://github.com/spring-projects/spring-petclinic.git \
       PETCLINIC_SOURCE_COMMIT=500158f732419217507c7656904b8e6aa1bcc0d6 PETCLINIC_APP_PORT=8080 \
       PETCLINIC_STAGING_SERVICE=petclinic-staging
pipelinek run --db run.db --control-root ctl pipelines/petclinic-maven.pipeline.kts
```

Expected, green: the publication receipts declare the unit tests with zero failures/errors,
`jacoco-html=jacoco-html/unit/index.html`, the run ends `SUCCESS`, and
`ctl/artefacts/<run>/html-JaCoCo_0020unit-*/index.html` is byte-identical to the one JaCoCo
wrote. Expected, with a failing test: the same XML is published first (receipts carried in the
publication step's failure output) and the HTML was already published before it, the stage ends
red at the publication step — AFTER publishing — and the run is `FAILURE`: publication precedes
the verdict, it does not replace it. A suite that wrote no execution data says
`jacoco-html=NOT_RUN reason=no-execution-data` and publishes no HTML.

Limits: the coverage shown is that of the unit suite only (integration tests are excluded from
it); the `real-ci` coverage floor reads the `jacoco.xml` that `package` renders from the accumulated execution data (PKH-959: no second test pass). An isolated HTML preview
does not run JavaScript, so the sortable tables of JaCoCo do not sort there, but every link and
asset is relative and works. The reports hold test names, class names and counters: no environment
values, credentials or host paths.

A timing/gates summary published by the local CI itself (dogfooding) is left as a later adoption in
the repository that owns that CI; this example adds no pipeline for it.

## Maven en directo en PetClinic y actualización de jobs (PKH-862)

Quien abre la consola debe ver qué tarea y qué clase corren antes de que acabe el build. Por eso
ninguna invocación Maven de `petclinic-maven` ni de `petclinic-hosted` redirige stdout+stderr a un
fichero del workdir:

Desde PKH-974 ninguna invocación necesita leer la salida después ni contar nada en shell: Maven
corre directo (`./mvnw -B -ntp ... || suite_status=$?`, canales separados, sin fichero temporal de
log) en las dos recetas; el estado capturado solo se imprime (`unit-maven-status=...`) y, en
`containers`, guarda el caso sin XML. El veredicto JUnit lo rinde la publicación nativa
(`publishJUnitReports(..., failOnFailure = true)`, PKH-973) sobre los `TEST-*.xml` del intento,
después de publicarlos; en `unit` el HTML de JaCoCo se publica antes que ese veredicto para que
una suite roja conserve su cobertura. El suelo de cobertura de `real-ci` lo rinde el paso nativo
`verifyCoverage` (`core.coverage.verify`, PKH-993): la etapa `coverage` copia el `jacoco.xml` que
`package` renderizó a `coverage-report/jacoco.xml` —el paso solo lee rutas relativas al workspace
y el workdir puede ser absoluto o externo— y el paso juzga el counter `LINE` del ámbito `report`
de esa copia contra `PETCLINIC_COVERAGE_MIN`, fallando cerrado si el informe falta, no parsea o no
declara líneas; ningún conteo queda en shell. La tabla siguiente es la forma vigente.

| Etapa | Maven | Veredicto desde |
|---|---|---|
| lab `quality` | `validate` directo | código de salida (`set -e`) |
| lab `unit` / `integration` | `test` directo, estado capturado | publicación nativa `failOnFailure` sobre los `TEST-*.xml` del intento |
| lab `containers` | `test` directo, estado capturado | igual, con publicación opcional (`required = false`); antes prueba el motor (`docker info`) y guarda el caso sin XML |
| lab `package` | `package -DskipTests` + CycloneDX (`makeAggregateBom`) | `test -f` del jar/`jacoco.xml`/`bom.json`; sin segunda pasada de tests |
| hosted `compile` / `unit-tests` / `package` | directo, estado capturado en `unit-tests` | publicación nativa `failOnFailure` en `unit-tests` |

Cada línea se ve una sola vez: no queda ningún `*.log` crudo en el workdir y ningún marcador de
veredicto; en rojo, el paso de publicación falla tras publicar, con los recibos en su salida.
`-ntp` suprime solo el progreso de transferencia; los totales los declaran los recibos de la
publicación, no una línea de shell.

### Cada suite cuenta solo sus XML (PKH-875)

Surefire no limpia `target/surefire-reports` entre invocaciones: los `TEST-*.xml` de una
suite quedaban en el proyecto y la suite siguiente los copiaba como suyos. En el testigo
mínimo (1 + 2 + 1 clases) los informes copiados eran 1, 3 y 4 mientras los resúmenes
decían 1, 2 y 1, y el `junit.xml` agregado de cada suite contenía los mismos duplicados:
el resumen y lo entregado a Jenkins no contaban lo mismo. No se ha comprobado si algún
lector de Jenkins descarta duplicados; la atribución se corrige en origen.

Cada suite del laboratorio (`unit`, `integration`, `containers`) aísla su intento antes
de lanzar Maven (paso 0 de su bloque): mueve —nunca borra— lo que una suite o un intento
anterior dejó en `target/surefire-reports` a
`$PETCLINIC_WORK_DIR/stale-reports/<suite>/attempt.XXXXXXXX`. Solo lo que escribe esta
ejecución se publica por suite; lo apartado queda inspeccionable y un reintento no mezcla
ni pierde los informes del intento anterior. La etapa `artifacts` ya no copia XML de
surefire: quedan publicados por suite en el carril de objetos (una suite sin informes,
`containers` sin motor, no publica nada y no falla por un glob vacío).

No cambia lo demás: el estado de Maven se imprime y la publicación nativa rinde el
veredicto tras publicar, y JaCoCo se sigue renderizando del `jacoco.exec` que la suite
dejó, publicándose antes que el veredicto. `containers` sin motor sigue diciendo `NOT_RUN`
con su motivo, ahora acreditado por la prueba directa del motor con salida verde (sin XML,
la publicación opcional queda ABSENT; con XML de omitidos, los recibos declaran los
omitidos). El ejemplo alojado aísla igual en `unit-tests`: una sola suite escribe informes
y el `checkout` borra el proyecto en cada corrida, pero un reintento de la etapa en el
mismo workspace no debe mezclar intentos.

La etapa `package` corría entonces `verify`, repitiendo las pruebas no MySQL. Desde
PKH-959 corre `package -DskipTests`: el informe de JaCoCo ligado a `prepare-package`
renderiza el `jacoco.xml` desde el `jacoco.exec` acumulado de las suites ya corridas, y
el JAR y el BOM salen de esa pasada y de CycloneDX sin repetir ningún test. La medición
está en la entrega de PKH-959 (mismo POM real, sin `verify`).

### El XML rojo manda sobre el aviso de Docker (PKH-925)

La etapa `containers` decidía antes de mirar el resultado: si el log decía
`Could not find a valid Docker environment`, la suite era `NOT_RUN` con salida 0
aunque Maven hubiera salido 1 con un XML en rojo. Ahora el veredicto lo rinde la
publicación nativa `failOnFailure` sobre el XML de este intento, después de
publicarlo: con fallo o error conserva `FAILED` aunque no haya motor. Sin XML,
solo una omisión acreditada puede ser `NOT_RUN`: la ausencia del motor se prueba
directamente (`command -v docker` y `docker info`, impreso como
`containers-engine=absent`) y, con salida de Maven verde, la publicación opcional
(`required = false`) queda ABSENT y la consola dice
`containers=NOT_RUN reason=no-container-engine`; con XML de omitidos
(`@Testcontainers(disabledWithoutDocker = true)` en el upstream fijado) la
publicación pasa y los recibos declaran los omitidos. Los dos casos sin evidencia
que una publicación opcional no ve fallan en el propio `sh`, antes de publicar
(nada que publicar): sin XML con salida distinta de cero, y sin XML con motor
presente. La consola muestra por separado `containers-maven-status`,
`containers-xml` (present/no) y `containers-engine`.

### Actualizar un job existente

- **Job inline (hosted):** el script vive en la configuración del job. Sustituye el script entero
  por el contenido de `pipelines/petclinic-hosted/petclinic-hosted.pipeline.kts` en el commit nuevo
  y guarda el job; no edites solo las líneas Maven sueltas.
- **Job desde SCM o catálogo (lab):** el job se crea desde [`../jobs/petclinic-maven.job.json`](../jobs/petclinic-maven.job.json),
  que apunta a `pipelines/petclinic-maven.pipeline.kts` y a su manifiesto. Actualizar es publicar
  el commit nuevo en la rama o referencia que el job sigue, y reimportar el job desde el catálogo
  si cambió su definición. Las copias derivadas divergentes de otros repos (`pipelinek-fabric-e2e`,
  `pipeline-kotlin`) no se actualizan solas —`sync` nunca reescribe un cuerpo divergente—: hay que
  portar el cambio allí (conservando el aviso de versión mínima del DSL/motor si la copia lo lleva)
  y re-fijarlo con `python3 tools/petclinic-source.py sync --force-hash <sha256>`. Para un cambio
  canónico: confirma primero el commit canónico y después ejecuta `sync`, que valida todas las
  salidas y la procedencia en memoria antes de escribir nada, no reescribe ficheros sin cambios
  (los commits de solo metadatos son un no-op) y conserva el `sourceCommit` de cada copia
  `divergente` mientras siga sin portar.

### Comprobar la revisión efectiva del script

1. **En el repo:** el `sha256` de `sha256sum pipelines/petclinic-maven.pipeline.kts` (y del hosted)
   ha de coincidir con el fijado en `tools/petclinic-source.pin.json`, y
   `python3 tools/check-petclinic-source.py` corrobora además que `examplesCommit` contiene
   exactamente esos bytes (`git show`). Ese commit es la revisión efectiva fijada.
2. **En el job:** la consola muestra Maven en directo —`[INFO] Running <Clase>` llega antes del
   `BUILD ...` final— y, en rojo, el paso `publishJUnitReports` falla tras publicar, con los
   recibos de los `TEST-*.xml` en su salida. Si solo ves el resumen cuando el build termina, el
   job sigue con el script anterior.
3. **En PipelineK/Fabric:** `pipelinek inspect <runId>` lista los digests y la procedencia del
   run; el digest del script ha de ser el sha256 del fichero esperado. Ojo: `source-commit=` en
   `prepare`/`checkout` nombra el commit de PetClinic (el upstream), no la revisión del script.

## Patrones empresariales: Maven en directo e informes nativos (PKH-980)

Los seis patrones de empresa (`matrix-jdk`, `pr-multibranch`, `scoped-credentials`,
`promotion-input`, `release-sbom`, `iac-plan-apply`) siguen el mismo trato que la canónica
de PetClinic: quien abre la consola ve la tarea correr mientras corre, y el veredicto lo
rinde la publicación nativa sobre los informes reales, nunca un conteo hecho en el shell.

**Redirecciones retiradas (ocho de Maven).** Cada invocación `./mvnw` de test y de `package`
en `matrix-jdk` (celda y package), `pr-multibranch` (suite y package), `scoped-credentials`
(unit y package) y `promotion-input` (unit y package) redirigía stdout+stderr a un `.log`
del workdir y lo releía después. Ahora corren en directo con `-B -ntp` —canales separados,
`set -eu` propaga el fallo—, solo ecanean el estado de salida, y la etapa publica con
`publishJUnitReports(..., failOnFailure = true)` sobre los `TEST-*.xml` de surefire que la
suite escribió. Con las redirecciones cae el parseo textual que las alimentaba: el `grep`
de la línea `[INFO] Tests run:` con su guarda de cero tests (matriz y PR), la agregación
`sed` de los XML por clase a un `junit.xml`, los ficheros `verdict`/`totals` y su replay, y
los `tail -40`/`tail -30` del log en rojo (la salida completa ya pasó por consola). En la
matriz una sola publicación sobre `cell-*/target/surefire-reports/TEST-*.xml` captura los
informes de todas las celdas antes de fallar —una celda roja no oculta los de las demás— y
un guardo posterior comprueba en el sistema de ficheros que cada celda escribió informes;
el informe de la matriz cuenta informes por celda sin leer ningún log. En `release-sbom` la
etapa `sbom` ecanea tamaño y sha256 del documento generado en vez de contar componentes con
`grep` sobre su JSON.

**Redirecciones que se quedan, y por qué.** Producen datos, no esconden salida: `env.sh` y
los manifiestos por heredoc, `changed-files.txt` del PR, `matrix-report.md`, `version` y
`CHANGELOG.md` de la release, `requirements.lock.txt` (salida del export) y `sbom.cdx.json`
(salida declarada de cyclonedx) de la release, `plan.txt`/`plan.json` de IaC (el texto del
plan que el aprobador lee y `archive` guarda; justificado también en el código) y los
`SHA256SUMS`. Las sondas `command -v … >/dev/null` y los guardes `docker info >/dev/null`
descartan salida por diseño. En `release-sbom` los `uv … > *.log` con `tail` en rojo se
quedan como en la canónica `fastapi`: el veredicto es la salida de pytest y su `junit.xml`
nativo, y el tail es solo el diagnóstico del fallo. Dos lecturas de datos primarios se
quedan como excepción declarada, sin paso nativo que las sustituya: la política de IaC lee
las acciones del `plan.json` con `grep` (un plan que destruye se niega) y la versión de la
release se lee de `pyproject.toml` con `sed`; ambas deciden sobre datos de entrada, no
sobre la salida de una herramienta.

**Asignación patrón → aplicación.** Cada patrón corre sobre la aplicación que le da valor
real, sin reutilizar PetClinic por comodidad: `matrix-jdk`, `pr-multibranch`,
`scoped-credentials` y `promotion-input` sobre spring-petclinic (el patrón es Java/Maven);
`release-sbom` sobre full-stack-fastapi-template (rueda Python y SBOM desde el lock);
`iac-plan-apply` sobre la réplica mínima que el propio pipeline escribe (`terraform_data`),
sin proveedor ni nube. Los ámbitos no cambian con este trato: `env.sh` lleva solo las
variables del manifiesto, ninguna credencial; cada secreto se enlaza solo en la etapa que
lo consume (`pr-status-token` en `status`; token demo y login en `bind-check`/`push`, con
la contraseña a crane por stdin; `promo-kubeconfig` en los despliegues; credenciales git
solo en `tag`). Todo destino (registro, namespace, remoto, API) sigue vacío por defecto y
todo interruptor en `false`, como exige `catalog.py check`.

**Despliegue y promoción.** Sin cambios de comportamiento: imagen siempre por digest con
readiness comprobado (`rollout status` + réplicas), namespaces efímeros borrados por trap
salga como salga la corrida, producción solo tras la segunda aprobación con
`PROMO_PROD=true` y namespace declarado existente, `apply` de IaC solo del `plan.tfplan`
guardado tras aprobación y con `IAC_APPLY=true`. Ninguna etapa declara un éxito que no
haya comprobado: lo no ejecutado dice `NOT_RUN` con su motivo. Los carriles vivos de los
seis siguen `NOT_RUN` en la visita (`jobs/*.job.json`): exigen JDK/git/uv/terraform,
registro o clúster y, en promoción e IaC, una persona que apruebe — no se ha ejecutado
ningún carril real-ci en esta normalización. Los hashes de los seis cuerpos en
`tools/canonical-catalog.pin.json` quedan pendientes de re-sellado por el pinworker tras
integrar; `tools/petclinic-source.pin.json` no se toca.

## The catalog of example jobs (`jobs/`)

Every pipeline in this directory has a job description in [`../jobs/`](../jobs/): one
`<key>.job.json` per example, naming its pipeline, its manifest, what it shows, what it needs, how
long it takes and whether it can run where the tour of `try-it.sh` runs. The folder is the single
source the Jenkins jobs of the examples are created from: nothing is created or edited by hand.
`python3 tools/catalog.py list` prints it; `python3 tools/catalog.py check` is the law that the
catalog is whole (a job per pipeline and a pipeline per job, a manifest that defaults to `quick`,
nothing that publishes, deploys, applies or reports unless declared, every destination empty, a
reason for every `NOT_RUN`, each product gap listed once in the job manifest, no secret);
`python3 tools/catalog.py self-test` plants a defect for each law and demands the check says it.

**Canonical catalog pin (PKH-958).** [`../tools/canonical-catalog.pin.json`](../tools/canonical-catalog.pin.json) is the registry that gives every real case exactly one identified source: the 18 cases of this repository with the sha256 of each pipeline, manifest and job at the pinned `examplesCommit` (the slice case is pending its reseal by the pinworker after PKH-983 integrates), the declared derived copies in sibling clones (today: the byte-identical Fabric test manifest), and the 43 harness↔engine cases whose source is the release harness and whose product copy is generated. `python3 tools/check-canonical-catalog.py check` verifies every record (an absent sibling clone is a `SKIP`, never a silent pass); `tools/validate-pipelines.sh` runs it. How a consumer fixes revision and hash without editing any body, and why the repository keeps its name, is decided in [`../docs/canonical-catalog.md`](../docs/canonical-catalog.md). The PetClinic `.kts` derived copies stay pinned in `tools/petclinic-source.pin.json`, as PKH-947 left them.

The six canonical pipelines (`petclinic-maven`, `fastapi`, `productcatalog-go`, `typescript`,
`axum-chat`, `eshop-dotnet`) are the per-language references; `online-boutique-slice` composes
two of them (Go and .NET) over one pinned upstream revision, as the PKH-983 section above shows. The nine below are the pipelines a
team knows from Jenkins, each over a real public project (spring-petclinic, or the backend of
full-stack-fastapi-template) or, for `iac-plan-apply`, a minimal replica the pipeline writes itself:

| Example | Jenkins pattern | Shows |
|---|---|---|
| `pr-multibranch` | multibranch / pull request | the ref under review, the files it changes, the unit suite on that checkout, the verdict back to the SCM |
| `matrix-jdk` | matrix and parallelism | one parallel branch per Java release, a JUnit report per branch, one matrix report |
| `promotion-input` | promotion with approval | one image digest through dev, staging and production, behind two `input` gates, ephemeral namespaces cleaned |
| `release-sbom` | release | version, changelog, wheel, CycloneDX SBOM from the lock, SHA-256 of every artifact, image digest and tag when declared |
| `nightly-scan` | nightly scan | tests inside `retry`, dependency audit, filesystem scan when the scanner exists, archived report |
| `iac-plan-apply` | infrastructure as code | validate, saved plan, destroy policy, approval, apply of exactly the approved plan |
| `scoped-credentials` | `withCredentials` | secrets bound only inside their block, a leak scan, a login by standard input |
| `failure-handling` | retry, timeout, post | a retried fixture, a timeout turned into UNSTABLE, `post` outcomes and a webhook |
| `toolchain-environment` | tool scope + reusable environment | a tool by identity and a composite environment by pinned reference, no image per combination |

**What the product does not give (declared in each script, listed in each job, never simulated):**
no multibranch job type (branch and pull-request discovery); no toolchain per parallel branch; no
cron trigger in the DSL; no step that reads the previous build's artifacts; `post` cannot bind a
credential; `input` carries no value and no diff; no signing or attestation step for an SBOM.

**How they were checked.** `tools/validate-pipelines.sh` compiles all of them with the installed
`pipelinek`; a compile does not build the plan, so each new one was also run with `pipelinek run`
(the quick or developer profile for real, and a real-ci run that declares everything and stops at
the first refusal to prove the plan builds). Running them end to end inside the custom Jenkins is
not claimed here: it needs a worker with the toolchain and, for four of them, a registry or a cluster.

## The parameters a canonical declares (PKH-793)

The four canonical pipelines declare the parameters they accept in the DSL itself:

```kotlin
parameters {
    choice("PETCLINIC_PROFILE", listOf("quick", "developer", "real-ci"), required = false)
    string("PETCLINIC_COVERAGE_MIN", required = false) { range(0, 100) }
    boolean("PETCLINIC_PUBLISH", required = false)
    // ... one declaration per parameter the manifest carries as overridable
}
```

The declaration is the CONTRACT: the name, the type and, for the profile, the closed set of
texts it accepts. The manifest beside the script keeps what the DEPLOYMENT is: the fixed
environment (`spec.env`) and the default of every declared parameter (`spec.overridable`).
The two do not declare the same thing twice: the manifest carries values, the script carries
the contract. `tools/check-declared-parameters.py` is the law that says so, and
`tools/catalog.py check` is the law of the manifest.

### How a run is invoked with parameters

```bash
pipelinek run --db run.db --control-root ctl \
  --param PETCLINIC_PROFILE=developer \
  --param PETCLINIC_COVERAGE_MIN=60 \
  --param PETCLINIC_PUBLISH=false \
  pipelines/petclinic-maven.pipeline.kts
```

`--param <name>=<value>` may be repeated, one per parameter. A value the declaration does not
accept is refused BY NAME before the run starts (the value of the parameter
PETCLINIC_PROFILE does not fit the type choice), and so is a name the pipeline does not
declare. `pipelinek validate --describe-parameters <script>` prints the contract as a JSON
Schema, and the defaults of the deployment are the ones the manifest carries.

The floor of the coverage declares the range it accepts (`range(0, 100)`), so a value outside
it is refused at the admission with `the-parameter-value-breaks-a-constraint`. That refusal
belongs to the channel that DELIVERS the value: the value that arrives through the environment
is not compared with the declaration, which is why the first stage validates the profile, the
floor and the publication switch again in the shell.

### The invocation the examples always had still works

The value the deployment carries keeps arriving as the environment it always arrived as, and a
parameter the run delivers wins over it:

| Where the value comes from | What the body of the script reads |
|---|---|
| `--param NAME=value` (the run delivers it) | the delivered value |
| the environment of the run (the manifest defaults, the fleet template) | that value |
| neither | the parameter is absent, the body reads nothing, and the run ends red in `prepare` |

So the invocation these examples have always documented keeps working, with the same values and
the same verdict:

```bash
export PETCLINIC_PROFILE=quick PETCLINIC_WORK_DIR=$PWD/petclinic-work PETCLINIC_PUBLISH=false \
       PETCLINIC_REGISTRY_INSECURE=false PETCLINIC_IMAGE_REPOSITORY=petclinic PETCLINIC_COVERAGE_MIN=60 \
       PETCLINIC_SOURCE_URL=https://github.com/spring-projects/spring-petclinic.git \
       PETCLINIC_SOURCE_COMMIT=500158f732419217507c7656904b8e6aa1bcc0d6 PETCLINIC_APP_PORT=8080 \
       PETCLINIC_STAGING_SERVICE=petclinic-staging
pipelinek run --db run.db --control-root ctl pipelines/petclinic-maven.pipeline.kts
```

The body reads the value it was given: the typed read of the declared parameter (`paramValue`)
when the run carries one, and the environment of the deployment when it carries none. The
stages inherit the effective value of every declared parameter, so the `sh` of a stage sees the
same value the body saw.

### The engine these scripts need

A declared parameter is read with the typed read of the plan, and an optional parameter is
declared with `required = false`: both live in the engine of `main` (pipeline-kotlin), not in
the released 0.109.0 runtime, which does not compile these scripts. The gate and the smokes of
this repository therefore run with an engine built from `main`:

```bash
PIPELINEK_BIN=<engine>/bin/pipelinek tools/validate-pipelines.sh
```

## Rust (`axum-chat`, PKH-977/PKH-983): Cargo sobre el worker universal por identidad

Referencia canónica Rust: el workspace de ejemplos de **tokio-rs/axum**, fijado en
`bfa66864176ffc03e508d8a8afd33c2e626ac38d` (`RS_SOURCE_COMMIT` en el manifiesto, misma
revisión en la anotación `upstream-commit`), **licencia MIT** verificada en ese commit
(`LICENSE`: «MIT License», `license = "MIT"` en `axum/Cargo.toml`). El ejemplo `chat` no
tiene ningún test en esa revisión, así que el pipeline corre el crate
`example-compression` (directorio `examples/compression`, ocho `#[tokio::test]` reales en
`src/tests.rs`) en el workspace `examples`, siempre con `--locked` contra su
`Cargo.lock` fijado: nada se resuelve contra lo que crates.io sirva hoy y el upstream no
se modifica para pasar nada. Requisitos del upstream: `rust-version = "1.85"` (workspace
raíz) y `"1.75"` (workspace de ejemplos); el pin `RS_TOOLCHAIN: "1.99.0"` los cubre y es
la toolchain con la que la referencia quedó fijada (un desacuerdo se anuncia como
`toolchain-warning`, no se maquilla). Comandos naturales, sin envoltorios: `cargo build`,
`cargo test`, `cargo clippy -- -D warnings`, `cargo fmt --check`, `cargo build --release`;
el binario de release se empaqueta con el `Cargo.lock` como procedencia. **Informes:**
Cargo no escribe JUnit por sí mismo y aquí no se convierte artificialmente a JUnit: la
ausencia es explícita; la evidencia nativa es el log de `cargo test` archivado como
artefacto (`artifacts/cargo-test.log`) y los totales sumados de sus líneas
`test result: ok. N passed; M failed; K ignored;` (una por binario de pruebas más los
doc-tests). Los perfiles son los tres del laboratorio: `quick` (build+test),
`developer` (+clippy+fmt) y `real-ci` (release, containers, package, publish, manifests,
deliver; publicación solo con `RS_PUBLISH=true`).

**Carril vivo (PKH-982/PKH-983).** PKH-982 catalogó `rust` 1.99.0 por identidad
(`core:rust@1.99.0`, `PipelinekFabric@5798fdb16e`) y este pipeline lo activa con `withTools` en
`build`, `test`, `lint`, `format` y `release`, sin imagen worker-rust (contrato PKH-970). El
worker base no trae enlazador C (`cc`), así que allí donde compila y enlaza el pipeline anida
`withTools(zig 0.17.1)` y, solo si falta `cc`, escribe en el workdir un wrapper `zig cc` (traduce
el `--target=x86_64-unknown-linux-gnu` que pasa el crate `cc` al `-target x86_64-linux-gnu` de zig,
con las cachés de cargo y de zig redirigidas al workdir y wrappers `ar`/`ranlib` vía `zig ar`).
En vivo sobre hodei-lab (rev44), run-0113 falló en `prepare` por la ruta relativa del workdir
(corregido absolutizando `RS_WORK_DIR`), run-0114 a run-0118 fueron cayendo en `build` por el
enlazador, las cachés de solo lectura, el target y la falta de `ar`, y **run-0119 concluyó SUCCESS
en 427 s** (commit `e562b16`, perfil `developer`): `build=ok`, `test-passed=8 test-failed=0
test-ignored=0`, `lint=ok`, `format=ok`; `release`, `containers`, `package`, `artifacts`, `publish`,
`manifests` y `deliver` declararon `NOT_RUN reason=profile-developer-does-not-run-it`. Sin toolchain
activable, las etapas de Cargo siguen diciendo `NOT_RUN reason=cargo-not-installed`, nunca un verde.

**Guía breve de adopción y ejercicio formativo** (el mismo pipeline, sin copiarlo):

1. Fija tu revisión y hash en tu pin (`examplesCommit` + sha256 de
   `tools/canonical-catalog.pin.json`) y no edites el cuerpo; lo que cambia en tu
   despliegue son los valores del manifiesto/`--param`, nunca el script.
2. Corre en local con el motor de `main`, la toolchain Rust ≥1.85 en el `PATH` y el mismo
   tools root por identidad que en Fabric (`rust` 1.99.0 y `zig` 0.17.1; si falta `cc`,
   el pipeline enlaza con `zig cc` también ahí)
   (red a github.com y crates.io para el primer `prepare`):

   ```bash
   export RS_PROFILE=quick RS_WORK_DIR=$PWD/rust-work RS_PUBLISH=false \
          RS_REGISTRY_INSECURE=false RS_IMAGE_REPOSITORY=axum-example-compression \
          RS_SOURCE_URL=https://github.com/tokio-rs/axum.git \
          RS_SOURCE_COMMIT=bfa66864176ffc03e508d8a8afd33c2e626ac38d \
          RS_WORKSPACE_DIR=examples RS_CRATE=example-compression RS_TOOLCHAIN=1.99.0 \
          RS_APP_PORT=3000 RS_STAGING_SERVICE=axum-staging
   PIPELINEK_BIN=<engine>/bin/pipelinek pipelinek run --db run.db --control-root ctl \
     pipelines/axum-chat.pipeline.kts
   ```

   Esperado en verde: `source-commit=bfa6686…`, `build=ok`,
   `test-passed=8 test-failed=0 test-ignored=0` (los ocho `#[tokio::test]` del crate;
   el `Cargo.lock` y el log de la suite se archivan como artefactos en `real-ci`).
3. Ejercicio: repite con `RS_PROFILE=developer` y observa `lint=ok`/`format=ok`; después
   retira `cargo` del `PATH` y comprueba que `build`/`test` dicen
   `NOT_RUN reason=cargo-not-installed` sin fingir un verde —esa es la frontera que
   si el tools root no puede servir el pin, el aprovisionamiento se niega
   por nombre antes de ejecutar cargo—.

## Toolchain por identidad y entorno reutilizable por referencia (`toolchain-environment`)

Enseña a correr con una herramienta que la imagen base no trae **sin construir una imagen por
combinación**, con el mismo fichero verificable en local y en el worker: la etapa `tools` fija
`yq` 4.53.3 por nombre, versión y digest de árbol y lo activa solo alrededor de sus pasos; la
etapa `environment` activa el entorno compuesto `toolchain-demo` (revisión 1, lock fijado en el
pipeline) cuya definición publicada trae la misma herramienta y dos variables planas. Cada etapa
imprime la versión activada y la salida de un comando real sobre datos que el propio pipeline
escribe, y solo termina en verde si ambos coinciden con los pines. Este ejemplo no clona nada,
no publica nada y no necesita red en ejecución.

**Versiones de la distribución.** El runtime publicado es la release estable **v0.109.0** de
PipelineK: su `manifest.json` (`pipelinek-release-manifest-1`, el mismo de la candidata
`v0.109.0-rc1` que la estable promueve) nombra el commit de tag
`76b6de7183ef4246b3d16b77ab6d4b31f110b688` y el zip `pipelinek-0.109.0.zip` con sha256
`072f2a1aef34e4ffb8e12817d763048ef134ba0cc98ccebe7ff04aa2ff4a6d90` (en `SHA256SUMS` con el zip
del SDK `a6674740c86e9f2c60ca57dfa3f6955a80e7088928ade52441021faea3e44dc0`). El lock de
procedencia de Fabric (`tools/pipelinek-provenance.lock`) fija hoy un freeze local del commit
`09688f0932359c4c0ce18671ad2a331fd62fc5eb` (`v0.109.0-112-g09688f093`, misma serie 0.109.0), con
huella de distribución sellada
`128ea5f83d28cd65e4c87e3272909337e9c1b65c00081e243c91bef8047ff1a7` (66 jars, 107663530 bytes),
porque la release publicada no compila los canónicos que declaran `parameters{}`; la receta de
sellado está en la entrada del lock. La candidata que fija este ejemplo,
`fabric-candidate@a8d21d7d62ba` (revisión `a8d21d7d62ba8f0e32f1022087855f727bfd6820`, la misma
que declara [`../tools/toolchain-environment.pin.json`](../tools/toolchain-environment.pin.json)),
declaraba el sello publicado anterior (`76b6de718`, huella
`5a89da05…`). Ninguna release publicada de Fabric sella aún 0.109.0 (la `v0.10.0` sella 0.108.0),
así que esa mitad queda registrada como **candidata** declarada en el árbol, no como release,
hasta que Fabric la distribuya; cuando exista su `release.json` publicado, el generador acepta
también esa vía (`--fabric-release`) y la etiqueta pasa a ser `fabric-<versión>`. La etapa
`prepare` imprime `distribution=fabric-candidate@a8d21d7d62ba pipelinek-0.109.0` para que cada
corrida nombre la distribución que ejecutó.

**Tres huellas distintas, generadas.** No son tres nombres de lo mismo:

| Huella | Qué cubre | Valor de este ejemplo |
|---|---|---|
| Huella del archivo | Los bytes del binario `yq` 4.53.3 para `linux-x64` (13750434 bytes, ejecutable) | `fa52a4e758c63d38299163fbdd1edfb4c4963247918bf9c1c5d31d84789eded4` |
| Huella del árbol | Las líneas canónicas `ruta\|sha256\|x\|-\|tamaño` del árbol instalado, ordenadas por ruta | `sha256:d0fa928b36e407686192e0bc3cd686590b9244b0687ed39699650240955bee5e` |
| Lock de entorno | El material canónico de la definición: nombre, revisión, herramientas en orden, variables por nombre y referencias de credenciales | `sha256:0c9b47183c154e91a3f8ab7adac6a8d47c05d1d0f13fc12831ab5117c6eef476` |

La huella del árbol **lee la ruta relativa**: este árbol instala el binario en `bin/yq` (como
declara `binDirs: ["bin"]` del descriptor), y los mismos bytes instalados como `yq` en la raíz
del árbol dan otra huella. Por eso el pin no se copia entre máquinas: se genera desde el binario
concreto y la disposición concreta. `python3 tools/toolchain-pins.py generate` lee el
`manifest.json` de la release publicada, el lock de procedencia de Fabric en la revisión
declarada (o su `release.json` publicado, si existe), el `SHA256SUMS` y
el binario de `yq`, escribe [`../tools/toolchain-environment.pin.json`](../tools/toolchain-environment.pin.json),
reescribe los literales del `.pipeline.kts` y puede emitir los fixtures locales (`--emit-demo`).
`python3 tools/toolchain-pins.py check` recalcula árbol y lock desde el fichero de pines y se
niega si el script, el job o esta guía dejan de coincidir con lo generado; `self-test` planta un
defecto por ley y exige verlo. Los pines van literales en el `.pipeline.kts` —en Fabric la
admisión lee la referencia del texto antes de arrancar y un pin calculado en ejecución no se
puede admitir—, pero literales generados, nunca copiados a mano.

**Plantilla frente a configuración de run.** El `.pipeline.kts` es la plantilla. El
`.pipeline.yaml` es la configuración del run y aquí solo lleva el perfil (`quick` por defecto;
`developer` y `real-ci` corren las mismas dos etapas). La configuración de la máquina —qué
instalaciones y qué catálogo de entornos responden— nunca va en ningún fichero del ejemplo: son
variables de entorno del proceso (`PIPELINEK_TOOLS_ROOT`, `PIPELINEK_ENVIRONMENTS_CATALOGUE`, y
opcionalmente el catálogo instalador `PIPELINEK_TOOLS_CATALOGUE` con `PIPELINEK_TOOLS_OFFLINE=true`).

**Perfil sin red.** Ningún perfil descarga en ejecución: los tres corren las mismas dos etapas
y el proveedor local no instala nada nunca —sin raíz configurada o sin el árbol presente, el
scope se niega por su nombre antes de correr ningún paso—. El modo sin red del catálogo
instalador (`offline: true` en el catálogo o `PIPELINEK_TOOLS_OFFLINE=true`) se niega a obtener
lo que no esté presente y fijado, con el remedio en el nombre: prepara fuera de línea el árbol
completo (binario, `tool.json`, `manifest.json`) y el catálogo en disco, y la ejecución no pide
nada a la red. El tramo local sin red es el que se midió aquí; el instalador con catálogo no se
ejercitó en este cambio.

**Casos con y sin credenciales.** La definición de este ejemplo **no enlaza ninguna credencial**
(`credentials: []`): el lock se calcula sin ellas y, en Fabric, un run cuya definición no pide
credenciales negocia su sesión de herramientas por la capacidad pensada para ese caso
(`tools.provider.withoutcredentials.v1`), que el runtime publicado 0.109.0 ya declara y que el
sello candidato de Fabric sobre ese mismo commit ya trae —la integración del worker lo prueba en
verde con una herramienta simulada y el asker de credenciales vacío—. Lo que falta para el tramo
positivo en el worker no es la capacidad sino el despliegue: que ese candidato se distribuya y
corra sobre un nodo listo con el árbol real de `yq` en su catálogo, y eso no se ha ejecutado; en
local ambos proveedores responden independientes y el ejemplo combinado corre entero contra los
bytes publicados. **Con credenciales**,
una definición puede enlazar credenciales de texto o de fichero por su id y su variable destino:
el material del lock incluye `tipo:id:variable` por cada enlace en orden, así que cambiar un
enlace cambia el lock y la referencia fijada se niega por lock; la admisión intersecta los
derechos de quien pide y del run antes de conceder nada, y los valores nunca viajan en el
pipeline, en el manifiesto ni en el catálogo —solo la referencia, y su material se adquiere al
entrar al scope, acotado al run admitido—. Este ejemplo no ejercita el caso con credenciales: lo
declara y explica su efecto sobre el lock, sin fingir una corrida que no hizo.

**Preparación y corrida local.** Hace falta el binario publicado 0.109.0 (un `pipelinek` de
versión anterior en el `PATH` no trae estos scopes): `PIPELINEK_BIN=<ruta>/bin/pipelinek`. La
herramienta se instala **por identidad**: un árbol `<root>/yq/4.53.3/` con `bin/yq`, su
`tool.json` (`name`, `version`, `digest`, `binDirs`, `exports`) y su `manifest.json`; sin
`manifest.json` vale el descriptor, con él el lector re-digiere el árbol y se niega si los bytes
cambiaron. Si tu build de plataforma o tu disposición difieren, el run se niega por digest con
nombre y remedio: regenera los pines desde tu binario con el generador y vuelve a entregar el
mismo fichero. El entorno se publica en un catálogo JSON de la máquina
(`{"schema":1,"environments":[{"name":"toolchain-demo","revision":"1","tools":[...],"variables":{...},"lock":"sha256:..."}]}`),
donde `lock` es la huella canónica de la definición; un catálogo que publique otra definición
con el mismo nombre y revisión se niega por lock. El generador emite ambos fixtures:

```bash
python3 tools/toolchain-pins.py generate \
  --pipelinek-manifest <manifest.json de la release v0.109.0> \
  --fabric-provenance-lock <tools/pipelinek-provenance.lock de Fabric en la revision declarada> \
  --fabric-revision <commit completo de ese arbol de Fabric> \
  --sha256sums <SHA256SUMS de la release v0.109.0> \
  --yq-binary <ruta al binario yq 4.53.3> --emit-demo "$PWD/tools-demo"
export PIPELINEK_BIN=<ruta>/bin/pipelinek
export PIPELINEK_TOOLS_ROOT=$PWD/tools-demo/tools-root
export PIPELINEK_ENVIRONMENTS_CATALOGUE=$PWD/tools-demo/environments.json
"$PIPELINEK_BIN" run --db run.db --control-root ctl pipelines/toolchain-environment.pipeline.kts
```

Verde esperado: `tools-scope=ok output=toolchain`, `environment-scope=ok output=true` y el run
en `SUCCESS`. Sin raíz de herramientas o sin catálogo, cada scope se niega **por su nombre**
antes de correr ningún paso: no hay respuesta por defecto ni sustitución silenciosa.

**Fabric y el mismo fichero.** En Fabric la referencia se admite antes de arrancar (nombre,
revisión y lock literales, generados) y la admisión escribe el catálogo del run con la
definición entera —herramientas incluidas, en su orden—, nunca el pipeline: el worker proyecta
la misma definición que se admitió, así que el lock coincide en ambos extremos y no hace falta
ninguna imagen con `yq` ni partir el ejemplo en dos runs. Lo que no se afirma es la corrida en
el worker: **el tramo del worker no se ejecutó en este cambio** (ninguna release distribuida sella
aún el 0.109.0, la imagen de `fabric-dev` es anterior a ese sello y su despliegue está atascado
sobre un nodo no listo, y ningún escenario e2e corre este script en workers del clúster —la ley de
integración del worker prueba la ruta con una herramienta simulada, no con el `yq` real—), así que
el job lo declara `NOT_RUN` con ese motivo y la condición exacta que lo desbloquea. El fichero que
se entrega al escenario de aceptación es este mismo
`.pipeline.kts`, compilado y corrido en local tal cual. Si un worker no tiene proveedor ni
catálogo (sin soporte de plataforma), se mantiene la opción previa de compatibilidad: la imagen
toolchain de siempre —imagen base con `yq` 4.53.3 instalado y los pasos `sh` directos, sin
scopes—; el pipeline no cambia salvo quitar los dos bloques `withTools`/`withEnvironment`.

## TypeScript sobre el worker universal (PKH-976)

El canónico `typescript` corre sobre la imagen base única del contrato del worker universal
(PKH-970), sin imagen `worker-node` horneada: la key nace del mismo digest base que
`petclinic-maven` y su toolchain llega por identidad, activada por ámbito.

- **Upstream fijado.** `nestjs/typescript-starter@3096ee7ccefed9afab2835f903ea9ad0956d62c5`
  (HEAD del upstream al adoptar; el pin no se ha movido en esta tarea). Licencia **MIT**
  declarada en `package.json` (y en la raíz del lockfile); el upstream no trae fichero
  `LICENSE` en ese commit, y no se inventa ninguno.
- **Gestor: npm**, fijado por el upstream con `package-lock.json` (`lockfileVersion` 3).
  El upstream no declara `engines` ni `packageManager`: no hay restricción declarada que
  Node 22.23.5 viole, y `npm ci` es el único modo reproducible (sin lockfile, `prepare`
  se niega antes de instalar nada).
- **Comandos naturales** (scripts del propio upstream; el pipeline no lo modifica):

  | Stage | Comando |
  |---|---|
  | `quality` | `npm run lint` (oxlint) |
  | `build` | `npm run build` (`nest build` → `dist/main.js`) |
  | `unit` | `npm run test` (Vitest) |
  | `e2e` | `npm run test:e2e` (Vitest) |
  | `coverage` | `npm run test:cov` (Vitest + `@vitest/coverage-v8`) |
  | imagen | `node dist/main` (el `start:prod` del upstream) |

- **Herramientas por identidad.** `node 22.23.5` (linux-x64) con `withTools` alrededor de
  `prepare`/`quality`/`build`/`unit`/`e2e`/`coverage`/`package`; `crane 0.22.1` en
  `publish`/`manifests` y `kubectl 1.34.0` en `deliver` (solo `real-ci` con publicación).
  Las recetas viven en `worker/process/tooling/tools-catalogue.json` de PipelinekFabric
  (`f2f1f9de`); el pipeline fija nombre y versión exacta, y el digest de árbol lo fija la
  publicación en el catálogo (PKH-971) — no se copia un digest inventado. `git` viene en
  la imagen base. Un stage que el perfil no corre no adquiere herramienta: declara
  `NOT_RUN` con su motivo. Un fallo de adquisición es infraestructura nombrada, nunca
  fallback silencioso a la imagen horneada.
- **Informes nativos, sin conversión ni parseo compensatorio.** El JUnit es el del reporter
  `junit` propio de Vitest, publicado con recibo tipado (`junitResults`) antes de
  reproducir el veredicto, y la cobertura es el `lcov.info` nativo de `@vitest/coverage-v8`.
  El veredicto es el código de salida de la suite (marcador + replay); los totales ya no se
  reconstruyen raspando el log de Vitest, viven en el recibo JUnit. Lo que una suite no
  ejecuta declara `NOT_RUN`: ninguna ausencia se disfraza de cero.

**Adopción.** 1) Fija `TS_SOURCE_URL`/`TS_SOURCE_COMMIT` en el manifiesto (o en tus
`overridable`) y no edites el upstream para que el ejemplo pase. 2) Crea el job desde
`jobs/typescript.job.json` (el catálogo es `tools/catalog.py`). 3) En el despliegue,
enlaza la key `typescript` a la plantilla base universal, no a `worker-node`: hoy el vivo
de hodei-lab (rev. 20) aún enlaza la plantilla horneada `pkh825`, mientras el repo de
Fabric ya declara `workers.toolchainTemplates` vacío en `values-hodei-lab.yaml`
(`f2f1f9de`); aplicar ese valor es paso del operador, con el rollback documentado en su
`HODEI-LAB.md`. 4) El primer run publica Node 22.23.5 en el catálogo: puede agotar la
slice de 20 s de adquisición de herramientas (run-0056 de PKH-971) hasta el resellado del
SDK de PKH-984; si ocurre, se declara `NOT_RUN` con esa causa, sin compensarla con la
imagen horneada. 5) `real-ci` con `TS_PUBLISH=true` exige además `crane`/`kubectl` por
identidad, registro, cluster y la credencial `typescript-staging-kubeconfig`.

**Ejercicio formativo.** Corre `quick` y verifica en consola `source-commit=<pin>`,
`node-version=v22.23.5`, `quality=ok`, `build=dist/main.js`, `junit-report=...`, `unit=ok`.
En **tu** clon del starter rompe una expectativa y repite: el stage cae en rojo, pero el
XML real (`failures=1`) ya está publicado — publicar primero, fallar después — y el run
acaba `FAILURE`. Restaura tu clon, corre `developer` (en el upstream fijado,
`coverage=100 threshold=60`), y comprueba los rechazos baratos: `TS_COVERAGE_MIN=101` y
un perfil inválido salen con código 2 antes de clonar nada.

**Límites.** El tramo de worker en hodei-lab es hoy `NOT_RUN` (rev. 20 con la plantilla
horneada enlazada + PKH-984 pendiente); lo medido en local —raíz de herramientas
instalada por identidad desde la receta del catálogo— es `quick`/`developer` en
`SUCCESS` y el negativo en `FAILURE` con JUnit publicado, y no cuenta como PASS del
worker. El carril de objetos sigue pendiente para este ejemplo (PKH-378, deuda ya
declarada arriba: `artifacts` usa aún `archiveArtifacts`). `containers` exige un motor
en el worker; sin motor declara `NOT_RUN` honesto. Nada publica ni despliega por
defecto: `TS_PUBLISH=false`.

## `productcatalog-go` en el worker universal (PKH-978)

El canónico Go corre como los demás canónicos: sobre la **imagen base del worker** del
despliegue (el mismo digest que usa la referencia Maven en la misma plataforma), sin plantilla
`worker-go` enlazada a su key. Go llega por identidad con
`withTools(ToolRequirement("go", "1.27.4"))` alrededor de las etapas que lo usan
(`quality`, `unit`, `race`, `coverage`, `package`); `crane` 0.22.1 y `kubectl` 1.34.0 llegan
igual, por identidad, en `manifests` y `deliver` de `real-ci`. La receta que produce Go es la
del catálogo que la imagen base trae (`core:go@1.27.4` en
`PipelinekFabric/worker/process/tooling/tools-catalogue.json`, fuente
`https://go.dev/dl/go1.27.4.linux-amd64.tar.gz`): si la activación no cuadra (versión, digest o
plataforma), el scope se niega por su nombre antes de correr el cuerpo y **no hay fallback** a
ninguna imagen especializada ni a una descarga no autorizada —se distingue el fallo de
aprovisionamiento del fallo de la aplicación—.

**Upstream fijado (no se inventa proyecto ni se retoca para pasar).** Repositorio
`GoogleCloudPlatform/microservices-demo`, commit
`c7cb6d5bfd6ea3aed768634ebbcb98cb7a523712`, slice `src/productcatalogservice`, licencia
Apache-2.0 (la del repo en esa revisión). Su `go.mod` declara `go 1.25.8` y
`toolchain go1.27.1`: el Go 1.27.4 activado lo satisface en local (`GOTOOLCHAIN=local`, que el
pipeline fija: el compilador es el que la activación nombró, no otro que Go descargue). La
revalidación barata del pin es `python3 tools/check-pins.py productcatalog-go`.

**Comandos naturales e informes, sin conversión a JUnit.** Cada etapa corre el comando propio
del upstream: `go build ./...` + `go vet ./...` (quality), `go test -v ./...` (unit y, con
`-race`, race), `go test -coverprofile=… .` + `go tool cover -func` (coverage, solo el paquete
del servicio: `genproto` es protobuf generado y queda fuera del suelo), `go mod verify` +
`go build -trimpath` + `go version -m` (package) y el `Dockerfile` propio del servicio
(publish). Go no emite JUnit XML y el pipeline **no lo convierte**: los informes nativos son el
log de `go test`, el `coverprofile` y el inventario de módulos que el binario lleva embebido; las
líneas `unit-tests=…` son evidencia de consola y el veredicto es el código de salida de
`go test` (una suite con cero tests se niega, nunca cuenta como verde). Lo que el worker base
no trae se declara, no se simula: `race` dice `NOT_RUN` sin compilador C (el detector es cgo),
`containers` dice `NOT_RUN` sin motor de contenedores o sin imagen toolchain OCI fijada por
digest, y `publish` exige el motor porque construye el `Dockerfile` del servicio.

**Adopción.** El job se crea desde [`../jobs/productcatalog-go.job.json`](../jobs/productcatalog-go.job.json)
enlazado a la plantilla **base** del despliegue (no a una `worker-go`), con los `overridable`
del manifiesto como entorno del run. En local, el mismo fichero corre contra un tools root que
lleve el árbol `go/1.27.4` por identidad (`PIPELINEK_TOOLS_ROOT`), igual que el ejemplo de
`toolchain-environment` instala `yq`:

```bash
export GO_PROFILE=quick GO_WORK_DIR=$PWD/productcatalog-go-work GO_PUBLISH=false \
       GO_TOOLCHAIN_VERSION=1.27.4 GO_COVERAGE_MIN=10 \
       GO_SOURCE_URL=https://github.com/GoogleCloudPlatform/microservices-demo.git \
       GO_SOURCE_COMMIT=c7cb6d5bfd6ea3aed768634ebbcb98cb7a523712 \
       GO_SERVICE_DIR=src/productcatalogservice GO_APP_PORT=3550 \
       GO_STAGING_SERVICE=productcatalog-go-staging
PIPELINEK_TOOLS_ROOT=<tools-root> pipelinek run --db run.db --control-root ctl \
  pipelines/productcatalog-go.pipeline.kts
```

**Ejercicio formativo (con este mismo pipeline).** 1) Corre `quick` y fija en la consola las
líneas `go-at=…`, `quality=ok toolchain=go1.27.4`, `unit-tests=4 …` y `source-commit=c7cb6d5…`:
nombran la herramienta activada, el upstream y el conteo. 2) Repite con `GO_PROFILE=developer`
y un suelo imposible por entorno (`GO_COVERAGE_MIN=100`): la etapa `coverage` se niega enseñando
el porcentaje real frente al suelo —el pipeline no fabrica el verde—. 3) Copia el fichero a un
temporal, cambia la copia a `ToolRequirement("go", "1.27.3")` y córrela en `quick`: el scope se
niega por nombre sin ejecutar `quality`; la copia se tira, el canónico no se toca. 4) Sube el
suelo solo en tu copia del manifiesto si quieres ver la admisión negando el valor antes de
arrancar. Al mover el upstream: commit nuevo en `GO_SOURCE_COMMIT` y en la anotación
`upstream-commit` del manifiesto (deben coincidir), `check-pins.py` en verde y re-sellado de
`tools/canonical-catalog.pin.json` en el commit siguiente, como manda el pin.

## Revalidación de pins upstream

Cada canónico fija su upstream en un commit. `python3 tools/check-pins.py` comprueba, sin
construir nada y sin clonar entero, que ese SHA sigue alcanzable (fetch puntual) y que el
lockfile de ese commit parsea y resuelve en la muestra barata de su ecosistema; deja una línea
de recibo por ejemplo y sale con código distinto de cero si algo falla. Los ejemplos alojados,
sin pin por diseño, salen como `SKIP`. El detalle, la invocación y el recibo de la primera
corrida están en [`../docs/revalidacion-pins.md`](../docs/revalidacion-pins.md).

## `eshop-dotnet` en el worker universal (PKH-979)

El canónico .NET reutiliza el upstream real `dotnet/eShop` fijado en
`669682e724306a48f6c6ec4c8afea941658bf3a7` (licencia MIT, .NET Foundation; verificado por
fetch puntual del commit y por `tools/check-pins.py eshop-dotnet`). La rebanada acotada es
`tests/Basket.UnitTests` (MSTest.Sdk 4.5.3 sobre Microsoft.Testing.Platform, `net11.0`) y su
proyecto referenciado `src/Basket.API`. El `global.json` upstream fija el SDK `11.0.100`
(`rollForward: latestFeature`): el pipeline pide exactamente ese SDK por identidad con
`withTools(ToolRequirement("dotnet", "11.0.100"))` y ningún digest inventado, porque el
catálogo de toolchains de Fabric (`worker/process/tooling/tools-catalogue.json` en
`PipelinekFabric@f2f1f9de87`) trae `go`, `node`, `java`, `python`, `uv`, `crane` y `kubectl`,
pero **ninguna entrada `dotnet`**. No hay imagen especializada ni provisioner paralelo: las
etapas `quality`, `unit`, `format` (solo con la puerta activada) y `package` corren `dotnet`
directamente en el worker base, y la admisión del scope nombra la causa cuando la herramienta
aún no está catalogada. El carril vivo queda **`NOT_RUN`** hasta que PKH-982 catalogue el SDK
.NET; la validación estática de este cambio es `tools/validate-pipelines.sh`.

Comandos naturales del upstream, sin adaptar el proyecto: `dotnet build` del proyecto de
pruebas en `quality`; `dotnet test` en `unit` (el veredicto es el código de salida del runner,
sin parsear su consola); `dotnet format --verify-no-changes` como puerta opt-in en `format`
(apagada por defecto: el upstream no formatea en su CI y la fuente fijada no está limpia de
formato, así que apagada dice `NOT_RUN` con ese motivo); `dotnet publish` y
`dotnet list package` en `package`. La suite no escribe fichero de informe sin extensión
adicional: si el run produce algún `*.trx` bajo `TestResults/`, se copia a los artefactos y se
nombra; si no produce ninguno, la etapa dice
`test-report=NOT_RUN reason=the-suite-writes-no-report-file`. Nada se convierte a JUnit.
Las etapas `containers` y `publish` conservan su guarda honesta: sin motor de contenedores en
el worker dicen `NOT_RUN reason=no-container-engine`.

**Guía breve de adopción.** Quien quiera correr esta referencia en su despliegue necesita:
(1) la entrada `dotnet` 11.0.100 en el catálogo de tooling que responde al worker (PKH-982),
o el mismo `withTools` resuelto por el proveedor local del CLI; (2) red saliente a
`github.com` y a NuGet (`api.nuget.org`, único origen que declara el `nuget.config` upstream);
(3) para `real-ci` con publicación, un registro y un motor de contenedores en el worker. Sin
(1), la corrida se niega en `quality` nombrando la herramienta, nunca cae a descargar un SDK
por su cuenta ni a otra imagen. Con (1), el mismo digest de worker base que usa Maven ejecuta
las cuatro etapas de herramienta; ninguna imagen por lenguaje interviene.

**Ejercicio formativo** (con el mismo pipeline, sin proyecto inventado):
1. Corre el perfil `quick` en local y observa dónde se niega hoy: `prepare` clona el upstream
   fijado y verifica `source-commit=`; la primera etapa con herramienta pide `dotnet 11.0.100`
   por identidad y la admisión responde que no está instalada/catalogada. Esa negativa nombrada
   es el `NOT_RUN` declarado, no un fallo del proyecto.
2. Cambia una sola cosa en el upstream clonado (por ejemplo, rompe un test de
   `Basket.UnitTests`) y confirma que, una vez catalogado el SDK, el rojo llega por el código
   de salida de `dotnet test` con la consola del runner a la vista, sin que el pipeline tenga
   que interpretar el resumen.
3. Activa `DOTNET_FORMAT_GATE=true` en `developer` y observa la diferencia entre la puerta
   real (roja sobre la fuente fijada) y el `NOT_RUN` honesto con la puerta apagada.
