#!/usr/bin/env python3
"""R3b.5g.1 isolated acceptance. Interactive evidence can only come from the live path."""
from __future__ import annotations

import argparse
from collections.abc import Callable, Iterable
import os
from pathlib import Path
import re
import runpy
import subprocess as sp
import sys
import tempfile
import threading
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
BACKEND = ROOT / "backend"
SCRIPTS = ROOT / ".github/scripts"
PACKAGE = "ru.safeai.attestation."
CONTROLS = {
    "LiveMessageIdentityTest": "MESSAGE OIDC OFFLINE PASS: signed RS256 controls, AMR, actor, pin and expiry",
    "LiveMessageTransitTest": "MESSAGE TRANSIT OFFLINE PASS",
    "LiveMessageFlowTest": "R3B CONTROL PASS: three PostgreSQL databases, simulated IdP and Transit",
}
STEPS = (
    "R3B-LIVE-READY",
    "Message step-up: OWNER — use the corresponding lab account.",
    "Message step-up: APPROVER — use the corresponding lab account.",
    "R3B-MFA-COMMITTED",
    "R3B-PERMIT-CONFIRMED",
    "R3B-LIVE-RECONCILED",
)
# Cumulative policy reads before each checkpoint. One before OWNER, two
# before APPROVER, five through MFA, eight through issuance, eight through execution.
CHECKPOINTS = (0, 1, 3, 8, 16, 24)
PROMPTS = (
    "Подготовка трёх временных БД PostgreSQL 16…",
    "Владелец — войдите в открывшемся окне Chrome как lab-owner и подтвердите WebAuthn.",
    "Согласующий — войдите в новом окне Chrome как lab-approver и подтвердите WebAuthn.",
    "Оба события MFA подтверждены.",
    "Подпись PERMIT проверена в отдельном журнале.",
    "Сверка после потери подтверждения COMMIT завершена.",
)


def check(ok: bool) -> None:
    if not ok:
        raise ValueError("Invalid live evidence")


def verify() -> None:
    gate = runpy.run_path(str(SCRIPTS / "check-trusted-source-final.py"))
    gate["verify_sources"](ROOT)


def classpath(backend: Path) -> str:
    # Reuse the exact dependencies of the freshly tested backend. Do not include
    # a trailing empty classpath element (the working directory).
    report = backend / "target/surefire-reports/TEST-ru.safeai.gateway.erasure.MessageReviewReaderIT.xml"
    suite = ElementTree.parse(report).getroot()
    check(suite.get("name") == "ru.safeai.gateway.erasure.MessageReviewReaderIT")
    props = suite.findall("./properties/property[@name='surefire.test.class.path']")
    check(len(props) == 1)
    value = props[0].attrib["value"].removesuffix(os.pathsep)
    paths = [Path(p) for p in value.split(os.pathsep)]
    check(paths[:2] == [backend / "target/test-classes", backend / "target/classes"] and len(paths) > 2)
    check(all(p.is_dir() and not p.is_symlink() for p in paths[:2]))
    check(all(p.is_absolute() and p.suffix == ".jar" and p.is_file() for p in paths[2:]))
    return value


def compile_lab(out: Path) -> list[str]:
    classes = classpath(BACKEND)
    service = ROOT / "attestation-service"
    source = service / "lab/message-live"
    sources = os.pathsep.join(map(str, (service / "src/main/java", service / "lab/issuer-core", source)))
    sp.run(["javac", "--release", "21", "-proc:none", "-Xlint:all,-path", "-Werror", "-encoding", "UTF-8",
            "-d", str(out), "-cp", classes, "-sourcepath", sources, *sorted(map(str, source.rglob("*.java")))],
           cwd=BACKEND, check=True, timeout=120)
    return ["java", "-Dsun.net.http.retryPost=false", "-Dfile.encoding=UTF-8", "-cp", str(out) + os.pathsep + classes]


def controls(command: list[str]) -> None:
    for name, marker in CONTROLS.items():
        print("Контрольный запуск — " + name, flush=True)
        result = sp.run([*command, PACKAGE + name], cwd=BACKEND, capture_output=True, timeout=420)
        check(result.returncode == 0 and result.stdout.splitlines().count(marker.encode()) == 1)
        print(marker, flush=True)


Pins = tuple[str, str]


def transcript(output: Iterable[bytes], send: Callable[[str], None], credentials: tuple[str, ...],
               refresh: Callable[[], Pins], pins: Pins) -> int:
    step = 0
    used: set[str] = set()
    for raw in output:
        check(len(raw) <= 65536 and raw.endswith(b"\n"))
        if not raw.startswith((b"R3B-", b"Message step-up:")):
            continue  # Discard framework output. Never forward child-controlled data.
        line = raw.removesuffix(b"\n").decode("utf-8")
        match = re.fullmatch(r"R3B-CHECK ([a-zA-Z0-9_-]{43})", line)
        if match:
            challenge = match[1]
            check(0 < step < len(STEPS) and len(used) < CHECKPOINTS[step] and challenge not in used)
            used.add(challenge)
            check(refresh() == pins)
            send(" ".join((challenge, *pins)))
            continue
        check(step < len(STEPS) and line == STEPS[step] and len(used) == CHECKPOINTS[step])
        print(PROMPTS[step], flush=True)
        if step == 0:
            check(len(credentials) == 6 and all(re.fullmatch(r"[a-zA-Z0-9._-]{8,1024}", x) is not None for x in credentials))
            send("\n".join(credentials))
        step += 1
    check(step == len(STEPS) and len(used) == CHECKPOINTS[-1])
    return len(used)


def launch(command: list[str], credentials: tuple[str, ...], refresh: Callable[[], Pins], pins: Pins) -> int:
    check(len(pins) == 2 and all(re.fullmatch("[a-f0-9]{64}", x) is not None for x in pins))
    check(refresh() == pins)
    # No administrator secret in the child environment, arguments, or logs.
    allowed = ("HOME", "PATH", "USER", "LOGNAME", "TMPDIR", "LANG", "JAVA_HOME", "DISPLAY",
               "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "XAUTHORITY",
               "DOCKER_HOST", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE")
    env = {k: os.environ[k] for k in allowed if k in os.environ}
    with sp.Popen([*command, PACKAGE + "LiveMessageMain"], cwd=BACKEND, env=env,
                  stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL) as child:
        writer, reader = child.stdin, child.stdout
        if writer is None or reader is None:
            child.kill()
            raise ValueError("Missing live channel")

        def send(message: str) -> None:
            writer.write((message + "\n").encode("ascii"))
            writer.flush()

        timer = threading.Timer(285, child.kill)
        timer.start()
        try:
            checks = transcript(iter(lambda: reader.readline(65537), b""), send, credentials, refresh, pins)
            check(child.wait(timeout=10) == 0 and refresh() == pins)
            return checks
        finally:
            timer.cancel()
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=10)
                except sp.TimeoutExpired:
                    child.kill()


def run_controls(out: Path) -> list[str]:
    sp.run([sys.executable, "-B", "-m", "unittest", "discover", "-b", "-s", "infra/identity-lab",
            "-p", "message_*test*.py"], cwd=ROOT, check=True)
    command = compile_lab(out)
    controls(command)
    return command


def interactive(*, prepare: bool) -> None:
    check(sys.stdin.isatty() and sys.stderr.isatty() and not os.getenv("CI") and not os.getenv("GITHUB_ACTIONS"))
    # Load administrative clients only after source verification and the interactive guard.
    import message_policy as policy
    import message_transit as transit

    print("Проверяю локальный Keycloak и регистрации lab-owner и lab-approver.", flush=True)
    if prepare:
        policy.prepare_local()
        policy.observe(*policy.participants())
        print("Локальная политика Keycloak и две регистрации WebAuthn проверены.", flush=True)
        transit.prepare()
        print("Ключи и политики лаборатории OpenBao проверены. Для приёмки нужен отдельный запуск.")
        return

    browser = ("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
               if sys.platform == "darwin" else "/usr/bin/google-chrome")
    if not os.access(browser, os.X_OK):
        sys.exit("STOP — нужен Google Chrome по пути " + browser)
    policy.observe(*policy.participants())
    print("Проверяю локальный OpenBao и закреплённые ключи.", flush=True)
    transit.preflight()
    for path in (SCRIPTS / "check-java-style.py", ROOT / "tools/ide/check-message-unified-lab.py"):
        sp.run([sys.executable, "-B", str(path)], cwd=ROOT, check=True)
    sp.run(["bash", ".github/scripts/run-message-unified-acceptance.sh"], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="safeai-r3b-live-") as directory:
        command = run_controls(Path(directory))
        verify()
        print("Проверяю участников и доступ к локальному OpenBao.", flush=True)
        actors = policy.participants()
        pins = policy.observe(*actors)
        with transit.access() as params:
            def refresh() -> Pins:
                transit.check_current()
                return policy.observe(*actors)

            count = launch(command, (*actors, *params), refresh, pins)
    verify()
    print(f"R3b.5g.1 LIVE LAB PASS — {count} повторных проверок. Production закрыт.")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--controls", action="store_true", help="CI after backend tests, no live authorization")
    mode.add_argument("--prepare", action="store_true", help="enroll local realm and Transit pins once")
    mode.add_argument("--live", action="store_true", help="full acceptance with two interactive authenticators")
    args = parser.parse_args()
    check(sys.version_info >= (3, 10) and os.name == "posix")
    print("Проверяю контрольные суммы исходников.", flush=True)
    verify()
    if args.controls:
        with tempfile.TemporaryDirectory(prefix="safeai-r3b-live-") as directory:
            run_controls(Path(directory))
        print("R3b.5g.1 CONTROLS ONLY — live authentication and signing not exercised")
        return
    check(args.prepare or args.live)
    interactive(prepare=args.prepare)


if __name__ == "__main__":
    try:
        main()
    except (Exception, KeyboardInterrupt):
        sys.exit("STOP — R3b.5g.1. Последний этап не подтверждён. См. инструкцию R3b.5g.1. Закрытые данные скрыты.")
