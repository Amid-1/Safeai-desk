# 3e.2 — Persistent external witness in the lab

Production HOLD. No PERMIT. The standalone witness and disposable launcher
live in test sources. The runtime package check excludes the witness process.
Run bash attestation-service/run.sh test from the repository root or execute
the Attestation regression suite via Maven on a local POSIX filesystem.

## Trust boundary

The trusted test launcher configures a fixed deployment UUID, two distinct
Ed25519 public keys (publisher and witness), a private 0700 state directory
and a separate 0600 file holding the witness's 48-byte PKCS#8 key. The launcher
creates disposable keys and controls the parent directory. Only the publisher
signs proposed states. Each invocation of LabPersistentWitness starts a new JVM.
The child receives no publisher secret or database credentials. The fixture
shares an OS identity and provisions both keys, so there is no protection
against a malicious launcher or local administrator. The command line is
trusted configuration, never a remote API. The environment is cleared.

## Protocol and recovery

The launcher writes a single bounded binary frame to stdin, closes it and
waits up to ten seconds for the child. Failure denies the operation. Read
takes the deployment UUID and 32-byte nonce. The response is the exact 3e.1
wire format and uses the committed head. The reader is recreated for each
comparison. It has no durable local cache.

A head encodes UUID, sequence, revision and three digests in 3e.1 order,
128 bytes total. Init and advance accept two heads followed by a raw Ed25519
signature over ASCII SAFEAI_LAB_WITNESS_ADVANCE_V1, witness SPKI and both
heads. Init requires an all-zero predecessor and sequence one. An existing
directory blocks init even after head loss. Advance compares every predecessor
byte, increments sequence by exactly one and requires a newer trust revision
or the identical pin. A successful write returns one byte with value one.

A stable lock file serializes all reads and changes. The state contains the
signed update followed by a witness signature over ASCII
SAFEAI_LAB_WITNESS_STATE_V1, publisher SPKI and the update. A writer forces
a same-directory temporary file, atomically replaces head and forces the
directory before acknowledging. Unsupported filesystem operations fail closed.
A crash before replacement may leave an ignored temporary file. After a lost
acknowledgment, read and reconcile before attempting another publication.
Never automatically initialize missing state. A failed initialization may
require operator recovery. Tests simulate abandoned files and corruption,
without simulating physical power loss.

## Remaining work

The lab uses synthetic measurements. Protect the witness filesystem and
provisioning separately from both database backups. Restoring an older valid
witness file together with the databases can still roll back a fresh reader.
Signatures authenticate bytes but do not prove which saved file is latest.
Stage 3e.3 must exercise real database restores against an independently held
floor, define the publication boundary and test coordinated rollback and
recovery. Separate OS identities and operational key custody remain pending.
