"""Package the V12 item 20A research-api release candidate.

The packager collects the source inputs, the frozen public input, the release
template and the local evidence into one self-contained directory, then writes
manifest.json and SHA256SUMS. It never reads credentials and never touches a
container runtime.
"""
from __future__ import annotations

from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
RELEASE_ID = "v12-20a-research-api-20261218"
OUTPUT = ROOT / "output" / "releases" / RELEASE_ID
TEMPLATE = ROOT / "release" / "v12-20a"
EVIDENCE = ROOT / "output" / "v12-20a"
FIXTURE = ROOT / "quant" / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"

QUANT_MODULES = (
    "research.py", "indicators.py", "instruments.py", "runner.py",
    "strategies.py", "parallel_demo_strategies.py", "btc_drift_strategy.py",
)
RUNTIME_MODULES = ("__init__.py", "schemas.py", "compute.py", "api.py", "requirements.txt")
EVIDENCE_FILES = (
    "test-research-v12.log", "legacy-parity.json", "legacy-parity-run.log", "clean-copy.json",
    "compose-config-excerpt.txt", "docker-build.log", "docker-version.txt",
)


def file_hash(path: Path) -> str:
    return sha256(path.read_bytes()).hexdigest()


def copy(source: Path, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, destination)


def git(*args: str) -> str | None:
    try:
        return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()
    except (OSError, subprocess.CalledProcessError):
        return None


def main() -> None:
    if OUTPUT.exists():
        raise SystemExit(f"release directory already exists: {OUTPUT}")
    OUTPUT.mkdir(parents=True)

    for name in ("compose.release.yaml", "compose.isolated.yaml", "config.example.env",
                 "RUNBOOK.md", "release.sh"):
        source = TEMPLATE / name
        destination = OUTPUT / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        data = source.read_bytes()
        if name.endswith(".sh"):
            data = data.replace(b"\r\n", b"\n")
        destination.write_bytes(data)

    context = OUTPUT / "build-context"
    copy(ROOT / "quant" / "Dockerfile.research-v12", context / "quant" / "Dockerfile.research-v12")
    for name in QUANT_MODULES:
        copy(ROOT / "quant" / name, context / "quant" / name)
    for name in RUNTIME_MODULES:
        copy(ROOT / "quant" / "research_v12" / name, context / "quant" / "research_v12" / name)
    runtime = ROOT / "integrations" / "vnpy-cta" / "runtime"
    for source in sorted(runtime.rglob("*")):
        if source.is_file() and "__pycache__" not in source.parts:
            copy(source, context / "integrations" / "vnpy-cta" / "runtime" / source.relative_to(runtime))

    copy(FIXTURE, OUTPUT / "fixtures" / FIXTURE.name)
    for name in EVIDENCE_FILES:
        source = EVIDENCE / name
        if source.is_file():
            copy(source, OUTPUT / "evidence" / name)

    context_files = sorted(path for path in context.rglob("*") if path.is_file())
    input_digest = sha256()
    for path in context_files:
        input_digest.update(path.relative_to(context).as_posix().encode("utf-8"))
        input_digest.update(b"\0")
        input_digest.update(file_hash(path).encode("ascii"))
        input_digest.update(b"\n")

    document = json.loads(FIXTURE.read_text(encoding="utf-8"))
    parity = json.loads((EVIDENCE / "legacy-parity.json").read_text(encoding="utf-8"))
    clean = json.loads((EVIDENCE / "clean-copy.json").read_text(encoding="utf-8"))
    test_log = (EVIDENCE / "test-research-v12.log").read_text(encoding="utf-8", errors="replace")
    ran = [line for line in test_log.splitlines() if line.startswith("Ran ")]
    tests_run = int(ran[-1].split()[1]) if ran else 0
    tests_passed = "OK" in test_log.splitlines()[-1] if test_log.splitlines() else False
    commit = git("rev-parse", "HEAD")
    status = git("status", "--porcelain")

    manifest = {
        "schema": "coinscope.release/1",
        "task": "20A",
        "title": "独立 FastAPI 研究服务",
        "releaseId": RELEASE_ID,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "source": {
            "gitCommit": commit,
            "worktreeDirty": bool(status),
            "note": "Built from the current uncommitted working tree; the commit id alone is not the input.",
            "buildInputDigest": input_digest.hexdigest(),
            "buildInputFiles": len(context_files),
            "sharedModules": {name: file_hash(ROOT / "quant" / name) for name in QUANT_MODULES},
        },
        "image": {
            "reference": "coinscope-research-v12:v12-20a-20261218",
            "imageId": None,
            "digest": None,
            "targetPlatform": "linux/amd64",
            "built": False,
            "baseImage": "python:3.13-slim-bookworm@sha256:a1165e272e578941b84abc79e4ab38a0305cd12803a5c4247979ac7655f4d641",
            "dockerfile": "quant/Dockerfile.research-v12",
            "buildContext": "repository root",
        },
        "services": ["research-api"],
        "networks": ["research-v12-internal"],
        "ports": {"release": [], "isolated": ["127.0.0.1:${RESEARCH_V12_TEST_PORT}:8100"]},
        "credentials": [],
        "migrations": [],
        "compatibility": {
            "baseCompose": "compose.yaml",
            "requires": ["docker compose v2 with profiles", "python 3.13 base image"],
            "changesExistingServices": [],
        },
        "fixture": {
            "path": f"fixtures/{FIXTURE.name}", "instId": document["instId"], "bar": document["bar"],
            "digest": document["digest"], "collectedAt": document["cutoff"]["collectedAt"],
            "lastClosedBar": document["cutoff"]["lastClosedBar"],
            "bars": document["cutoff"]["bars"], "source": document["source"],
        },
        "verification": {
            "localTests": {"run": tests_run, "passed": tests_passed},
            "legacyParity": {
                "passed": parity["passed"],
                "scenarios": [{"scenario": row["scenario"], "maxNumericDelta": row["maxNumericDelta"],
                               "mismatches": len(row["mismatches"])} for row in parity["scenarios"]],
            },
            "cleanCopy": {"outsideRepository": clean["outsideRepository"],
                          "ready": clean["ready"], "digestMatchesFixture": clean["digestMatchesFixture"]},
            "composeConfig": "valid",
            "dockerBuild": "blocked: docker daemon unavailable",
            "isolatedApplyVerifyRollback": False,
            "rollbackRehearsed": False,
            "deployable": False,
            "status": "CANDIDATE_NOT_DEPLOYABLE",
        },
        "rollback": "docker compose -p <isolated-project> ... stop research-api; no data, port or shared config to revert",
        "gaps": [
            "docker image not built: daemon unavailable, imageId/digest missing",
            "no isolated apply/verify/rollback/apply-again run on a Docker host",
            "real comparison inside the built image still pending",
        ],
    }
    (OUTPUT / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
                                         encoding="utf-8", newline="\n")

    entries = []
    for path in sorted(OUTPUT.rglob("*")):
        if path.is_file() and path.name != "SHA256SUMS":
            entries.append(f"{file_hash(path)}  {path.relative_to(OUTPUT).as_posix()}")
    (OUTPUT / "SHA256SUMS").write_text("\n".join(entries) + "\n", encoding="utf-8", newline="\n")

    total = sum(path.stat().st_size for path in OUTPUT.rglob("*") if path.is_file())
    files = sum(1 for path in OUTPUT.rglob("*") if path.is_file())
    print(json.dumps({"release": str(OUTPUT), "files": files, "bytes": total,
                      "entries": len(entries),
                      "manifestSha256": file_hash(OUTPUT / "manifest.json"),
                      "sha256sumsSha256": file_hash(OUTPUT / "SHA256SUMS"),
                      "buildInputDigest": input_digest.hexdigest(),
                      "tests": tests_run, "parityPassed": parity["passed"]}, ensure_ascii=False))


if __name__ == "__main__":
    sys.exit(main())
