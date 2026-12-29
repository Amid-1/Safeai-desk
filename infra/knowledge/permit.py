# SafeAI-Desk/infra/knowledge/permit.py
"""Explicit LAB signing and registration in separate processes. OpenSSL 3 and psql."""
import argparse
import hashlib
import re
import subprocess
import tempfile
import time
from pathlib import Path
from uuid import UUID, uuid4


def run(cmd, data=None):
    return subprocess.run(cmd, input=data, capture_output=True, check=True, timeout=30).stdout


def psql(sql, values):
    args = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1"]
    for k, v in values.items():
        args.extend(["-v", f"{k}={v}"])
    return run(args, sql.encode()).decode().strip()


def verify(key, data, sig):
    if len(sig) != 64:
        raise ValueError("signature length")
    with tempfile.TemporaryDirectory() as directory:
        body, signature = Path(directory, "body"), Path(directory, "signature")
        body.write_bytes(data)
        signature.write_bytes(sig)
        run(["openssl", "pkeyutl", "-verify", "-rawin", "-pubin", "-inkey", str(key),
             "-in", str(body), "-sigfile", str(signature)])


def parse(body):
    fields = body.decode('ascii').split('|')
    if len(fields) != 20 or fields[0] != "SAFEAI-KNOWLEDGE-LAB-1":
        raise ValueError("domain")
    for pos in (1, 2, 3, 4, 5, 7, 8, 11):
        if pos == 4 and fields[pos] == "BASE":
            continue
        value = UUID(fields[pos])
        if not value.int or str(value) != fields[pos]:
            raise ValueError("identifier")
    for pos in (6, 9, 10, 12, 13, 14, 15, 16, 18):
        if not re.fullmatch("0|[1-9][0-9]{0,18}", fields[pos]):
            raise ValueError("revision")
    for pos in (17, 19):
        if not re.fullmatch("[0-9a-f]{64}", fields[pos]):
            raise ValueError("digest")
    start, end = int(fields[9]), int(fields[10])
    if fields[5] == fields[11] or not start <= time.time() < end <= start + 300:
        raise ValueError("independence or expiry")
    return dict(p=fields[1], q=fields[7], n=fields[8], i=start, e=end)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest='mode', required=True)
    plan = modes.add_parser("plan")
    plan.add_argument("operation", type=UUID)
    plan.add_argument("request", type=UUID)
    sign = modes.add_parser("sign")
    sign.add_argument("key", type=Path)
    sign.add_argument("approved_sha256")
    register = modes.add_parser("register")
    register.add_argument("public_key", type=Path)
    for mode in (plan, sign, register):
        mode.add_argument("payload", type=Path)
        if mode != plan:
            mode.add_argument("signature", type=Path)
    args = parser.parse_args()
    binding = ":'p',:'q',:'n',:'i',:'e'"
    if args.mode == "plan":
        now = int(time.time())
        body = psql("SELECT knowledge_guard.plan(" + binding + ");",
                    dict(p=args.operation, q=args.request, n=uuid4(), i=now, e=now + 300)).encode()
        parse(body)
        with args.payload.open("xb") as out:
            out.write(body)
        print(hashlib.sha256(body).hexdigest())
        return
    body = args.payload.read_bytes()
    values = parse(body)
    if args.mode == "sign":
        if hashlib.sha256(body).hexdigest() != args.approved_sha256:
            raise ValueError("approval mismatch")
        with tempfile.TemporaryDirectory() as directory:
            copy = Path(directory, 'verified')
            copy.write_bytes(body)
            signature = run(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(args.key),
                             "-in", str(copy)])
        with args.signature.open("xb") as out:
            out.write(signature)
    else:
        sig = args.signature.read_bytes()
        verify(args.public_key, body, sig)
        psql("SELECT knowledge_guard.register(" + binding + ",:'body',decode(:'sig','hex'));",
             dict(values, body=body.decode(), sig=sig.hex()))
        print("Registered one LAB permit")


if __name__ == "__main__":
    main()
