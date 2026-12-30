#!/usr/bin/env python3
"""OpenBao v1 keys and one-use credentials for the loopback message lab only."""
from __future__ import annotations

import argparse
import base64
from collections.abc import Iterator, Mapping
from contextlib import contextmanager, ExitStack
from getpass import getpass, GetPassWarning
import http.client
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import threading
from typing import TypedDict
import warnings

import lab

PINS = lab.STATE / 'message-transit-v1.json'
KEYS = ('lab-message-mfa', 'lab-message-permit')
SPKI = '302a300506032b6570032100'
TOKEN = re.compile(r'[A-Za-z0-9._-]{8,1024}')
READER = 'safeai-message-live-read-v1'
POLICIES = {key: 'safeai-' + key + '-live-v1' for key in KEYS}
SESSION = threading.Lock()
JsonObject = dict[str, object]


class Pins(TypedDict):
    cluster: str
    keys: dict[str, str]


_observer: tuple[str, Pins] | None = None


def _check(ok: bool) -> None:
    if not ok:
        raise ValueError('Message Transit configuration or response denied')


def _hint(message: str) -> None:
    # Only fixed local labels. Never forward provider messages, request bodies or exceptions.
    if sys.stderr.isatty():
        print(message, file=sys.stderr, flush=True)


@contextmanager
def _stage(message: str) -> Iterator[None]:
    try:
        yield
    except (Exception, KeyboardInterrupt):
        _hint(message)
        raise


def _object(value: object) -> JsonObject:
    if not isinstance(value, dict) or not all(isinstance(k, str) for k in value):
        raise ValueError('Expected Transit JSON object')
    return value


def _text(value: object) -> str:
    if not isinstance(value, str) or not value:
        raise ValueError('Expected Transit text field')
    return value


def _ttl(value: object) -> bool:
    if not isinstance(value, int) or type(value) is not int:
        return False
    return 0 < value <= 300


def _private(path: Path) -> bytes:
    info = path.parent.lstat()
    _check(info.st_uid == os.getuid() and stat.S_ISDIR(info.st_mode) and stat.S_IMODE(info.st_mode) == 0o700)
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        info = os.fstat(stream.fileno())
        _check(info.st_uid == os.getuid() and stat.S_ISREG(info.st_mode) and info.st_nlink == 1
               and stat.S_IMODE(info.st_mode) == 0o600 and 0 < info.st_size < 4096)
        return stream.read(4096)


def _docker(*args: str) -> str:
    return subprocess.check_output(['docker', *args], text=True, timeout=10,
                                   stderr=subprocess.DEVNULL).strip()


def _local() -> None:
    # Check the owner of the only accepted loopback listener before asking for credentials.
    env = lab.unique_pairs(line.split('=', 1) for line in _private(lab.ENV).decode('ascii').splitlines())
    _check(set(env) == {*lab.IMAGES, 'LAB_ADMIN_PASSWORD'})
    lab.local_docker()
    image = env['LAB_OPENBAO_IMAGE']
    _check(re.fullmatch(r'(?:docker\.io/)?openbao/openbao@sha256:[a-f0-9]{64}', image) is not None)
    cid = _docker('ps', '--no-trunc', '--quiet', '--filter', 'label=com.docker.compose.project=safeai-identity-lab',
                  '--filter', 'label=com.docker.compose.service=openbao')
    _check(re.fullmatch('[a-f0-9]{64}', cid) is not None)
    _check(_docker('inspect', '--format', '{{.Image}}', cid)
           == _docker('image', 'inspect', '--format', '{{.Id}}', image))
    _check(_docker('port', cid, '8200/tcp') == '127.0.0.1:18200')


def _api(path: str, token: str | None = None, body: Mapping[str, object] | None = None,
         expected: tuple[int, ...] = (200,)) -> JsonObject | None:
    # No proxy, redirects, cookies or global authorization handlers.
    conn = http.client.HTTPConnection('127.0.0.1', 18200, timeout=2)
    try:
        headers = {'Accept': 'application/json', 'Content-Type': 'application/json'}
        if token is not None:
            _check(TOKEN.fullmatch(token) is not None)
            headers['X-Vault-Token'] = token
        encoded = None if body is None else json.dumps(body).encode('ascii')
        conn.request('GET' if body is None else 'POST', '/v1/' + path, encoded, headers)
        with conn.getresponse() as result:
            if result.status in (401, 403):
                _hint('OPENBAO_ACCESS — сервис отказал в доступе. Проверьте токен и его права.')
            _check(result.status in expected)
            if result.status != 200:
                return None
            raw = result.read(131073)
            _check(len(raw) <= 131072)
            return _object(lab.json_read(raw))
    finally:
        conn.close()


def _required(path: str, token: str | None = None, body: Mapping[str, object] | None = None) -> JsonObject:
    """Only provisioning probes and acknowledgements may omit a JSON response."""
    return _object(_api(path, token, body))


def _cluster() -> str:
    status = _required('sys/health')
    _check(status['initialized'] is True and status['sealed'] is False and status['standby'] is False)
    cluster = _text(status['cluster_id'])
    _check(re.fullmatch(r'[0-9a-f-]{36}', cluster) is not None)
    return cluster


def _operator() -> str:
    _check(sys.stdin.isatty() and sys.stderr.isatty())
    with _stage('OPENBAO_INPUT — ввод токена прерван или формат не подходит.'), warnings.catch_warnings():
        warnings.simplefilter('error', GetPassWarning)
        token = getpass('OpenBao 127.0.0.1:18200 — токен оператора лаборатории '
                        'из записи «openbao-root» (ввод скрыт): ')
        _check(TOKEN.fullmatch(token) is not None)
        return token


def _rules() -> dict[str, str]:
    policies = {}
    read = []
    for key, name in POLICIES.items():
        policies[name] = ('path "transit/sign/' + key + '" {\n'
                          '  capabilities = ["update"]\n'
                          '  required_parameters = ["input", "key_version"]\n'
                          '  allowed_parameters = { "input" = [], "key_version" = ["1"] }\n'
                          '}\n')
        for path in ('transit/keys/' + key, 'sys/policies/acl/' + name):
            read.append('path "' + path + '" { capabilities = ["read"] }\n')
    policies[READER] = ''.join(read)
    return policies


def _key(data: JsonObject, name: str) -> str:
    versions = _object(data['keys'])
    _check(data['name'] == name and data['type'] == 'ed25519' and data['exportable'] is False
           and data['allow_plaintext_backup'] is False and data['derived'] is False
           and data['deletion_allowed'] is False and type(data['latest_version']) is int
           and data['latest_version'] == 1 and set(versions) == {'1'}
           and not data.get('auto_rotate_period') and not data.get('imported'))
    encoded = _text(_object(versions['1'])['public_key'])
    raw = base64.b64decode(encoded, validate=True)
    _check(len(raw) == 32 and lab.b64(raw) == encoded)
    return SPKI + raw.hex()


def _resource(path: str, token: str, create: Mapping[str, object] | None, expected: tuple[int, ...]) -> JsonObject:
    if create is None:
        return _object(_required(path, token)['data'])
    current = _api(path, token, expected=(200, 404))
    if current is None:
        _api(path, token, create, expected=expected)
        current = _required(path, token)
    return _object(current['data'])


def _snapshot(token: str, *, provision: bool = False, observer: bool = False) -> Pins:
    cluster = _cluster()
    keys: dict[str, str] = {}
    template = {'type': 'ed25519', 'exportable': False, 'allow_plaintext_backup': False, 'derived': False}
    for key in KEYS:
        path = 'transit/keys/' + key
        keys[key] = _key(_resource(path, token, template if provision else None, (200, 204)), key)
    _check(len(set(keys.values())) == 2)
    for name, rules in _rules().items():
        if observer and name == READER:
            continue
        path = 'sys/policies/acl/' + name
        data = _resource(path, token, {'policy': rules} if provision else None, (204,))
        _check(data['name'] == name and data['policy'] == rules)
    return {'cluster': cluster, 'keys': keys}


def _read_pins() -> Pins:
    raw = _object(lab.json_read(_private(PINS)))
    _check(set(raw) == {'cluster', 'keys'})
    keys = _object(raw['keys'])
    _check(set(keys) == set(KEYS))
    public = {key: _text(keys[key]) for key in KEYS}
    _check(len(set(public.values())) == 2 and
           all(re.fullmatch(SPKI + r'[0-9a-f]{64}', pin) is not None for pin in public.values()))
    return {'cluster': _text(raw['cluster']), 'keys': public}


def _local_pins() -> Pins:
    _local()
    pins = _read_pins()
    _check(_cluster() == pins['cluster'])
    return pins


def preflight() -> None:
    """Check local service ownership, the pin file and active cluster before asking for a token."""
    _local_pins()


def prepare() -> None:
    _local()
    if PINS.exists() or PINS.is_symlink():
        pinned = _read_pins()
        _check(_cluster() == pinned['cluster'] and _snapshot(_operator()) == pinned)
        return
    cluster = _cluster()
    operator = _operator()
    mounts = _object(_required('sys/mounts', operator)['data'])
    if 'transit/' not in mounts:
        _api('sys/mounts/transit', operator, {'type': 'transit'}, (204,))
    else:
        _check(_object(mounts['transit/'])['type'] == 'transit')
    pins = _snapshot(operator, provision=True)
    _check(cluster == pins['cluster'])
    fd = os.open(PINS, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, 'w', encoding='ascii') as out:
        json.dump(pins, out, sort_keys=True)
        out.write('\n')
        out.flush()
        os.fsync(out.fileno())


def _revoke(operator: str, token: str) -> None:
    # OpenBao treats a repeat revocation of a consumed token as idempotent.
    with _stage('OPENBAO_REVOKE — не подтверждён отзыв временного токена.'):
        _api('auth/token/revoke', operator, {'token': token}, (204,))


def _credential(stack: ExitStack, operator: str, policy: str) -> str:
    uses = 0 if policy == READER else 1
    response = _required('auth/token/create', operator, {
        'policies': [policy], 'no_default_policy': True, 'type': 'service',
        'renewable': False, 'ttl': '5m', 'explicit_max_ttl': '5m', 'num_uses': uses,
    })
    auth = _object(response['auth'])
    token = _text(auth['client_token'])
    _check(token != operator and TOKEN.fullmatch(token) is not None)
    stack.callback(_revoke, operator, token)
    _check(auth['policies'] == [policy] and auth['renewable'] is False
           and _ttl(auth['lease_duration']))
    info = _object(_required('auth/token/lookup', operator, {'token': token})['data'])
    _check(info['policies'] == [policy] and not info.get('identity_policies') and info['type'] == 'service'
           and info['renewable'] is False and type(info['num_uses']) is int and info['num_uses'] == uses
           and _ttl(info['ttl']))
    return token


def check_current() -> None:
    active = _observer
    if active is None:
        raise ValueError('Missing live Transit observer')
    reader, pins = active
    with _stage('OPENBAO_OBSERVER — не подтверждены текущие ключи и политики наблюдателем.'):
        _check(_read_pins() == pins == _snapshot(reader, observer=True) and active is _observer)


@contextmanager
def access() -> Iterator[tuple[str, str, str, str]]:
    """Only public pins and short-lived single-use signing tokens cross the JVM boundary."""
    global _observer
    _check(SESSION.acquire(blocking=False))
    try:
        with _stage('OPENBAO_LOCAL — проверьте контейнер, разблокировку и идентификатор кластера.'):
            pins = _local_pins()
        operator = _operator()
        with _stage('OPENBAO_PINS — не удалось сверить ключи и политики с закреплёнными значениями.'):
            _check(_snapshot(operator) == pins)
        with ExitStack() as cleanup:
            with _stage('OPENBAO_READER — не подтверждён выпуск токена наблюдателя.'):
                reader = _credential(cleanup, operator, READER)
            with _stage('OPENBAO_MFA — не подтверждён одноразовый токен подписи MFA.'):
                mfa = _credential(cleanup, operator, POLICIES[KEYS[0]])
            with _stage('OPENBAO_PERMIT — не подтверждён отдельный одноразовый токен подписи PERMIT.'):
                permit = _credential(cleanup, operator, POLICIES[KEYS[1]])
                _check(len({reader, mfa, permit}) == 3)
            _observer = reader, pins
            try:
                check_current()
                _hint('OpenBao — временные токены проверены. В Chrome сначала lab-owner, затем lab-approver.')
                yield pins['keys'][KEYS[0]], mfa, pins['keys'][KEYS[1]], permit
                check_current()
            finally:
                _observer = None
    finally:
        SESSION.release()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--prepare', action='store_true', required=True)
    parser.parse_args()
    try:
        prepare()
        print('MESSAGE TRANSIT PINS VERIFIED')
    except (Exception, KeyboardInterrupt):
        sys.exit('STOP — local message Transit setup denied. Details withheld.')
