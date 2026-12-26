# 3e.3 — V111 witness restore acceptance

Lab only. Production HOLD. No PERMIT. The acceptance probe is excluded from
the runtime JAR. Run the V111 migration integration test on disposable databases
and check its Surefire evidence with check-v111-inventory-reports.py.

## Publication boundary

The old Backend measurement precedes the hold and revocation. The old
Attestation measurement precedes consumption. After journal reconciliation
the Python launcher measures Attestation again and pauses before restore.
The Backend process checks the hold mutation, restores the function, revokes
the grant and measures Backend. The two immutable source measurements for
each generation are paired by the test orchestration. Both sources are
rechecked for drift. This depends on quiescent fixtures, without a distributed
snapshot or atomic cross-database commit.

A separate publisher JVM authenticates the lab's initial and rotated trust
fixtures as two explicit test generations. These are selected test snapshots,
not deductions about the active trust revision from the SQL dumps. The
publisher initializes the 3e.2 store and advances it with signed CAS. It
confirms both commits through fresh signed challenges. Only public key pins
and a digest binding both keys, root, deployment, sequence, trust revision,
snapshot digest and both database digests return to the Backend test JVM.
The publisher exits. No private publisher key is persisted. The witness key
is disposable. The launcher retains the exact expected commitment in memory
outside both restores and the witness state.

## Acceptance

After actual dump restores, another JVM uses the measured restored digests,
checks the independent commitment and requests fresh witness evidence.
The latest pair must pass. Old and mixed pairs, old trust and a wrong anchor
must fail. The probe temporarily reinstates the original signed witness file
and requires a successful fresh response for the old pair as a positive
control. The retained anchor must reject that same pair. The rolled-back
witness must also reject the latest comparison. The exact current file is
restored and verified again. CI requires one matching marker in its owning
test case.

## Limits

The launcher is trusted for the duration of this test. Restarting that launcher
loses its anchor. An unavailable anchor blocks verification. A separate
durable trusted anchor and provisioning policy are still needed to survive
coordinated rollback across a full environment restart. This test assumes
one local OS identity and does not provide production runtime isolation,
independent administration or witness enforcement on the signing path.
