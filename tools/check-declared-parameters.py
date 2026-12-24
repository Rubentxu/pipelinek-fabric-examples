#!/usr/bin/env python3
"""La declaracion de parametros de los pipelines canonicos, comprobada.

Los pipelines canonicos declaran en el DSL los parametros que aceptan: el
nombre, el tipo y, para el perfil, el conjunto cerrado. El manifiesto hermano
conserva los defaults del despliegue y el entorno fijo; la declaracion es el
contrato, y el manifiesto no es una segunda declaracion.

Lo que este comprobador exige, y por que:

  * cada canonico tiene un bloque `parameters { }`;
  * los nombres declarados son los que el manifiesto lleva como overridable
    (una sola fuente de verdad: el default del despliegue y la declaracion
    nombran los mismos parametros);
  * el perfil se declara como `choice` y su conjunto cerrado es el de los
    perfiles que el pipeline corre;
  * los interruptores de publicacion se declaran como `boolean`;
  * ninguna declaracion lleva default (el default es del despliegue);
  * ninguna declaracion es obligatoria (el valor del despliegue llega por el
    entorno, y una obligatoria rechazaria la invocacion antigua);
  * cada parametro declarado llega al guion: lo lee el cuerpo con
    `paramValue("NOMBRE")`, o lo escribe el primer stage en `env.sh`;
  * cada lectura con `paramValue("NOMBRE")` nombra un parametro declarado: una
    lectura de un nombre que nadie declara rompe el guion al construir el plan;
  * el perfil se lee con la lectura tipada, porque es el parametro que decide
    que etapas corren y el valor lo decide el plan, no el shell;
  * el piso de la cobertura declara el rango que acepta, para que un valor que
    no encaja se niegue en la admision y no solo en el shell que lo lee;
  * los valores privados de la app no son parametros ni se exportan a `env.sh`:
    el manifiesto no los lleva como overridable, el primer stage no los copia
    al fichero persistente, las etapas que los consumen los enlazan como
    credenciales del store y el perfil sin enlace cae a un valor efimero en
    el proceso del paso (PKH-845).

    catalog.py check              las leyes del catalogo de jobs/
    catalog.py self-test          la prueba de esas leyes
    check-declared-parameters.py  este comprobador
    check-declared-parameters.py self-test   la prueba de sus leyes

Codigos de salida: 0 si todo lo comprobado esta OK, 1 si algo falla (la linea
FAIL nombra el pipeline y la causa), 2 en errores de uso.
"""

from __future__ import annotations

import argparse
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import textwrap
from pathlib import Path

# Los pipelines que declaran sus parametros, y el prefijo de sus nombres.
CANONICAL = ("petclinic-maven", "fastapi", "productcatalog-go", "typescript", "axum-chat", "online-boutique-slice")

# Los valores privados de la app de fastapi: nunca un parametro del job ni una
# linea de env.sh. developer/real-ci los enlazan desde el store solo en las
# etapas que los consumen; quick corre sin enlace y el shell cae al literal
# efimero del fragmento. PKH-793 difirio esta conversion; PKH-845 la cierra.
# Cada tupla: (variable de entorno del paso, identificador de la credencial).
PRIVATE_VALUES = {
    "fastapi": (
        ("FASTAPI_SECRET_KEY", "fastapi-secret-key"),
        ("FASTAPI_FIRST_SUPERUSER_PASSWORD", "fastapi-first-superuser-password"),
    ),
}

# Los marcadores sinteticos de la simulacion: si aparecen en un fichero
# persistente o en una salida, la ley de lo privado esta rota.
PRIVATE_MARKERS = ("pk845-marker-secret-7f3a1c", "pk845-marker-password-9c2e4b")

# Los parametros que son un interruptor de publicacion: su valor es un si o un no.
SWITCH = re.compile(r"_(PUBLISH|REGISTRY_INSECURE)$")

# Una llamada: el identificador, el espacio que el formato quiera y el
# parentesis. El espacio entre el nombre y el parentesis es FORMATO, no la ley:
# un reformateo cosmetico no puede poner el comprobador en rojo.
CALL = r"[ \t]*\("

DECLARATION = re.compile(
    r'^\s*(?P<kind>string|boolean|choice)' + CALL + r'\s*"(?P<name>[A-Za-z_][A-Za-z0-9_]*)"(?P<rest>.*)$'
)
CHOICES = re.compile(r'listOf' + CALL + r'(?P<values>[^)]*)\)')

# El mapa de etapas que dice que perfil corre que. Los perfiles son sus claves,
# y la forma de escribir el mapa no es la ley: la factoria del valor, los
# espacios y los saltos de linea son formato, y una ley que lee un formato
# convierte un reformateo cosmetico en un rojo que no dice nada.
STAGES_OF_PROFILE = re.compile(r'^\s*val\s+stagesOfProfile\b', re.MULTILINE)
NEXT_DECLARATION = re.compile(r'^\s*val\s', re.MULTILINE)
PROFILE_KEY = re.compile(r'^\s*"(?P<profile>[a-z][a-z0-9-]*)"\s+to\b', re.MULTILINE)

# El rango que declara un parametro numerico, leido de su linea.
DECLARED_RANGE = re.compile(r'range' + CALL + r'\s*(?P<min>-?\d+)\s*,\s*(?P<max>-?\d+)\s*\)')

EXPORTED = re.compile(r'^\s*"(?P<name>[A-Z][A-Z0-9_]*)",?\s*$')
PARAMETER_READ = re.compile(r'paramValue' + CALL + r'\s*"(?P<name>[A-Za-z_][A-Za-z0-9_]*)"\s*\)')


def manifest_overridables(text: str) -> list[str]:
    """Los nombres que el manifiesto declara como overridable, en el orden del fichero."""
    names: list[str] = []
    in_overridable = False
    for line in text.splitlines():
        if re.match(r"^  overridable:\s*$", line):
            in_overridable = True
            continue
        if in_overridable and re.match(r"^  \S", line):
            in_overridable = False
        if not in_overridable:
            continue
        name = re.match(r"^    ([A-Z][A-Z0-9_]*):\s*$", line)
        if name:
            names.append(name.group(1))
    return names


def parameters_block(script: str) -> list[str] | None:
    """Las lineas del bloque `parameters { }`, o None si el pipeline no lo tiene."""
    lines = script.splitlines()
    start = None
    for index, line in enumerate(lines):
        if re.match(r"^\s*parameters\s*\{\s*$", line):
            start = index
            break
    if start is None:
        return None
    block: list[str] = []
    for line in lines[start + 1:]:
        if re.match(r"^\s*\}\s*$", line):
            return block
        block.append(line)
    return None


def declared(block: list[str]) -> list[tuple[str, str, str | None, bool, bool]]:
    """Cada declaracion del bloque: (nombre, tipo, conjunto cerrado, obligatorio, declara default)."""
    found: list[tuple[str, str, str | None, bool, bool]] = []
    for line in block:
        match = DECLARATION.match(line)
        if not match:
            continue
        rest = match.group("rest")
        choices = None
        listed = CHOICES.search(rest)
        if listed:
            choices = ",".join(re.findall(r'"([^"]*)"', listed.group("values")))
        required = not re.search(r"required\s*=\s*false", rest)
        declares_default = re.search(r"default(Value)?\s*=", rest) is not None
        found.append((match.group("name"), match.group("kind"), choices, required, declares_default))
    return found


def declared_ranges(block: list[str]) -> dict[str, tuple[int, int]]:
    """El rango que declara cada parametro que declara uno, por nombre."""
    ranges: dict[str, tuple[int, int]] = {}
    for line in block:
        match = DECLARATION.match(line)
        if not match:
            continue
        found = DECLARED_RANGE.search(line)
        if found:
            ranges[match.group("name")] = (int(found.group("min")), int(found.group("max")))
    return ranges


def profiles_of(script: str) -> list[str]:
    """Los perfiles que el pipeline declara que corre: las claves del mapa de etapas.

    El mapa se busca por su declaracion y se lee hasta la siguiente, y de el se
    toman las claves. El valor del mapa se lee por su forma --la factoria, los
    espacios, los saltos de linea-- y no por una letra: un reformateo cosmetico no
    puede poner el comprobador en rojo.
    """
    start = STAGES_OF_PROFILE.search(script)
    if start is None:
        return []
    block = script[start.start():]
    following = NEXT_DECLARATION.search(block, start.end() - start.start())
    if following is not None:
        block = block[:following.start()]
    return [m.group("profile") for m in PROFILE_KEY.finditer(block)]


def exported_names(script: str) -> list[str]:
    """Los nombres que el primer stage escribe en `env.sh`."""
    names: list[str] = []
    inside = False
    for line in script.splitlines():
        if re.match(r"^\s*val exportedVariables\s*=", line):
            inside = True
            continue
        if inside:
            if re.match(r"^\s*\)", line):
                break
            match = EXPORTED.match(line)
            if match:
                names.append(match.group("name"))
    return names


def check(root: Path) -> list[str]:
    """Cada manera en que la declaracion no es la que debe, como frases. Vacio significa que las leyes se cumplen."""
    problems: list[str] = []
    for key in CANONICAL:
        script_path = root / "pipelines" / f"{key}.pipeline.kts"
        manifest_path = root / "pipelines" / f"{key}.pipeline.yaml"
        if not script_path.is_file():
            problems.append(f"{key}: the pipeline is not a file")
            continue
        if not manifest_path.is_file():
            problems.append(f"{key}: the manifest is not a file")
            continue
        script = script_path.read_text(encoding="utf-8")
        manifest = manifest_path.read_text(encoding="utf-8")

        block = parameters_block(script)
        if block is None:
            problems.append(f"{key}: the pipeline declares no parameters")
            continue

        declarations = declared(block)
        if not declarations:
            problems.append(f"{key}: the parameters block declares nothing")
            continue

        names = [name for name, _, _, _, _ in declarations]
        duplicates = {name for name in names if names.count(name) > 1}
        for name in sorted(duplicates):
            problems.append(f"{key}: the parameter '{name}' is declared more than once")

        overridables = manifest_overridables(manifest)
        expected = overridables
        for name in expected:
            if name not in names:
                problems.append(f"{key}: the parameter '{name}' is not declared")
        for name in names:
            if name not in expected:
                problems.append(f"{key}: the parameter '{name}' is declared and the manifest does not carry it")

        profiles = profiles_of(script)
        for name, kind, choices, required, declares_default in declarations:
            if required:
                problems.append(f"{key}: the parameter '{name}' is required and the deployment's value would be refused")
            if declares_default:
                problems.append(f"{key}: the parameter '{name}' declares a default and the manifest owns the deployment's default")
            if name.endswith("_PROFILE"):
                if kind != "choice":
                    problems.append(f"{key}: the parameter '{name}' is not a choice")
                elif choices != ",".join(profiles):
                    problems.append(f"{key}: the parameter '{name}' accepts {choices!r} and the pipeline runs {profiles!r}")
            elif SWITCH.search(name):
                if kind != "boolean":
                    problems.append(f"{key}: the parameter '{name}' is a publication switch and is not a boolean")
            elif kind != "string":
                problems.append(f"{key}: the parameter '{name}' is not a string")

        reads = {m.group("name") for m in PARAMETER_READ.finditer(script)}
        exported = exported_names(script)
        for name, credential in PRIVATE_VALUES.get(key, ()):
            if name in overridables:
                problems.append(f"{key}: the private value '{name}' is a plain manifest parameter and would persist in env.sh")
            if name in exported:
                problems.append(f"{key}: the private value '{name}' is exported to env.sh and would persist in the work directory")
            if f'CredentialsBinding.string("{credential}", "{name}")' not in script:
                problems.append(f"{key}: the private value '{name}' is not bound from credential '{credential}'")
            if f"{name}:-" not in script:
                problems.append(f"{key}: the private value '{name}' has no ephemeral fallback for the unbound profile")
        for name, _, _, _, _ in declarations:
            if name not in reads and name not in exported:
                problems.append(f"{key}: the parameter '{name}' reaches neither the body nor the shell")
        for name in sorted(reads):
            if name not in names:
                problems.append(f"{key}: the body reads '{name}' and the pipeline declares no such parameter")
        for name in names:
            if name.endswith("_PROFILE") and name not in reads:
                problems.append(f"{key}: the profile '{name}' is not read with the typed read")

        ranges = declared_ranges(block)
        for name in names:
            if not name.endswith("_COVERAGE_MIN"):
                continue
            if name not in ranges:
                problems.append(f"{key}: the coverage floor '{name}' declares no range")
            elif ranges[name] != (0, 100):
                problems.append(f"{key}: the coverage floor '{name}' declares the range {ranges[name]} and not the one of a percentage")

    return problems


def app_env_fragment(script: str) -> str:
    """El fragmento shell de `appEnvExports`, tal como el DSL lo entrega al paso."""
    match = re.search(r'val appEnvExports\s*=\s*"""(.*?)"""', script, re.DOTALL)
    if match is None:
        return ""
    return textwrap.dedent(match.group(1)).replace("${'$'}", "$")


def prove_private_values_absent(source: Path) -> list[str]:
    """La preparacion del entorno, ejecutada en un temporal con marcadores.

    Genera el env.sh con las mismas reglas que el primer stage (solo los
    nombres exportados, con los marcadores presentes en el entorno del
    despliegue), resuelve el fragmento de la app con los valores enlazados
    y sin enlazar, y exige tres cosas: el valor enlazado llega al proceso,
    el perfil sin enlace resuelve a un efimero no vacio, y ningun fichero
    persistente (env.sh incluido) ni salida del paso contiene un marcador.
    Al morir cada proceso no queda rastro en disco: esa es la limpieza al
    cancelar, porque lo privado nunca toco el directorio de trabajo.
    """
    problems: list[str] = []
    shell = shutil.which("sh")
    if shell is None:
        return ["fastapi: no sh on PATH to simulate the environment preparation"]
    script = (source / "pipelines" / "fastapi.pipeline.kts").read_text(encoding="utf-8")
    fragment = app_env_fragment(script)
    if not fragment:
        return ["fastapi: no appEnvExports fragment to simulate"]
    secret_marker, password_marker = PRIVATE_MARKERS
    deployment = {
        "FASTAPI_PROFILE": "developer",
        "FASTAPI_WORK_DIR": "work",
        "FASTAPI_DATABASE_URL": "postgresql://postgres:postgres@localhost:5432/app",
        "FASTAPI_PROJECT_NAME": "Full Stack FastAPI Example",
        "FASTAPI_FIRST_SUPERUSER": "admin@example.com",
        "FASTAPI_SECRET_KEY": secret_marker,
        "FASTAPI_FIRST_SUPERUSER_PASSWORD": password_marker,
    }
    env_sh = "\n".join(
        f"export {name}={shlex.quote(deployment.get(name, ''))}"
        for name in exported_names(script)
    ) + "\n"
    bound_probe = (
        '. "$1/env.sh"\n' + fragment + "\n"
        '[ "$SECRET_KEY" = "$FASTAPI_SECRET_KEY" ] && [ "$FIRST_SUPERUSER_PASSWORD" = "$FASTAPI_FIRST_SUPERUSER_PASSWORD" ]'
        " && echo resolved=bound || echo resolved=not-bound\n"
        "printf '%s\\n' '5 passed in 0.1s' > \"$1/unit.log\"\n"
        "mkdir -p \"$1/artifacts\" && printf '%s\\n' '<testsuites/>' > \"$1/artifacts/junit-unit.xml\"\n"
    )
    quick_probe = (
        '. "$1/env.sh"\n' + fragment + "\n"
        '[ -n "$SECRET_KEY" ] && [ "$SECRET_KEY" != "${FASTAPI_SECRET_KEY:-}" ]'
        ' && [ -n "$FIRST_SUPERUSER_PASSWORD" ] && [ "$FIRST_SUPERUSER_PASSWORD" != "${FASTAPI_FIRST_SUPERUSER_PASSWORD:-}" ]'
        " && echo resolved=ephemeral || echo resolved=broken\n"
    )
    base_env = {"PATH": os.environ.get("PATH", "")}
    with tempfile.TemporaryDirectory() as scratch:
        work = Path(scratch) / "work"
        work.mkdir()
        (work / "env.sh").write_text(env_sh, encoding="utf-8")
        bound = subprocess.run(
            [shell, "-c", bound_probe, "probe", str(work)],
            env={**base_env, "FASTAPI_SECRET_KEY": secret_marker,
                 "FASTAPI_FIRST_SUPERUSER_PASSWORD": password_marker},
            capture_output=True, text=True, timeout=30,
        )
        if "resolved=bound" not in bound.stdout:
            problems.append(f"fastapi: the bound private values did not reach the step (said: {bound.stdout.strip()[:80]!r})")
        quick = subprocess.run(
            [shell, "-c", quick_probe, "probe", str(work)],
            env=base_env, capture_output=True, text=True, timeout=30,
        )
        if "resolved=ephemeral" not in quick.stdout:
            problems.append(f"fastapi: the unbound profile did not resolve ephemeral values (said: {quick.stdout.strip()[:80]!r})")
        outputs = bound.stdout + bound.stderr + quick.stdout + quick.stderr
        for marker in PRIVATE_MARKERS:
            if marker in outputs:
                problems.append("fastapi: a private marker reached the step output")
            for path in sorted(work.rglob("*")):
                if path.is_file() and marker in path.read_text(encoding="utf-8", errors="replace"):
                    problems.append(f"fastapi: a private marker persisted in {path.relative_to(Path(scratch))}")
    return problems


def self_test() -> int:
    """Planta un defecto por cada ley y exige que el comprobador lo vea."""
    source = Path(__file__).resolve().parent.parent
    failures = 0

    def expect_red(name: str, mutate, needle: str) -> None:
        nonlocal failures
        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__"))
            mutate(copy)
            said = check(copy)
            if not any(needle in line for line in said):
                print(f"FAIL the law of {name} did not see its defect (said: {said[:2]})")
                failures += 1

    def expect_green(name: str, mutate) -> None:
        nonlocal failures
        with tempfile.TemporaryDirectory() as scratch:
            copy = Path(scratch) / "tree"
            shutil.copytree(source, copy, ignore=shutil.ignore_patterns(".git", "__pycache__"))
            mutate(copy)
            said = check(copy)
            if said:
                print(f"FAIL the law of {name} turned a reformatted tree red (said: {said[:2]})")
                failures += 1

    def edit(path: str, old: str, new: str):
        def apply(root: Path) -> None:
            file = root / path
            text = file.read_text(encoding="utf-8")
            assert old in text, f"the mutant has nothing to change in {path}"
            file.write_text(text.replace(old, new, 1), encoding="utf-8")
        return apply

    def edit_all(path: str, old: str, new: str):
        """El mismo cambio en TODAS las ocurrencias: un reformateo del fichero entero."""
        def apply(root: Path) -> None:
            file = root / path
            text = file.read_text(encoding="utf-8")
            assert old in text, f"the mutant has nothing to change in {path}"
            file.write_text(text.replace(old, new), encoding="utf-8")
        return apply

    if check(source):
        print(f"FAIL the declarations as they stand do not hold: {check(source)[:3]}")
        failures += 1
    expect_red("a declared parameter", edit("pipelines/petclinic-maven.pipeline.kts", '        string("PETCLINIC_WORK_DIR", required = false)\n', ""), "is not declared")
    expect_red("a type of the declaration", edit("pipelines/petclinic-maven.pipeline.kts", 'boolean("PETCLINIC_PUBLISH", required = false)', 'string("PETCLINIC_PUBLISH", required = false)'), "is not a boolean")
    expect_red("the closed set of the profile", edit("pipelines/petclinic-maven.pipeline.kts", 'listOf("quick", "developer", "real-ci")', 'listOf("quick", "developer")'), "accepts")
    expect_red("a default of the declaration", edit("pipelines/petclinic-maven.pipeline.kts", 'string("PETCLINIC_WORK_DIR", required = false)', 'string("PETCLINIC_WORK_DIR", required = false, defaultValue = "petclinic-work")'), "default")
    expect_red("an obligatory parameter", edit("pipelines/petclinic-maven.pipeline.kts", 'string("PETCLINIC_WORK_DIR", required = false)', 'string("PETCLINIC_WORK_DIR", required = true)'), "is required")
    expect_red("a parameter that reaches nobody", edit("pipelines/petclinic-maven.pipeline.kts", '        "PETCLINIC_IMAGE_TAG",\n', ""), "reaches neither")
    expect_red("a typed read of a name nobody declares", edit("pipelines/petclinic-maven.pipeline.kts", 'paramValue("PETCLINIC_PROFILE")', 'paramValue("PETCLINIC_NOPE")'), "declares no such parameter")
    expect_red("the profile read with the typed read", edit("pipelines/petclinic-maven.pipeline.kts", 'paramValue("PETCLINIC_PROFILE")', 'env("PETCLINIC_PROFILE")'), "is not read with the typed read")
    expect_red("the range of the coverage floor", edit("pipelines/petclinic-maven.pipeline.kts", "{ range(0, 100) }", "{ range(0, 1000) }"), "declares the range")
    expect_red("a private value exported to env.sh", edit("pipelines/fastapi.pipeline.kts", '        "FASTAPI_DATABASE_URL",\n', '        "FASTAPI_DATABASE_URL",\n        "FASTAPI_SECRET_KEY",\n'), "exported to env.sh")
    expect_red("a private value as a manifest parameter", edit("pipelines/fastapi.pipeline.yaml", "  overridable:\n    FASTAPI_PROFILE:", '  overridable:\n    FASTAPI_SECRET_KEY:\n      default: planted\n      description: "planted defect"\n    FASTAPI_PROFILE:'), "plain manifest parameter")
    expect_red("a private value without its credential binding", edit_all("pipelines/fastapi.pipeline.kts", 'CredentialsBinding.string("fastapi-secret-key", "FASTAPI_SECRET_KEY")', 'CredentialsBinding.string("fastapi-staging-kubeconfig", "E2E_KUBECONFIG")'), "is not bound from credential")
    expect_green("a reformatted map of stages", edit_all("pipelines/petclinic-maven.pipeline.kts", '" to setOf(', '" to setOf ('))
    expect_green("a reformatted closed set", edit_all("pipelines/petclinic-maven.pipeline.kts", "listOf(", "listOf ("))
    expect_green("a reformatted range", edit_all("pipelines/petclinic-maven.pipeline.kts", "range(", "range ("))
    expect_green("a reformatted typed read", edit_all("pipelines/petclinic-maven.pipeline.kts", "paramValue(", "paramValue ("))
    expect_green("a reformatted declaration", edit_all("pipelines/petclinic-maven.pipeline.kts", "string(", "string ("))
    expect_green("a reformatted choice", edit_all("pipelines/petclinic-maven.pipeline.kts", "choice(", "choice ("))
    expect_green("a reformatted switch", edit_all("pipelines/petclinic-maven.pipeline.kts", "boolean(", "boolean ("))
    absent = prove_private_values_absent(source)
    for line in absent:
        print(f"FAIL {line}")
        failures += 1
    if not absent:
        print("private values resolve inside the step and persist nowhere (temp-dir simulation with synthetic markers)")
    print("the proof of the declaration laws:", "every defect was seen and no reformat turned the tree red" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=("check", "self-test"))
    parser.add_argument("--root", default=str(Path(__file__).resolve().parent.parent))
    args = parser.parse_args(argv)
    root = Path(args.root)
    if args.command == "self-test":
        return self_test()
    problems = check(root)
    for line in problems:
        print(f"FAIL {line}")
    print(f"declared-parameters: {len(CANONICAL)} canonical pipeline(s), {len(problems)} problem(s)")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
