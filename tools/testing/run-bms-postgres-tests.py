#!/usr/bin/env python3
"""Chạy fixture BMS trên PostgreSQL 16 tạm, không đọc credential/DB của app."""
from __future__ import annotations

import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import uuid


SERIAL_TESTS = """
gradle.projectsEvaluated {
    allprojects {
        tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
            maxParallelForks = 1
            reports.junitXml.required = true
            afterSuite { descriptor, result ->
                if (!descriptor.parent) {
                    println("BMS_TEST_SUMMARY " + path + " tests=" + result.testCount +
                        " passed=" + result.successfulTestCount + " failed=" + result.failedTestCount +
                        " skipped=" + result.skippedTestCount)
                }
            }
        }
    }
}
"""


def run_cli(arguments: list[str], environment: dict[str, str]) -> None:
    result = subprocess.run(arguments, env=environment, text=True, capture_output=True, timeout=60)
    if result.returncode:
        raise RuntimeError("Disposable PostgreSQL operation failed: " + result.stderr[-1800:])


def interrupt(signum: int, _frame: object) -> None:
    raise KeyboardInterrupt(signum)


def terminate_group(process: subprocess.Popen | None) -> None:
    if process is None or process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait(timeout=15)
    except ProcessLookupError:
        process.wait(timeout=15)


def main(patterns: list[str]) -> int:
    if patterns == ["--help"] or patterns == ["-h"]:
        print("Usage: python3 tools/testing/run-bms-postgres-tests.py [JUnit class patterns ...]")
        print("Default: *TypedDatabaseBackupRestorePostgresTest; requires PostgreSQL 16 CLI and cached Gradle dependencies.")
        return 0
    if any(pattern.startswith("-") for pattern in patterns):
        raise ValueError("Arguments are JUnit class patterns, not Gradle options")

    workspace = Path(__file__).resolve().parents[2]
    if not (workspace / "gradlew").is_file():
        raise RuntimeError("Cannot locate Integrate-MaxiEMS/gradlew from this runner")
    # Drop inherited libpq settings so neither ~/.pgpass nor a service definition can
    # redirect these tools to a database or credential outside the disposable cluster.
    environment = {key: value for key, value in os.environ.items() if not key.startswith("PG")}
    version = subprocess.check_output(["pg_config", "--version"], env=environment, text=True).strip()
    if not re.match(r"PostgreSQL 16(?:\.|\s|$)", version):
        raise RuntimeError("PostgreSQL 16 CLI is required; pg_config reports " + version)
    pg_bin = Path(subprocess.check_output(["pg_config", "--bindir"], env=environment, text=True).strip())
    for executable in ("initdb", "pg_ctl", "createdb", "pg_dump", "pg_restore"):
        if not os.access(pg_bin / executable, os.X_OK):
            raise RuntimeError("Missing PostgreSQL CLI tool: " + executable)

    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    temporary = Path(tempfile.mkdtemp(prefix="bms-pg-tests-"))
    database = "bms_test_normalization_" + uuid.uuid4().hex[:12]
    password_file = temporary / "empty.pgpass"
    environment.update(PGHOST="127.0.0.1", PGPORT=str(port), PGUSER="bms_test_admin",
                       PGDATABASE=database, PGPASSWORD="", PGPASSFILE=str(password_file),
                       PGCONNECT_TIMEOUT="5", PGSSLMODE="disable")
    gradle: subprocess.Popen | None = None
    handlers = {number: signal.signal(number, interrupt) for number in (signal.SIGINT, signal.SIGTERM)}
    exit_code = 1
    try:
        password_file.touch(mode=0o600)
        run_cli([str(pg_bin / "initdb"), "-D", str(temporary / "data"), "-U", "bms_test_admin",
                 "--auth-local=trust", "--auth-host=trust", "--no-locale", "--encoding=UTF8"], environment)
        server_options = shlex.join(["-h", "127.0.0.1", "-p", str(port), "-k", str(temporary)])
        run_cli([str(pg_bin / "pg_ctl"), "-D", str(temporary / "data"), "-l", str(temporary / "server.log"),
                 "-w", "-o", server_options, "start"], environment)
        run_cli([str(pg_bin / "createdb"), "--no-password", "--host=127.0.0.1", "--port=" + str(port),
                 "--username=bms_test_admin", database], environment)
        print("Isolated PostgreSQL 16 ready; database=" + database + ", port=" + str(port), flush=True)
        test_environment = environment.copy()
        test_environment["BMS_TEST_POSTGRES_URL"] = f"jdbc:postgresql://127.0.0.1:{port}/{database}"
        test_environment["BMS_TEST_POSTGRES_USER"] = "bms_test_admin"
        test_environment["BMS_TEST_POSTGRES_PASSWORD"] = ""
        test_environment["BMS_TEST_POSTGRES_TEMP_DIR"] = str(temporary)
        for suffix in ("URL", "USER", "PASSWORD"):
            test_environment["BMS_SESSION_TEST_POSTGRES_" + suffix] = test_environment["BMS_TEST_POSTGRES_" + suffix]
        init_script = temporary / "serial-tests.gradle"
        init_script.write_text(SERIAL_TESTS, encoding="utf-8")
        command = ["bash", "./gradlew", "--offline", "--no-daemon", "--max-workers=1", "--init-script",
                   str(init_script), ":io.openems.edge.bms.service:test"]
        for pattern in patterns or ["*TypedDatabaseBackupRestorePostgresTest"]:
            command.extend(["--tests", pattern])
        gradle = subprocess.Popen(command, cwd=workspace, env=test_environment, start_new_session=True)
        exit_code = gradle.wait()
    except KeyboardInterrupt:
        print("Interrupted; terminating the test process and removing the disposable cluster.", file=sys.stderr, flush=True)
        exit_code = 130
    finally:
        # A second Ctrl-C must not interrupt cleanup. A partly successful pg_ctl start
        # can leave postmaster.pid even when its caller timed out or was interrupted.
        for number in handlers:
            signal.signal(number, signal.SIG_IGN)
        cleanup_errors = []
        try:
            terminate_group(gradle)
        except (OSError, subprocess.SubprocessError) as error:
            cleanup_errors.append("Cannot terminate test process: " + str(error))
        try:
            if (temporary / "data" / "postmaster.pid").exists():
                run_cli([str(pg_bin / "pg_ctl"), "-D", str(temporary / "data"), "-m", "immediate", "-w", "stop"], environment)
            if (temporary / "data" / "postmaster.pid").exists():
                raise RuntimeError("Disposable postmaster is still running")
            shutil.rmtree(temporary)
            print("Isolated PostgreSQL cluster, restore databases and temporary files removed.", flush=True)
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            cleanup_errors.append("Cannot remove disposable cluster " + str(temporary) + ": " + str(error))
        finally:
            for number, handler in handlers.items():
                signal.signal(number, handler)
        if cleanup_errors:
            for error in cleanup_errors:
                print(error, file=sys.stderr, flush=True)
            exit_code = 1
    return exit_code


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
