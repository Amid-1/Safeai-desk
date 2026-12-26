# R3a.1d.4b.3c.1 — V86 deterministic fixture timestamps

The reported four Backend errors at the `lifecycle.archive` call are consistent with `ChatSessionEntity.touch` comparing Java `Clock.systemUTC()` with a database `clock_timestamp()` creation time. The exact clock offset and stack trace were not supplied. This is a fixture correction, not a change to the production time invariant or proof of a clock synchronization issue.

- Three V86 integration test classes now seed actors at the existing fixture `NOW - 3600s`, chats at `NOW - 1s` (both timestamps identical), and messages at `NOW` (batch messages advance in microseconds).
- Actual archive/restore, worker behavior, SQL guards, time validation, test discovery, assertions and reviewed skip policy remain unchanged. The intentionally active-turn test retains its original lease and message timestamp.
- Three fixture files join the reviewed source manifest (252 -> 255); no existing checked paths or checks removed.
- No migration, ACL, runtime configuration or production Java changes. No PERMIT release.
- Run all three V86 classes plus `ChatEntityInvariantTest` before clean full Backend verify. Re-run the full gate with the 3c.1 logs if generated from unchanged Attestation/issuer sources and successful live test; otherwise regenerate. No push until the full gate passes.
- This environment lacks Maven, Docker and PostgreSQL; actual integration acceptance remains required.
