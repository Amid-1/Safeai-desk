# R3a.1d.4a — ядро Trusted Permit Issuer

Статус: offline core / лабораторный журнал. Production HOLD.
Основа: коммит `17501ecb7b09403300b0f2c711488c9a1ae852c0`.

## Контракт

- Три исходные подписи и root-signed snapshot проверяются до сетевого запроса.
- Получается свежий Source Evidence (identity и authority), связанный с nonce и pin.
- Наблюдение V109/V110 повторно сверяется с grant ID, revision, expiry, actor versions,
  authority epoch, holds, а живой инвентарь — с исходным manifest digest и hold revision.
- Источник pin читается повторно. Любое изменение полного trust view отменяет попытку.
- Журнал должен атомарно зафиксировать 11 различных UUID до обращения к PERMIT signer:
  permit ID, три proof reference, три proof nonce, два identity event, source nonce,
  permit nonce. Все UUID глобально уникальны в журнале (включая разные типы).
- SHA-256 резервации связывает запрос подписи, три proof, source query/response и подписи.
  Канонические байты не содержат текста чатов, паролей или токенов.
- Резервация необратима после commit, даже при недоступности signer или потере ответа.
  Возвращать старый результат или автоматически повторять запрос запрещено.
- PERMIT proof использует начало собственного окна на момент создания запроса подписи,
  не раньше начала Candidate. Это не серверный timestamp завершения KMS-подписи.
  Остальные три proof по-прежнему должны начинаться не позже начала Candidate.
  `checkedAt` фиксирует момент последней проверки. Candidate TTL не увеличен.
- Повторная сверка полномочий, pin, инвентаря и четырёх подписей обязательна после KMS.
  Возврат кандидата возможен только до окончания исходного 15-секундного source query.

## Журнал

`permit-issuance-lab.sql` — одноразовая независимая лабораторная схема, не Flyway.
Роль `safeai_permit_reserver` создаётся NOLOGIN, без наследования и прямых прав на таблицы.
Один SECURITY DEFINER API резервирует строки и UUID в единой транзакции. `fsync` обязателен;
функция устанавливает transaction-local `synchronous_commit=on`. Уникальные ограничения
откатывают весь проигравший запрос. Защита от восстановления старой копии не реализована.

`ChatExecutionPermitJournalLab` — JDBC-адаптер, не Spring bean. Нужен отдельный datasource
с правами только на reserve. SQL не проверяет криптографию: доверяет независимому процессу.
Это не хранение production permit, не согласование с V106 и не потребление V86.

## Проверки

Из корня проекта:

```bash
bash attestation-service/run.sh test
python3 attestation-service/test_postgres.py
```

Вторая команда проверяет 50 Identity Binding + 41 Step-up + 30 Permit Journal сценариев
на одноразовом контейнере PostgreSQL 16. Основная БД не используется. Существующий
Attestation Security CI автоматически включает расширенный Python-набор.

Из каталога backend:

```bash
./mvnw --batch-mode --no-transfer-progress \
  -Dtest=ChatExecutionPermitIssuerTest,ChatExecutionPermitVerifierTest,ChatExecutionSourceEvidenceTest,ChatExecutionIndependentEvidenceTest,ChatExecutionTrustStoreTest \
  test
```

Тесты ядра используют временные JDK Ed25519 ключи и in-memory journal double.
На машине подготовки выполнен JDK harness (19 новых тестовых методов, 25 прежних
методов Source/IndependentEvidence и 118 verifier checks). В harness извлечены точные
record-типы из Spring-классов, JUnit assertions заменены минимальными эквивалентами.
Это не Maven/JUnit/Spring приёмка. Дополнительно прошли 67 автономных attestation Java
проверок. PostgreSQL, настоящий JDBC и полный Maven/CI ещё предстоит проверить.

## HOLD: до следующего этапа

- Подтвердить замену раскрытых секретов OpenBao и `STEP-UP LIVE LAB PASS`.
- Согласовать production challenge-to-candidate контракт с durable step-up events;
  лабораторные подписи не принимаются как trusted identity/authority source.
- Реализовать доверенные источники identity/manifest/decision и внешний pin вне rollbackable БД.
- Вынести issuer в отдельную границу доверия; отдельная аутентификация, ключ PERMIT,
  ограниченная policy, TLS, аудит, запрет общего API произвольного подписания.
- Подтвердить постоянный независимый журнал, crash/restart, rollback protection и JDBC E2E.
- Выполнить интеграционную приёмку и атомарную DB-проверку непосредственно перед удалением.
  Point-in-time проверки не являются межбазовой транзакцией: изменения после проверки возможны.
- Не включать флаги удаления. V106 остаётся SEALED; V1–V110 не меняются, V111 не требуется.
