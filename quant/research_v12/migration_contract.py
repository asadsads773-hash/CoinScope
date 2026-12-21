"""Trusted migration contract for the isolated research database.

The checksums below are the build-time identity of the packaged SQL files.
``migrate`` refuses to run when a file does not match, and readiness treats
any ledger row that differs from this contract as unavailable.
"""
from __future__ import annotations


MIGRATION_VERSIONS: tuple[str, ...] = (
    "001_research_inputs",
    "002_research_jobs",
    "003_research_events",
    "004_research_results",
    "005_research_checkpoints",
    "006_research_worker_lanes",
    "007_research_workers",
    "008_job_digest_version_and_worker_claim",
)

# Filled from the final packaged SQL files; see tests/test_research_v12_jobs.py.
MIGRATION_CHECKSUMS: dict[str, str] = {
    "001_research_inputs": "39d2acccdca32f047b9cd5c1c4f27cb84d0a31e1a9f3137eb5a40a4174f8e0e2",
    "002_research_jobs": "8e6be8d0cca6c055e07eebd085662276487af399910f778f9e7a312a7cae9d18",
    "003_research_events": "8bc3d29f5539dc4c820c38080ad58a3e5150903bbc2bb91b225b80f8624303c4",
    "004_research_results": "9b17ada6ebb13517be236719d5a35594197a966823c366bb051820bb296f07cb",
    "005_research_checkpoints": "a1c6f5291629eaff1214c84d75d761148c06cd3b7fac30775e2e8734720d0381",
    "006_research_worker_lanes": "7d81df995586abca9078829c39b71f3b67b8ad2900ac629093e5345b8d7251cc",
    "007_research_workers": "a617805e68d48dafda924c7dd33738376789193c7486e7ec66e958d454b5f907",
    "008_job_digest_version_and_worker_claim": "c1d5af1e1b2025f32e9af6dab300fd350d0f6292d6e3766fc21cb7c38153b571",
}

LATEST_SCHEMA_VERSION = MIGRATION_VERSIONS[-1]
EXPECTED_SCHEMA_VERSION_COUNT = len(MIGRATION_VERSIONS)

__all__ = [
    "EXPECTED_SCHEMA_VERSION_COUNT",
    "LATEST_SCHEMA_VERSION",
    "MIGRATION_CHECKSUMS",
    "MIGRATION_VERSIONS",
]
