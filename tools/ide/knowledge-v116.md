# SafeAI-Desk/tools/ide/knowledge-v116.md

# Knowledge V116: DDL resolution in IntelliJ IDEA

**Scope:** IDE only. The DDL below is generated from the disposable cluster
used by the existing Knowledge acceptance tests. It is not a migration,
production schema, database restore input, signature authority or approval.

## 1. Generate both models from the actual PostgreSQL 16 laboratory

Run from the root of SafeAI-Desk after accepting the r3 diff. Use the same
PostgreSQL 16 binaries as the existing Knowledge test. For a Homebrew setup,
if required, add `$(brew --prefix postgresql@16)/bin` to PATH. Do not use
a production service, database, Docker endpoint or password.

```bash
python3 -B infra/knowledge/test_cluster.py \
  --ide-model-dir "$HOME/Desktop/SafeAI-Knowledge-V116-DDL"
```

The optional flag does not change the default test invocation. It runs the
existing disposable loopback cluster and its tests, using the current V115
and V116 migration files. It captures two schema-only projections and
publishes them to a new directory outside the repository only after all
existing tests and cluster shutdown succeed:

* `knowledge-v116-lab.sql`: after V116, before the recovery fixture changes
  public-table definitions. Correct source for the test-cluster inserts.
* `knowledge-v116-recovery.sql`: after recovery_fixture.sql in lab_copy,
  including the real knowledge_guard generation and test RAG projections.

No data, private signing keys, application credentials or production
connections are exported. Review the schema-only models locally. Do not
execute or restore them. Use a fresh directory for each generation; the tool
does not overwrite one. If full production-like column validation is needed,
create a third DDL source from a schema-only dump of an independently
migrated local development/test database (not from production), without the
fixture sources. These two models are not a replacement for full Flyway DDL.

## 2. Configure IntelliJ IDEA

The Database Tools and SQL plugin is required. In Database tool window,
create two separate DDL Data Sources using the two SQL files above. Choose
PostgreSQL dialect and include `public` and `knowledge_guard` in the
resolution model. Name them `SafeAI Knowledge V116 Lab` and
`SafeAI Knowledge V116 Recovery`.

Settings → Languages & Frameworks → SQL Dialects: PostgreSQL for
`infra/knowledge` and `infra/scripts/knowledge_restore_check.py`.
Do not replace unrelated project-wide dialect settings.

Settings → Languages & Frameworks → SQL Resolution Scopes:
explicitly select the correct data source for each file.

| Path | DDL source |
| --- | --- |
| infra/knowledge/test_cluster.py | SafeAI Knowledge V116 Lab |
| infra/knowledge/independent.py | SafeAI Knowledge V116 Recovery |
| infra/knowledge/recovery.py | SafeAI Knowledge V116 Recovery |
| infra/knowledge/replica_audit.py | SafeAI Knowledge V116 Recovery |
| infra/scripts/knowledge_restore_check.py | SafeAI Knowledge V116 Recovery |
| infra/knowledge/recovery_fixture.sql | SafeAI Knowledge V116 Lab (input before modification) |

Do not merge both models: both define the same objects but have deliberately
different public-table stages. Do not map the production Backend DDL onto
`test_cluster.py`; that would falsely demand production Flyway history,
hold and outbox columns missing from the disposable fixture. For normal
Backend sources, keep the existing Backend DDL resolution scope.

Check Ctrl/Cmd-click navigation on knowledge_guard.record_v116,
knowledge_guard.permit, knowledge_guard.signing_attempt and signing_result.
Verify that the lab history table has its test shape, not the production
Flyway shape.

## 3. Named parameters and generated SQL

Settings → Tools → Database → User Parameters. Add the exact pattern:

```text
:'([a-z]+)'
```

Enable it in SQL-injected string literals. Leave unrelated patterns intact.
The syntax matches only the named placeholders that independent.bind()
validates and renders as quoted values. It is not an executable SQL
substitution or authority. Keep all runtime validation and parameter
binding; never change the real SQL solely to satisfy IDE parsing.

For complete static SQL, keep SQL injection and reference resolution.
Individual dynamically composed fragments (RAG, fingerprint subqueries,
template fragments around `{...}`, and partial concatenations in test_cluster)
are not standalone SQL. If the IDE still reports `missing_value` or
`EXISTS` on a fragment **after** dialect, model and parameter configuration,
use the IDE's language injection intention to remove the SQL injection from
that specific incomplete fragment, or use correct prefix/suffix context.
Do not globally disable SQL resolution or syntax inspection. Validate the
fully composed statement via the existing PostgreSQL test. Do not ignore a
warning on a complete query that is independently reproducible.

The two whole-table mutation statements in the disposable immutable-guard
negative test are intentional; their exact inspection markers do not disable
other SQL checks. HTTP `do_GET/do_POST` retain the standard-library names.

## 4. Verification

Run the existing Knowledge suite, repeat IDE inspections, and retain the
generated DDL only as local developer metadata. Both the actual PostgreSQL
tests and trusted-source review must pass; IDE green alone is not evidence.

Official JetBrains documentation:
- https://www.jetbrains.com/help/idea/ddl-data-sources.html
- https://www.jetbrains.com/help/idea/settings-languages-sql-resolution-scopes.html
- https://www.jetbrains.com/help/idea/settings-tools-database-user-parameters.html
- https://www.jetbrains.com/help/idea/using-language-injections.html

The two CREATE DATABASE template references in the disposable cluster refer
to PostgreSQL cluster-level databases, not schema objects. The narrowly
scoped resolution markers preserve the actual tested SQL. They are not a
general exception for unresolved references in Knowledge queries.
