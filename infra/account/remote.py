# SafeAI-Desk/infra/account/remote.py
"""Сверка одноимённой версии Object Lock и сессий без прав изменения."""
from datetime import datetime, timezone, timedelta
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.parse import urlsplit
from uuid import UUID


def require(ok):
    if not ok:
        raise ValueError('external reconciliation failed')


def storage(deployment, plan, binding, version):
    require(isinstance(version,str) and version not in ('','null') and len(version)<=1024)
    bucket=os.environ['SAFEAI_R6_JOURNAL_BUCKET']
    key=f'r6/{deployment}/{plan}/verified'
    endpoint=urlsplit(os.environ['SAFEAI_R6_JOURNAL_ENDPOINT'])
    require(endpoint.scheme=='https' and endpoint.hostname and not endpoint.username and not endpoint.password
            and not endpoint.query and not endpoint.fragment and endpoint.path in ('','/'))
    command=['aws','--endpoint-url',endpoint.geturl(),'--no-cli-pager','--output','json','s3api']
    args=['--bucket',bucket,'--key',key,'--version-id',version]
    def aws(action,*extra):
        result=subprocess.run(command+[action]+args+list(extra),capture_output=True,timeout=30,check=True)
        return json.loads(result.stdout)
    with tempfile.TemporaryDirectory() as work:
        path=Path(work)/'event'
        result=aws('get-object',str(path))
        require(result['VersionId']==version and path.stat().st_size<=1024)
        require(path.read_bytes()==f'SAFEAI-R6-EVIDENCE-1|{deployment}|{plan}|verified|{binding}'.encode())
        retention=aws('get-object-retention')['Retention']
        require(retention['Mode']=='COMPLIANCE' and datetime.fromisoformat(retention['RetainUntilDate'].replace('Z','+00:00'))
                > datetime.now(timezone.utc)+timedelta(days=1))


def identity(issuer, subject):
    require(re.fullmatch(r'https://[A-Za-z0-9.:-]+/realms/[A-Za-z0-9_-]+',issuer) and not issuer.endswith('/master'))
    url=urlsplit(issuer)
    def get(path):
        connection=HTTPSConnection(url.hostname,url.port or 443,timeout=8)
        try:
            connection.request('GET','/admin'+url.path+path,
                               headers={'Authorization':'Bearer '+os.environ['R6_AUDIT_REALM_TOKEN']})
            response=connection.getresponse()
            require(response.status==200)
            body=response.read(1048577)
            require(len(body)<=1048576)
            return json.loads(body)
        finally:
            connection.close()
    clients={str(UUID(x)) for x in os.environ['SAFEAI_R6_CLIENT_UUIDS'].split(',')}
    seen=get('/clients?first=0&max=101&briefRepresentation=true')
    require(0<len(clients)<=100 and len(seen)==len(clients) and {x['id'] for x in seen}==clients)
    path='/users/'+str(UUID(subject))
    account=get(path)
    require(account['id']==subject and account['enabled'] is False and get(path+'/sessions')==[])
    for client in clients:
        require(get(path+'/offline-sessions/'+client)==[])


def verify_all(data, jobs):
    require(set(data['objects'])==set(jobs)==set(data['versions']) and jobs)
    for plan, binding in data['objects'].items():
        require(str(UUID(plan))==plan and re.fullmatch('[a-f0-9]{64}',binding))
        storage(data['deployment'],plan,binding,data['versions'][plan])
        identity(data['issuer'],jobs[plan])
