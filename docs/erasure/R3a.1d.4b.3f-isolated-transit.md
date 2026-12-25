# 3f — Laboratory Transit runtime isolation

Production HOLD. No Backend PERMIT. The V111 full-live cases use only the
disposable lab-full-revalidation key and the existing diagnostic domain.
The worker is test-only and excluded from the runtime package.

## Boundary

The trusted host launcher still provisions disposable PostgreSQL roles, the
OpenBao dev root and one-use tokens. The JDBC coordinator receives the public
pin and test database credentials. It does not receive a Transit token. The
worker receives the scoped token on stdin only after a read-only launcher
query confirms the committed reservation and start for this case, the exact
request digest, an open deadline and no outcome. The launcher retains host
and Docker privileges and is inside the lab trust boundary.

One short-lived container per signing case runs the digest-pinned Attestation
JRE as 10002:10002 with a read-only root, no capabilities, no new privileges,
no IPC namespace sharing and no Docker log driver. Its only explicit bind is
a read-only directory containing LabIsolatedTransit, StrictJson and LabEd25519.
The JVM limits modules to java.base and jdk.crypto.ec. The worker has no JDBC
driver, host Docker socket, SQL credentials or application configuration.
The coordinator and worker communicate through launcher-controlled pipes.

The worker joins a dedicated internal Docker network with just the disposable
OpenBao peer. The launcher checks network membership and container settings
before providing the token. OpenBao also has a loopback publication on its
original network for launcher administration. This is a local HTTP lab with
Docker DNS, not a production egress firewall or authenticated TLS transport.

## Protocol and evidence

The coordinator sends a 4-byte big-endian size followed by the diagnostic
bytes after PRE_SIGN. The launcher sends the worker a length-prefixed ASCII
pin and token (two-byte lengths), then the original bytes and EOF. The worker
validates domain, key, pin, nonce, ordered references, framing and deadline.
It submits once to the fixed Transit route and verifies the returned signature.
The coordinator independently verifies the same diagnostic signature and
retains the existing post-sign and outcome checks. Only digests and case
results leave the test harness. An uncertain exchange is never retried.

The pre-sign rejection has no worker and consumes no token use. The other
two cases each use one worker. Existing independent token lookup and journal
checks remain mandatory. The report checker requires the isolation marker
exactly once in the owning V111 test. Run ChatExecutionV106MigrationIT with
local Docker and then check-v111-inventory-reports.py.

## Limits

The launcher remains a single privileged lab authority. The isolated adapter
does not independently reconstruct business authorization or consult the
restore witness. A durable external floor beyond launcher restart, production
secret custody, independently administered policy and an authenticated
signing channel remain outstanding. This does not enable issuance.
