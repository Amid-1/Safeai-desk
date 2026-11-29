# V110 — authority hardening (candidate)

V109 checksum -2147206670 remains immutable. Stop application and workers before migration. V110 creates a separate monotonic catalog generation, bumps it on every committed statement mutating roles (including no-op statements and TRUNCATE), and serializes grant capture with existing global epoch locking. Changes to other grants do not bump this catalog generation. Existing V109 grant rows are retained with generation 0 and are not accepted; revoke and explicitly re-grant if appropriate. If the registry was populated, the global and platform epochs increase once. Source checks database CREATE/TEMP, role membership and attributes. Source login is not enabled by this package.

Run local preflight via `bash infra/scripts/check-local-execution-authority-preflight.sh` before migration. For V108 missing role, execute reviewed `infra/postgres/prepare-execution-authority-v109.sql` as bootstrap superuser in an offline transaction; then repeat preflight. Never drop roles, repair history or remove volumes in a live installation. For production use existing offline bootstrap/migration entry point and independently verified backups. Local preflight is not production acceptance.

Full PostgreSQL and Maven tests must run before local upgrade. V110 is not a production permit issuer, independent IdP, KMS, external rollback witness or cutover. Existing legacy gate stays unchanged. Test changes include populated V109, missing role preflight failure, overprivileged source, role catalog commit/rollback, re-grant, and existing concurrency coverage. Historical migrations and V0 unchanged.

## Pre-application review B

Only for a database where V110 has never been applied. V1-V109 remain unchanged.
Acquire grant history then roles with NOWAIT during the offline preflight.
Verify historical V109 grant table ownership/direct ACL, all three triggers, all
three routines including attributes and direct/effective routine ACL before DDL.
Integration scenarios cover unexpected EXECUTE and a live roles lock, both
leaving V110 unapplied, and actual removal/reinsertion of an unused role.
No change to the trust boundary, execution eligibility or runtime role grants.
