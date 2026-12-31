# SafeAI-Desk/infra/account/crash_restore.py
"""Сбой только одноразового сервера, созданного verify-account-r6.sh."""
import hashlib
import os
from pathlib import Path
import subprocess
import time

root = Path(os.environ["R6_TMP"]).resolve()
db = root / "db"
port = int(os.environ["PGPORT"])
if root.parent != Path("/tmp").resolve() or not root.name.startswith("safeai-r6.") or db.is_symlink():
    raise RuntimeError("Unexpected temporary directory")


def query(statement, database="safeai_r6_disposable"):
    return subprocess.check_output(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-d", database,
                                    "-c", statement], text=True).strip()


actual = Path(query("SHOW data_directory"))
if not actual.is_absolute() or not actual.samefile(db):
    raise RuntimeError(f"Unexpected cluster: {actual} vs {db}")
if query("SELECT account_guard.active()") != "t":
    raise RuntimeError("R6 lab inactive before crash test")


def fingerprint(database):
    digest = hashlib.sha256()
    for table in "activation identity_map plan consent receipt logout_job logout_ack seal".split():
        rows = query(f"SET TIME ZONE 'UTC'; SELECT to_jsonb(t)::text FROM account_guard.{table} t "
                     'ORDER BY to_jsonb(t)::text COLLATE "C"', database)
        digest.update((table + "\n" + rows + "\n").encode())
    return digest.digest()


source = "safeai_r6_disposable"
before = fingerprint(source)
with subprocess.Popen(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-c",
                       "BEGIN; INSERT INTO account_guard.identity_map(tenant,actor,issuer,sub) VALUES(gen_random_uuid(),gen_random_uuid(),"
                       "'https://example.invalid/realms/crash',gen_random_uuid()); SELECT pg_sleep(15); ROLLBACK;"],
                      env=dict(os.environ, PGAPPNAME="r6-crash"), stderr=subprocess.DEVNULL) as child:
    for _ in range(100):
        if query("SELECT count(*) FROM pg_stat_activity WHERE application_name='r6-crash' AND wait_event='PgSleep'") == "1":
            break
        time.sleep(.04)
    else:
        raise RuntimeError("No outstanding transaction")
    subprocess.run(["pg_ctl", "-D", db, "stop", "-m", "immediate"], check=True)
    if child.wait(timeout=10) == 0:
        raise RuntimeError("Transaction unexpectedly survived")
subprocess.run(["pg_ctl", "-D", db, "-l", root / "log", "-o",
                f"-h 127.0.0.1 -p {port} -c unix_socket_directories=''", "start"], check=True)
for target in (source, "r6_restore"):
    if query("SELECT account_guard.catalog_ok() AND NOT account_guard.active()", target) != "t" or fingerprint(target) != before:
        raise RuntimeError("Unexpected journal or activation after recovery")
print("PostgreSQL crash, rollback, restore and quarantine PASS")
