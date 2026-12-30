# SafeAI-Desk/infra/knowledge/independent.py
"""Knowledge signing boundary. No delete, register, release or private signing key."""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import stat
import subprocess
import sys
import tempfile
import time
from uuid import UUID, uuid4

import permit
# Resolve the same repository module in direct CLI invocation and IDE analysis.
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from infra.scripts.knowledge_restore_check import unique


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def read(path, limit, private=False):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
        st = os.fstat(stream.fileno())
        require(stat.S_ISREG(st.st_mode) and st.st_uid in (0, os.geteuid())
                and not st.st_mode & (0o077 if private else 0o022), "unsafe input")
        data = stream.read(limit + 1)
        require(0 < len(data) <= limit, "invalid length")
        return data


def write_once(path, data):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def public_key(value):
    der = base64.b64decode(value, validate=True)
    require(len(der) == 44 and der[:12].hex() == "302a300506032b6570032100"
            and base64.b64encode(der).decode() == value, "Ed25519 SPKI")


def settings(path, pin):
    raw = read(path, 8192)
    require(sha(raw) == pin, "untrusted configuration")
    cfg = json.loads(raw.decode(), object_pairs_hook=unique)
    require(set(cfg) == {"deployment", "service", "host", "port", "key", "version",
                         "issuer", "approver", "revision", "ca", "token", "journal"}, "configuration")
    for field in ("deployment", "service", "key"):
        require(re.fullmatch(r"[a-z][a-z0-9_-]{1,62}", cfg[field]), field)
    require(re.fullmatch(r"[A-Za-z0-9.-]{1,253}", cfg["host"])
            and type(cfg["port"]) is int and 0 < cfg["port"] < 65536
            and type(cfg["version"]) is int and 0 < cfg["version"] < 2**31, "endpoint")
    require(type(cfg["revision"]) is int and 0 < cfg["revision"] < 2**63, "trust revision")
    for field in ("issuer", "approver"):
        public_key(cfg[field])
    require(cfg["issuer"] != cfg["approver"], "distinct keys required")
    for field in ("ca", "token", "journal"):
        require(Path(cfg[field]).is_absolute(), "absolute paths required")
    return cfg


def verify(pin, data, signature):
    public_key(pin)
    with tempfile.TemporaryDirectory() as tmp:
        key = Path(tmp, "pin.pem")
        key.write_text(f"-----BEGIN PUBLIC KEY-----\n{pin}\n-----END PUBLIC KEY-----\n", encoding="ascii")
        permit.verify(key, data, signature)


def canonical(cfg, body):
    values = permit.parse(body)
    require(len(body) <= 1400 and values["i"] > 0, "plan")
    prefix = f"SAFEAI-KNOWLEDGE-PERMIT-2|{cfg['deployment']}|{cfg['key']}|{cfg['version']}|{cfg['issuer']}|"
    suffix = f"|{cfg['revision']}|{cfg['approver']}"
    return prefix.encode("ascii") + body.split(b"|", 1)[1] + suffix.encode("ascii")


def bind(sql, values):
    for field in values:
        require(re.fullmatch(r"[a-z]+", field) and re.fullmatch(r"[A-Za-z0-9_+=/|.-]*", str(values[field])),
                "unsafe SQL input")
        sql = sql.replace(":'" + field + "'", "'" + str(values[field]) + "'")
    return sql


def query(cfg, sql, values, readonly=False):
    env: dict[str, str] = {k: os.environ[k] for k in ("PATH", "HOME", "PGSERVICEFILE", "PGPASSFILE")
                           if k in os.environ}
    env.update(PGSERVICE=cfg["service"], PGCONNECT_TIMEOUT="5", PGSSLMODE="verify-full",
               PGGSSENCMODE="disable", PGCLIENTENCODING="UTF8")
    if readonly:
        env["PGOPTIONS"] = "-c default_transaction_read_only=on -c search_path=pg_catalog -c statement_timeout=90000"
    cmd = ["psql", "-XqAtw", "-d", "service=" + cfg["service"] + " sslmode=verify-full gssencmode=disable",
           "-v", "ON_ERROR_STOP=1"]
    sql = bind(sql, values)
    return subprocess.run(cmd, input=sql.encode(), capture_output=True, timeout=100 if readonly else 12, check=True).stdout


# IDE: use the actual V116 Knowledge DDL model and the named parameter pattern
# documented in tools/ide/knowledge-v116.md. bind() validates these placeholders.
def record(cfg, values, message, approval, signature=None):
    sql = """BEGIN;
SET LOCAL search_path=pg_catalog;
SET LOCAL synchronous_commit=on;
SET LOCAL statement_timeout='6s';
SELECT knowledge_guard.record_v116(:'p',:'q',:'n',:'i',:'e',:'body',
       decode(:'proof','hex'),decode(nullif(:'signature',''),'hex'))
 WHERE session_user='safeai_knowledge_verifier' AND current_user=session_user
 AND (SELECT ssl FROM pg_catalog.pg_stat_ssl WHERE pid=pg_backend_pid());
COMMIT;
"""
    params = dict(values, body=message.decode("ascii"), proof=approval.hex(),
                  signature="" if signature is None else signature.hex())
    require(query(cfg, sql, params) == (sha(message) + "\n").encode(), "unconfirmed commit")


def plan(cfg, values):
    # Read facts from a dedicated service. Never accept arbitrary SQL or caller-provided content.
    sql = """BEGIN READ ONLY;
SET LOCAL search_path=pg_catalog;
SET LOCAL statement_timeout='5s';
SELECT knowledge_guard.plan(:'p',:'q',:'n',:'i',:'e')
 WHERE session_user='safeai_knowledge_verifier' AND current_user=session_user
 AND (SELECT ssl FROM pg_catalog.pg_stat_ssl WHERE pid=pg_backend_pid());
COMMIT;
"""
    raw = query(cfg, sql, values)
    require(raw.endswith(b"\n"), "no live evidence")
    body = raw[:-1]
    require(permit.parse(body) == values, "plan binding")
    return body


def transit(cfg, message):
    token = read(cfg["token"], 4096, private=True).removesuffix(b"\n")
    require(re.fullmatch(rb"[A-Za-z0-9._~-]+", token), "token format")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_verify_locations(cadata=read(cfg["ca"], 131072).decode("ascii"))
    conn = http.client.HTTPSConnection(cfg["host"], cfg["port"], timeout=8, context=context)
    try:
        payload = json.dumps({"input": base64.b64encode(message).decode(), "key_version": cfg["version"]})
        conn.request("POST", "/v1/transit/sign/" + cfg["key"], body=payload,
                     headers={"X-Vault-Token": token.decode(), "Content-Type": "application/json"})
        response = conn.getresponse()
        require(response.status == 200 and response.headers.get_content_type() == "application/json", "transit")
        raw = response.read(65537)
        require(len(raw) <= 65536, "transit response")
        data = json.loads(raw.decode(), object_pairs_hook=unique)
        require(not data.get("errors"), "transit errors")
        signature = data["data"]["signature"]
        prefix = f"vault:v{cfg['version']}:"
        require(signature.startswith(prefix), "unexpected signing version")
        sig = base64.b64decode(signature[len(prefix):], validate=True)
        require(len(sig) == 64 and prefix + base64.b64encode(sig).decode() == signature, "signature format")
        return sig
    finally:
        conn.close()


def approval_bytes(message):
    return b"SAFEAI-KNOWLEDGE-APPROVAL-2|" + sha(message).encode()


def issue(cfg, body, approval, output):
    values = permit.parse(body)
    message = canonical(cfg, body)
    verify(cfg["approver"], approval_bytes(message), approval)
    require(plan(cfg, values) == body, "changed before reservation")
    journal = Path(cfg["journal"])
    st = journal.lstat()
    require(stat.S_ISDIR(st.st_mode) and st.st_uid == os.geteuid() and not st.st_mode & 0o077, "journal")
    marker = journal / values["p"]
    write_once(marker, sha(message).encode())
    record(cfg, values, message, approval)
    # One writer per operation. An ambiguous timeout permanently consumes this attempt.
    require(plan(cfg, values) == body, "changed before signing")
    permit.parse(body)
    signature = transit(cfg, message)
    verify(cfg["issuer"], message, signature)
    require(plan(cfg, values) == body, "changed after signing")
    permit.parse(body)
    record(cfg, values, message, approval, signature)
    require(plan(cfg, values) == body, "changed before publication")
    permit.parse(body)
    receipt = {"permit": message.decode(), "approval": approval.hex(), "signature": signature.hex()}
    write_once(output, json.dumps(receipt, sort_keys=True).encode())
    write_once(marker.with_suffix(".verified"), sha(message).encode())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config", type=Path)
    parser.add_argument("--config-sha256", required=True)
    sub = parser.add_subparsers(dest="action", required=True)
    draft = sub.add_parser("prepare")
    draft.add_argument("operation", type=UUID)
    draft.add_argument("request", type=UUID)
    draft.add_argument("body", type=Path)
    sign = sub.add_parser("issue")
    for field in ("body", "approval", "output"):
        sign.add_argument(field, type=Path)
    args = parser.parse_args()
    cfg = settings(args.config, args.config_sha256)
    if args.action == "prepare":
        now = int(time.time())
        body = plan(cfg, dict(p=str(args.operation), q=str(args.request), n=str(uuid4()), i=now, e=now+240))
        write_once(args.body, body)
        print(approval_bytes(canonical(cfg, body)).decode())
    else:
        issue(cfg, read(args.body, 1400), read(args.approval, 64), args.output)
        print("Signed and verified. Execution disabled.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        raise SystemExit("HOLD — " + type(error).__name__ + ". Reconcile before retry.") from None
