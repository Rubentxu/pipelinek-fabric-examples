# Maquinaria Jenkins alojada (timeout, retry, post y parámetros tipados)

Este directorio versiona un ejemplo alojado corto de la maquinaria clásica de
Jenkins que no depende del lenguaje del proyecto medido: un `timeout` que
corta de verdad, un `retry` que reintenta, un `post` que corre tras éxito y
tras fallo, y parámetros tipados que cambian el comportamiento. Corre como
job inline (`pipelineKey` = nombre del job) con el `.pipeline.kts` verbatim
como `inlineScript`. Sin red, sin toolchain y sin secretos; cada corrida dura
~21 s.

## Qué demuestra (y su oráculo en consola)

- **Parámetros tipados** (`parameters {}`: `string`, `boolean`, `choice`).
  En alojado los declara también el formulario del job con los mismos nombres
  y defectos, y el valor entregado llega al entorno de los pasos `sh` como
  variable del mismo nombre: la consola muestra
  `parametro-who=…`, `parametro-fail=…` y `parametro-mode=…` con lo entregado,
  no con el defecto. El boolean manda de verdad: con `MAQ_FAIL=true` la etapa
  `fallo-controlado` sale con código 1 y la corrida cierra FAILURE; con
  `false` ni se inmuta.
- **`retry(3) { }`.** La etapa `reintento` lleva un contador en el workspace
  (`attempts.txt`, persiste entre intentos): la consola muestra el intento 1
  en FAILURE (`shell exited with code 1`), `retry-attempt=2` y
  `retry-passed-attempt=2`. La etapa cierra SUCCESS al segundo intento.
- **`timeout(2, "SECONDS") { }`.** La etapa `timeout-cortado` duerme 30 s con
  un timeout de 2 s. La consola nombra el corte:
  `failed [RESOURCE]: durable shell timed out`. Un `catchError(buildResult =
  "SUCCESS")` pliega ese fallo para que la corrida siga y cierre SUCCESS; el
  paso FAILED por timeout queda a la vista en el resumen de la etapa.
- **`post { }` de pipeline.** `always` deja `post-always-marker` en éxito y
  en fallo; `success` deja `post-success-marker` solo en la corrida SUCCESS y
  `failure` deja `post-failure-marker` solo en la FAILURE. El marcador
  contrario está ausente en cada corrida.

## Qué necesita en alojado

- Un job `PipelineKFlowDefinition` (`sourceType=inline`, `pipelineKey` =
  nombre del job) con este `.pipeline.kts` verbatim como `inlineScript`, un
  formulario con los tres parámetros declarados (`MAQ_WHO` string defecto
  `mundo`, `MAQ_FAIL` boolean defecto `false`, `MAQ_MODE` choice
  `fast`/`safe` defecto `fast`) y la concesión `pipelineKey -> plantilla`.
- Una plantilla de flota con shell (`sh`, `expr`, `sleep`): en `fabric-dev`,
  la base `worker` (padre de las demás, entorno de plantilla vacío). Este
  script no lee `System.getenv` para configurarse y no toca red ni
  credenciales. El manifiesto gemelo fija estos valores.

## Verificación al versionarlo (PKH-677)

Sonda previa en `fabric-dev` (jobs desechables `ej677-sonda*`, corridas
`run-0091`–`run-0095`, plantilla `worker`) y verificación desde este fichero
(job desechable `ej677-maquinaria`, script verbatim, concesión a `worker`):

- Corrida 1 (`MAQ_FAIL=false`, `MAQ_WHO=verificacion-677`, `MAQ_MODE=safe`):
  build #1 / `run-0096` SUCCESS (21340 ms). Parámetros con lo entregado,
  retry aprobado en el intento 2, timeout nombrado
  (`durable shell timed out`) y plegado por `catchError`,
  `post-always-marker` + `post-success-marker` presentes,
  `post-failure-marker` ausente.
- Corrida 2 (`MAQ_FAIL=true`): build #2 / `run-0097` FAILURE (20840 ms).
  `fallo-controlado-on-purpose`, `post-always-marker` +
  `post-failure-marker` presentes, `post-success-marker` ausente.
- `tools/catalog.py check`: `14 job(s), 0 problem(s)`.
  `tools/validate-pipelines.sh`: `validated 14 pipeline(s), 0 failure(s)`.
  Este subdirectorio alojado queda fuera del glob de ambas puertas por
  diseño, como `petclinic-hosted/`. Además,
  `pipelinek validate maquinaria-hosted.pipeline.kts` pasa en local
  (`VALIDATION SUCCESSFUL`): el ejemplo usa solo superficie validable, así
  que la puerta local también lo cubre.

## Límites medidos (qué quedó fuera y por qué)

- **`System.getenv` del script no ve los parámetros del formulario**
  (medido: `NULL` con el valor entregado presente en el shell). En alojado
  la lectura soportada es la variable de entorno del paso `sh`; por eso el
  branch del fallo controlado va en shell y no en Kotlin.
- **El paso `param("…")` existe y corre en alojado** (SUCCESS en sonda), pero
  por diseño no vuelca el valor ni a la consola ni al shell, así que este
  ejemplo no lo usa como oráculo: lee la variable de entorno, que sí se ve.
- **Timeout sin `catchError`**: medido en sonda (`run-0095`): la etapa y la
  corrida cierran FAILURE con el mismo corte nombrado. Este ejemplo lo pliega
  con `catchError(buildResult = "SUCCESS")` para cerrar SUCCESS en la primera
  corrida; el `catchError` pelado (sin resultado) deja la corrida UNSTABLE
  (medido en sonda, `run-0091`).
- **`options { timeout }` por etapa existe en el DSL**
  (`OptionsScope.timeout`) pero no se ejercitó en alojado: el ejemplo usa el
  bloque `timeout { }`, que sí está probado. Tampoco hay `retry` con delay:
  el DSL lo rechaza nombrando la forma de bloque.
- **Validación de tipos en alojado**: un `choice` fuera del conjunto se
  rechaza al lanzar (HTTP 500 de `buildWithParameters`, sin build); un
  `boolean` con texto no booleano lo coerciona Jenkins a `false` y la
  corrida sigue (medido). El parámetro de tipo password lo rechaza Fabric
  (PKH-674/F12); aquí no se duplica.
