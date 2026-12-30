"""Read-only project contract and local tool version checks. No build or install."""
from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
Version = tuple[int, int, int]
VERSION_TOKEN = r"(\d+(?:\.\d+){0,3}(?:[-+][0-9A-Za-z][0-9A-Za-z.+-]*)?)"
ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]")


class ContractError(ValueError):
    """Invalid or unsupported project contract, with a safe diagnostic."""


def version_key(value: str) -> Version:
    match = re.fullmatch(r"(\d+)(?:\.(\d+))?(?:\.(\d+))?", value)
    if match is None:
        raise ContractError("Unsupported numeric version in project contract")
    major, minor, patch = (int(part or "0") for part in match.groups())
    return major, minor, patch


def installed_key(value: str) -> Version:
    # A fourth build component or a vendor suffix does not change the major/minor/patch.
    numeric = re.match(r"\d+(?:\.\d+){0,2}", value)
    if numeric is None:
        raise ValueError("Unrecognized installed version")
    return version_key(numeric.group())


@dataclass(frozen=True)
class VersionRange:
    text: str
    minimum: Version
    maximum: Version | None

    def accepts(self, version: str) -> bool:
        key = installed_key(version)
        upper = self.maximum
        return key >= self.minimum and (upper is None or key < upper)


def make_range(text: str, lower: str, upper: str | None) -> VersionRange:
    minimum = version_key(lower)
    maximum = version_key(upper) if upper else None
    if maximum is not None and minimum >= maximum:
        raise ContractError("Invalid project version range")
    return VersionRange(text, minimum, maximum)


def maven_range(text: str) -> VersionRange:
    match = re.fullmatch(r"\[\s*([0-9.]+)\s*,\s*([0-9.]*)\s*\)", text)
    if match is None:
        raise ContractError("Unsupported Maven Enforcer range; review environment checker")
    return make_range(text, match.group(1), match.group(2))


def engine_range(text: str) -> VersionRange:
    match = re.fullmatch(r">=\s*([0-9.]+)\s+<\s*([0-9.]+)", text)
    if match is None:
        raise ContractError("Unsupported frontend engines range; review environment checker")
    return make_range(text, match.group(1), match.group(2))


def required_text(tree: ElementTree.Element, xpath: str) -> str:
    nodes = tree.findall(xpath)
    if len(nodes) != 1:
        raise ContractError(f"Missing or ambiguous project contract element: {xpath}")
    value = nodes[0].text
    if value is None or not value.strip():
        raise ContractError(f"Empty project contract element: {xpath}")
    return value.strip()


def unique_json_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ContractError("Duplicate JSON key in frontend/package.json")
        result[key] = value
    return result


def required_string(mapping: dict[str, object], key: str) -> str:
    value = mapping.get(key)
    if not isinstance(value, str) or not value.strip():
        raise ContractError(f"Missing or invalid frontend contract field: {key}")
    return value


@dataclass(frozen=True)
class Policy:
    java: tuple[VersionRange, VersionRange]
    java_major: int
    maven: tuple[VersionRange, VersionRange]
    wrapper: str
    node: VersionRange
    npm: VersionRange
    npm_pin: str


def read_policy(root: Path) -> Policy:
    backend = ElementTree.parse(root / "backend/pom.xml").getroot()
    attestation = ElementTree.parse(root / "attestation-service/pom.xml").getroot()
    java = (
        maven_range(required_text(backend, ".//{*}requireJavaVersion/{*}version")),
        maven_range(required_text(attestation, ".//{*}requireJavaVersion/{*}version")),
    )
    maven = (
        maven_range(required_text(backend, ".//{*}requireMavenVersion/{*}version")),
        maven_range(required_text(attestation, ".//{*}requireMavenVersion/{*}version")),
    )
    release = required_text(backend, "{*}properties/{*}java.version")
    lab_release = required_text(attestation, "{*}properties/{*}maven.compiler.release")
    if not release.isdecimal() or release != lab_release:
        raise ContractError("Backend and Attestation Java compiler contracts differ")
    if not all(rule.accepts(release) for rule in java):
        raise ContractError("Java compiler release conflicts with Maven Enforcer ranges")

    properties = (
        root / "backend/.mvn/wrapper/maven-wrapper.properties"
    ).read_text(encoding="utf-8")
    urls = re.findall(r"^distributionUrl\s*=\s*(\S+)\s*$", properties, re.MULTILINE)
    if len(urls) != 1:
        raise ContractError("Missing or ambiguous Maven Wrapper distribution URL")
    wrapper = re.search(r"/apache-maven-([0-9.]+)-bin\.(?:zip|tar\.gz)$", urls[0])
    if wrapper is None:
        raise ContractError("Unsupported Maven Wrapper distribution filename")
    wrapper_version = wrapper.group(1)
    version_key(wrapper_version)
    if not all(rule.accepts(wrapper_version) for rule in maven):
        raise ContractError("Maven Wrapper pin conflicts with Maven Enforcer ranges")

    package = json.loads(
        (root / "frontend/package.json").read_text(encoding="utf-8"),
        object_pairs_hook=unique_json_object,
    )
    if not isinstance(package, dict):
        raise ContractError("Expected a JSON object in frontend/package.json")
    engines = package.get("engines")
    if not isinstance(engines, dict):
        raise ContractError("Missing or invalid frontend contract field: engines")
    node = engine_range(required_string(engines, "node"))
    npm = engine_range(required_string(engines, "npm"))
    npm_pin = re.fullmatch(r"npm@(\d+\.\d+\.\d+)", required_string(package, "packageManager"))
    if npm_pin is None or not npm.accepts(npm_pin.group(1)):
        raise ContractError("npm packageManager pin is invalid or outside engines.npm")
    return Policy(java, int(release), maven, wrapper_version, node, npm, npm_pin.group(1))


@dataclass(frozen=True)
class Probe:
    version: str | None
    detail: str


def probe(root: Path, command: list[str], pattern: str) -> Probe:
    """Run only a fixed version command; never expose arbitrary subprocess output."""
    env = dict(os.environ, LC_ALL="C", NO_COLOR="1", npm_config_update_notifier="false",
               npm_config_logs_max="0")
    try:
        result = subprocess.run(
            command, cwd=root, env=env, capture_output=True, text=True,
            errors="replace", stdin=subprocess.DEVNULL, timeout=10,
        )
    except FileNotFoundError:
        return Probe(None, "command not found")
    except subprocess.TimeoutExpired:
        return Probe(None, "version command timed out")
    except OSError:
        return Probe(None, "version command could not start")
    if result.returncode:
        return Probe(None, f"version command exit {result.returncode}")
    output = ANSI.sub("", result.stdout + "\n" + result.stderr)
    match = re.search(pattern, output, re.MULTILINE)
    if match is None:
        return Probe(None, "version output not recognized")
    return Probe(match.group(1), "")


@dataclass(frozen=True)
class Row:
    tool: str
    status: str
    actual: str
    required: str
    detail: str = ""


def assess(tool: str, value: Probe, expected: str,
           ranges: tuple[VersionRange, ...] = (), major: int | None = None,
           *, pin: str | None = None, optional: bool = False,
           stable: bool = False) -> Row:
    if value.version is None:
        status = "INFO" if optional and value.detail == "command not found" else (
            "WARN" if optional else "FAIL"
        )
        return Row(tool, status, "-", expected, value.detail)
    version = value.version
    key = installed_key(version)
    if (major is not None and key[0] != major
            or any(not rule.accepts(version) for rule in ranges)
            or stable and "-" in version.split("+", 1)[0]):
        return Row(tool, "WARN" if optional else "FAIL", version, expected,
                   "outside project contract")
    if pin is not None and version != pin:
        return Row(tool, "WARN", version, expected, f"declared pin: {pin}")
    return Row(tool, "PASS", version, expected)


def range_text(ranges: tuple[VersionRange, ...]) -> str:
    return " & ".join(dict.fromkeys(rule.text for rule in ranges))


def assess_compose(value: Probe) -> Row:
    expected = "Compose V2 (project README)"
    if value.version is not None and installed_key(value.version)[0] == 5:
        # Docker documents V5 as functionally equivalent to V2. Project docs still say V2.
        return Row("Docker Compose", "WARN", value.version, expected,
                   "Compose V5 upstream-compatible; confirm project CI")
    return assess("Docker Compose", value, expected, major=2)


def wrapper_check(root: Path, policy: Policy, windows: bool) -> Row:
    wrapper = root / "backend" / ("mvnw.cmd" if windows else "mvnw")
    launcher = root / "attestation-service/maven.sh"
    if not wrapper.is_file() or not launcher.is_file():
        return Row("Maven Wrapper", "FAIL", policy.wrapper, range_text(policy.maven),
                   "repository wrapper or Attestation launcher missing")
    if not windows and not os.access(wrapper, os.X_OK):
        return Row("Maven Wrapper", "FAIL", policy.wrapper, range_text(policy.maven),
                   "repository wrapper is not executable")
    return Row("Maven Wrapper", "PASS", policy.wrapper, range_text(policy.maven),
               "declared distribution; wrapper not executed or downloaded")


def collect(root: Path) -> list[Row]:
    try:
        policy = read_policy(root)
    except (OSError, ValueError, KeyError, TypeError, ElementTree.ParseError) as error:
        # Only diagnostics authored by this checker may reach the report.
        if isinstance(error, ContractError):
            detail = str(error)
        else:
            detail = "missing or invalid project manifest; inspect pom.xml/package.json/wrapper"
        return [Row("Project contract", "FAIL", "-", "valid manifests", detail)]

    rows = [Row("Project contract", "PASS", "read", "local manifests")]
    py = ".".join(str(part) for part in sys.version_info[:3])
    rows.append(Row("Python", "PASS" if sys.version_info >= (3, 10) else "FAIL", py,
                    ">=3.10", "running interpreter"))
    windows = os.name == "nt"
    java_requirement = f"JDK {policy.java_major}; " + range_text(policy.java)
    java_commands = (
        ("java", r'(?:^|\s)version\s+"' + VERSION_TOKEN + r'"'),
        ("javac", r"^javac\s+" + VERSION_TOKEN + r"(?:\s|$)"),
    )
    home = os.environ.get("JAVA_HOME")
    for tool, pattern in java_commands:
        executable = tool + (".exe" if windows else "")
        rows.append(assess(tool + " (PATH)", probe(root, [executable, "-version"], pattern),
                           java_requirement, policy.java, policy.java_major, stable=True))
        if home:
            command = str(Path(home) / "bin" / executable)
            rows.append(assess(tool + " (JAVA_HOME)", probe(root, [command, "-version"], pattern),
                               java_requirement, policy.java, policy.java_major, stable=True))
    if not home:
        rows.append(Row("JAVA_HOME", "INFO", "unset", "optional if PATH is correct"))
    rows.append(wrapper_check(root, policy, windows))
    mvn = "mvn.cmd" if windows else "mvn"
    rows.append(assess("Maven (system, optional)",
                       probe(root, [mvn, "--version"],
                             r"^Apache Maven\s+" + VERSION_TOKEN + r"(?:\s|$)"),
                       range_text(policy.maven), policy.maven, optional=True, stable=True,
                       pin=policy.wrapper))
    rows.append(assess("Node.js",
                       probe(root, ["node", "--version"], r"^v?" + VERSION_TOKEN + r"\s*$"),
                       policy.node.text, (policy.node,), stable=True))
    npm = "npm.cmd" if windows else "npm"
    rows.append(assess("npm", probe(root, [npm, "--version"], r"^" + VERSION_TOKEN + r"\s*$"),
                       policy.npm.text, (policy.npm,), stable=True, pin=policy.npm_pin))
    rows.append(assess("Docker CLI",
                       probe(root, ["docker", "--version"],
                             r"^Docker version\s+" + VERSION_TOKEN + r"(?:[,\s]|$)"),
                       "installed; no pinned CLI minimum"))
    rows.append(assess_compose(
        probe(root, ["docker", "compose", "version", "--short"],
              r"^v?" + VERSION_TOKEN + r"\s*$")
    ))
    rows.append(assess("Git",
                       probe(root, ["git", "--version"],
                             r"^git version\s+(" + r"\d+(?:\.\d+){0,3}"
                             r"(?:\.windows\.\d+)?(?:[-+][0-9A-Za-z.+-]+)?"
                             r")(?:\s|$)"),
                       "installed; no pinned minimum"))
    if windows:
        rows.append(Row("POSIX lab", "WARN", "native Windows", "Unix lab runtime",
                        "full Attestation lab needs a compatible Unix environment"))
    else:
        rows.append(assess("Bash",
                           probe(root, ["bash", "--version"],
                                 r"^GNU bash, version\s+" + VERSION_TOKEN + r"(?:[(\s]|$)"),
                           "installed; lab launchers"))
    rows.append(Row("Docker daemon", "INFO", "not checked", "local engine for integration tests",
                    "no Docker context or server connection was initiated"))
    return rows


def summary(rows: list[Row]) -> str:
    if not rows or any(row.status == "FAIL" for row in rows):
        return "FAIL"
    if any(row.status == "WARN" for row in rows):
        return "WARN"
    return "PASS"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="Machine-readable report to stdout")
    parser.add_argument("--strict", action="store_true", help="Treat warnings as failures")
    options = parser.parse_args()
    rows = collect(ROOT)
    status = summary(rows)
    report = {
        "scope": "developer tool version preflight; not CI or production readiness",
        "platform": platform.system(),
        "status": status,
        "checks": [asdict(row) for row in rows],
    }
    if options.json:
        print(json.dumps(report, indent=2, ensure_ascii=True))
    else:
        print("SafeAI-Desk environment | " + platform.system())
        for row in rows:
            print(f"{row.status:4} | {row.tool}: {row.actual} | required: {row.required}")
            if row.detail:
                print("       " + row.detail)
        print(f"RESULT: {status} — tool/version preflight only; no build, CI or production claim")
    return int(status == "FAIL" or (options.strict and status == "WARN"))
