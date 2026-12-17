# Fix3.5 — Trusted Context Integration Acceptance (laboratory candidate)

Base: Fix3.4, Git `843a9dce5e94a3e2a3c8c780493bb97252ca5be5`. Backend local acceptance 3287 tests, 3281 passed, 6 reviewed skips. Fix3.4 remote CI is separate. No migration, runtime change, signature on Source Evidence, or PERMIT authority is introduced.

## Additional acceptance cases

The existing V111 two-database runner now executes ten registered intents with real JDBC authority, inventory, identity registry and root-signed lab trust. Preserve all eight Fix3.4 scenarios, including pre/post-consumption rotation, backup/restore and the terminal hold. New cases:

- `concurrent-replay`: two independent Java threads and separate JDBC connections, sharing one immutable intent and its two event IDs. A bounded two-party barrier at the second pre-consumption inventory read prevents one attempt from completing before the other starts. Exactly one diagnostic candidate; independent SQL observer requires 1 consumption, 1 receipt, 1 exact reconciliation. No claim of simultaneous entry into SQL or production distributed atomicity.
- `crash-recovery`: an independent JVM registers an intent and events, invokes the strict path, and halts with code 73 at the third inventory observation, after JDBC consumption returned and resources closed, before post-consumption verification completes. The parent checks exit code, exact digest and durable SQL receipt before starting another JVM. The restart reconstructs the exact original unexpired intent from the public fixture metadata, with no registration or event recreation. It must attempt consumption exactly once through the strict path and deny. A separate explicit negative JDBC probe requires SQLSTATE 23505; this is a test assertion, not an automatic retry. The full selected 13-table ledger fingerprint must remain unchanged across restart. The independent observer reconciles original event IDs, permit ID (reserved intent metadata only), digest, and timestamps. No diagnostic candidate emitted by the crashed or recovering process.

The crash is deliberately placed after confirmed JDBC return. It does not simulate loss of a COMMIT acknowledgement or failure during server-side commit. Prior ambiguous-close tests remain; no distributed exactly-once or production durability guarantee is inferred. All work occurs in disposable loopback test databases. Python owns the Attestation container and tears it down in finally. Existing hold handshake remains last. The observer additionally requires zero rows in both PERMIT reservations and used refs.

## Autonomous acceptance

28 new simulated-source/JDBC checks (real Ed25519): missing results and SQL exceptions from Authority, Inventory, Identity at each of four reads (24); registry epoch drift alone and together with authentic Trust rotation at the second and fourth reads (4). Pre-consumption faults must leave the simulated receipt call count at zero, post-consumption faults at one. Total 67 Trusted Context checks and 603 autonomous Java checks. Existing 9 JUnit wrappers retained. Two additional report-parser tests reject missing, duplicate, malformed crash/replay evidence and old eight-case reports. Total 102 Python CI tests. Existing coverage thresholds, migration checks and previous V110/V111 gates preserved. These are acceptance tests, not new production runtime protection.

## Local acceptance

Extract the package, `python3 install.py --audit`, `python3 install.py --apply`, `python3 install.py --audit`. Expected nine changes on exact Fix3.4, then zero. From repo root:

```bash
set -o pipefail
bash attestation-service/run.sh test | tee "$HOME/safeai-fix35-java.log"
python3 -m unittest discover -s .github/scripts -p 'test_attestation_ci.py' -v
cd backend
./mvnw --batch-mode --no-transfer-progress '-Dtest=ChatExecutionV106MigrationIT#v111ProvisioningUpgradeAndInventoryIsolation' clean test | tee "$HOME/safeai-fix35-selected.log"
cd ..
python3 attestation-service/test_postgres.py | tee "$HOME/safeai-fix35-psql.log"
bash attestation-service/maven.sh clean verify | tee "$HOME/safeai-fix35-maven.log"
python3 .github/scripts/check-attestation-reports.py --java-log "$HOME/safeai-fix35-java.log" --psql-log "$HOME/safeai-fix35-psql.log" --maven-log "$HOME/safeai-fix35-maven.log"
cd backend
./mvnw --batch-mode --no-transfer-progress clean verify | tee "$HOME/safeai-fix35-backend.log"
cd ..
python3 .github/scripts/check-v111-inventory-reports.py backend/target/surefire-reports --full
python3 .github/scripts/check-maven-reports.py standard
python3 .github/scripts/check-backend-test-discovery.py
python3 .github/scripts/check-backend-coverage.py --check
```

Expected mandatory evidence:

- `TRUSTED CONTEXT JAVA PASS: 67 checks; real signed trust; simulated JDBC; no permit`
- `V111 TWO DB RECONCILIATION PASS: concurrent-replay 1|1|1`
- `V111 TWO DB RECONCILIATION PASS: crash-recovery 1|1|1`
- `V111 TWO DB CRASH RECOVERY PASS: JVM halt 73 after commit; separate restart; SQLSTATE 23505; exact ledger unchanged`
- `V111 TWO DB ACCEPTANCE PASS: 10 cases; signed Trust with external lab pin; synthetic step-up events; no PERMIT`
- `V111 FULL BACKEND REPORTS PASS: 3287 tests; six reviewed skips; V110 and V111 complete`
- `V111 INVENTORY BACKEND PASS: 5 real PostgreSQL cases`

Expected Backend 3287 / 3281 passed / 0 failures / 0 errors / 6 reviewed skips. Maven, JaCoCo, real PostgreSQL and Docker unavailable in packaging environment; real two-database runs, Maven acceptance and remote CI still required. Remaining trust gaps: synthetic step-up, unsigned Source Evidence (Fix4), durable external witness with anti-rollback, root rotation, bounded I/O, actual signer and atomic execution. Production and merge NO-GO.
