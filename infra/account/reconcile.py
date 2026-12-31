# SafeAI-Desk/infra/account/reconcile.py
"""Сверка R6 после логического восстановления на новом выключенном стенде."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from uuid import UUID

TABLES = ('identity_map','plan','consent','receipt','logout_job','logout_ack','seal_v118','seal')
LOCKS = ','.join('account_guard.'+name for name in TABLES+('activation',))
LEDGER = " UNION ALL ".join(
    f"SELECT '{name}' AS kind,to_jsonb(x)::text AS row FROM account_guard.{name} x" for name in TABLES)
DIGEST = f"""(SELECT encode(sha256(convert_to(coalesce(jsonb_agg(jsonb_build_array(kind,row)
 ORDER BY kind COLLATE "C",row COLLATE "C")::text,'[]'),'UTF8')),'hex') FROM ({LEDGER}) items)"""
TARGET = """concat_ws('|',(SELECT system_identifier FROM pg_control_system()),
 (SELECT oid FROM pg_database WHERE datname=current_database()),extract(epoch FROM pg_postmaster_start_time()))"""
CLOSED = """current_database()='safeai_r6_disposable' AND NOT pg_is_in_recovery()
 AND account_guard.catalog_ok() AND NOT EXISTS(SELECT FROM account_guard.activation)
 AND (SELECT count(*) FROM pg_roles WHERE rolname IN
 ('safeai_account_api','safeai_account_worker','safeai_account_verifier','safeai_account_dispatch') AND NOT rolcanlogin)=4
 AND NOT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND backend_type='client backend')
 AND EXISTS(SELECT FROM account_guard.receipt)
 AND NOT EXISTS(SELECT FROM account_guard.plan p WHERE NOT EXISTS(SELECT FROM account_guard.receipt r WHERE r.plan_id=p.id)
                OR NOT EXISTS(SELECT FROM account_guard.logout_ack a WHERE a.plan_id=p.id))"""


def require(ok, label):
    if not ok:
        raise ValueError(label)


def sql(query):
    return subprocess.run(['psql','-XqAtw','-v','ON_ERROR_STOP=1','-d','safeai_r6_disposable'],
                          input="SET TIME ZONE 'UTC'; SET search_path=pg_catalog,pg_temp; SET lock_timeout='3s';\n"+query,
                          check=True, text=True, timeout=60, capture_output=True).stdout.strip()


def verify(pin, data, signature):
    key = base64.b64decode(pin, validate=True)
    require(len(key)==44 and key[:12].hex()=='302a300506032b6570032100' and len(signature)==64,'Ed25519')
    with tempfile.TemporaryDirectory() as tmp:
        path=Path(tmp)
        for name,value in [('key',key),('body',data),('sig',signature)]:
            (path/name).write_bytes(value)
        subprocess.run(['openssl','pkeyutl','-verify','-pubin','-inkey','key','-keyform','DER',
                        '-rawin','-in','body','-sigfile','sig'],cwd=tmp,check=True,timeout=10,capture_output=True)


def unique(pairs):
    require(len(pairs)==len(dict(pairs)),'duplicate field')
    return dict(pairs)


def validate(raw, signatures, pins, now):
    require(len(raw)<=4_000_000 and len({base64.b64decode(pin,validate=True) for pin in pins})==len(pins)==len(signatures)==2,'independent approvals')
    for pin,sig in zip(pins,signatures):
        verify(pin,raw,sig)
    data=json.loads(raw,object_pairs_hook=unique)
    require(data['domain']=='SAFEAI-R6-RESTORE-1' and type(data['expires']) is int
            and now < data['expires'] <= now+300,'expired')
    require(re.fullmatch(r'[0-9a-f]{64}',data['ledger']) and re.fullmatch(r'[0-9]+[|][0-9]+[|][0-9]+[.][0-9]+',data['target']),'target')
    require(str(UUID(data['deployment']))==data['deployment'] and type(data['version']) is int and data['version']>0
            and re.fullmatch(r'https://[A-Za-z0-9.:-]+/realms/[A-Za-z0-9_-]+',data['issuer']),'identity')
    require(data['sessionsVerified'] is True and data['replicasVerified'] is True and data['objects'],'evidence')
    return data


def release(data):
    # Полностью закрытый стенд. Контрольные значения проверяются повторно под блокировками.
    deployment=data['deployment']
    values=[]
    for plan,binding in data['objects'].items():
        require(str(UUID(plan))==plan and re.fullmatch('[a-f0-9]{64}',binding),'binding')
        values.append(f"('{plan}'::uuid,'{binding}'::text)")
    return sql(f"""BEGIN;
 LOCK TABLE {LOCKS},public.users,public.refresh_tokens,public.knowledge_base_memberships IN SHARE ROW EXCLUSIVE MODE;
 DO $$ BEGIN
 IF ({CLOSED}) IS NOT TRUE OR {DIGEST}<>'{data['ledger']}' OR {TARGET}<>'{data['target']}'
 THEN RAISE EXCEPTION 'R66 quarantine'; END IF;
 INSERT INTO account_guard.activation(deployment,issuer,key_version)
 VALUES('{deployment}','{data['issuer']}',{data['version']});
 IF NOT account_guard.active() OR EXISTS(
 WITH proof(plan_id,binding) AS (VALUES {','.join(values)}),
 actual AS (SELECT r.plan_id,e.binding FROM account_guard.receipt r LEFT JOIN LATERAL account_flow.evidence(r.plan_id) e ON true)
 SELECT FROM actual FULL JOIN proof USING(plan_id) WHERE actual.binding IS NULL OR actual.binding IS DISTINCT FROM proof.binding)
 OR extract(epoch FROM clock_timestamp())>={data['expires']}
 THEN RAISE EXCEPTION 'R66 reconciliation'; END IF;
 END $$;
 COMMIT; SELECT 'LAB_RELEASED_ROLES_OFFLINE';""")


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--release',nargs=3,type=Path,metavar=('MANIFEST','SIGNATURE_A','SIGNATURE_B'))
    args=parser.parse_args()
    require(os.getenv('PGHOST')=='127.0.0.1' and os.getenv('SAFEAI_R6_ISOLATED')=='true'
            and not any(os.getenv(k) for k in ('PGHOSTADDR','PGSERVICE','PGOPTIONS')),'loopback only')
    if not args.release:
        print(sql(f"SELECT jsonb_build_object('target',{TARGET},'ledger',{DIGEST},'closed',{CLOSED});"))
        return
    manifest,a,b=args.release
    pins=[os.environ['R6_RECOVERY_PIN_'+k] for k in ('A','B')]
    data=validate(manifest.read_bytes(),[a.read_bytes(),b.read_bytes()],pins,time.time())
    require(data['deployment']==os.environ['SAFEAI_R6_DEPLOYMENT'] and data['issuer']==os.environ['SAFEAI_R6_ISSUER']
            and data['version']==int(os.environ['SAFEAI_R6_VERSION']),'wrong environment')
    from remote import verify_all
    proofs=json.loads(sql("SELECT jsonb_agg(jsonb_build_array(payload,jti,encode(proof,'hex'))) FROM account_guard.consent;"))
    for payload,jti,proof in proofs:
        require(payload.startswith(f"SAFEAI-R6-1|{data['deployment']}|{data['version']}|"),"trust epoch")
        verify(os.environ["SAFEAI_R6_SPKI"],(payload+"|"+jti).encode(),bytes.fromhex(proof))
    jobs=json.loads(sql("SELECT jsonb_object_agg(plan_id,sub) FROM account_guard.logout_job;"))
    verify_all(data,jobs)
    require(release(data)=='LAB_RELEASED_ROLES_OFFLINE','no commit confirmation')
    print('LAB_RELEASED_ROLES_OFFLINE')


if __name__=='__main__':
    main()
