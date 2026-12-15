# Revalidación de pins upstream de los ejemplos canónicos

Los ejemplos canónicos fijan su proyecto upstream en un commit concreto, declarado en el
manifiesto (`*_SOURCE_URL` y `*_SOURCE_COMMIT` en `pipelines/<ejemplo>.pipeline.yaml`, con el
mismo SHA en la anotación `upstream-commit`). Si ese commit deja de servirse o el lockfile deja
de resolver, el ejemplo fallaría en su etapa de preparación sin aviso previo. La comprobación
periódica de esos pins es `tools/check-pins.py`: barata, sin construir nada, con una línea de
recibo por ejemplo.

## Cómo se invoca

```bash
python3 tools/check-pins.py                 # los 4 canónicos con lockfile + SKIP de los alojados
python3 tools/check-pins.py typescript      # solo los ejemplos nombrados
python3 tools/check-pins.py --all           # todo pipeline fijado de pipelines/
python3 tools/check-pins.py self-test       # prueba offline de los parsers (sin red)
```

Opciones: `--root DIR` (raíz del repo, por defecto la carpeta del propio script),
`--max-heads N` (hrefs del lock realmente preguntados por HEAD, por defecto 8) y
`--timeout S` (segundos por operación de red, por defecto 30).

Códigos de salida: `0` si todo lo comprobado está OK, `1` si algo falla (la línea `FAIL` nombra
el ejemplo y la causa), `2` en errores de uso (por ejemplo, un ejemplo que no existe).

## Qué comprueba y qué no

Por cada ejemplo con pin, sin clonar el repo entero y sin ejecutar ningún build:

1. **El SHA sigue alcanzable.** `git ls-remote` prueba que el repositorio responde, y un fetch
   puntual y somero (`--depth 1 --filter=blob:none`) de ese único commit prueba que el objeto se
   sirve: el HEAD del fetch ha de ser exactamente el pin. Un commit abandonado por un force-push
   se rechaza aquí, antes de que ningún build lo intente.
2. **El lockfile resuelve en el sentido barato de su ecosistema.** El fichero está en el árbol
   fijado y se lee de ese fetch puntual; se parsea (`pom.xml`, `uv.lock`, `package-lock.json`,
   `go.mod`/`go.sum` de la rebanada), se verifica su coherencia interna (cada `require` de Go
   está en `go.sum`, cada dependencia de `uv.lock` es un paquete bloqueado, cada entrada de npm
   lleva versión) y se pregunta por HEAD una muestra acotada de los hrefs que el propio lock
   declara: POMs en Maven Central, ficheros en el host de PyPI tras `uv.lock`, tarballs en el
   registro de npm o documentos `.info` en el proxy de Go. La línea de recibo dice siempre
   cuántos hrefs de cuántos se han preguntado.

Lo que **no** comprueba, dicho sin rodeos: ningún build, restore ni instalación completos, ni
la descarga del árbol de dependencias. Una muestra HEAD en verde prueba que esos hrefs e índices
responden, no que `npm ci`, `uv sync --frozen`, `go mod verify` o un build Maven pasarían. Las
dependencias Maven sin versión declarada (las fija el parent o el BOM) se cuentan en el recibo
pero no se preguntan una a una.

Los ejemplos alojados no fijan upstream —`petclinic-hosted` clona `main` y `maquinaria-hosted`
no tiene upstream—: quedan fuera de la comprobación y el recibo lo dice con una línea `SKIP`.

## Primera corrida (2026-12-15)

Salida literal de `python3 tools/check-pins.py`, con la herramienta ya terminada:

```text
check-pins 2026-12-15: upstream pin revalidation (targeted fetch + lock parse + bounded HEAD sample; no build)
OK petclinic-maven: sha=500158f73241 SHA reachable by targeted fetch (reachable object, not a ref tip, FETCH_HEAD == pin); lock pom.xml parses (parent org.springframework.boot:spring-boot-starter-parent:4.1.0, 3 concrete-version dependencies, 25 without a declared version -- fixed by the parent/BOM, not HEAD-checked); HEAD 4 of 4 declared hrefs by HEAD all 200
OK fastapi: sha=aabb90126964 SHA reachable by targeted fetch (reachable object, not a ref tip, FETCH_HEAD == pin); lock uv.lock parses (80 packages, 79 file hrefs, index https://pypi.org/simple); HEAD 8 of 79 declared hrefs by HEAD all 200
OK productcatalog-go: sha=c7cb6d5bfd6e SHA reachable by targeted fetch (reachable object, not a ref tip, FETCH_HEAD == pin); lock go.mod/go.sum parse (57 requires, every one present in go.sum); HEAD 8 of 57 declared hrefs by HEAD all 200
OK typescript: sha=3096ee7ccefe SHA reachable by targeted fetch (tip of HEAD, FETCH_HEAD == pin); lock package-lock.json parses (lockfileVersion 3, 381 entries, 380 with a resolved href); HEAD 8 of 380 declared hrefs by HEAD all 200
SKIP maquinaria-hosted: no upstream pin (no pin is declared); hosted/no-pin example, out of scope for pin revalidation
SKIP petclinic-hosted: no upstream pin (main (sin fijar)); hosted/no-pin example, out of scope for pin revalidation
summary: 4 OK, 0 FAIL, 2 SKIP
```

En corto: los cuatro pins siguen alcanzables hoy y sus lockfiles parsean y resuelven en la
muestra preguntada. El pin de `typescript` es además la punta de `HEAD` en su repo; los otros
tres son objetos alcanzables que ya no son punta de ninguna rama, y el fetch puntual los sirve
igual. No se ha encontrado ningún pin muerto en esta primera corrida, así que no hay nada que
arreglar: si una corrida futura imprime un `FAIL`, esa línea es el aviso y la corrección del
pin es otra tarea.

La misma comprobación con `--all` (13 OK, 0 FAIL, 3 SKIP el 2026-12-15) cubre también los
canónicos de Rust y .NET y los pipelines de patrones Jenkins que comparten los mismos pins
upstream, reutilizando cada fetch puntual por (repo, SHA).
