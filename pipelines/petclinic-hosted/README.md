# PetClinic alojado (ejemplo inline para Jenkins/Fabric)

Este directorio versiona el ejemplo que corre en vivo en `fabric-dev` como
job inline (`ejemplo-pipeline-real`, probado desde PKH-664 y recuperado de
su `config.xml` en PKH-672). Antes de PKH-672 vivía solo como script del
job: recrearlo a mano podía divergir de lo probado.

## Qué es

Ocho etapas sobre spring-petclinic, tal cual las escribe el script vivo:
`checkout` (clona `main` y registra el commit), `compile`, `unit-tests`
(suite sin `MySqlIntegrationTests`, JUnit publicado con
`publishJUnitReports`), `quality-gate` en paralelo (sin secretos obvios en
el fuente y conteo de informes coherente), `package` (jar fino archivado y
guardado con `stash`), `stash-restore` (borra `dist`, restaura con
`unstash` y verifica el SHA-256), `report` (informe HTML publicado) y
`summary`.

## Qué necesita en alojado

- Un job `PipelineKFlowDefinition` (`sourceType=inline`, `pipelineKey` =
  nombre del job) con este `.pipeline.kts` verbatim como `inlineScript`, y
  la concesión `pipelineKey -> plantilla` que le da el worker.
- Una plantilla de flota con toolchain Maven/JDK y `git` (en `fabric-dev`,
  `worker-maven`: imagen por digest, padre `worker`, CPU 2,0 y 4096 MiB
  heredados, plazos heredados). Su entorno de plantilla va **vacío**: a
  diferencia del canónico, este script no lee `System.getenv`, así que no
  hay variables que fijar por plantilla. Este repositorio no tiene
  manifiesto de plantillas; la definición necesaria es esa: imagen con el
  toolchain y entorno vacío.
- Salida de red a `github.com` y Maven Central desde el worker.
- El spool `/var/lib/pipelinek/spool/petclinic-hosted` escribible por el
  usuario del worker: ahí van `TMPDIR` y el repo local de Maven.

## Dos límites medidos que el script ya trae resueltos

- **Tmpfs de 256 MiB del worker.** El scratch de control no admite el repo
  de Maven ni los temporales de la compilación: por eso todo Maven usa
  `-Dmaven.repo.local=/var/lib/pipelinek/spool/petclinic-hosted/m2` y
  `TMPDIR` bajo ese spool (medido en PKH-664 y confirmado en PKH-676).
- **Jar fino.** El `package` usa `-Dspring-boot.repackage.skip=true`: el
  artefacto archivado es el jar sin el repackage gordo de Spring Boot. Es
  una decisión de este ejemplo alojado, no del canónico.

## Cuál usar

- Para correrlo **alojado como job inline** y ver las ocho etapas de
  Jenkins (JUnit, artefacto descargable, informe HTML, stash verificado):
  este directorio.
- Para correrlo **en local con `pipelinek run`** y manifiesto, con commit
  fijado, perfiles `quick`/`developer`/`real-ci`, cobertura, SBOM e imagen:
  el canónico [`../petclinic-maven.pipeline.kts`](../petclinic-maven.pipeline.kts)
  con su [`../petclinic-maven.pipeline.yaml`](../petclinic-maven.pipeline.yaml).
  Este ejemplo alojado no lo duplica ni lo sustituye: no fija el commit de
  upstream (el conteo de tests es el del `main` del momento y queda
  registrado en la consola y en el informe de cada corrida).

## Verificación al versionarlo (PKH-672)

Corrida desde el `.pipeline.kts` de este directorio, verbatim como
`inlineScript` de un job desechable en `fabric-dev` (misma plantilla
`worker-maven` y concesión `pipelineKey -> worker-maven` que
`ejemplo-pipeline-real`): build #1 / `run-0090` en SUCCESS (116080 ms).
En esa corrida el `main` medido era `3be767b4d6ebde5e331302c546d31a3e6884737c`:
82 tests (80 pasados, 0 fallos, 2 omitidos; 17 informes JUnit), jar
`spring-petclinic-4.0.0-SNAPSHOT.jar` (464945 bytes) descargable como
artefacto con su SHA-256 verificado tras stash/unstash, e informe HTML en
verde. Esos conteos son los de ese commit: upstream sigue en `main` sin
pin, así que cambiarán con cada corrida.
