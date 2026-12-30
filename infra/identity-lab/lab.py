#!/usr/bin/env python3
# SafeAI-Desk/infra/identity-lab/lab.py
"""Isolated local infrastructure and smoke probes. Never issues SafeAI evidence or permits."""
import argparse
import base64
import getpass
import hashlib
import http.server
import json
import os
from pathlib import Path
import re
import secrets
import socket
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from typing import Any

HERE = Path(__file__).resolve().parent
STATE = Path.home() / '.safeai-identity-lab'
ENV = STATE / 'compose.env'
ISSUER = 'http://localhost:18881/realms/safeai-erasure-lab'
OIDC = ISSUER + '/protocol/openid-connect'
CLIENT = 'safeai-erasure-lab'
REDIRECT = 'http://localhost:18882/callback'
BAO = 'http://127.0.0.1:18200/v1/'
KEYS = ('lab-identity', 'lab-decision', 'lab-manifest', 'lab-permit')
IMAGES = {'LAB_KEYCLOAK_IMAGE': 'quay.io/keycloak/keycloak:26.8.2',
          'LAB_OPENBAO_IMAGE': 'openbao/openbao:2.7.3'}
MAX_BODY = 1024 * 1024


def require(ok, message):
    if not ok:
        raise ValueError(message)


def run(args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def docker_text(args: list[str]) -> str:
    """Docker inspection output must be text; do not coerce bytes into commands."""
    output = subprocess.check_output(args, text=True)
    if not isinstance(output, str):
        raise ValueError('Docker inspection did not return text')
    return output


def local_docker():
    context = docker_text(['docker', 'context', 'show']).strip()
    endpoint = docker_text(['docker', 'context', 'inspect', context, '--format', '{{.Endpoints.docker.Host}}']).strip()
    require(endpoint.startswith('unix://') and (not os.environ.get('DOCKER_HOST') or os.environ['DOCKER_HOST'].startswith('unix://')), 'Only local Unix-socket Docker contexts are allowed')


def prepare():
    local_docker()
    require(not STATE.is_symlink(), 'Unsafe lab directory')
    STATE.mkdir(mode=0o700, exist_ok=True)
    require(stat.S_IMODE(STATE.stat().st_mode) == 0o700 and STATE.stat().st_uid == os.getuid(), 'Lab directory must be owned by you and mode 0700')
    require(not ENV.exists() and not ENV.is_symlink(), 'Lab already prepared; do not overwrite its image lock or password')
    result = {}
    for var, image in IMAGES.items():
        run(['docker', 'pull', image])
        raw = docker_text(['docker', 'image', 'inspect', '--format', '{{json .RepoDigests}}', image])
        repo = image.rsplit(':', 1)[0]
        matches = [x for x in json.loads(raw) if x.startswith(repo + '@') or x.startswith('docker.io/' + repo + '@')]
        require(len(matches) == 1 and re.fullmatch(r'[^@]+@sha256:[0-9a-f]{64}', matches[0]), 'Cannot pin downloaded image')
        result[var] = matches[0]
    result['LAB_ADMIN_PASSWORD'] = secrets.token_urlsafe(32)
    fd = os.open(ENV, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as out:
        for k, v in result.items():
            out.write(f'{k}={v}\n')
    print('LAB PREPARED: local digest pins and random admin password stored outside Git')
    for k in IMAGES:
        print(k + '=' + result[k])


def compose(args):
    local_docker()
    require(ENV.is_file() and not ENV.is_symlink() and stat.S_IMODE(ENV.stat().st_mode) == 0o600 and ENV.stat().st_uid == os.getuid(), 'Run prepare first; private env must be mode 0600')
    entries = dict(line.split('=', 1) for line in ENV.read_text().splitlines())
    require(set(entries) == {*IMAGES, 'LAB_ADMIN_PASSWORD'}, 'Unexpected lab env entry')
    for var, image in IMAGES.items():
        repo = image.rsplit(':', 1)[0]

        escaped_repo = re.escape(repo)
        if not isinstance(escaped_repo, str):
            raise ValueError('Unexpected repository pattern type')

        pattern = rf'(?:docker\.io/)?{escaped_repo}@sha256:[0-9a-f]{{64}}'
        require(
            re.fullmatch(pattern, entries[var]),
            'Unexpected image pin',
        )
    require(re.fullmatch(r'[A-Za-z0-9_-]{40,64}', entries['LAB_ADMIN_PASSWORD']), 'Invalid lab admin password')
    env = {k: v for k, v in os.environ.items() if k not in {*IMAGES, 'LAB_ADMIN_PASSWORD'} and not k.startswith('COMPOSE_')}
    run(['docker', 'compose', '--project-name', 'safeai-identity-lab', '--env-file', str(ENV), '-f', str(HERE / 'compose.yml'), *args], env=env)


def unique_pairs(pairs):
    result = {}
    for k, v in pairs:
        require(k not in result, 'Duplicate JSON field')
        result[k] = v
    return result


def json_read(raw):
    return json.loads(raw, object_pairs_hook=unique_pairs, parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Invalid JSON constant')))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def request(url: str, data: dict[str, Any] | None = None, token: str | None = None,
            form: bool = False, method: str | None = None,
            expected: int | tuple[int, ...] = 200) -> dict[str, Any]:
    headers = {'Accept': 'application/json'}
    if token:
        headers['X-Vault-Token'] = token
    body = None
    if data is not None:
        headers['Content-Type'] = 'application/x-www-form-urlencoded' if form else 'application/json'
        body = (urllib.parse.urlencode(data) if form else json.dumps(data)).encode()
    statuses: tuple[int, ...] = (expected,) if isinstance(expected, int) else expected
    try:
        with OPENER.open(urllib.request.Request(url, body, headers, method=method), timeout=8) as response:
            require(response.status in statuses, 'Unexpected HTTP status: ' + str(response.status))
            raw = response.read(MAX_BODY + 1)
            require(len(raw) <= MAX_BODY, 'Response too large')
            value = json_read(raw) if raw else {}
            if not isinstance(value, dict):
                raise ValueError('Unexpected JSON response shape')
            return value
    except urllib.error.HTTPError as http_error:
        if http_error.code in statuses:
            return {}
        raise ValueError('Unexpected HTTP status: ' + str(http_error.code)) from None


def b64(data):
    return base64.b64encode(data).decode('ascii')


def b64url(data):
    return base64.urlsafe_b64encode(data).decode('ascii').rstrip('=')


def decode_url(s: object) -> bytes:
    if not isinstance(s, str) or not re.fullmatch(r'[A-Za-z0-9_-]+', s):
        raise ValueError('Malformed base64url')
    raw = base64.urlsafe_b64decode(s + '=' * (-len(s) % 4))
    require(b64url(raw) == s, 'Noncanonical base64url')
    return raw


def verify_signature(mode, key_parts, message, signature):
    command = ['java', str(HERE / 'LabSignature.java')]
    lines = [mode, *(b64(k) for k in key_parts), b64(message), b64(signature)]
    result = subprocess.run(command, input='\n'.join(lines) + '\n', text=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=20)
    return result.returncode == 0


def validate_id_token(token, jwks, nonce, started, now):
    require(isinstance(token, str) and len(token) < 32768, 'Invalid ID token size')
    parts = token.split('.')
    require(len(parts) == 3, 'Invalid JWT format')
    header, claims = (json_read(decode_url(x)) for x in parts[:2])
    require(isinstance(header, dict) and isinstance(claims, dict), 'Invalid JWT JSON')
    require(header.get('alg') == 'RS256' and isinstance(header.get('kid'), str) and header['kid'], 'Unexpected JWT algorithm/key')
    require(not set(header) & {'jku', 'jwk', 'x5u', 'crit', 'b64'}, 'Untrusted JWT header parameter')
    keys = [k for k in jwks['keys'] if k.get('kid') == header['kid']]
    require(len(keys) == 1, 'Unknown or ambiguous JWKS key')
    key = keys[0]
    require(key.get('kty') == 'RSA' and key.get('alg', 'RS256') == 'RS256' and key.get('use', 'sig') == 'sig', 'Unexpected JWKS key')
    require(verify_signature('RS256', [decode_url(key['n']), decode_url(key['e'])], '.'.join(parts[:2]).encode(), decode_url(parts[2])), 'ID token signature invalid')
    aud = claims.get('aud')
    require(aud == CLIENT or aud == [CLIENT], 'ID token audience mismatch')
    require(claims.get('azp', CLIENT) == CLIENT and claims.get('iss') == ISSUER, 'ID token issuer/authorized party mismatch')
    require(claims.get('nonce') == nonce and claims.get('acr') == '2', 'Nonce or ACR mismatch')
    require(isinstance(claims.get('sub'), str) and bool(claims['sub']), 'Missing subject')
    require(all(type(claims.get(k)) is int for k in ('iat', 'exp', 'auth_time')), 'Missing numeric time claim')
    require(started <= claims['auth_time'] <= claims['iat'] <= now + 2, 'Authentication is not fresh')
    require(claims['iat'] <= now + 2 and now < claims['exp'] <= claims['iat'] + 300 and now - claims['auth_time'] <= 120, 'ID token is expired or outside lab window')
    if 'nbf' in claims:
        require(type(claims['nbf']) is int and claims['nbf'] <= now, 'ID token not yet valid')
    return claims['sub']


def oidc():
    discovery = request(ISSUER + '/.well-known/openid-configuration')
    require(discovery.get('issuer') == ISSUER and discovery.get('authorization_endpoint') == OIDC + '/auth' and discovery.get('token_endpoint') == OIDC + '/token' and discovery.get('jwks_uri') == OIDC + '/certs', 'Discovery endpoint mismatch')
    state, nonce, verifier = (secrets.token_urlsafe(32) for _ in range(3))
    code: list[str | None] = []

    class Callback(http.server.BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(3)
            super().setup()
        def log_message(self, *args):
            pass
        # HTTPServer dispatches to this exact standard-library method name.
        # noinspection PyPep8Naming
        def do_GET(self):
            parsed = urllib.parse.urlsplit(self.path)
            query = urllib.parse.parse_qs(parsed.query, max_num_fields=12)
            valid = (self.headers.get('Host') == 'localhost:18882' and parsed.path == '/callback'
                     and query.get('state') == [state] and len(query.get('code', [])) == 1
                     and not query.get('error') and query.get('iss') == [ISSUER] and not code)
            if valid:
                code.append(query['code'][0])
            elif not code and query.get('state') == [state] and query.get('error'):
                code.append(None)
            self.send_response(200 if valid else 400)
            self.send_header('Content-Type', 'text/plain; charset=utf-8')
            self.send_header('Cache-Control', 'no-store')
            self.send_header('Referrer-Policy', 'no-referrer')
            self.end_headers()
            self.wfile.write(b'Callback received. Return to terminal.' if valid else b'Authentication denied.')
    # An explicitly typed factory avoids the IDE's class-as-callable mismatch.
    def callback_handler(connection: socket.socket, client_address: tuple[str, int],
                         http_server: http.server.HTTPServer) -> http.server.BaseHTTPRequestHandler:
        return Callback(connection, client_address, http_server)

    with http.server.HTTPServer(('127.0.0.1', 18882), callback_handler) as server:
        server.timeout = 1
        started = int(time.time())
        deadline = time.monotonic() + 120
        url = OIDC + '/auth?' + urllib.parse.urlencode(dict(client_id=CLIENT, redirect_uri=REDIRECT, response_type='code', scope='openid', state=state, nonce=nonce, code_challenge=b64url(hashlib.sha256(verifier.encode()).digest()), code_challenge_method='S256', prompt='login', max_age='0', claims=json.dumps({'id_token': {'acr': {'essential': True, 'values': ['2']}}})))
        print('Complete password + WebAuthn in the browser within 120 seconds. Do not share the URL or token.')
        require(webbrowser.open(url), 'Could not open local browser')
        while not code and time.monotonic() < deadline:
            server.handle_request()
        authorization_code = code[0] if code else None
        if not authorization_code or time.monotonic() >= deadline:
            raise ValueError('Authentication denied or timed out')
    response = request(OIDC + '/token', dict(grant_type='authorization_code', client_id=CLIENT, code=authorization_code, redirect_uri=REDIRECT, code_verifier=verifier), form=True)
    subject = validate_id_token(response['id_token'], request(OIDC + '/certs'), nonce, started, int(time.time()))
    print('OIDC PROBE PASS: verified RS256, issuer, audience, nonce, ACR=2, fresh auth_time, PKCE exchange')
    print('Lab subject (not a SafeAI binding): ' + subject)
    print('No evidence or permit issued. Review actual WebAuthn prompt and enrollment separately.')


def kms():
    root = getpass.getpass('OpenBao lab root token (not stored): ')
    require(bool(root), 'Root token required')
    mounts = request(BAO + 'sys/mounts', token=root)
    mounts = mounts.get('data', mounts)
    if 'transit/' not in mounts:
        request(BAO + 'sys/mounts/transit', {'type': 'transit'}, root, expected=204)
    else:
        require(mounts['transit/']['type'] == 'transit', 'Unexpected transit mount')
    public = {}
    for name in KEYS:
        request(BAO + 'transit/keys/' + name, {'type': 'ed25519', 'exportable': False, 'allow_plaintext_backup': False, 'derived': False}, root, expected=(200, 204))
        key = request(BAO + 'transit/keys/' + name, token=root)['data']
        require(key['type'] == 'ed25519' and key['exportable'] is False and key['allow_plaintext_backup'] is False and key['derived'] is False and key['deletion_allowed'] is False and key['latest_version'] == 1, 'Unexpected key configuration; no automatic rotation')
        raw = base64.b64decode(key['keys']['1']['public_key'], validate=True)
        require(len(raw) == 32, 'Unexpected Transit Ed25519 public key')
        public[name] = raw
    require(len(set(public.values())) == len(KEYS), 'Signing keys must be distinct')
    for name in KEYS[:2]:
        policy = 'safeai-' + name + '-sign'
        request(BAO + 'sys/policies/acl/' + policy, {'policy': 'path "transit/sign/' + name + '" { capabilities = ["update"] }\npath "auth/token/revoke-self" { capabilities = ["update"] }'}, root, expected=204)
        token = request(BAO + 'auth/token/create', {'policies': [policy], 'no_default_policy': True, 'ttl': '5m', 'explicit_max_ttl': '5m'}, root)['auth']['client_token']
        try:
            message = b'SAFEAI_LAB_ONLY_V1\x00' + secrets.token_bytes(32)
            data = {'input': b64(message), 'key_version': 1, 'prehashed': False}
            result = request(BAO + 'transit/sign/' + name, data, token)['data']['signature']
            require(result.startswith('vault:v1:'), 'Unexpected signature key version')
            signature = base64.b64decode(result.removeprefix('vault:v1:'), validate=True)
            require(len(signature) == 64 and verify_signature('Ed25519', [public[name]], message, signature), 'Transit signature invalid')
            require(not verify_signature('Ed25519', [public[name]], message + b'changed', signature), 'Tampered message accepted')
            for other in KEYS:
                if other != name:
                    request(BAO + 'transit/sign/' + other, data, token, expected=403)
            request(BAO + 'transit/keys/' + name, token=token, expected=403)
            request(BAO + 'transit/export/signing-key/' + name, token=token, expected=403)
            request(BAO + 'transit/keys/' + name + '/rotate', {}, token, expected=403)
            print(name + ': Ed25519 PASS; cross-purpose signing, key read, export, rotation DENIED')
        finally:
            request(BAO + 'auth/token/revoke-self', {}, token, expected=204)
    print('KMS PROBE PASS: four distinct non-exportable keys, two scoped ephemeral signers, no permit signer token')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['prepare', 'up', 'ps', 'stop', 'init-kms', 'unseal-kms', 'oidc-probe', 'kms-probe'])
    action = parser.parse_args().action
    if action == 'prepare': prepare()
    elif action == 'up':
        compose(['config', '--quiet'])
        compose(['up', '-d', '--pull', 'never'])
    elif action in ('ps', 'stop'): compose([action])
    elif action == 'init-kms': compose(['exec', 'openbao', 'bao', 'operator', 'init', '-key-shares=3', '-key-threshold=2'])
    elif action == 'unseal-kms': compose(['exec', 'openbao', 'bao', 'operator', 'unseal'])
    elif action == 'oidc-probe': oidc()
    elif action == 'kms-probe': kms()


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, KeyError, TypeError, subprocess.SubprocessError) as error:
        # Do not print raw response, token, command output, or callback URL.
        print('LAB FAILED: ' + (str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else type(error).__name__), file=sys.stderr)
        sys.exit(1)
