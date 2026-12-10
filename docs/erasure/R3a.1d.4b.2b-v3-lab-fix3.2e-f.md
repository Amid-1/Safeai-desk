# V111 Inventory SQL source — laboratory patch, acceptance pending

Baseline b93d4d4064ac3504c5f6fd5fce98f89e95efe4ef. No production activation.

- V1–V110 and Attestation V1–V4 are unchanged. New V111 requires a reviewed V110 and isolated NOLOGIN inventory role. No passwords in production provisioning.
- Existing V110 upgrade: use `infra/postgres/prepare-inventory-source-v111.sql` under the trusted bootstrap administrator in an offline disposable copy, then the normal migration entry point. Fresh bootstrap creates the disabled role. Do not enable a production login.
- Inventory exposes metadata and bounded UUID arrays only; canonicalization remains in Java. No deletion, PERMIT signing or trusted Trust wiring is introduced.
- Backend integration test `ChatExecutionV106MigrationIT#v111ProvisioningUpgradeAndInventoryIsolation` exercises missing/unsafe role, rollback, actual migration, exact frozen manifest, privilege denial, hold and preservation of history. CI requires its report. PostgreSQL execution is pending.
- Restore script rejects active or enabled inventory source; restore rehearsal audits metadata. A full V111 backup/restore and reviewed exact ACL reconstruction are still required. Never automatically reopen traffic.
- The mandatory Backend V111 test now launches a second real PostgreSQL with Flyway V1–V4 and a separate Java VM using only limited JDBC credentials. It requires valid, wrong-manifest, denied login, replay and a real post-consumption hold plus independent receipt reconciliation. Trust and step-up events remain synthetic. The two-database suite is implemented but execution is pending.
- Attestation baseline package coverage: LINE 772/1017, BRANCH 655/1009, INSTRUCTION 5213/6683. Existing component gates retained.

Local verification:

```bash
bash attestation-service/run.sh test
python3 -m unittest discover -s .github/scripts -p test_attestation_ci.py
bash attestation-service/maven.sh clean verify
(cd backend && ./mvnw --batch-mode --no-transfer-progress -Dtest=ChatExecutionV106MigrationIT,ChatExecutionInventoryReaderIT,RuntimeAclPolicyTest,DatabaseMigrationMainTest clean test)
python3 .github/scripts/check-v111-inventory-reports.py backend/target/surefire-reports
```

Run full Backend `clean verify`, native Docker/bootstrap tests and restore rehearsal before merging. No GO on missing or failed tests. No automatic production operation.

The existing local database is not migrated by the installer. For a disposable V110 clone, provision the role offline before the normal migration. A database at V111 is not automatically rolled back by restoring source files. Any rollback of the database requires the reviewed backup/restore procedure. Do not use the installer on production infrastructure.

## Fix3.2g–i partial hardening (supersedes the earlier unaccepted V111)

- All non-system schemas, cross-database ownership dependencies, default ACLs, grant options, active-login validity and routine metadata are checked. The current application schema is still `public`; the role does not gain new grants.
- Added ACL drift checks (12 mutations), Authority/Inventory differential observations, four SQL mutation probes (including a composite tenant-binding mutant), exact message limits and bounded concurrent JDBC observations. These real database tests are **not executed** in the packaging environment. The Python report gate requires both named JUnit cases.
- The existing local PostgreSQL volume does not rerun its initialization scripts when Compose is started. A database at V110 must be provisioned explicitly by the trusted bootstrap administrator before migration. Do not enable the inventory role or start the local Backend with V111 until disposable tests pass.
- The package includes a source-only V110 recovery tool for the local `safeai-local-postgres-1` container. It checks migration history and absence of the V111 function via a read-only transaction and refuses unknown source versions. It does not roll back a database or change database privileges.
- Remaining blockers: real PostgreSQL and Maven acceptance, complete retrieval boundaries, per-predicate business checks, full restore rehearsal, challenge binding, cross-database pg_hba/network enforcement, external trust anchor, atomic worker. Production NO-GO.
