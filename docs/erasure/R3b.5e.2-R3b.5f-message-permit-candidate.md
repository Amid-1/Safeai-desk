# R3b — постоянная схема допуска V113 и криптографический контракт сообщения

**Статус:** кандидат к production-приёмке; режим SEALED, выдача и исполнение отключены.
Исходная ревизия: `08e1a6d5`. V112 уже опубликована в Git, поэтому не изменяется:
усиление оформлено следующей миграцией V113. V67/V86 не изменены.

## Назначение и границы

Система позволяет в будущем безопасно маскировать содержимое ровно одного сообщения
или ответа AI по независимому подписанному допуску. История операции должна быть
неизменяемой, привязанной к точному ресурсу и разрешению. Локальная маскировка не
доказывает физического удаления исходных данных, резервных копий или данных провайдера.

```mermaid
flowchart TD
    A["Запрос на удаление одного сообщения"] --> B["Инвентаризация / Review"]
    B --> C["Независимые доказательства"]
    C --> D["Будущий подписант"]
    D --> E["MessageExecutionPermitVerifier"]
    F["Внешний текущий trust pin"] --> E
    E --> G{"Подписи и привязка верны?"}
    G -->|Нет| H["DENIED"]
    G -->|Да| I["VERIFIED_ENVELOPE_ONLY"]
    I --> J["SEALED: стоп"]
    J -. "после отдельной приёмки" .-> K["Будущий admission gate / worker"]
    K --> L["Маскировка и журнал в одной транзакции"]
```

Java-верификатор не является выдающим разрешение сервисом и не открывает запись
в БД. Лабораторный исполнитель в `src/test/resources/erasure-pending/message-worker.sql`
не является production-миграцией. Результат VERIFIED_ENVELOPE_ONLY не означает
PERMIT к исполнению. Право на Review также не является правом на исполнение.

## 1. V113: новая постоянная схема

Файл: `backend/src/main/resources/db/migration/V113__message_erasure_signed_admission.sql`.
Flyway выполняет его в транзакции. V112 и её исходная контрольная сумма сохранены.
Миграция проверяет PostgreSQL 16, исходную V112, роль и ACL, блокирует две таблицы
на время изменения и отказывается от обновления, если в них есть данные.
Никакие подписи не синтезируются для ранее созданных строк, данные не очищаются.
Миграция и последующая ACL-проверка требуют READ COMMITTED: это исключает
устаревший снимок после ожидания блокировки. ACL дополнительно удерживает SHARE
на обеих таблицах до конца своей транзакции. Прямые внешние ключи из посторонних
таблиц, в том числе в других схемах, и FORCE ROW LEVEL SECURITY отклоняются.
Локальная инспекция JetBrains SqlAddNotNullColumn подавлена только на четырёх
DDL-операторах миграции (двух постоянных и двух свежих временных таблицах)
и двух эталонных DDL-операторах ACL. NOT NULL, запрет заполнения старых строк,
контроль отпечатков и все реальные ограничения остаются без изменений.
Это намеренное fail-closed ограничение; если обнаружены записи, нужна отдельная
согласованная миграция, а не обход проверки.

### message_admission_r3b

Сохраняются существующие поля операции, разрешения, tenant, owner, chat, message,
scope, версий полномочий, политики и удержаний, времени и отзыва. Добавлены:

| Поля | Назначение |
| --- | --- |
| deployment_id, request_id, case_id | Точное развёртывание, запрос и дело |
| reviewer_id, approver_id | Раздельные субъекты; отличны друг от друга и owner |
| case_version, review_version | Версии решения |
| reviewer_token_version, approver_token_version | Версии полномочий участников |
| intake_digest, manifest_digest, evidence_digest | SHA-256 исходных доказательств |
| trust_revision, trust_digest | Ревизия и SHA-256 снимка доверия |
| signing_key_id | Идентификатор ключа PERMIT |
| identity_nonce, manifest_nonce, decision_nonce, permit_nonce | Уникальность каждого назначения и различие внутри конверта |
| permit_signature | 64 байта подписи Ed25519 |
| permit_digest | 32 байта коммитмента полного подписанного PERMIT |

Все новые поля обязательны. Проверяются размеры, ненулевые UUID, ключевой ID,
неотрицательные версии и положительная ревизия доверия. Уникальность nonce
между всеми назначениями разных конвертов потребует отдельного durable anti-replay
при реальном выпуске; текущие UNIQUE действуют по назначению. Форматы полей
не заменяют криптографическую проверку.

### message_journal_r3b

Добавлены owner_id, request_id, permit_digest. Журнал связан с допуском новым
9-польным внешним ключом:

```text
operation_id, permit_id, tenant_id, owner_id,
chat_id, message_id, scope, request_id, permit_digest
```

Старый 6-польный FK и неизменяемость V112 сохраняются. Обычные FK на живые
ресурсы намеренно не добавлены, чтобы история не мешала дальнейшему удалению.
Реальность ресурса и актуальные версии должны проверяться рабочим gate под
блокировками. Запись LOCAL_CONTENT_MASKED сама по себе не доказывает изменения.

### SEALED и ACL

- В обеих постоянных таблицах новый BEFORE INSERT statement trigger всегда
  отклоняет запись с MESSAGE_R3B_SEALED. Это защищает также от ложной регистрации
  результата доступным runtime-путём. Даже корректная подпись не открывает gate.
- Runtime не получает табличных, колоночных или функциональных прав на допуск,
  журнал и запечатывающую функцию. Мигратор требует LOGIN, NOINHERIT, отсутствие
  SUPERUSER, BYPASSRLS, CREATEROLE, CREATEDB, REPLICATION и любого членства в обе стороны.
- Проверяются роль, точные ACL, владельцы, запрет неожиданных таблиц-потомков,
  функции, их SHA-256, триггеры и отсутствие рабочего исполнителя.
- Схема сверяется с фиксированным проверенным DDL временной эталонной модели
  (колонки, ограничения, индексы, FK, внутренние триггеры); эталон не извлекается
  из фактической схемы. Предыдущий фиксированный отпечаток V112 сохраняется.
- Числа битов tgtype описывают BEFORE/ROW/UPDATE/DELETE/TRUNCATE/INSERT;
  PostgreSQL 16 зафиксирован как целевая версия. При обновлении major требуется
  отдельное ревью каталога и регрессия восстановления.
- `reviewed-migrations.sha256`, RuntimeAclPolicy, локальная проверка ACL и
  Trusted Source Manifest согласованы с новой границей 113. Область доверия
  остаётся LAB_ONLY_NO_PERMIT.

## 2. Криптографический контракт-кандидат

`MessageExecutionPermitVerifier` — чистый Java 21, без сети, Spring, JDBC,
секретов или production side effects. Не использует протокол full-chat как
допуск на одно сообщение.

| Группа | Проверяемые поля |
| --- | --- |
| Изоляция | deploymentId, tenantId, ownerId |
| Операция | operationId, permitId, requestId, caseId |
| Ресурс | chatId, messageId, scope |
| Субъекты | ownerId, reviewerId, approverId |
| Версии | case, chat, review, owner/reviewer/approver token, auth, policy, authority, holds |
| Доказательства | intakeDigest, manifestDigest, evidenceDigest |
| Доверие | trustRevision, trustDigest, current external pin, root signature |
| Время | issuedAt, expiresAt; окно до 5 минут; снимок доверия до 1 часа |

Пять различных ключевых материалов: внешний корневой ключ и четыре ключа Ed25519
назначений IDENTITY, MANIFEST, INDEPENDENT_DECISION, PERMIT. Снимок доверия связан с
развёртыванием и внешней текущей ревизией/дайджестом. Ключи имеют keyId,
период действия и признак отзыва. PERMIT подписывает точные метаданные и подписи
остальных трёх доказательств. В пределах конверта запрещены повтор nonce и keyId,
общий материал разных ключей и корневой ключ в прикладной роли.

Домены SAFEAI_MESSAGE_ERASURE_CANDIDATE_V1 и SAFEAI_MESSAGE_ERASURE_TRUST_V1.
UUID — 16 байт, версии — signed long big endian; Instant — epoch seconds и nanos,
строго с микросекундной точностью, без округления. Допустимые строковые поля ASCII,
DataOutputStream.writeUTF с префиксом длины. SHA-256 — 32 байта; Ed25519 — 64 байта;
SPKI — 44 байта. Точный порядок задают snapshotBytes и proofBytes.
Коммитмент permit_digest — SHA-256 канонического финального proof frame и его
исходной 64-байтной подписи. Контракт подлежит независимому согласованию с signer.
Время из будущего пока запрещено (нулевой допуск на clock skew).

### Что контракт пока не делает

- expectedPermitId, Binding expected и ExternalPin должны быть получены из
  доверенного независимого источника, не из тела запроса или envelope.
- Канонизация настоящих доказательств, текущий rollback floor, актуальная
  политика доверия, KMS/подписант и связанный с БД атомарный admission gate
  ещё не интегрированы. SHA-256 не доказывает истинность исходных данных.
- Верификация повторной подписи сама по себе не резервирует операцию.
- Лабораторные строки используют синтетические значения и не являются
  подписанными production-допусками.

## 3. Регрессия и приёмка

Лабораторный SQL применяется только в disposable DB и с отдельным тестовым
исполнителем. Production schema guard не допускает его в постоянной схеме.
Тесты проверяют блокировку миграции при непустых таблицах или конкурентном lock,
privilege drift, размеры/форматы и уникальность, подмену коммитмента журнала,
защиту от ложного результата (deferred check реального ресурса и значения),
отзыв/конкурентный lock, rollback, disconnect, повтор, restore, планы запросов.
Лабораторная проверка не заменяет production gate.

| Этап | Статус |
| --- | --- |
| R3b.5e.2 | V113, ACL и тесты подготовлены; PG16/Maven acceptance требуется |
| R3b.5f | Криптографический verifier-кандидат; реальный signer, authoritative evidence и durable anti-replay предстоят |
| R3b.5g | Production worker, атомарное завершение, recheck времени/полномочий/hold, commit acknowledgement loss, crash recovery и нагрузка предстоят |
| R3b.6–R3b.8 | Backend API, UI, сквозная приёмка предстоят |
| R4–R6 | Отдельные последующие этапы |

До активного исполнения необходимы реальные тесты ротации/отзыва, смены SEALED
в рантайме, 50–100 workers, независимых tenant, конкурентных hold, миллиона
записей, аварийного PostgreSQL/JVM и неизвестного COMMIT. При неизвестном COMMIT
не повторять мутацию; проверять точный подтверждённый журнал по доверенному пути.

## 4. Как проверить

Из корня проекта после применения патча:

```bash
git diff --check
python3 -B -m unittest discover -s .github/scripts -p 'test_*.py'
python3 -B - <<'PY'
import runpy
from pathlib import Path
gate = runpy.run_path(".github/scripts/check-trusted-source-final.py")
print("PASS:", gate["verify_sources"](Path.cwd()), "trusted source files")
PY
python3 -B .github/scripts/check-flyway-migrations.py --base 08e1a6d5
```

На Java 21 и Docker, только с отдельной disposable БД:

```bash
(
  cd backend &&
  bash ./mvnw --batch-mode --no-transfer-progress \
    -Dtest=MessageExecutionPermitVerifierTest,ChatExecutionV106MigrationIT,RuntimeAclPolicyTest,DatabaseMigrationMainTest,FlywaySequentialUpgradeIT test
)
```

После — полный backend `bash ./mvnw clean verify`, Redis/attestation, независимый
Security CI, включая Gitleaks и Semgrep на новом точном коммите. Не пропускать
тесты и не менять Reviewed Findings по результату сканера автоматически.
Существующая квалификация V106:380 обновлена только для прежнего синтетического
last_key с неизменённой строкой и контекстом, с точной привязкой к новому файлу.

Локально при подготовке: 459 Python regression tests, 70 автономных JDK 21
криптографических проверок, точные reviewed source bytes и append-only Flyway.
Реальный PostgreSQL/Docker/Maven, Semgrep/Gitleaks/OSV/Trivy в среде подготовки
не запущены. Полная production-приёмка и ввод в эксплуатацию **HOLD**.
