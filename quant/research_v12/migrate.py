import argparse
from hashlib import sha256
from pathlib import Path
import sys

import pymysql

from .config import ConfigurationError, DatabaseSettings
from .db import Database
from .migration_contract import MIGRATION_CHECKSUMS, MIGRATION_VERSIONS


MIGRATION_LOCK = "coinscope_research_v12_migrations"


class MigrationError(RuntimeError):
    pass


def _migration_files(directory: Path) -> list[Path]:
    files = sorted(directory.glob("*.sql"))
    if not files:
        raise MigrationError(f"no migration files found in {directory}")
    versions = tuple(path.stem for path in files)
    if versions != MIGRATION_VERSIONS:
        raise MigrationError(
            "packaged migration set does not match the trusted contract: "
            f"found {versions}, expected {MIGRATION_VERSIONS}"
        )
    for path in files:
        checksum = sha256(path.read_text(encoding="utf-8").encode("utf-8")).hexdigest()
        expected = MIGRATION_CHECKSUMS[path.stem]
        if not expected or checksum != expected:
            raise MigrationError(f"packaged migration checksum mismatch for {path.stem}")
    return files


def _statements(sql: str) -> list[str]:
    return [statement.strip() for statement in sql.split(";") if statement.strip()]


def _ensure_ledger(cursor) -> None:
    cursor.execute(
        """
        CREATE TABLE IF NOT EXISTS schema_migrations (
          version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          checksum CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          applied_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
          PRIMARY KEY (version)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
        """
    )


def migrate(database: Database, directory: Path, up_to: str | None = None) -> list[str]:
    files = _migration_files(directory)
    applied_now: list[str] = []
    with database.connection(autocommit=True) as connection:
        with connection.cursor() as cursor:
            cursor.execute("SELECT GET_LOCK(%s, 30) AS acquired", (MIGRATION_LOCK,))
            lock = cursor.fetchone()
            if not lock or lock["acquired"] != 1:
                raise MigrationError("could not acquire migration lock")
            try:
                _ensure_ledger(cursor)
                cursor.execute("SELECT version, checksum FROM schema_migrations")
                applied = {row["version"]: row["checksum"] for row in cursor.fetchall()}
                for path in files:
                    version = path.stem
                    if up_to is not None and version > up_to:
                        break
                    source = path.read_text(encoding="utf-8")
                    checksum = sha256(source.encode("utf-8")).hexdigest()
                    if version in applied:
                        if applied[version] != checksum:
                            raise MigrationError(f"checksum mismatch for applied migration {version}")
                        continue
                    for statement in _statements(source):
                        cursor.execute(statement)
                    cursor.execute(
                        "INSERT INTO schema_migrations (version, checksum) VALUES (%s, %s)",
                        (version, checksum),
                    )
                    applied[version] = checksum
                    applied_now.append(version)
                return applied_now
            finally:
                cursor.execute("SELECT RELEASE_LOCK(%s)", (MIGRATION_LOCK,))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Apply CoinScope research database migrations")
    parser.add_argument("--migration-dir", default=str(Path(__file__).with_name("migrations")))
    parser.add_argument("--up-to", default=None)
    arguments = parser.parse_args(argv)
    try:
        settings = DatabaseSettings.from_env()
        applied = migrate(Database(settings), Path(arguments.migration_dir), arguments.up_to)
    except (ConfigurationError, MigrationError, pymysql.MySQLError, OSError) as error:
        print(f"migration failed: {error}", file=sys.stderr)
        return 1
    print("applied " + (", ".join(applied) if applied else "no new migrations"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
