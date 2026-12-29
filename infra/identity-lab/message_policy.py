#!/usr/bin/env python3
"""Read the current, local-only Keycloak R3b configuration and its reviewed public pins."""
from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
from typing import Iterable, Protocol, Sequence, TypedDict
import re
import stat
import subprocess
import sys
import time
from urllib.parse import urlencode
from uuid import UUID

Fields = dict[str, object]


class AdminAPI(Protocol):
    def __call__(self, path: str, data: Fields | None = None) -> object: ...


class Profile(TypedDict):
    version: int
    realm: Fields
    realm_id: str
    not_before: int
    client: Fields
    client_id: str
    client_not_before: int
    attributes: Fields
    flow: list[Fields]
    mappers: dict[str, list[Fields]]
    kid: str


STATE = Path.home() / ".safeai-identity-lab"
PINS = STATE / "message-oidc-v1.json"
REALM = "safeai-erasure-lab"
ADMIN = "/admin/realms/" + REALM
FLOW = "/authentication/flows/lab-browser/executions"
AMR: Fields = {
    "name": "message-amr", "protocol": "openid-connect", "protocolMapper": "oidc-amr-mapper",
    "config": {"id.token.claim": "true"},
}
# Position is part of the contract. The last execution is a completion marker
# after the two REQUIRED real methods. It is not itself an authentication factor.
MARKER = "allow-access-authenticator"
METHODS = {2: "pwd", 5: "webauthn", 6: "mfa"}
LOA = "conditional-level-of-authentication"
EXECUTIONS = (
    (0, "lab-level-1", "CONDITIONAL", 10), (1, LOA, "REQUIRED", 10),
    (1, "auth-username-password-form", "REQUIRED", 20),
    (0, "lab-level-2", "CONDITIONAL", 20), (1, LOA, "REQUIRED", 10),
    (1, "webauthn-authenticator", "REQUIRED", 20), (1, MARKER, "REQUIRED", 30),
)
SCOPES = {"basic", "acr", "email", "profile", "roles", "web-origins"}
REALM_SETTINGS: Fields = {
    "realm": REALM, "enabled": True, "browserFlow": "lab-browser",
    "defaultSignatureAlgorithm": "RS256", "accessTokenLifespan": 120,
    "registrationAllowed": False, "resetPasswordAllowed": False, "bruteForceProtected": True,
    "webAuthnPolicyUserVerificationRequirement": "required", "webAuthnPolicyRpId": "localhost",
    "webAuthnPolicyExtraOrigins": [], "webAuthnPolicySignatureAlgorithms": ["ES256", "RS256"],
}
CLIENT_SETTINGS: Fields = {
    "clientId": REALM, "protocol": "openid-connect", "enabled": True, "publicClient": True,
    "standardFlowEnabled": True, "implicitFlowEnabled": False, "directAccessGrantsEnabled": False,
    "serviceAccountsEnabled": False, "bearerOnly": False, "authenticationFlowBindingOverrides": {},
    "redirectUris": ["http://localhost:18882/callback"], "webOrigins": [],
}


def require(ok: bool, stage: str) -> None:
    if not ok:
        raise ValueError("Keycloak lab refused: " + stage)


def fields(value: object) -> Fields:
    if not isinstance(value, dict) or not all(isinstance(k, str) for k in value):
        raise ValueError("Expected a Keycloak object")
    return value


def rows(value: object) -> list[Fields]:
    if not isinstance(value, list):
        raise ValueError("Expected a Keycloak array")
    return [fields(item) for item in value]


def text(value: object) -> str:
    if not isinstance(value, str):
        raise ValueError("Expected a Keycloak string")
    return value


def integer(value: object) -> int:
    # Narrow the input for type checkers, then exclude bool and all other int subclasses.
    if not isinstance(value, int) or type(value) is not int:
        raise ValueError("Expected a Keycloak integer")
    return value


def unique(pairs: Iterable[Sequence[object]]) -> Fields:
    result: Fields = {}
    for raw, value in pairs:
        key = text(raw)
        require(key not in result, "duplicate JSON field")
        result[key] = value
    return result


def canonical(obj: object) -> bytes:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii")


def identifier(value: object) -> str:
    raw = text(value)
    parsed = UUID(raw)
    require(parsed.int != 0 and str(parsed) == raw, "noncanonical ID")
    return raw


def private(path: Path) -> bytes:
    info = STATE.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid()
            and stat.S_IMODE(info.st_mode) == 0o700, "private state directory")
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
        info = os.fstat(stream.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600 and 0 < info.st_size < 4096, "private state file")
        return stream.read(4096)


def local_password() -> str:
    # Validate the expected compose deployment before sending a disposable admin credential.
    env = unique(line.split("=", 1) for line in private(STATE / "compose.env").decode("ascii").splitlines())
    password = text(env["LAB_ADMIN_PASSWORD"])
    image = text(env["LAB_KEYCLOAK_IMAGE"])
    require(set(env) == {"LAB_ADMIN_PASSWORD", "LAB_KEYCLOAK_IMAGE", "LAB_OPENBAO_IMAGE"}
            and re.fullmatch(r"[a-zA-Z0-9_-]{43}", password) is not None
            and re.fullmatch(r"quay.io/keycloak/keycloak@sha256:[0-9a-f]{64}", image) is not None, "compose pins")

    def docker(*args: str) -> str:
        return subprocess.check_output(["docker", *args], text=True, timeout=4, stderr=subprocess.DEVNULL).strip()

    host = os.getenv("DOCKER_HOST", "")
    require((not host or host.startswith("unix://")) and
            docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}").startswith("unix://"),
            "local Docker required")
    cid = docker("ps", "--no-trunc", "--filter", "label=com.docker.compose.project=safeai-identity-lab",
                 "--filter", "label=com.docker.compose.service=keycloak", "--format", "{{.ID}}")
    require(re.fullmatch(r"[0-9a-f]{64}", cid) is not None, "one local Keycloak service")
    running, ports = docker("inspect", "--format", "{{.Image}} {{json .NetworkSettings.Ports}}", cid).split(" ", 1)
    require(running == docker("image", "inspect", "--format", "{{.Id}}", image)
            and fields(json.loads(ports)).get("8080/tcp") == [{"HostIp": "127.0.0.1", "HostPort": "18881"}],
            "pinned loopback service")
    return password


class Admin:
    """Fixed loopback transport. No proxies, redirects, cookies or HTTP retries."""

    def __init__(self) -> None:
        self.conn = http.client.HTTPConnection("127.0.0.1", 18881, timeout=1.5)
        self.token = ""
        self.refresh = 0.0

    def request(self, path: str, body: bytes | None = None, *, login: bool = False) -> object:
        headers = {"Accept": "application/json"}
        if login:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        else:
            headers.update({"Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        self.conn.request("GET" if body is None else "POST", path, body=body, headers=headers)
        with self.conn.getresponse() as response:
            require(response.status == (200 if login or body is None else 201), "admin API status")
            payload = response.read(1_048_577)
            require(len(payload) <= 1_048_576, "oversized response")
            return json.loads(payload, object_pairs_hook=unique) if payload else None

    def __call__(self, path: str, data: Fields | None = None) -> object:
        now = time.monotonic()
        if now >= self.refresh:
            self.conn.close()
            form = urlencode(dict(client_id="admin-cli", username="lab-admin", grant_type="password",
                                  password=local_password())).encode("ascii")
            auth = fields(self.request("/realms/master/protocol/openid-connect/token", form, login=True))
            lifetime = integer(auth["expires_in"])
            token = text(auth["access_token"])
            require(lifetime > 5 and re.fullmatch(r"[A-Za-z0-9._-]{32,8192}", token) is not None,
                    "lab admin login")
            self.token = token
            self.refresh = now + min(45, lifetime - 5)
        return self.request(ADMIN + path, canonical(data) if data is not None else None)


def settings(actual: Fields, expected: Fields) -> None:
    require(canonical({key: actual[key] for key in expected}) == canonical(expected), "realm or client settings")


def method_config(name: str) -> Fields:
    return {"alias": "message-" + name,
            "config": {"default.reference.value": name, "default.reference.maxAge": "120"}}


def execution_profile(read: AdminAPI, preparing: bool = False) -> list[Fields]:
    executions = rows(read(FLOW))
    require(len(executions) == 7 or (preparing and len(executions) == 6), "unexpected login flow")
    profile: list[Fields] = []
    for index, row in enumerate(executions):
        level, provider, requirement, priority = EXECUTIONS[index]
        require(integer(row["level"]) == level and integer(row["priority"]) == priority and
                row["requirement"] == requirement and row.get("authenticationFlow", False) is (level == 0) and
                row["providerId" if level else "displayName"] == provider, "login order or method")
        item: Fields = {"id": identifier(row["id"]), "provider": provider, "requirement": requirement}
        if level == 0:
            item["flowId"] = identifier(row["flowId"])
            require(not row.get("authenticationConfig"), "unexpected flow config")
        elif preparing and index in METHODS and "authenticationConfig" not in row:
            pass  # Only an absent reference on the reviewed factor may be added.
        else:
            config_id = identifier(row["authenticationConfig"])
            config = fields(read("/authentication/config/" + config_id))
            if index in METHODS:
                expected = method_config(METHODS[index])
            else:
                level_id = "1" if index == 1 else "2"
                expected = {"alias": "lab-loa" + level_id,
                            "config": {"loa-condition-level": level_id, "loa-max-age": "0"}}
            require(config == {"id": config_id, **expected}, "AMR or ACR settings")
            item["config"] = config
        profile.append(item)
    return profile


def mappers(read: AdminAPI, client: Fields, preparing: bool = False) -> dict[str, list[Fields]]:
    scopes = client["defaultClientScopes"]
    require(isinstance(scopes, list) and len(scopes) == len(SCOPES) and set(scopes) == SCOPES,
            "OIDC default scopes")
    scoped = [s for s in rows(read("/client-scopes")) if text(s["name"]) in SCOPES]
    require(len(scoped) == len(SCOPES) and {s["name"] for s in scoped} == SCOPES, "effective scopes")
    result: dict[str, list[Fields]] = {}
    for scope in scoped:
        entries = rows(scope["protocolMappers"])
        for mapper in entries:
            kind = text(mapper["protocolMapper"])
            cfg = fields(mapper["config"])
            claim = text(cfg.get("claim.name", "")).split(".")[0]
            require(mapper["protocol"] == "openid-connect", "non-OIDC mapper")
            if scope["name"] == "acr":
                require(len(entries) == 1 and kind == "oidc-acr-mapper" and cfg["id.token.claim"] == "true",
                        "acr mapping")
            elif scope["name"] == "basic":
                require(len(entries) == 2 and (kind == "oidc-sub-mapper" or
                        (kind == "oidc-usersessionmodel-note-mapper" and cfg.get("user.session.note") == "AUTH_TIME"
                         and cfg.get("claim.name") == "auth_time" and cfg.get("id.token.claim") == "true")),
                        "basic claims")
            else:
                require(kind in {"oidc-full-name-mapper", "oidc-usermodel-attribute-mapper",
                                 "oidc-usermodel-property-mapper", "oidc-allowed-origins-mapper",
                                 "oidc-usermodel-client-role-mapper", "oidc-usermodel-realm-role-mapper",
                                 "oidc-audience-resolve-mapper"}
                        and claim not in {"amr", "acr", "iss", "exp", "iat", "sub", "aud", "nonce", "auth_time"},
                        "unexpected claim source")
        result[text(scope["name"])] = sorted(entries, key=canonical)
    require(len(result["acr"]) == 1 and {e["protocolMapper"] for e in result["basic"]} ==
            {"oidc-sub-mapper", "oidc-usersessionmodel-note-mapper"}, "basic scopes")
    direct = rows(client.get("protocolMappers", []))
    if direct or not preparing:
        require(len(direct) == 1, "one direct mapper required")
        settings(direct[0], AMR)
    result["direct"] = direct
    return result


def key_pin(keys: Fields) -> tuple[str, str]:
    kid = text(fields(keys["active"])["RS256"])
    require(re.fullmatch(r"[A-Za-z0-9_-]{1,128}", kid) is not None, "invalid kid")
    key, = [k for k in rows(keys["keys"]) if k["kid"] == kid]
    settings(key, {"algorithm": "RS256", "type": "RSA", "status": "ACTIVE", "use": "SIG"})
    require(integer(key["validTo"]) > time.time() * 1000, "expired key")
    # Keycloak Admin /keys returns the DER SubjectPublicKeyInfo, not a certificate.
    # StepUpOidc independently verifies the signature and checks the actual key used.
    spki = base64.b64decode(text(key["publicKey"]), validate=True)
    require(290 <= len(spki) <= 1200 and spki.startswith(b"\x30\x82"), "unexpected SPKI")
    return kid, hashlib.sha256(spki).hexdigest()


def read_policy(read: AdminAPI, *, preparing: bool = False) -> tuple[Profile, str]:
    realm = fields(read(""))
    settings(realm, REALM_SETTINGS)
    client, = rows(read("/clients?clientId=" + REALM))
    settings(client, CLIENT_SETTINGS)
    attrs = fields(client["attributes"])
    settings(attrs, {"pkce.code.challenge.method": "S256", "id.token.signed.response.alg": "RS256"})
    require(not any("acr" in k.lower() for k in (*fields(realm["attributes"]), *attrs)),
            "unexpected ACR override")
    mappings = mappers(read, client, preparing)
    flow = execution_profile(read, preparing)
    kid, spki = key_pin(fields(read("/keys")))
    measured: Profile = {
        "version": 1, "realm": {k: realm[k] for k in REALM_SETTINGS},
        "realm_id": text(realm["id"]), "not_before": integer(realm["notBefore"]),
        "client": {k: client[k] for k in CLIENT_SETTINGS}, "client_id": identifier(client["id"]),
        "client_not_before": integer(client["notBefore"]), "attributes": attrs,
        "flow": flow, "mappers": mappings, "kid": kid,
    }
    return measured, spki


def measure(read: AdminAPI) -> dict[str, str]:
    profile, spki = read_policy(read)
    return {"realm": hashlib.sha256(canonical(profile)).hexdigest(), "spki": spki}


def prepare(read: AdminAPI, pins: Path) -> None:
    # Existing pins are immutable. Re-running cannot silently re-approve changed settings.
    if pins.exists() or pins.is_symlink():
        verify(read, pins)
        return
    policy, _ = read_policy(read, preparing=True)
    flow = policy["flow"]
    if len(flow) == 6:
        read("/authentication/executions", {"parentFlow": flow[3]["flowId"], "authenticator": MARKER,
                                            "authenticatorFlow": False, "priority": 30, "requirement": "REQUIRED"})
        flow = execution_profile(read, preparing=True)
    for position, name in METHODS.items():
        if "config" not in flow[position]:
            read("/authentication/executions/" + identifier(flow[position]["id"]) + "/config", method_config(name))
    if not policy["mappers"]["direct"]:
        read("/clients/" + policy["client_id"] + "/protocol-mappers/models", AMR)
    value = measure(read)
    require(measure(read) == value, "unstable enrollment")
    with os.fdopen(os.open(pins, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600), "wb") as stream:
        stream.write(canonical(value) + b"\n")
        stream.flush()
        os.fsync(stream.fileno())


def actor(read: AdminAPI, subject: object, name: str) -> tuple[str, int, list[tuple[str, str, int]]]:
    user_id = identifier(subject)
    path = "/users/" + user_id
    user = fields(read(path))
    settings(user, {"id": user_id, "enabled": True, "username": name, "requiredActions": []})
    require(not user.get("federationLink") and not user.get("serviceAccountClientId"), "non-local account")
    credentials = rows(read(path + "/credentials"))
    require(len(credentials) == 2 and {c["type"] for c in credentials} == {"webauthn", "password"},
            "enroll one password and one WebAuthn credential for each lab account")
    # Counter changes on a normal WebAuthn login. Pin immutable enrollment metadata only.
    enrollment = sorted((text(c["type"]), identifier(c["id"]), integer(c["createdDate"])) for c in credentials)
    require(all(t > 0 for _, _, t in enrollment), "credential metadata")
    return user_id, integer(user["notBefore"]), enrollment


def verify(read: AdminAPI, pins: Path, owner: str | None = None, approver: str | None = None) -> tuple[str, str]:
    expected = private(pins)
    current = measure(read)
    require(canonical(current) + b"\n" == expected, "realm or signing key changed")
    digest = current["realm"]
    if owner is not None or approver is not None:
        require(identifier(owner) != identifier(approver), "distinct subjects required")
        records = [actor(read, owner, "lab-owner"), actor(read, approver, "lab-approver")]
        require(len({c[1] for _, _, entries in records for c in entries}) == 4, "duplicate credentials")
        digest = hashlib.sha256(canonical([digest, records])).hexdigest()
    require(private(pins) == expected, "pins changed during read")
    return digest, current["spki"]


_admin = Admin()


def prepare_local() -> None:
    prepare(_admin, PINS)


def participants() -> tuple[str, str]:
    def lookup(name: str) -> str:
        matches = rows(_admin("/users?exact=true&username=" + name))
        require(len(matches) == 1 and matches[0]["username"] == name, "exact lab account required")
        return identifier(matches[0]["id"])

    owner = lookup("lab-owner")
    approver = lookup("lab-approver")
    require(owner != approver, "distinct subjects required")
    return owner, approver


def observe(owner: str | None = None, approver: str | None = None) -> tuple[str, str]:
    """Always re-read policy, signatures' public pin and both enrollments. Single-threaded lab."""
    try:
        return verify(_admin, PINS, owner, approver)
    except Exception:
        _admin.conn.close()
        raise ValueError("Current message authentication policy unavailable") from None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prepare-amr", action="store_true", help="Configure and pin the local lab realm only")
    args = parser.parse_args()
    if args.prepare_amr:
        prepare_local()
    observe()
    print("PASS: reviewed local Keycloak flow, signed AMR mapper, PKCE and active SPKI pin")


if __name__ == "__main__":
    try:
        main()
    except (Exception, KeyboardInterrupt):
        sys.exit("STOP: Keycloak profile unavailable or different. Review message-policy.md.")
