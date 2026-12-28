#!/usr/bin/env python3
"""Disposable Redis TLS lab. Docker network NONE; Maven test namespace shares only loopback."""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
CLUSTER = tuple(range(17000, 17006))
DATA = (16379, 16380, 16381)
SENTINELS = (26379, 26380, 26381)
WRONG = 16400
MASTER = "safeai-lab"
IMAGE_TAGS = {
    "redis": "docker.io/library/redis:8.12.2-alpine",
    "jdk": "docker.io/library/eclipse-temurin:21.0.13_9-jdk-noble",
}
HELPER = "backend/src/test/java/ru/safeai/gateway/ratelimit/external/RedisTlsLab.java"
CANDIDATE_ROOTS = ("backend/src/", "backend/.mvn/")
MVN = [
    "./mvnw", "--batch-mode", "--no-transfer-progress",
    "-Dmaven.repo.local=/maven-home/repository",
    "-Prate-limit-topology-it", "-Dit.test=RedisClusterRateLimitIT,RedisSentinelFailoverIT",
    "test-compile", "failsafe:integration-test", "failsafe:verify",
]
ID = re.compile(r"[0-9a-f]{64}")
HEX = re.compile(r"[0-9a-f]{64}")


class LabError(RuntimeError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise LabError(message)


def images(root: Path) -> dict[str, str]:
    lock = json.loads((root / "infra/redis-tls-lab/images.json").read_text(encoding="utf-8"))
    require(isinstance(lock, dict) and set(lock) == set(IMAGE_TAGS), "Invalid image lock")
    for name, tag in IMAGE_TAGS.items():
        value = lock[name]
        require(isinstance(value, str) and value.startswith(tag + "@sha256:")
                and HEX.fullmatch(value[len(tag) + 8:]) is not None, "Unpinned lab image")
    return lock


def run_quiet(command: list[str], stage: str, timeout: int = 120) -> str:
    try:
        result = subprocess.run(command, capture_output=True, text=True, errors="replace", timeout=timeout)
    except (OSError, subprocess.SubprocessError) as error:
        raise LabError(stage) from error
    require(result.returncode == 0, stage)
    return result.stdout.strip()


def write(path: Path, text: str) -> None:
    path.write_text(text, encoding="utf-8")
    path.chmod(0o600)


def make_ca(directory: Path, stem: str) -> None:
    cfg = directory / (stem + ".cnf")
    key = directory / (stem + ".key")
    cert = directory / (stem + ".crt")
    write(cfg, "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ca\n"
          "[dn]\nCN=SafeAI temporary Redis TLS CA\n"
          "[ca]\nbasicConstraints=critical,CA:TRUE,pathlen:0\n"
          "keyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\n")
    run_quiet(["openssl", "req", "-new", "-x509", "-newkey", "rsa:2048",
               "-nodes", "-sha256", "-days", "1", "-config", str(cfg),
               "-keyout", str(key), "-out", str(cert)], "CA generation")
    key.chmod(0o600)


def issue(directory: Path, stem: str, usage: str, san: str) -> None:
    key = directory / (stem + ".key")
    csr = directory / (stem + ".csr")
    ext = directory / (stem + ".ext")
    cert = directory / (stem + ".crt")
    write(ext, "basicConstraints=critical,CA:FALSE\n"
          "keyUsage=critical,digitalSignature,keyEncipherment\n"
          f"extendedKeyUsage={usage}\nsubjectAltName={san}\n")
    run_quiet(["openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-sha256",
               "-subj", "/CN=SafeAI disposable Redis lab", "-keyout", str(key),
               "-out", str(csr)], "Leaf key generation")
    run_quiet(["openssl", "x509", "-req", "-in", str(csr), "-CA", str(directory / "ca.crt"),
               "-CAkey", str(directory / "ca.key"), "-set_serial", "0x" + secrets.token_hex(16),
               "-days", "1", "-sha256", "-extfile", str(ext), "-out", str(cert)],
              "Leaf certificate signing")
    # Netty's JDK key manager requires a portable unencrypted PKCS#8 PEM.
    pkcs8 = directory / (stem + ".pkcs8")
    run_quiet(["openssl", "pkcs8", "-topk8", "-nocrypt", "-in", str(key),
               "-out", str(pkcs8)], "Converting temporary leaf key to PKCS#8")
    pkcs8.chmod(0o600)
    pkcs8.replace(key)


def material(work: Path) -> tuple[Path, Path]:
    pki = work / "pki"
    server = work / "server"
    client = work / "client"
    for folder in (pki, server, client):
        folder.mkdir(mode=0o700)
    make_ca(pki, "ca")
    make_ca(pki, "rogue")
    issue(pki, "server", "serverAuth,clientAuth", "IP:127.0.0.1")
    issue(pki, "wrong", "serverAuth", "IP:127.0.0.2")
    issue(pki, "client", "clientAuth", "DNS:redis-lab-client")
    for name in ("ca.crt", "rogue.crt", "server.crt", "server.key", "wrong.crt",
                 "wrong.key", "client.crt", "client.key"):
        shutil.copyfile(pki / name, server / name)
        (server / name).chmod(0o600)
    for name in ("ca.crt", "client.crt", "client.key"):
        shutil.copyfile(pki / name, client / name)
        (client / name).chmod(0o600)
    data_pass, sentinel_pass = secrets.token_hex(32), secrets.token_hex(32)
    for folder in (server, client):
        write(folder / "data-auth", data_pass + "\n")
        write(folder / "sentinel-auth", sentinel_pass + "\n")
    for port in DATA + CLUSTER + SENTINELS + (WRONG,):
        write(server / f"{port}.conf", config(port, data_pass, sentinel_pass))
    shutil.rmtree(pki)  # CA signing keys never enter either container.
    return server, client


def config(port: int, data_pass: str, sentinel_pass: str) -> str:
    require(port in DATA + CLUSTER + SENTINELS + (WRONG,), "Unexpected Redis port")
    require(HEX.fullmatch(data_pass) is not None and HEX.fullmatch(sentinel_pass) is not None,
            "Invalid generated credential")
    require(data_pass != sentinel_pass, "Lab credentials must differ")
    cert = "wrong" if port == WRONG else "server"
    password = sentinel_pass if port in SENTINELS else data_pass
    lines = [
        ("bind 127.0.0.1 127.0.0.2" if port == WRONG else "bind 127.0.0.1"),
        "protected-mode yes", "port 0", f"tls-port {port}",
        f"tls-cert-file /lab-server/{cert}.crt", f"tls-key-file /lab-server/{cert}.key",
        "tls-ca-cert-file /lab-server/ca.crt", "tls-auth-clients yes",
        'tls-protocols "TLSv1.2 TLSv1.3"', "tls-replication yes",
        f"requirepass {password}", "daemonize no", f"dir /data/{port}",
        'save ""', "appendonly no", "maxmemory 32mb", "maxmemory-policy noeviction",
    ]
    if port in DATA + CLUSTER:
        lines += [f"masterauth {data_pass}", "replica-announce-ip 127.0.0.1",
                  f"replica-announce-port {port}", "repl-diskless-sync yes", "repl-diskless-sync-delay 1"]
    if port in DATA[1:]:
        lines += [f"replicaof 127.0.0.1 {DATA[0]}"]
    if port in CLUSTER:
        lines += ["cluster-enabled yes", "cluster-config-file nodes.conf",
                  "cluster-node-timeout 5000", "tls-cluster yes", "cluster-announce-ip 127.0.0.1",
                  f"cluster-announce-tls-port {port}", f"cluster-announce-bus-port {port + 10000}"]
    if port in SENTINELS:
        lines += [f"sentinel monitor {MASTER} 127.0.0.1 {DATA[0]} 2",
                  f"sentinel auth-pass {MASTER} {data_pass}",
                  f"sentinel down-after-milliseconds {MASTER} 5000",
                  f"sentinel failover-timeout {MASTER} 30000",
                  f"sentinel parallel-syncs {MASTER} 1",
                  "sentinel announce-ip 127.0.0.1", f"sentinel announce-port {port}"]
    return "\n".join(lines) + "\n"


START = r"""
for conf in /lab-server/*.conf; do
    port=${conf##*/}; port=${port%.conf}
    mkdir "/data/$port"
    cp "$conf" "/data/$port/redis.conf"
    chmod 600 "/data/$port/redis.conf"
    case "$port" in
      26379|26380|26381) redis-server "/data/$port/redis.conf" --sentinel & ;;
      *) redis-server "/data/$port/redis.conf" & ;;
    esac
done
wait
"""
AUTH = 'export REDISCLI_AUTH="$(cat "$1")"; shift; exec redis-cli "$@"'


def copy_backend(root: Path, work: Path) -> Path:
    raw = subprocess.check_output(["git", "-C", str(root), "ls-files", "-z", "--", "backend"])
    tracked = {name.decode("utf-8") for name in raw.split(b"\0") if name}
    selected = {name for name in tracked if name in ("backend/pom.xml", "backend/mvnw")
                or name.startswith(CANDIDATE_ROOTS)}
    selected.add(HELPER)  # Reviewed new file can be tested before staging.
    require({"backend/pom.xml", "backend/mvnw"} <= selected, "Backend source inventory missing")
    for name in sorted(selected):
        source = root / name
        require(source.is_file() and source.resolve() == source, "Missing or nonregular backend input")
        target = work / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
    return work / "backend"


class Docker:
    def __init__(self, work: Path) -> None:
        self.work = work
        self.containers: list[str] = []
        self.label = "safeai.redis-tls-lab=" + secrets.token_hex(16)
        self.index = 0

    def create(self, image: str, network: str, mounts: list[str], env: list[str],
               entry: list[str], *, memory: str, pwd: str | None = None) -> str:
        self.index += 1
        args = ["docker", "create", "--label", self.label, "--name",
                self.label.split("=")[1] + "-" + str(self.index),
                "--network", network, "--read-only", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "--user", f"{os.getuid()}:{os.getgid()}",
                "--memory", memory, "--pids-limit", "768", "--tmpfs",
                "/tmp:rw,nosuid,nodev,size=512m,mode=1777"]
        if network == "none":
            args += ["--tmpfs", "/data:rw,nosuid,nodev,size=256m,mode=1777"]
        for binding in mounts:
            args += ["--volume", binding]
        for variable in env:
            args += ["--env", variable]
        if pwd:
            args += ["--workdir", pwd]
        args += ["--entrypoint", entry[0], image, *entry[1:]]
        container = run_quiet(args, "Creating isolated lab container")
        require(ID.fullmatch(container) is not None, "Invalid Docker container id")
        self.containers.append(container)
        info = json.loads(run_quiet(["docker", "inspect", container], "Inspecting lab isolation"))[0]
        host = info["HostConfig"]
        require(host["NetworkMode"] == network and not host.get("PortBindings")
                and not host.get("Privileged") and host.get("ReadonlyRootfs"),
                "Docker isolation differs")
        return container

    def attached(self, container: str, stage: str, timeout: int) -> None:
        log = self.work / (stage + ".log")
        with log.open("wb") as stream:
            try:
                result = subprocess.run(["docker", "start", "-a", container],
                                        stdout=stream, stderr=subprocess.STDOUT, timeout=timeout)
            except (OSError, subprocess.SubprocessError) as error:
                raise LabError(stage + " did not complete") from error
        state = json.loads(run_quiet(["docker", "inspect", "--format", "{{json .State}}", container],
                                     "Inspecting Maven completion"))
        require(result.returncode == 0 and state.get("Status") == "exited"
                and state.get("ExitCode") == 0, stage + " failed")

    def cleanup(self) -> None:
        # Only containers created by this invocation (never prune / compose down).
        # Discover labels too if create succeeded before its ID was recorded.
        try:
            listed = run_quiet(["docker", "ps", "-aq", "--no-trunc", "--filter", "label=" + self.label],
                               "Listing owned lab containers", 20).splitlines()
        except LabError:
            listed = []
        ids = list(dict.fromkeys(self.containers + listed))
        failed = False
        for container in reversed(ids):
            if ID.fullmatch(container) is None:
                failed = True
                continue
            result = subprocess.run(["docker", "rm", "-f", "-v", container],
                                    capture_output=True, timeout=30)
            failed |= result.returncode != 0
        remaining = run_quiet(["docker", "ps", "-aq", "--no-trunc", "--filter", "label=" + self.label],
                              "Checking lab cleanup", 20)
        require(not failed and not remaining, "Lab cleanup incomplete (only owned resources)")

    @staticmethod
    def cli(container: str, port: int, *args: str, tls: bool = True,
            ca: str = "ca.crt", client_cert: bool = True, authenticated: bool = True,
            timeout: int = 8) -> subprocess.CompletedProcess[str]:
        command = ["docker", "exec", container, "sh", "-euc", AUTH if authenticated else
                   'unset REDISCLI_AUTH; shift; exec redis-cli "$@"',
                   "sh", "/lab-server/sentinel-auth" if port in SENTINELS else "/lab-server/data-auth",
                   "-h", "127.0.0.2" if port == WRONG else "127.0.0.1", "-p", str(port), "--raw"]
        if tls:
            command += ["--tls", "--cacert", "/lab-server/" + ca]
            if client_cert:
                command += ["--cert", "/lab-server/client.crt", "--key", "/lab-server/client.key"]
        return subprocess.run(command + list(args), capture_output=True, text=True,
                              errors="replace", timeout=timeout)


def ok(result: subprocess.CompletedProcess[str], expected: str) -> bool:
    return result.returncode == 0 and result.stdout.strip() == expected


def eventually(predicate, description: str, seconds: int = 90) -> None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if predicate():
                return
        except subprocess.TimeoutExpired:
            pass
        time.sleep(1)
    raise LabError(description)


def rejected_transport(result: subprocess.CompletedProcess[str]) -> bool:
    diagnostic = result.stderr.lower()
    return (result.returncode != 0 and not result.stdout.strip()
            and not any(word in diagnostic for word in (
                "error response from daemon", "noauth", "wrongpass", "permission denied",
                "connection refused", "no such container"))
            and any(word in diagnostic for word in (
                "ssl", "tls", "certificate", "server closed the connection",
                "connection reset by peer", "i/o error", "broken pipe", "eof")))


def topology(docker: Docker, container: str) -> list[str]:
    for startup_port in DATA + CLUSTER + SENTINELS + (WRONG,):
        eventually(lambda: ok(docker.cli(container, startup_port, "PING"), "PONG"),
                   "Redis TLS startup failed")
    out = docker.cli(container, CLUSTER[0], "--cluster", "create",
                     *[f"127.0.0.1:{port}" for port in CLUSTER],
                     "--cluster-replicas", "1", "--cluster-yes", timeout=90)
    require(out.returncode == 0, "Cluster initialization failed")

    def cluster_ready():
        infos = [docker.cli(container, port, "CLUSTER", "INFO") for port in CLUSTER]
        roles = [docker.cli(container, port, "INFO", "replication") for port in CLUSTER]
        return (all(o.returncode == 0 and "cluster_state:ok" in o.stdout
                    and "cluster_slots_ok:16384" in o.stdout
                    and "cluster_known_nodes:6" in o.stdout for o in infos)
                and sum("role:master" in o.stdout and "connected_slaves:1" in o.stdout
                        for o in roles) == 3
                and sum("role:slave" in o.stdout and "master_link_status:up" in o.stdout
                        for o in roles) == 3)
    eventually(cluster_ready, "Cluster topology not healthy")

    def sentinel_ready():
        primary = docker.cli(container, DATA[0], "INFO", "replication")
        return (primary.returncode == 0 and "connected_slaves:2" in primary.stdout
                and all("master_link_status:up" in docker.cli(container, port, "INFO", "replication").stdout
                        for port in DATA[1:])
                and all(docker.cli(container, port, "SENTINEL", "CKQUORUM", MASTER)
                        .stdout.startswith("OK 3 usable Sentinels")
                        and docker.cli(container, port, "SENTINEL", "GET-MASTER-ADDR-BY-NAME", MASTER)
                        .stdout.splitlines() == ["127.0.0.1", str(DATA[0])] for port in SENTINELS))
    eventually(sentinel_ready, "Sentinel quorum or replicas not ready")

    # Test the actual transport on both data and control ports. Never send
    # credentials over the negative plaintext connection.
    results = []
    for probe_port in (DATA[0], CLUSTER[0], SENTINELS[0]):
        checks = (
            ("plaintext", {"tls": False, "authenticated": False}),
            ("untrusted-ca", {"ca": "rogue.crt", "authenticated": False}),
            ("missing-client-certificate", {"client_cert": False, "authenticated": False}),
        )
        for name, kwargs in checks:
            try:
                result = docker.cli(container, probe_port, "PING", **kwargs)
            except subprocess.TimeoutExpired:
                # A hang is not positive proof of a security rejection.
                raise LabError("Negative TLS probe timed out: " + name) from None
            # A NOAUTH reply would prove the session succeeded; reject that too.
            require(rejected_transport(result), "TLS negative probe did not fail as required: " + name)
            results.append(f"{probe_port}:{name}")
        require(ok(docker.cli(container, probe_port, "PING"), "PONG"), "TLS positive control failed")
    return results


def confirm_promotion(docker: Docker, container: str) -> int:
    promoted: list[int] = []

    def agreed():
        addresses = [docker.cli(container, port, "SENTINEL", "GET-MASTER-ADDR-BY-NAME", MASTER)
                     for port in SENTINELS]
        if any(result.returncode != 0 for result in addresses):
            return False
        chosen = addresses[0].stdout.splitlines()
        if chosen not in [["127.0.0.1", str(port)] for port in DATA[1:]]:
            return False
        if not all(result.stdout.splitlines() == chosen for result in addresses):
            return False
        port = int(chosen[1])
        new = docker.cli(container, port, "INFO", "replication")
        old = docker.cli(container, DATA[0], "INFO", "replication")
        if (new.returncode != 0 or old.returncode != 0 or "role:master" not in new.stdout
                or "role:slave" not in old.stdout or "master_link_status:up" not in old.stdout
                or f"master_port:{port}" not in old.stdout):
            return False
        promoted.append(port)
        return True

    eventually(agreed, "No agreed Sentinel promotion and old-primary demotion", seconds=90)
    return promoted[0]


def check_reports(work: Path) -> list[str]:
    path = ROOT / ".github/scripts/check-redis-topology-reports.py"
    spec = importlib.util.spec_from_file_location("redis_lab_reports", path)
    if spec is None or spec.loader is None:
        raise LabError("Report validator missing")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.verify_reports(work / "backend/target/failsafe-reports")


def launch(report: Path, local_logs: Path | None) -> int:
    report.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(not any(report.iterdir()), "Report directory must be empty")
    evidence = {"status": "FAIL", "scope": "disposable TLS topology only",
                "images": {}, "stage": "preflight", "negative_checks": [], "cases": []}
    try:
        return execute_lab(local_logs, evidence)
    finally:
        write(report / "summary.json", json.dumps(evidence, indent=2, ensure_ascii=True) + "\n")


def execute_lab(local_logs: Path | None, evidence: dict) -> int:
    require(os.name == "posix" and os.getuid() != 0, "Run lab as a non-root macOS/Linux user")
    require(not os.environ.get("DOCKER_HOST"), "Unset custom DOCKER_HOST before running lab")
    endpoint = run_quiet(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"],
                         "Docker context required")
    require(endpoint.startswith("unix:///"), "Only a local Unix Docker context is supported")
    locked = images(ROOT)
    for name, image in locked.items():
        run_quiet(["docker", "pull", image], "Pulling pinned " + name, 240)
    evidence["images"] = locked
    evidence["stage"] = "preparation"
    with tempfile.TemporaryDirectory(prefix="safeai-redis-tls-") as directory:
        work = Path(directory).resolve()
        docker = Docker(work)
        try:
            backend = copy_backend(ROOT, work)
            home = work / "maven-home"
            home.mkdir(mode=0o700)
            mounts = [f"{backend}:/workspace:rw", f"{home}:/maven-home:rw"]
            env = ["HOME=/maven-home", "MAVEN_USER_HOME=/maven-home/.m2",
                   "MAVEN_OPTS=-Duser.home=/maven-home"]
            # First compile and warm the Maven/Failsafe provider without lab
            # material, endpoints, credentials or Docker socket. Skips here
            # are deliberate and their reports will never be accepted.
            print("Stage: Maven dependency preparation", flush=True)
            pre = docker.create(locked["jdk"], "bridge", mounts, env, MVN,
                                memory="3g", pwd="/workspace")
            docker.attached(pre, "maven-prepare", 1200)
            reports = backend / "target/failsafe-reports"
            require(reports.is_dir() and not reports.is_symlink(), "Warm-up reports missing")
            shutil.rmtree(reports)
            evidence["stage"] = "tls-topology"
            server, client = material(work)
            redis = docker.create(locked["redis"], "none", [f"{server}:/lab-server:ro"],
                                  [], ["/bin/sh", "-euc", START], memory="768m")
            run_quiet(["docker", "start", redis], "Starting loopback-only Redis lab")
            print("Stage: TLS Cluster and Sentinel, negative transport probes", flush=True)
            evidence["negative_checks"] = topology(docker, redis)
            evidence["stage"] = "offline-failsafe"
            print("Stage: offline Java tests (no external network)", flush=True)
            offline = [MVN[0], "--offline", *MVN[1:]]
            test = docker.create(locked["jdk"], "container:" + redis,
                                 mounts + [f"{client}:/lab-client:ro"],
                                 env + ["SAFEAI_REDIS_TLS_LAB=true"], offline,
                                 memory="3g", pwd="/workspace")
            docker.attached(test, "maven-offline", 600)
            evidence["cases"] = check_reports(work)
            evidence["stage"] = "sentinel-promotion-confirmation"
            evidence["promoted_lab_port"] = confirm_promotion(docker, redis)
            evidence["stage"] = "cleanup"
        finally:
            try:
                if local_logs is not None:
                    local_logs.mkdir(mode=0o700, parents=True, exist_ok=False)
                    for log in work.glob("maven-*.log"):
                        shutil.copyfile(log, local_logs / log.name)
                        (local_logs / log.name).chmod(0o600)
            finally:
                docker.cleanup()
    evidence["status"] = "PASS"
    evidence["stage"] = "complete"
    print("PASS: real isolated TLS Cluster and Sentinel tests, no skipped methods")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report-dir", type=Path, required=True)
    parser.add_argument("--local-logs", type=Path, help="Local-only raw Maven logs, never CI artifacts")
    args = parser.parse_args()
    if args.local_logs is not None and os.environ.get("GITHUB_ACTIONS"):
        parser.error("Raw log export is local-only")
    def interrupted(_signum, _frame):
        raise LabError("Redis lab interrupted")
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    try:
        report = Path(args.report_dir).resolve()
        logs = Path(args.local_logs).resolve() if args.local_logs is not None else None
        if logs is not None:
            require(not logs.exists() and not logs.is_relative_to(report)
                    and not logs.is_relative_to(ROOT), "Raw log directory must be new and private")
        require(not report.is_relative_to(ROOT), "Reports must be outside the repository")
        return launch(report, logs)
    except (LabError, OSError, ValueError, KeyError, ElementTree.ParseError, subprocess.SubprocessError) as error:
        detail = str(error) if isinstance(error, LabError) else type(error).__name__
        print("FAIL: Redis TLS lab:", detail, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
