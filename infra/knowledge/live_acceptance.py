# SafeAI-Desk/infra/knowledge/live_acceptance.py
"""Проверка стенда V117 без выдачи PERMIT и без снятия карантина."""
import argparse
import datetime
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

import independent as signer
import replica_audit as audit
from independent import read, require, sha, verify, write_once
from recovery import unique


def parse(raw):
    return json.loads(raw, object_pairs_hook=unique)


def check_mfa(raw, signature, cfg, challenge, now):
    verify(cfg["mfa_spki"], b"SAFEAI-KNOWLEDGE-MFA-CHECK-1|" + raw, signature)
    event = parse(raw)
    require(event["challenge"] == challenge and event["subject"] == cfg["subject"]
            and event["subject"] and event["issuer"] == cfg["issuer"]
            and event["acr"] == cfg["acr"] and event["acr"]
            and event["mfa"] is True and type(event["auth_time"]) is int
            and challenge["created"] <= event["auth_time"] <= now < challenge["created"] + 300,
            "MFA evidence")


def journal(location, digest):
    version = location["version"]
    require(isinstance(version, str) and version not in ("", "null"), "journal version")
    with tempfile.TemporaryDirectory() as tmp:
        target = Path(tmp, "events")
        result = subprocess.run(["aws", "--profile", location["profile"], "--no-cli-pager",
            "--output", "json", "s3api", "get-object", "--bucket", location["bucket"],
            "--expected-bucket-owner", location["owner"], "--key", location["key"],
            "--version-id", version, str(target)], check=True, capture_output=True, timeout=60,
            env=dict(os.environ, AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true"))
        meta = parse(result.stdout)
        require(meta["VersionId"] == version and meta["ObjectLockMode"] == "COMPLIANCE"
                and datetime.datetime.fromisoformat(meta["ObjectLockRetainUntilDate"].replace("Z", "+00:00"))
                > datetime.datetime.now(datetime.timezone.utc), "journal retention")
        receipts = audit.load_receipts(read(target, 128 << 20), digest)
        require(receipts, "empty journal")
        return receipts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("config", "manifest", "signature", "challenge"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--pin", required=True)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    raw = read(args.config, 65536)
    require(sha(raw) == args.pin, "configuration")
    cfg = parse(raw)
    manifest = read(args.manifest, 32 << 20)
    verify(cfg["recovery_spki"], manifest, read(args.signature, 64))
    plan = parse(manifest)
    require(plan["schema"] in (117, 118, 119) and plan["expires"] > time.time(), "manifest")
    kms = signer.settings(Path(cfg["probe_config"]), cfg["probe_sha256"])
    keys = [cfg["mfa_spki"], cfg["recovery_spki"], kms["issuer"]]
    require(len(set(keys)) == 3 and cfg["trust"] and all(
        not set(keys).intersection((entry["issuer"], entry["approver"])) for entry in cfg["trust"]),
        "separate probe keys")
    binding = dict(config=args.pin, manifest=sha(manifest))
    if not args.check:
        write_once(args.challenge, json.dumps(dict(binding, nonce=secrets.token_hex(32),
                   created=int(time.time())), sort_keys=True).encode())
        return
    challenge = parse(read(args.challenge, 2048))
    require(all(challenge[k] == v for k, v in binding.items())
            and len(bytes.fromhex(challenge["nonce"])) == 32, "binding")
    event = read(Path(str(args.challenge)+".mfa"), 8192)
    proof = read(Path(str(args.challenge)+".sig"), 64)
    check_mfa(event, proof, cfg, challenge, time.time())
    receipts = journal(cfg["journal"], plan["sha256"])
    audit.audit(plan, receipts, cfg["topology"], cfg["trust"])
    check_mfa(event, proof, cfg, challenge, time.time())
    probe = b"SAFEAI-KNOWLEDGE-KMS-CHECK-1|" + sha(event).encode()
    write_once(Path(str(args.challenge)+".started"), sha(probe).encode())
    verify(kms["issuer"], probe, signer.transit(kms, probe))
    require(time.time() < min(plan["expires"], challenge["created"]+300), "expired")
    print("Knowledge external checks PASS — HOLD", sha(manifest))


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        raise SystemExit("HOLD — " + type(error).__name__) from None
