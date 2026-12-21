"""Package the V12 item 20B research-jobs release candidate."""
from __future__ import annotations

from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]
RELEASE_ID = "v12-20b-research-jobs-20261218"
OUTPUT = ROOT / "output" / "releases" / RELEASE_ID
TEMPLATE = ROOT / "release" / "v12-20b"
EVIDENCE = ROOT / "output" / "v12-20b"
FIXTURE = ROOT / "quant" / "tests" / "fixtures" / "btc-usdt-swap-4h-300.json"

QUANT_MODULES = (
    "research.py",
    "indicators.py",
    "instruments.py",
    "runner.py",
    "strategies.py",
    "parallel_demo_strategies.py",
    "btc_drift_strategy.py",
)
RUNTIME_MODULES = (
    "__init__.py",
    "schemas.py",
    "compute.py",
    "market_state.py",
    "canonical.py",
    "config.py",
    "db.py",
    "repository.py",
    "jobs.py",
    "worker.py",
    "migrate.py",
    "api.py",
    "requirements.txt",
)
TEMPLATE_FILES = (
    "compose.release.yaml",
    "compose.isolated.yaml",
    "config.example.env",
    "provision.sql.example",
    "provision-isolated.sh",
    "release.sh",
    "RUNBOOK.md",
    "verify_job.py",
    "wait_idle.py",
)
EVIDENCE_FILES = (
    "test-research-v12-20a.log",
    "test-research-v12-20b.log",
    "mysql-version.txt",
    "migration-empty-and-legacy.log",
    "compose-config-excerpt.txt",
    "docker-build.log",
    "clean-copy.json",
    "process-verify.log",
    "process-wait-idle.log",
    "release-plan.log",
    "release-check.log",
)


def file_hash(path: Path) -> str:
    return sha256(path.read_bytes()).hexdigest()


def copy(source: Path, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, destination)


def git(*arguments: str) -> str | None:
    try:
        return subprocess.check_output(
            ["git", *arguments],
            cwd=ROOT,
            text=True,
        ).strip()
    except (OSError, subprocess.CalledProcessError):
        return None


def test_summary(path: Path) -> dict:
    if not path.is_file():
        return {"run": 0, "passed": False}
    text = path.read_text(encoding="utf-8", errors="replace")
    match = re.search(r"Ran (\d+) tests", text)
    return {
        "run": int(match.group(1)) if match else 0,
        "passed": bool(match) and text.rstrip().endswith("OK"),
    }


def main() -> int:
    if OUTPUT.exists():
        raise SystemExit(f"release directory already exists: {OUTPUT}")
    OUTPUT.mkdir(parents=True)

    for name in TEMPLATE_FILES:
        source = TEMPLATE / name
        destination = OUTPUT / name
        data = source.read_bytes()
        if name.endswith((".sh", ".py")):
            data = data.replace(b"\r\n", b"\n")
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)

    context = OUTPUT / "build-context"
    copy(
        ROOT / "quant" / "Dockerfile.research-v12",
        context / "quant" / "Dockerfile.research-v12",
    )
    for name in QUANT_MODULES:
        copy(ROOT / "quant" / name, context / "quant" / name)
    for name in RUNTIME_MODULES:
        copy(
            ROOT / "quant" / "research_v12" / name,
            context / "quant" / "research_v12" / name,
        )
    for source in sorted((ROOT / "quant" / "research_v12" / "migrations").glob("*.sql")):
        copy(source, context / "quant" / "research_v12" / "migrations" / source.name)
    runtime = ROOT / "integrations" / "vnpy-cta" / "runtime"
    for source in sorted(runtime.rglob("*")):
        if source.is_file() and "__pycache__" not in source.parts:
            copy(
                source,
                context / "integrations" / "vnpy-cta" / "runtime" / source.relative_to(runtime),
            )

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
    test_20a = test_summary(EVIDENCE / "test-research-v12-20a.log")
    test_20b = test_summary(EVIDENCE / "test-research-v12-20b.log")
    clean_copy = (
        json.loads((EVIDENCE / "clean-copy.json").read_text(encoding="utf-8"))
        if (EVIDENCE / "clean-copy.json").is_file()
        else {}
    )
    migrations = [
        {
            "file": path.relative_to(context).as_posix(),
            "sha256": file_hash(path),
        }
        for path in context_files
        if "research_v12/migrations/" in path.as_posix()
    ]
    manifest = {
        "schema": "coinscope.release/1",
        "task": "20B",
        "title": "独立 Worker、MySQL 任务和断点恢复",
        "releaseId": RELEASE_ID,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "source": {
            "gitCommit": git("rev-parse", "HEAD"),
            "worktreeDirty": bool(git("status", "--porcelain")),
            "note": "Built from the current working tree; the commit id alone is not the build input.",
            "buildInputDigest": input_digest.hexdigest(),
            "buildInputFiles": len(context_files),
            "sharedModules": {
                name: file_hash(ROOT / "quant" / name) for name in QUANT_MODULES
            },
        },
        "image": {
            "reference": "coinscope-research-v12:v12-20b-20261218",
            "imageId": None,
            "digest": None,
            "targetPlatform": "linux/amd64",
            "built": False,
            "baseImage": (
                "python:3.13-slim-bookworm@"
                "sha256:a1165e272e578941b84abc79e4ab38a0305cd12803a5c4247979ac7655f4d641"
            ),
            "dockerfile": "quant/Dockerfile.research-v12",
            "buildContext": "repository root",
        },
        "services": ["research-migrate", "research-api", "research-worker"],
        "networks": ["research-v12-internal", "isolated:research-v12-isolated-db"],
        "ports": {
            "release": [],
            "isolated": ["127.0.0.1:${RESEARCH_V12_TEST_PORT}:8100"],
        },
        "credentials": [
            "research migration/API/worker database passwords: protected files only",
            "internal service token: protected file only",
            "exchange credentials: deliberately absent",
            "trading database credentials: deliberately absent",
        ],
        "migrations": migrations,
        "schemaVersion": 7,
        "compatibility": {
            "baseCompose": "compose.yaml",
            "requires": [
                "docker compose v2 profiles and secrets",
                "mysql 8.4 isolated rehearsal",
                "20A source delivered in the same working tree",
            ],
            "changesExistingServices": [],
        },
        "fixture": {
            "path": f"fixtures/{FIXTURE.name}",
            "instId": document["instId"],
            "bar": document["bar"],
            "digest": document["digest"],
            "collectedAt": document["cutoff"]["collectedAt"],
            "lastClosedBar": document["cutoff"]["lastClosedBar"],
            "bars": document["cutoff"]["bars"],
        },
        "verification": {
            "item20aRegression": test_20a,
            "item20bBehaviorAndMySQL": test_20b,
            "isolatedMySQL": "8.4.13 local temporary instance",
            "emptyAndLegacyMigration": True,
            "dedupeClaimLeaseCancelRetryAtomicity": True,
            "runtimeLeastPrivilege": True,
            "backlogApiRead": True,
            "rollbackGatesAndRetainedData": True,
            "composeConfig": "valid",
            "cleanCopy": clean_copy,
            "dockerBuild": "blocked: docker daemon unavailable",
            "isolatedContainerApplyVerifyRollback": False,
            "deployable": False,
            "status": "CANDIDATE_NOT_DEPLOYABLE",
        },
        "rollback": (
            "close intake and claim, drain worker, restore compatible API image if supplied, "
            "retain research schema/tables/rows and dedicated volume"
        ),
        "gaps": [
            "docker image not built: daemon unavailable, imageId/digest missing",
            "no isolated container apply/verify/rollback/apply-again rehearsal",
            "no real container-level network or MySQL sidecar startup evidence",
            "no target server release performed or requested",
        ],
    }
    (OUTPUT / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )

    entries = []
    for path in sorted(OUTPUT.rglob("*")):
        if path.is_file() and path.name != "SHA256SUMS":
            entries.append(f"{file_hash(path)}  {path.relative_to(OUTPUT).as_posix()}")
    (OUTPUT / "SHA256SUMS").write_text(
        "\n".join(entries) + "\n",
        encoding="utf-8",
        newline="\n",
    )

    total = sum(path.stat().st_size for path in OUTPUT.rglob("*") if path.is_file())
    files = sum(1 for path in OUTPUT.rglob("*") if path.is_file())
    print(json.dumps({
        "release": str(OUTPUT),
        "files": files,
        "bytes": total,
        "entries": len(entries),
        "manifestSha256": file_hash(OUTPUT / "manifest.json"),
        "sha256sumsSha256": file_hash(OUTPUT / "SHA256SUMS"),
        "buildInputDigest": input_digest.hexdigest(),
        "tests20A": test_20a,
        "tests20B": test_20b,
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
