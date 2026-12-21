from contextlib import contextmanager
from datetime import datetime, timezone
import json
import threading
from typing import Any, Iterator

import pymysql
from pymysql.cursors import DictCursor

from .config import DatabaseSettings


class Database:
    def __init__(self, settings: DatabaseSettings):
        self.settings = settings
        self._connections = threading.BoundedSemaphore(settings.max_connections)

    @contextmanager
    def connection(self, autocommit: bool = False) -> Iterator[Any]:
        self._connections.acquire()
        connection = None
        try:
            connection = pymysql.connect(
                host=self.settings.host,
                port=self.settings.port,
                user=self.settings.user,
                password=self.settings.password,
                database=self.settings.database,
                charset="utf8mb4",
                autocommit=autocommit,
                connect_timeout=self.settings.connect_timeout,
                read_timeout=self.settings.read_timeout,
                write_timeout=self.settings.write_timeout,
                cursorclass=DictCursor,
            )
            with connection.cursor() as cursor:
                cursor.execute("SET SESSION time_zone = '+00:00'")
                cursor.execute("SET SESSION transaction_isolation = 'READ-COMMITTED'")
            yield connection
        finally:
            if connection is not None:
                try:
                    connection.close()
                except Exception:
                    pass
            self._connections.release()

    @contextmanager
    def transaction(self) -> Iterator[Any]:
        with self.connection(autocommit=False) as connection:
            connection.begin()
            try:
                yield connection
            except Exception:
                connection.rollback()
                raise
            else:
                connection.commit()

    def ping(self) -> None:
        with self.connection(autocommit=True) as connection:
            with connection.cursor() as cursor:
                cursor.execute("SELECT 1 AS ok")
                cursor.fetchone()

    def close(self) -> None:
        return None


def parse_json(value: Any, default: Any = None) -> Any:
    if value is None:
        return default
    if isinstance(value, (dict, list)):
        return value
    return json.loads(value)


def utc_iso(value: datetime | None) -> str | None:
    if value is None:
        return None
    if value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc).isoformat()


def mysql_error_code(error: Exception) -> int | None:
    args = getattr(error, "args", ())
    if args and isinstance(args[0], int):
        return args[0]
    return None
