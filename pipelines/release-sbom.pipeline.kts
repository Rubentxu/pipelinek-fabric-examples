// The release pipeline: version, changelog, tag, build, SBOM and digests of a Python application.
//
// This file holds the logic only. The values it runs with come from the environment and the
// manifest beside it declares them: `release-sbom.pipeline.yaml`. Nothing here names a registry,
// a remote or a token.
//
// **What it shows.** The backend of fastapi/full-stack-fastapi-template is checked out at a pinned
// commit with its history. The release version is read from `pyproject.toml` (or `REL_VERSION`),
// refused unless it is a semantic version no tag already uses, and the changelog is the commit
// subjects since the previous tag. The locked environment is synced, the no-database tests run,
// `uv build` produces the wheel and the sdist, a CycloneDX SBOM is generated from the LOCKED
// requirements, and every artifact gets a SHA-256 in `SHA256SUMS`. The artifacts are archived.
//
// **The profile says which stages run.** `quick` versions, changelogs, tests and builds; `developer`
// adds the SBOM and the archived artifacts; `real-ci` adds the image and the tag. A stage that
// does not run says `NOT_RUN` and why.
//
// **Nothing is published unless the run declares it.** The image needs `REL_PUBLISH=true` and its
// registry values; the pushed tag needs `REL_PUSH_TAG=true` and two secret-text credentials,
// `release-git-user` and `release-git-password`, bound only inside the step that pushes. They are
// two strings and not one user/password pair because the credential broker serves no pair kind.
// Without them the stages say NOT_RUN. The tag is annotated and created in the checkout; pushing
// it is the declared act.
//
// **Product gap (declared, not simulated).** The SBOM is a build artifact: there is no step that
// signs it or attaches it to the image as an attestation, and no step that creates a release page
// on the SCM host. The digests are the evidence this pipeline can give.
//
// Run: pipelinek run release-sbom.pipeline.kts (with the manifest's values in the environment)

import dev.rubentxu.pipeline.v2.dsl.StepSpec
import dev.rubentxu.pipeline.v2.sdk.junit.step.junitResults

pipeline {
    val exportedVariables = listOf(
        "REL_PROFILE", "REL_WORK_DIR", "REL_SOURCE_URL", "REL_SOURCE_COMMIT", "REL_VERSION",
        "REL_SBOM_TOOL", "REL_PUBLISH", "REL_PUSH_TAG", "REL_TAG_REMOTE", "REL_PUSH_REGISTRY",
        "REL_REGISTRY_INSECURE", "REL_IMAGE_REPOSITORY", "REL_BASE_IMAGE",
    )

    val stagesOfProfile: Map<String, Set<String>> = mapOf(
        "quick" to setOf("prepare", "version", "changelog", "unit", "build"),
        "developer" to setOf("prepare", "version", "changelog", "unit", "build", "sbom", "artifacts"),
        "real-ci" to setOf(
            "prepare", "version", "changelog", "unit", "build", "sbom", "artifacts", "image", "tag",
        ),
    )

    /** The stages that reach outside the worker, and the variable that has to say `true` for each. */
    val declaredBy: Map<String, String> = mapOf("image" to "REL_PUBLISH", "tag" to "REL_PUSH_TAG")

    val activeProfile: String = System.getenv("REL_PROFILE") ?: ""
    val workDir: String = System.getenv("REL_WORK_DIR") ?: ""

    fun reasonToSkip(stage: String): String? = when {
        stagesOfProfile[activeProfile]?.contains(stage) != true -> "profile-$activeProfile-does-not-run-it"
        declaredBy[stage]?.let { System.getenv(it) != "true" } == true -> "not-declared-${declaredBy[stage]}-is-not-true"
        else -> null
    }

    fun stageOrSkip(stage: String, script: String): String {
        val reason = reasonToSkip(stage) ?: return script
        return "echo $stage=NOT_RUN reason=$reason"
    }

    fun shellQuoted(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Shell text: `§` stands for the shell's dollar, so no template escape hides the script. */
    fun bash(text: String): String = text.trimIndent().replace('§', '$')

    fun exportLines(): String = exportedVariables.joinToString("\n") { name ->
        "export $name=${shellQuoted(System.getenv(name) ?: "")}"
    }

    val loadEnv = ". ${shellQuoted("$workDir/env.sh")}"

    stages {
        stage("prepare") {
            val head = bash("""
                set -eu
                mkdir -p ${shellQuoted(workDir)}
                cat > ${shellQuoted("$workDir/env.sh")} <<'EXPORTS'
            """) + "\n" + exportLines() + "\n" + bash("""
                export HOME="§REL_WORK_DIR/home"
                export UV_CACHE_DIR="§REL_WORK_DIR/home/.uv-cache"
                export UV_PYTHON_INSTALL_DIR="§REL_WORK_DIR/home/.uv-python"
            """) + "\nEXPORTS\n"
            sh(head + bash("""
                $loadEnv
                case "§REL_PROFILE" in quick|developer|real-ci) ;; *) echo "refused: the profile '§REL_PROFILE' is not quick, developer or real-ci" >&2; exit 2 ;; esac
                case "§REL_PUBLISH§REL_PUSH_TAG" in truetrue|truefalse|falsetrue|falsefalse) ;; *) echo "refused: REL_PUBLISH and REL_PUSH_TAG must be true or false" >&2; exit 2 ;; esac
                missing=""
                if [ "§REL_PROFILE" = real-ci ] && [ "§REL_PUBLISH" = true ]; then
                  [ -n "§REL_PUSH_REGISTRY" ] || missing="§missing REL_PUSH_REGISTRY"
                  [ -n "§REL_BASE_IMAGE" ] || missing="§missing REL_BASE_IMAGE"
                fi
                if [ "§REL_PROFILE" = real-ci ] && [ "§REL_PUSH_TAG" = true ]; then
                  [ -n "§REL_TAG_REMOTE" ] || missing="§missing REL_TAG_REMOTE"
                fi
                [ -z "§missing" ] || { echo "refused: the run declares a publication and does not declare:§missing" >&2; exit 2; }
                mkdir -p "§REL_WORK_DIR/home"
                cd "§REL_WORK_DIR"
                rm -rf project
                # The history is part of the input: the changelog is read from it and the tags decide
                # whether the version is free.
                git clone --quiet "§REL_SOURCE_URL" project
                cd project
                git -c advice.detachedHead=false checkout --quiet "§REL_SOURCE_COMMIT"
                [ "§(git rev-parse HEAD)" = "§REL_SOURCE_COMMIT" ] || { echo "the checkout is not the pinned commit" >&2; exit 1; }
                echo source-commit=§(git rev-parse HEAD) profile=§REL_PROFILE
            """))
        }
        stage("version") {
            sh(stageOrSkip("version", bash("""
                set -eu
                $loadEnv
                cd "§REL_WORK_DIR/project"
                declared=§(sed -n 's/^version = "\(.*\)"§/\1/p' backend/pyproject.toml | head -1)
                version="§{REL_VERSION:-§declared}"
                case "§version" in
                  [0-9]*.[0-9]*.[0-9]*) ;;
                  *) echo "refused: '§version' is not a semantic version (MAJOR.MINOR.PATCH)" >&2; exit 2 ;;
                esac
                if git rev-parse -q --verify "refs/tags/v§version" >/dev/null; then
                  echo "refused: the tag v§version already exists" >&2; exit 2
                fi
                echo "§version" > "§REL_WORK_DIR/version"
                echo release-version=§version declared-in-pyproject=§declared
            """)))
        }
        stage("changelog") {
            sh(stageOrSkip("changelog", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§REL_WORK_DIR/project"
                mkdir -p "§workspace/artifacts"
                version=§(cat "§REL_WORK_DIR/version")
                previous=§(git describe --tags --abbrev=0 2>/dev/null || true)
                range="§{previous:+§previous..}HEAD"
                { echo "# Changelog v§version"; echo
                  echo "Changes since §{previous:-the beginning of the history}:"; echo
                  git log --no-merges --pretty='- %s (%h)' "§range" | head -50
                } > "§workspace/artifacts/CHANGELOG.md"
                echo changelog-entries=§(git log --no-merges --oneline "§range" | wc -l) since=§{previous:-beginning}
            """)))
        }
        stage("unit") {
            sh(stageOrSkip("unit", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                mkdir -p "§workspace/junit-reports/unit" "§REL_WORK_DIR/nodb-tests"
                cat > "§REL_WORK_DIR/nodb-tests/test_release_contract.py" <<'TESTS'
                import jwt
                import pytest
                from datetime import timedelta

                from app.core import security
                from app.core.config import settings
                from app.utils import generate_password_reset_token, verify_password_reset_token


                def test_password_hash_roundtrip() -> None:
                    hashed = security.get_password_hash("a-test-password")
                    ok, _ = security.verify_password("a-test-password", hashed)
                    assert ok
                    wrong, _ = security.verify_password("another-password", hashed)
                    assert not wrong


                def test_access_token_carries_the_subject() -> None:
                    token = security.create_access_token("user-42", expires_delta=timedelta(minutes=5))
                    claims = jwt.decode(token, settings.SECRET_KEY, algorithms=[security.ALGORITHM])
                    assert claims["sub"] == "user-42"


                def test_expired_access_token_is_rejected() -> None:
                    token = security.create_access_token("user-42", expires_delta=timedelta(minutes=-5))
                    with pytest.raises(jwt.ExpiredSignatureError):
                        jwt.decode(token, settings.SECRET_KEY, algorithms=[security.ALGORITHM])


                def test_password_reset_token_roundtrip() -> None:
                    assert verify_password_reset_token(generate_password_reset_token("someone@example.com")) == "someone@example.com"
                TESTS
                cd "§REL_WORK_DIR/project"
                uv sync --frozen > "§REL_WORK_DIR/sync.log" 2>&1 || { tail -40 "§REL_WORK_DIR/sync.log"; exit 1; }
                cd backend
                # Test scaffolding only: placeholders the settings need to import, never a secret.
                export PROJECT_NAME=release-example SECRET_KEY=test-only-not-a-secret FIRST_SUPERUSER=admin@example.com
                export FIRST_SUPERUSER_PASSWORD=test-only-not-a-secret POSTGRES_SERVER=localhost POSTGRES_USER=test POSTGRES_PASSWORD=test-only POSTGRES_DB=test
                status=0
                uv run python -m pytest -p no:cacheprovider --junitxml="§workspace/junit-reports/unit/junit.xml" "§REL_WORK_DIR/nodb-tests" > "§REL_WORK_DIR/unit.log" 2>&1 || status=§?
                [ "§status" = "0" ] || tail -40 "§REL_WORK_DIR/unit.log"
                echo "§status" > "§workspace/junit-reports/unit/verdict"
                echo junit-report=junit-reports/unit/junit.xml
            """)))
            if (reasonToSkip("unit") == null) junitResults("junit-reports/unit/junit.xml", ".", failOnFailure = false)
            sh(stageOrSkip("unit", bash("""
                set -eu
                [ "§(cat junit-reports/unit/verdict 2>/dev/null || echo none)" = "0" ] || { echo "the unit suite failed: nothing is released from a red tree" >&2; exit 1; }
                echo unit=ok
            """)))
        }
        stage("build") {
            sh(stageOrSkip("build", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§REL_WORK_DIR/project"
                rm -rf dist
                uv build --package app --out-dir dist > "§REL_WORK_DIR/build.log" 2>&1 || { tail -40 "§REL_WORK_DIR/build.log"; exit 1; }
                ls -l dist
                test -n "§(ls dist/*.whl 2>/dev/null)"
                echo built=§(ls dist | tr '\n' ' ')
            """)))
        }
        stage("sbom") {
            sh(stageOrSkip("sbom", bash("""
                set -eu
                $loadEnv
                workspace="§PWD"
                cd "§REL_WORK_DIR/project"
                # The inventory of the LOCK, frozen and without the dev group, so the SBOM names what
                # ships and not what the build used. The generator is pinned by REL_SBOM_TOOL.
                uv export --frozen --no-dev --no-emit-project --no-hashes --package app > "§REL_WORK_DIR/requirements.lock.txt" 2> "§REL_WORK_DIR/sbom.log" || { tail -40 "§REL_WORK_DIR/sbom.log"; exit 1; }
                mkdir -p "§workspace/artifacts"
                uvx --from "§REL_SBOM_TOOL" cyclonedx-py requirements "§REL_WORK_DIR/requirements.lock.txt" --of JSON -o "§workspace/artifacts/sbom.cdx.json" >> "§REL_WORK_DIR/sbom.log" 2>&1 || { tail -40 "§REL_WORK_DIR/sbom.log"; exit 1; }
                echo sbom-components=§(grep -c '"purl"' "§workspace/artifacts/sbom.cdx.json")
                test -s "§workspace/artifacts/sbom.cdx.json"
            """)))
        }
        stage("artifacts") {
            sh(stageOrSkip("artifacts", bash("""
                set -eu
                $loadEnv
                mkdir -p artifacts
                cp "§REL_WORK_DIR/project/dist/"* artifacts/
                ( cd artifacts && sha256sum * | grep -v SHA256SUMS > SHA256SUMS )
                cat artifacts/SHA256SUMS
            """)))
            if (reasonToSkip("artifacts") == null) archiveArtifacts("artifacts/**")
        }
        stage("image") {
            sh(stageOrSkip("image", bash("""
                set -eu
                $loadEnv
                insecure=""
                [ "§REL_REGISTRY_INSECURE" != true ] || insecure="--insecure"
                version=§(cat "§REL_WORK_DIR/version")
                image="§REL_PUSH_REGISTRY/§REL_IMAGE_REPOSITORY:§version"
                layer="§REL_WORK_DIR/layer"
                rm -rf "§layer"; mkdir -p "§layer/dist"
                cp artifacts/*.whl "§layer/dist/"
                tar -cf "§layer/layer.tar" -C "§layer" dist
                crane append §insecure -b "§REL_BASE_IMAGE" -f "§layer/layer.tar" -t "§image"
                echo release-image-digest=§(crane digest §insecure "§image")
            """)))
        }
        stage("tag") {
            val reason = reasonToSkip("tag")
            if (reason != null) {
                sh("echo tag=NOT_RUN reason=$reason")
            } else {
                // The credentials exist only inside this block; they reach git through the URL of one command.
                withCredentials(
                    listOf(
                        StepSpec.CredentialsBinding.string("release-git-user", "GIT_USER"),
                        StepSpec.CredentialsBinding.string("release-git-password", "GIT_PASS"),
                    ),
                ) {
                    sh(bash("""
                        set -eu
                        $loadEnv
                        cd "§REL_WORK_DIR/project"
                        version=§(cat "§REL_WORK_DIR/version")
                        git -c user.name=release -c user.email=release@example.invalid tag -a "v§version" -m "release v§version"
                        remote=§(printf '%s' "§REL_TAG_REMOTE" | sed "s#://#://§GIT_USER:§GIT_PASS@#")
                        git push --quiet "§remote" "refs/tags/v§version" 2>&1 | sed "s#§GIT_PASS#***#g"
                        echo tagged=v§version
                    """))
                }
            }
        }
    }
}
