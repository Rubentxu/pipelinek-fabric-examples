# pipelinek-fabric-examples

Canonical PipelineK Fabric examples. Pipelines live under `pipelines/`.

License: Apache-2.0 (see LICENSE).

## Publicación explícita de informes JUnit (PKH-355, migrada a `junit.results` en PKH-403)

The three JVM/JS/Python references (`petclinic-maven`, `typescript`, `fastapi`) publish the **real**
JUnit XML of every suite they run, **even when that suite fails**, as an explicit publication:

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

**Migrated:** `petclinic-maven` and `fastapi`. **Pending (declared debt):** `typescript`,
`axum-chat`, `eshop-dotnet`, `productcatalog-go` — their `artifacts` stage still calls
`archiveArtifacts`.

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


## Reports of the PetClinic unit suite, also when it fails

`petclinic-maven` publishes three things from the `unit` stage (any profile that runs it), before
the verdict is replayed:

| What | Where it lands | How |
|---|---|---|
| JUnit receipt | the `junit.results` step output | `junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)` |
| Per-class `TEST-*.xml` | archived artifacts of the run, under `unit/junit-reports/unit/` | `archiveArtifacts("junit-reports/unit/TEST-*.xml")`: the controller counts the suite from these files |
| JaCoCo HTML | the HTML report `JaCoCo unit`, with its own `index.html`, `jacoco-resources/` and package pages | `jacoco:report` from the execution data the test JVM left, then `publishHTML("JaCoCo unit", "jacoco-html/unit")` |

The same `archiveArtifacts` line covers the `integration` and `containers` suites (no HTML there).

Run it locally with the sealed runtime (the `pipelinek` of the PATH may be older):

```
export PETCLINIC_PROFILE=quick PETCLINIC_WORK_DIR=$PWD/petclinic-work PETCLINIC_PUBLISH=false \
       PETCLINIC_REGISTRY_INSECURE=false PETCLINIC_IMAGE_REPOSITORY=petclinic PETCLINIC_COVERAGE_MIN=60 \
       PETCLINIC_SOURCE_URL=https://github.com/spring-projects/spring-petclinic.git \
       PETCLINIC_SOURCE_COMMIT=500158f732419217507c7656904b8e6aa1bcc0d6 PETCLINIC_APP_PORT=8080 \
       PETCLINIC_STAGING_SERVICE=petclinic-staging
pipelinek run --db run.db --control-root ctl pipelines/petclinic-maven.pipeline.kts
```

Expected, green: `unit-tests=72 unit-failures=0 ...`, `jacoco-html=jacoco-html/unit/index.html`, the
run ends `SUCCESS`, `ctl/artefacts/<run>/unit/junit-reports/unit/` holds one `TEST-*.xml` per test
class and `ctl/artefacts/<run>/html-JaCoCo_0020unit-*/index.html` is byte-identical to the one JaCoCo
wrote. Expected, with a failing test: the same files exist (plus the failing class), the stage still
ends red with `the unit suite failed: its real XML is published at ...` and the run is `FAILURE`:
publishing never changes the verdict. A suite that wrote no execution data says
`jacoco-html=NOT_RUN reason=no-execution-data` and publishes no HTML.

Limits: the coverage shown is that of the unit suite only (integration tests are excluded from
it); the `real-ci` coverage floor still reads the full `verify` report. An isolated HTML preview
does not run JavaScript, so the sortable tables of JaCoCo do not sort there, but every link and
asset is relative and works. The reports hold test names, class names and counters: no environment
values, credentials or host paths.

A timing/gates summary published by the local CI itself (dogfooding) is left as a later adoption in
the repository that owns that CI; this example adds no pipeline for it.

## The catalog of example jobs (`jobs/`)

Every pipeline in this directory has a job description in [`../jobs/`](../jobs/): one
`<key>.job.json` per example, naming its pipeline, its manifest, what it shows, what it needs, how
long it takes and whether it can run where the tour of `try-it.sh` runs. The folder is the single
source the Jenkins jobs of the examples are created from: nothing is created or edited by hand.
`python3 tools/catalog.py list` prints it; `python3 tools/catalog.py check` is the law that the
catalog is whole (a job per pipeline and a pipeline per job, a manifest that defaults to `quick`,
nothing that publishes, deploys, applies or reports unless declared, every destination empty, a
reason for every `NOT_RUN`, a product gap listed wherever the script declares one, no secret);
`python3 tools/catalog.py self-test` plants a defect for each law and demands the check says it.

The six canonical pipelines (`petclinic-maven`, `fastapi`, `productcatalog-go`, `typescript`,
`axum-chat`, `eshop-dotnet`) are the per-language references. The nine below are the pipelines a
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

## Toolchain por identidad y entorno reutilizable por referencia (`toolchain-environment`)

Enseña a correr con una herramienta que la imagen base no trae **sin construir una imagen por
combinación**: la etapa `tools` fija `yq` 4.53.3 por nombre, versión y digest y lo activa solo
alrededor de sus pasos; la etapa `environment` activa el entorno compuesto `toolchain-demo`
(revisión 1, lock fijado en el pipeline) cuya definición publicada trae la misma herramienta y
dos variables planas. Cada etapa imprime la versión activada y la salida de un comando real
sobre datos que el propio pipeline escribe, y solo termina en verde si ambos coinciden con los
pines. Este ejemplo no clona nada, no publica nada y no necesita red en ejecución.

**Plantilla frente a configuración de run.** El `.pipeline.kts` es la plantilla: los pines van
literales en el texto (nombre, versión, digest; nombre, revisión numérica y lock), porque en
Fabric la admisión lee la referencia del texto antes de arrancar y un pin calculado en tiempo de
ejecución no se puede admitir. El `.pipeline.yaml` es la configuración del run y aquí solo lleva
el perfil (`quick` por defecto; `developer` y `real-ci` corren las mismas dos etapas). La
configuración de la máquina —qué instalaciones y qué catálogo de entornos responden— nunca va en
ningún fichero del ejemplo: son variables de entorno del proceso (`PIPELINEK_TOOLS_ROOT`,
`PIPELINEK_ENVIRONMENTS_CATALOGUE`, y opcionalmente el catálogo instalador
`PIPELINEK_TOOLS_CATALOGUE` con `PIPELINEK_TOOLS_OFFLINE=true` para no instalar nada en línea).

**Precondiciones y preparación local.** Hace falta el runtime sellado 0.106.0 (un `pipelinek` de
versión anterior en el `PATH` no trae estos scopes): `PIPELINEK_BIN=<ruta>/bin/pipelinek`.
La herramienta se instala **por identidad**: un árbol `<root>/yq/4.53.3/` con `bin/yq`, su
`tool.json` (`name`, `version`, `digest`, `binDirs`, `exports`) y su `manifest.json`; sin
`manifest.json` vale el descriptor, con él el lector re-digiere el árbol y se niega si los bytes
cambiaron. El digest fijado es el del árbol (`sha256` de la línea canónica
`bin/yq|<sha256 del binario>|x|<tamaño>`): si tu build de plataforma difiere, el run se niega por
digest con nombre y remedio; recalcula el digest de tu árbol y vuelve a fijarlo en el pipeline y
en la definición del entorno. El entorno se publica en un catálogo JSON de la máquina
(`{"schema":1,"environments":[{"name":"toolchain-demo","revision":"1","tools":[...],"variables":{...},"lock":"sha256:..."}]}`),
donde `lock` es la huella canónica de la definición; el pipeline fija ese lock y un catálogo que
publique otra definición con el mismo nombre y revisión se niega por lock. Con eso:

```bash
export PIPELINEK_BIN=/ruta/al/runtime-0.106.0/bin/pipelinek
export PIPELINEK_TOOLS_ROOT=$PWD/tools-demo
export PIPELINEK_ENVIRONMENTS_CATALOGUE=$PWD/environments.json
"$PIPELINEK_BIN" run --db run.db --control-root ctl pipelines/toolchain-environment.pipeline.kts
```

Verde esperado: `tools-scope=ok output=toolchain`, `environment-scope=ok output=true` y el run
en `SUCCESS`. Sin raíz de herramientas o sin catálogo, cada scope se niega **por su nombre**
antes de correr ningún paso: no hay respuesta por defecto ni sustitución silenciosa.

**Fabric, con honestidad.** En Fabric la referencia se admite antes de arrancar (nombre, revisión
y lock literales; el catálogo del run lo escribe la admisión, nunca el pipeline) y las herramientas
las responde el broker bajo el lease del run: no hace falta ninguna imagen con `yq`. **Límite
vigente:** un servicio que lleva los entornos de un run no puede brokerar también sus herramientas
(un servicio compone un solo tipo de sesión de proveedor), así que un run que fija herramientas
dentro de un entorno que activa se niega antes de empezar, con ese motivo. Por eso el ejemplo
**no se afirma ejecutado en cluster**: `NOT_RUN` en `fabric-dev` (sin carril que lo demuestre aquí).
La forma que sí corre extremo a extremo en Fabric es partirlo en dos runs —uno solo con la etapa
de herramienta y otro solo con la de entorno, quitando el bloque que no aplique—; en local ambos
proveedores responden independientes y el ejemplo combinado corre entero. Si un worker no tiene
proveedor ni catálogo (sin soporte de plataforma), la vuelta es la imagen toolchain de siempre:
imagen base con `yq` 4.53.3 instalado y los pasos `sh` directos, sin scopes; el pipeline no cambia
salvo quitar los dos bloques.

**Air-gap.** Prepara fuera de línea el árbol completo de la release (binario, `tool.json`,
`manifest.json`) y el catálogo JSON en disco: el proveedor local no instala nada nunca, y con el
catálogo instalador el modo offline se niega a obtener lo que no esté presente y fijado. Nada del
ejemplo descarga en ejecución.

**Secretos.** El ejemplo no enlaza ninguna credencial y la definición tampoco: solo declara
referencias y variables planas. Una definición puede enlazar credenciales `string`/`file` por su
id (la admisión las acota al run); los valores nunca viajan en el pipeline, en el manifiesto ni en
el catálogo, y el ámbito es el del run admitido, sin privilegios globales.

## Revalidación de pins upstream

Cada canónico fija su upstream en un commit. `python3 tools/check-pins.py` comprueba, sin
construir nada y sin clonar entero, que ese SHA sigue alcanzable (fetch puntual) y que el
lockfile de ese commit parsea y resuelve en la muestra barata de su ecosistema; deja una línea
de recibo por ejemplo y sale con código distinto de cero si algo falla. Los ejemplos alojados,
sin pin por diseño, salen como `SKIP`. El detalle, la invocación y el recibo de la primera
corrida están en [`../docs/revalidacion-pins.md`](../docs/revalidacion-pins.md).
