#!/usr/bin/env bash
# SafeAI-Desk/scripts/verify-knowledge-controls.sh
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -B - <<'CHECK'
from pathlib import Path
import runpy
db = Path("backend/src/main/resources/db")
for version, name in [(114, "message_erasure_requests"), (115, "knowledge_permit"), (116, "knowledge_signing_journal"), (117, "knowledge_signed_execution")]:
    sql = f"V{version}__{name}.sql"
    if {p.name for p in (db / "migration").glob(f"V{version}__*")} != {sql, sql + ".conf"}:
        raise SystemExit(f"Unexpected Flyway files for V{version}")
if Path("infra/knowledge/V115__knowledge_permit.sql").exists():
    raise SystemExit("Duplicate V115")
bootstrap = Path("infra/postgres/prepare-knowledge-v115.sql").read_text()
if bootstrap[bootstrap.index("DO $knowledge_bootstrap$"):bootstrap.index("DO $empty$")] not in Path(
        "infra/postgres/init/10-create-app-roles.sh").read_text():
    raise SystemExit("Knowledge bootstrap mismatch")
gate = runpy.run_path(".github/scripts/check-trusted-source-final.py")
print("Trusted sources", gate["verify_sources"](Path.cwd()))
CHECK
bash -n infra/scripts/prepare-local-knowledge-v115.sh
bash -n infra/postgres/init/10-create-app-roles.sh
if command -v brew >/dev/null; then
  export PATH="$(brew --prefix)/opt/postgresql@16/bin:$(brew --prefix)/opt/openssl@3/bin:$PATH"
fi
for tool in pg_ctl psql initdb pg_basebackup pg_dump pg_restore javac java python3 openssl docker; do
  command -v "$tool" >/dev/null || { echo "Не найден $tool" >&2; exit 1; }
done
pg_ctl --version | grep -E 'PostgreSQL.*16[.]'
openssl version | grep '^OpenSSL 3[.]'
bash -n infra/scripts/restore-postgres.sh
python3 -B -m unittest discover -s infra/knowledge -p test_independent.py
python3 -B infra/knowledge/test_cluster.py
python3 -B infra/knowledge/test_cluster.py --signed-v117
bash scripts/verify-knowledge-erasure.sh
python3 -B - <<'PY'
from pathlib import Path
from xml.etree import ElementTree
for name in ("KnowledgeV115IT", "KnowledgeSignedWorkerIT", "KnowledgePermitTest", "KnowledgeRestoreBarrierTest"):
    report, = Path("backend/target/surefire-reports").glob(f"TEST-*.{name}.xml")
    attrs = ElementTree.parse(report).getroot().attrib
    if int(attrs["tests"]) < 1 or any(int(attrs[k]) for k in ("skipped", "errors", "failures")):
        raise SystemExit(name)
PY
echo 'KNOWLEDGE V117 CONTROLS PASS — PRODUCTION HOLD'
