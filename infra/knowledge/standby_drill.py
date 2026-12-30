# SafeAI-Desk/infra/knowledge/standby_drill.py
"""Test-only physical replication in a temporary loopback cluster."""
import json
import socket
import time
from replica_audit import STATUS, LEDGER


def drill(tmp, run, sql, primary_port, password):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    standby = tmp / "standby"
    run("pg_basebackup", "-D", standby, "-X", "stream", "-c", "fast", "-w")
    (standby / "standby.signal").touch()
    with (standby / "postgresql.auto.conf").open("a") as out:
        out.write(f"\nprimary_conninfo='host=127.0.0.1 port={primary_port} user=postgres password={password} sslmode=disable'\n")
    run("pg_ctl", "-D", standby, "-l", tmp / "replica.log", "-o",
        f"-p {port} -h 127.0.0.1 -c unix_socket_directories=''", "start")
    try:
        def replica(statement):
            return run("psql", "-XqAtw", "-p", port, "-v", "ON_ERROR_STOP=1", data=statement)
        sql("CREATE TABLE public.knowledge_replay_probe AS SELECT gen_random_uuid() AS id;")
        source = json.loads(sql(STATUS))
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            if replica(f"SELECT pg_last_wal_replay_lsn()>='{source[5]}'::pg_lsn;") == "t":
                break
            time.sleep(.15)
        else:
            raise TimeoutError("standby did not catch up")
        remote = json.loads(replica(STATUS))
        if (source[:2] != remote[:2] or source[3] == remote[3] or source[4] or not remote[4]
                or not remote[7] or remote[8] != "116" or replica(LEDGER) != sql(LEDGER)
                or replica("TABLE knowledge_replay_probe;") != sql("TABLE knowledge_replay_probe;")):
            raise RuntimeError("standby identity or replay mismatch")
        print("Physical PostgreSQL standby, WAL replay and signing journal PASS")
    finally:
        run("pg_ctl", "-D", standby, "stop", "-m", "fast")
