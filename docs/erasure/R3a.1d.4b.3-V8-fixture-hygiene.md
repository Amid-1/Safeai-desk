<!-- SafeAI-Desk/docs/erasure/R3a.1d.4b.3-V8-fixture-hygiene.md -->
# V8 fixture, independent live admission and floor-write review

* `attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaFixture.java`: scope fixture-specific keys, policy, pin and committed rows locally; remove genuinely unused flag. Preserve the zero-argument valid constructor used by the issuer-side test. Both constructors exercised by the standard regression. Clean up after assertion or exception, preserving the original throwable.
* `attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaJdbcFixture.java`: genuine use by `lab/issuer-core/ru/safeai/gateway/erasure/LabCanonicalIdentityJdbcProbe.java` and the new `LabCanonicalMfaJdbcIT.java` in the standard test root. Both actual live paths are required; neither is a real production IdP or KMS integration.
* `LabCanonicalMfaTest.java`: remove unused import; assert interruption is preserved until explicit cleanup.
* `LabDurableTrustFloor.java`: handle the byte count from each channel write. Zero or negative results throw rather than looping; no fsync or atomic replacement on failed write. Test partial writes with a deterministic contract channel; real signed witness and fresh-JVM floor tests remain. Move the regression into the Maven test root, add JUnit and offline runner coverage. Strict gates demand the new 15-check marker, up from 12.

Migration path: `attestation-service/src/main/resources/db/migration/V8__committed_mfa_event_reader.sql`.

The migration remains byte-identical to the original V8 and to the preceding
integration and audit candidates. Its SHA-256 is
`bbb319dde246ea56abd412968e8e908efddf15a5931521a0dbf83220febad403`.
Adding a path comment to a previously applied Flyway migration can change
its checksum and is intentionally not done. This document records the name
and location without altering migration history. Preserve all 111 backend
migrations and V1–V8. Every modified or new Java file in this review has a
repository-relative path comment.

The live admission test uses actual disposable V6/V8 reads and a test IdP,
backend sources, keys. It does not release a PERMIT. The existing actual
signer/revocation test remains mandatory. No production authorization or
cross-system atomic revocation claim follows from these checks.
