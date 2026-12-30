# SafeAI Attestation Service

**Версия:** `0.0.1-SNAPSHOT` · **Актуализация:** 25.12.2026\
**Статус:** диагностическая лаборатория (LAB), **Production HOLD**.

Независимый компонент проверки личности, полномочий, состояния и доказательств для критических
операций необратимого удаления данных SafeAI Desk. Не является production issuer, не выдаёт
доверенный Execution Permit, не выполняет удаление и не предоставляет постоянный HTTP API.

Документ описывает снимок исходников от 25.12.2026. Наличие реализации или теста не означает
завершённую production-приёмку. Исторические результаты и прежняя редакция документации сохранены в
[ACCEPTANCE_HISTORY.md](ACCEPTANCE_HISTORY.md).

Дополнение 27.12.2026 (кандидат, не принятый release):
[Canonical independent PERMIT signer](../docs/erasure/R3a.1d.4b.3-Final-independent-permit-signer.md).
Новые offline-проверки обязательны; реальная интеграционная и production-приёмка остаются открытыми.

## Содержание

- [1. Быстрый старт](#1-быстрый-старт)
- [2. Архитектура](#2-архитектура)
- [3. Структура и компоненты](#3-структура-и-компоненты)
- [4. Контракты backend](#4-контракты-backend)
- [5. База данных и миграции](#5-база-данных-и-миграции)
- [6. Сборка и тестирование](#6-сборка-и-тестирование)
- [7. Диагностические сценарии](#7-диагностические-сценарии)
- [8. Docker и CI](#8-docker-и-ci)
- [9. IntelliJ IDEA](#9-intellij-idea)
- [10. Модель безопасности](#10-модель-безопасности)
- [11. Границы готовности](#11-границы-готовности)

## 1. Быстрый старт

Работать из корня полного репозитория `SafeAI-Desk`, а не из отдельно распакованного архива модуля.
На macOS можно выбрать установленный JDK 21 командой
`export JAVA_HOME=$(/usr/libexec/java_home -v 21)` и `export PATH="$JAVA_HOME/bin:$PATH"`.

```bash
java -version
bash attestation-service/run.sh test
bash attestation-service/run.sh --help
```

Автономные проверки не требуют запущенных PostgreSQL, Keycloak, OpenBao или backend. Нужны JDK 21 и
пять исходных контрактов backend. Для Maven требуется также `backend/mvnw`.

```bash
bash attestation-service/maven.sh clean package
java -jar attestation-service/target/safeai-attestation-lab.jar --help
```

Ожидаемая справка:

```text
check <candidate.properties> : local metadata diagnostic only; no evidence or permit
```

Процесс завершится. Это штатное поведение CLI. Не нужно запускать его вместе с backend для
регистрации, авторизации, работы с организациями или чатами. Не публиковать порты и не добавлять
лабораторию в production Compose.

## 2. Архитектура

Backend остаётся владельцем бизнес-операций. Attestation отделяет независимые проверки от обычного
JWT/RBAC. Сборка отдельная, без Spring Boot; исходные контракты backend используются на этапе
компиляции.

```mermaid
flowchart TD
  B[Backend: V110 / V111] --> A[Independent admission]
  A --> I[Identity and step-up]
  I --> R[(Attestation DB V1-V8)]
  R --> C[Intent and committed receipt]
  C --> E[Source Evidence V3]
  E --> S[Semantic checks and revalidation]
  S --> J[Isolated issuer and journal]
  J -. future integration .-> G[Execution gate: HOLD]
```

Внешние источники: Keycloak для Step-up, OpenBao Transit для подписи,
Independent Trust и External Witness для проверки доверенного состояния.
Схема группирует этапы логически, не задаёт точный порядок вызовов.

Схема логическая: стрелки отражают контракты и лабораторные сценарии, а не единый запущенный
HTTP-процесс. Браузерный Step-up остаётся отдельным синтетическим probe с legacy consume_pair.
Persistent Witness реализован в тестовом контуре; наличие verifier не означает наличие production
witness endpoint.

Основные уровни: identity binding и повторное чтение authority; одноразовая дополнительная
аутентификация; неизменяемый Intent и атомарная Receipt; независимое чтение inventory и trust;
криптографическое связывание Source Evidence V3; независимая admission и семантическая проверка;
повторные проверки на RESERVATION, PRE_SIGN, POST_SIGN, OUTCOME_CONFIRMATION; изолированный issuer и
журнал результата. Диагностические результаты не дают права на execution.

## 3. Структура и компоненты

Дерево соответствует Project View в IntelliJ IDEA. Пакеты Java показаны компактно.
`target/` и `.iml` — локальные артефакты, а не исходники.
`ACCEPTANCE_HISTORY.md` — добавляемый документ.

```text
attestation-service/
├── lab/
│   └── issuer-core/
│       └── ru/safeai/
│           ├── attestation/
│           │   └── LabIssuerCoreTransit.java
│           └── gateway/
│               └── erasure/
│                   ├── LabPermitDurableJournalProbe.java
│                   ├── LabPermitIssuerCoreProbe.java
│                   ├── LabSigningJournalHardeningTest.java
│                   └── LabSigningOutcomeJournal.java
├── sql/
│   └── bootstrap/
│       ├── bootstrap-roles.sql
│       └── upgrade-v5-receipt-reader.sql
├── src/
│   ├── main/
│   │   ├── java/
│   │   │   └── ru.safeai.attestation/
│   │   │       ├── AttestationLabMain.java
│   │   │       ├── IdentityBindingService.java
│   │   │       ├── IndependentTrustReader.java
│   │   │       ├── JdbcCommittedReceiptReader.java
│   │   │       ├── JdbcIdentityRegistry.java
│   │   │       ├── JdbcInventorySource.java
│   │   │       ├── JdbcPersistentIntentLab.java
│   │   │       ├── JdbcStepUpLab.java
│   │   │       ├── LabBrowserOidc.java
│   │   │       ├── LabCandidateHandoff.java
│   │   │       ├── LabCryptographicEvidenceV3.java
│   │   │       ├── LabEd25519.java
│   │   │       ├── LabEvidence.java
│   │   │       ├── LabExternalTrustWitness.java
│   │   │       ├── LabHttp.java
│   │   │       ├── LabIndependentAdmission.java
│   │   │       ├── LabPermitTransit.java
│   │   │       ├── LabSigningRevalidation.java
│   │   │       ├── LabSourceAdmissionContract.java
│   │   │       ├── LabSourceEvidenceV3.java
│   │   │       ├── LabTransitSigner.java
│   │   │       ├── LabTrustedSemanticEvidence.java
│   │   │       ├── LocalDataSource.java
│   │   │       ├── StepUpLabMain.java
│   │   │       ├── StepUpOidc.java
│   │   │       └── StrictJson.java
│   │   └── resources/
│   │       └── db/migration/
│   │           ├── V1__identity_binding.sql
│   │           ├── V2__step_up.sql
│   │           ├── V3__permit_issuance.sql
│   │           ├── V4__persistent_intent.sql
│   │           ├── V5__signing_outcome.sql
│   │           ├── V6__persistent_receipt_reader.sql
│   │           ├── V7__signing_confirmation_hardening.sql
│   │           └── V8__committed_mfa_event_reader.sql
│   └── test/
│       └── java/
│           └── ru.safeai.attestation/
│               ├── AttestationHardeningChecks.java
│               ├── AttestationRegressionTest.java
│               ├── IdentityBindingServiceTest.java
│               ├── IndependentTrustReaderTest.java
│               ├── JdbcCommittedReceiptReaderTest.java
│               ├── LabCandidateHandoffTest.java
│               ├── LabCommittedReceiptJdbcIT.java
│               ├── LabCryptographicEvidenceV3Test.java
│               ├── LabEvidenceSignerFixture.java
│               ├── LabExternalTrustWitnessTest.java
│               ├── LabFullLiveSigningIT.java
│               ├── LabIndependentAdmissionTest.java
│               ├── LabIndependentInventoryTest.java
│               ├── LabInventoryV111JdbcIT.java
│               ├── LabIsolatedTransit.java
│               ├── LabLiveWitnessIT.java
│               ├── LabPermitOpenBaoBoundaryTest.java
│               ├── LabPersistentIntentTest.java
│               ├── LabPersistentWitness.java
│               ├── LabPersistentWitnessTest.java
│               ├── LabSigningRevalidationTest.java
│               ├── LabSourceAdmissionContractTest.java
│               ├── LabSourceEvidenceV3JdbcIT.java
│               ├── LabSourceEvidenceV3Test.java
│               ├── LabTrustedContextTest.java
│               ├── LabTrustedSemanticEvidenceTest.java
│               ├── LabTrustFixture.java
│               ├── LabWitnessRestoreIT.java
│               └── StepUpLabTest.java
├── .gitignore
├── ACCEPTANCE_HISTORY.md
├── candidate.example.properties
├── Dockerfile
├── Dockerfile.dockerignore
├── lab_migrations.py
├── maven.sh
├── pom.xml
├── README.md
├── run.sh
├── safeai-attestation-lab.iml
├── stepup_live_lab.py
├── target/
├── test_inventory_v111_e2e.py
├── test_permit_openbao.py
├── test_postgres.py
└── verify_package.py
```

### Основные Java-классы

- **`AttestationLabMain`** — Одноразовый metadata CLI; `--help`, `check`.
- **`IdentityBindingService`** — Сверка привязок участников, authority и версий с повторным чтением.
- **`IndependentTrustReader`** — Проверка подписанного trust snapshot и независимого pin.
- **`JdbcCommittedReceiptReader`** — Независимое чтение committed receipt через V6 SQL API.
- **`JdbcIdentityRegistry`** — JDBC-реестр активных привязок.
- **`JdbcInventorySource`** — Чтение независимого inventory V111, проверка состава и версий.
- **`JdbcPersistentIntentLab`** — Регистрация Intent и атомарное погашение с Receipt.
- **`JdbcStepUpLab`** — Challenge, события и погашение Step-up.
- **`LabBrowserOidc`** — Браузерный Authorization Code / PKCE.
- **`LabCandidateHandoff`** — Канонический Intent, Candidate и проверка актуальности.
- **`LabCryptographicEvidenceV3`** — Подписанные commitments и цепочки Source Evidence V3.
- **`LabEd25519`** — Проверка Ed25519 и форматов ключей/подписей.
- **`LabEvidence`** — Канонический синтетический контекст и диагностическое evidence.
- **`LabExternalTrustWitness`** — Verifier свежего подписанного ответа независимого witness;
  отдельный ключ и challenge.
- **`LabHttp`** — Ограниченный HTTP-клиент лаборатории.
- **`LabIndependentAdmission`** — Независимое повторное чтение receipt, authority, inventory и
  времени.
- **`LabPermitTransit`** — Диагностическая граница Transit для handoff.
- **`LabSigningRevalidation`** — Повторная проверка на четырёх signing checkpoints.
- **`LabSourceAdmissionContract`** — Контракт допуска на основании source evidence.
- **`LabSourceEvidenceV3`** — Подготовка канонического кандидата Source Evidence V3.
- **`LabTransitSigner`** — Адаптер OpenBao Transit.
- **`LabTrustedSemanticEvidence`** — Сопоставление подписанного evidence с независимо наблюдаемым
  состоянием.
- **`LocalDataSource`** — Ограниченный локальный JDBC DataSource.
- **`StepUpLabMain`** — Интерактивная точка входа Step-up probe.
- **`StepUpOidc`** — Проверка OIDC ID token и claims.
- **`StrictJson`** — Строгий разбор JSON.

### Детали базовых компонентов

#### AttestationLabMain
Точка входа диагностического JAR. Принимает `--help` или `check <candidate.properties>`.
В режиме `check` читает конфигурацию без паролей, проверяет UUID и отдельные локальные
JDBC endpoints, запрашивает два пароля через интерактивную консоль и создаёт
`IdentityBindingService`. Разные порты не доказывают физическую изоляцию БД.
Возвращает код 0 для совпадения метаданных, 2 при отказе. Никакие разрешения не выдаёт.

#### JdbcIdentityRegistry
Использует `identity_binding.read_pair(?,?)` через подготовленный запрос.
Проверяет autocommit, количество и принадлежность строк, NULL, UUID и согласованность
registry epoch. SQL timeout 5 секунд. Не читает таблицы напрямую и не регистрирует
пользователей. Закрывает JDBC-ресурсы через try-with-resources.

#### LabBrowserOidc
Создаёт случайные state и PKCE verifier, использует SHA-256 challenge, фиксированный
Keycloak client и временный HTTP callback на `127.0.0.1:18882`. Проверяет Host,
маршрут, метод, state, issuer и уникальность параметров. Запрашивает fresh login
и ACR 2, обменивает authorization code на токен и передаёт его `StepUpOidc`.
Ограничивает ожидание браузера и закрывает callback server. Не является постоянным API.

#### LabEd25519
Общий криптографический код для двух адаптеров: разбирает raw Ed25519 public pin,
проверяет канонический Base64 и длину ключа/подписи, формирует Transit-запрос,
проверяет ответ `vault:v1:` локально. Не содержит приватных ключей и сетевого
выбора произвольного ключа. Домены и полномочия identity/permit остаются раздельными.

#### LabHttp
HTTP-клиент с точным allowlist URL, методов, content type и допустимых токенов.
Не использует proxy, redirects или глобальные CookieHandler/Authenticator.
Connect timeout 3 с, read timeout 4 с, тело запроса и ответа до 128 KiB.
Эти ограничения не эквивалентны строгому общему deadline всего HTTP-вызова.

#### LocalDataSource
Разрешает только канонические URL вида `jdbc:postgresql://127.0.0.1:PORT/database`.
Порт 1–65535, без ведущих нулей и query options. Проверяет логин и пароль,
отклоняет пустые и NUL-содержащие credentials. Connect timeout 5 с, socket timeout 6 с.
`sslmode=disable` допустим исключительно для данного loopback lab, не для production.
Нет пула соединений и production credential provider.

#### StepUpOidc
Проверяет RS256, kid и параметры RSA из JWKS, подпись, точный issuer, subject,
audience, azp при наличии, nonce, ACR, auth_time, iat, exp и nbf при наличии.
Отклоняет подмену алгоритма и внедрение ключа через заголовки. Принимает только
канонический Base64URL, целочисленные claims времени и свежее challenge.
`Verified` создаётся только после успешной проверки; хранит subject, время и хеши.
ACR 2 имеет смысл только в рамках независимо проверенной политики конкретного realm.

#### StrictJson
JSON-парсер для ограниченного лабораторного протокола. Проверяет UTF-8,
максимальный размер, вложенность, дублирующиеся поля (включая escaped keys),
строки, surrogate pairs и синтаксис чисел. Отклоняет лишние данные за объектом.
Не заменяет полноценную JSON Schema или валидацию OIDC claims.

### Изолированный issuer core

- **`LabIssuerCoreTransit.java`** — Transit-адаптер изолированного issuer probe.
- **`LabPermitIssuerCoreProbe.java`** — Проверка actual issuer core на лабораторных источниках.
- **`LabPermitDurableJournalProbe.java`** — Durable journal, outcome и crash-сценарии.
- **`LabSigningOutcomeJournal.java`** — JDBC-граница журнала подписания.
- **`LabSigningJournalHardeningTest.java`** — Тесты транзакционных границ и подтверждения.

Не переносить эти файлы в `src/main/java`: специальные runner компилируют их отдельно. Не включать
probes в runtime JAR.

### Тестовые классы

- `AttestationHardeningChecks` — JDBC, HTTP allowlist, callback, UUID, время и JSON.
- `AttestationRegressionTest` — JUnit-обёртка автономных наборов.
- `IdentityBindingServiceTest` — Привязки, отзыв, epoch, ошибки authority и время.
- `IndependentTrustReaderTest` — Проверка trust snapshot и независимого pin.
- `JdbcCommittedReceiptReaderTest` — Проверка контракта чтения committed receipt.
- `LabCandidateHandoffTest` — Intent, handoff, replay и изменение состояния.
- `LabCommittedReceiptJdbcIT` — Интеграционный probe.
- `LabCryptographicEvidenceV3Test` — Криптографические commitments и цепочки V3.
- `LabEvidenceSignerFixture` — Тестовый вспомогательный компонент.
- `LabExternalTrustWitnessTest` — Свежесть, подпись и challenge внешнего witness.
- `LabFullLiveSigningIT` — Интеграционный probe.
- `LabIndependentAdmissionTest` — Независимый допуск и повторное чтение источников.
- `LabIndependentInventoryTest` — Проверка независимого inventory и manifest.
- `LabInventoryV111JdbcIT` — Интеграционный probe.
- `LabIsolatedTransit` — Тестовый вспомогательный компонент.
- `LabLiveWitnessIT` — Интеграционный probe.
- `LabPermitOpenBaoBoundaryTest` — Граница подписи OpenBao.
- `LabPersistentIntentTest` — Канонизация, JDBC и подмена Receipt.
- `LabPersistentWitness` — Тестовый вспомогательный компонент.
- `LabPersistentWitnessTest` — Проверка постоянного witness.
- `LabSigningRevalidationTest` — Повторная проверка состояния при signing.
- `LabSourceAdmissionContractTest` — Контракт допуска по source evidence.
- `LabSourceEvidenceV3JdbcIT` — Интеграционный probe.
- `LabSourceEvidenceV3Test` — Канонизация V3 и отрицательные сценарии.
- `LabTrustFixture` — Тестовый вспомогательный компонент.
- `LabTrustedContextTest` — Проверка доверенного контекста.
- `LabTrustedSemanticEvidenceTest` — Семантическая сверка подписанных доказательств.
- `LabWitnessRestoreIT` — Интеграционный probe.
- `StepUpLabTest` — OIDC claims, RSA, Ed25519, JSON и контекст.

### Скрипты и конфигурация

- **`run.sh`** — Строгая автономная компиляция и CLI.
- **`maven.sh`** — Wrapper соседнего backend с POM лаборатории.
- **`pom.xml`** — Сборка, зависимости, JUnit, JaCoCo, Flyway plugin, verify.
- **`lab_migrations.py`** — Общий runner миграций disposable PostgreSQL.
- **`test_postgres.py`** — SQL, ACL, транзакции, Flyway, JDBC integration.
- **`test_permit_openbao.py`** — Offline/live границы подписи, issuer и журнал.
- **`test_inventory_v111_e2e.py`** — Двухбазовый backend/attestation E2E.
- **`stepup_live_lab.py`** — Интерактивный OIDC/OpenBao probe.
- **`verify_package.py`** — Контроль контрактов, JAR, runtime и CLI.
- **`candidate.example.properties`** — Синтетический пример, без credentials.
- **`Dockerfile`, `Dockerfile.dockerignore`** — Сборка и ограничение контекста образа.

`target/`, `__pycache__/`, `__MACOSX/` и IDE metadata не являются исходниками. Не удалять SQL,
probes или тесты. Правила `.gitignore` необходимо сверить в полном репозитории: файл отсутствует в
снимке.

## 4. Контракты backend

Из `backend/src/main/java/ru/safeai/gateway/erasure/` используются:

- `ChatExecutionPermitVerifier.java` — Binding, Envelope и verifier contract.
- `ChatExecutionAuthorityReader.java` — V110 authority observation.
- `ChatExecutionFrozenManifest.java` — контракт frozen manifest.
- `ChatExecutionTrustStore.java` — trust snapshot и external pin.
- `../chat/service/ChatErasureLimits.java` — общие ограничения erasure.

Maven Antrun на `generate-sources` копирует пять исходников в `target/generated-sources/contracts`,
Build Helper регистрирует source root. `run.sh` компилирует оригиналы напрямую. `verify_package.py`
проверяет совпадение байтов. Не создавать ручные копии и не коммитить generated sources. Отдельный
JAR не означает автономный checkout. Issuer probes дополнительно используют исходники и сборку
backend.

## 5. База данных и миграции

Выделенная `safeai_attestation_lab`, PostgreSQL 16. Не применять миграции в основной БД SafeAI.
V110/V111 относятся к backend и не входят в Flyway лаборатории.

- **`V1__identity_binding.sql`** — Identity registry, proposals, bindings, revocations, epoch.
- **`V2__step_up.sql`** — Challenge, events, одноразовое погашение.
- **`V3__permit_issuance.sql`** — Reservations и уникальные used_refs.
- **`V4__persistent_intent.sql`** — Неизменяемые intents и receipts.
- **`V5__signing_outcome.sql`** — Signing starts/outcomes, подтверждение и reconciliation.
- **`V6__persistent_receipt_reader.sql`** — Read-only committed receipt API и отдельная роль reader.
- **`V7__signing_confirmation_hardening.sql`** — Усиление ACL, дедлайнов, блокировок и подтверждения
  signing.
- **`V8__committed_mfa_event_reader.sql`** — Независимая read-only проекция exact committed MFA events; отдельная роль.

Bootstrap: `sql/bootstrap/bootstrap-roles.sql` для чистого disposable стенда;
`upgrade-v5-receipt-reader.sql` для отдельного reviewed перехода существующего V5 lab перед V6. Не
использовать bootstrap повторно как универсальный upgrade. Для существующего V7 lab: отдельный
`upgrade-v7-mfa-event-reader.sql` после backup и проверки истории Flyway V1–V7.

Flyway 12.4.0, история `attestation_history.flyway_schema_history`. `cleanDisabled=true`,
`baselineOnMigrate=false`, `createSchemas=false`, `validateOnMigrate=true`, `outOfOrder=false`,
`mixed=false`. DDL не входит в runtime JAR. V1–V8 неизменяемы после применения; следующее изменение
— новая миграция V9 после review. Не исправлять checksum вручную.

### Таблицы

- **`identity_binding`** — Таблица: `registry_state`; Назначение: Глобальная версия реестра (epoch).
- **`identity_binding`** — Таблица: `audit_refs`; Назначение: Уникальные ссылки на внешние
  согласования.
- **`identity_binding`** — Таблица: `proposals`; Назначение: Неизменяемые предложения привязок.
- **`identity_binding`** — Таблица: `bindings`; Назначение: История утверждённых привязок.
- **`identity_binding`** — Таблица: `revocations`; Назначение: История отзывов.
- **`step_up_lab`** — Таблица: `challenges`; Назначение: Одноразовые запросы подтверждения.
- **`step_up_lab`** — Таблица: `events`; Назначение: Проверенные события с хешами nonce/token.
- **`step_up_lab`** — Таблица: `consumptions`; Назначение: Записи однократного погашения пары
  событий.
- **`permit_issuance_lab`** — Таблица: `reservations`; Назначение: Резервации выдачи и канонический
  digest.
- **`permit_issuance_lab`** — Таблица: `used_refs`; Назначение: Глобально уникальные ссылки
  резерваций.
- **`persistent_intent_lab`** — Таблица: `intents`; Назначение: Канонические байты Intent и его
  контекста.
- **`persistent_intent_lab`** — Таблица: `receipts`; Назначение: Квитанции погашения, связанные с
  Intent.
- **`permit_issuance_lab`** — Таблица: `signing_starts`; Назначение: Начало попытки подписания.
- **`permit_issuance_lab`** — Таблица: `signing_outcomes`; Назначение: Зафиксированный результат
  попытки.

### Роли

- **`safeai_idbind_owner`** — Владелец DDL, NOLOGIN.
- **`safeai_attestation_migrator`** — Временный migration login, явный SET ROLE, затем NOLOGIN.
- **`safeai_idbind_proposer`** — Предложение и отзыв привязки.
- **`safeai_idbind_approver`** — Проверка предложения, утверждение и отзыв.
- **`safeai_idbind_reader`** — Чтение активной пары.
- **`safeai_stepup_lab`** — Challenge, event, consume.
- **`safeai_intent_lab`** — Регистрация Intent.
- **`safeai_permit_reserver`** — Резервация permit.
- **`safeai_permit_outcome_writer`** — Начало/завершение signing.
- **`safeai_permit_outcome_verifier`** — Независимое подтверждение результата.
- **`safeai_permit_reconciler`** — Ограниченное reconciliation и discovery.
- **`safeai_receipt_reader`** — Чтение committed receipt через V6.
- **`safeai_mfa_event_reader`** — Чтение exact committed MFA pair через V8; без доступа к V6.

Bootstrap создаёт 13 ролей NOLOGIN/NOINHERIT без административных привилегий. Runtime-доступ только
через предусмотренные функции; временные LOGIN выдаются runner в disposable среде. Не объединять
роли ради удобства. Точные GRANT и сигнатуры определяются SQL, а не этой таблицей.

### SQL API

**V1**

- `identity_binding.reject_mutation`
- `identity_binding.assert_actor`
- `identity_binding.require_durable_write`
- `identity_binding.propose`
- `identity_binding.approve`
- `identity_binding.revoke`
- `identity_binding.inspect_proposal`
- `identity_binding.read_pair`
**V2**

- `step_up_lab.assert_actor`
- `step_up_lab.current_epoch`
- `step_up_lab.start_challenge`
- `step_up_lab.record_event`
- `step_up_lab.consume_pair`
**V3**

- `permit_issuance_lab.reserve`
**V4**

- `persistent_intent_lab.assert_actor`
- `persistent_intent_lab.register_intent`
- `persistent_intent_lab.consume`
**V5**

- `permit_issuance_lab.assert_signing_acl`
- `permit_issuance_lab.begin_signing`
- `permit_issuance_lab.finish_signing`
- `permit_issuance_lab.reconcile_signing`
- `permit_issuance_lab.confirm_signing_start`
- `permit_issuance_lab.confirm_verified_outcome`
- `permit_issuance_lab.find_expired_signing_attempts`
**V6**

- `persistent_intent_lab.read_committed_receipt`
**V7**

- `permit_issuance_lab.assert_signing_acl`
- `permit_issuance_lab.reserve`
- `permit_issuance_lab.begin_signing`
- `permit_issuance_lab.finish_signing`
- `permit_issuance_lab.confirm_signing_start`
- `permit_issuance_lab.confirm_verified_outcome`

**V8**

- `persistent_intent_lab.read_committed_mfa_events`

V8 не заменяет V6, проверку подписанного MFA policy, внешнего IdP или независимый KMS.
В V7 переопределены существующие функции; использовать актуальное определение после всех миграций.
V6 reader не заменяет запись Receipt и не является signer credential. V7 проверяет подтверждения с
учётом живых блокировок и истечения окна. Не считать неопределённый commit разрешением повторить
signing.

## 6. Сборка и тестирование

- **JDK** — 21; Maven Enforcer допускает диапазон `[21,22)`.
- **Maven** — Wrapper backend; диапазон `[3.9,4)`.
- **PostgreSQL JDBC** — Согласованная версия 42.7.15.
- **Python** — Python 3.10+ (рекомендуется 3.12), стандартная библиотека; pip-зависимости для этих runner-скриптов не требуются.
- **Docker** — Для SQL integration и проверки контейнерного образа.
- **PostgreSQL** — 16; лабораторный образ pgvector 0.8.7.
- **Keycloak / OpenBao** — Keycloak для интерактивного Step-up; OpenBao также для отдельных signing
  live probes.

Команды ниже выполняются из корня `SafeAI-Desk`, если не указано иное.

```bash
java -version
python3 --version
bash attestation-service/maven.sh --version
```

### Python SDK в IntelliJ IDEA (Java SDK остаётся 21)

Если IDE не видит даже `os`, `pathlib` или `subprocess`, сначала проверьте
локальный интерпретатор, а не изменяйте импорты:

```bash
python3 -c 'import sys, os, pathlib, subprocess, typing; print(sys.version); print(sys.executable)'
python3 -m venv .venv
.venv/bin/python -m compileall -q attestation-service
.venv/bin/python -m unittest discover -s .github/scripts -p 'test_attestation_ci.py' -v
```

Включите Python plugin и добавьте существующий Python SDK из
`.venv/bin/python` (File → Project Structure → SDKs). Назначьте его
Python-модулю или Python facet/настройкам интерпретатора вашей версии IDE;
не заменяйте JDK Java/Maven-модулей. Локальный путь и настройки IDE не
коммитятся. Если весь проект уже имеет рабочий Python SDK, вместо создания
нового окружения используйте его. `.venv/` исключён из Git.

SQL dialect для лабораторных Python-строк — PostgreSQL. Источники данных
настраивайте только на отдельную disposable БД с V1–V8 и Flyway history;
не на production. Flyway создаёт `attestation_history.flyway_schema_history`
при миграции, поэтому без схемы IDE не может разрешить историю и её колонки.
В динамических SQL f-строках IDE не всегда может восстановить полный запрос.
Отрицательные тесты намеренно содержат неправильные комбинации аргументов,
запрещённые UPDATE/DELETE и мутации ACL: их корректность определяется
точным SQLSTATE, проверкой неизменности данных и реальным PostgreSQL suite,
а не отсутствием IDE-подсветки. Не отключайте инспекции глобально и не
меняйте эти запросы ради устранения предупреждений.

### Автономная сборка

```bash
bash attestation-service/run.sh test
bash attestation-service/run.sh --help
```

Компиляция выполняется через `javac --release 21 -Xlint:all -Werror` во временном
каталоге, который удаляется при завершении скрипта. JDBC jar не нужен для offline
тестов, но требуется для реальных JDBC CLI. `SAFEAI_ATTESTATION_JDBC_JAR` задаёт
путь к проверенному локальному драйверу, если он отличается от Maven cache.

### Maven

```bash
bash attestation-service/maven.sh generate-sources
bash attestation-service/maven.sh clean test
bash attestation-service/maven.sh clean package
```

`clean test` выполняет Java/JUnit; `package` дополнительно собирает JAR и runtime
библиотеки. SQL integration выполняется на фазе `integration-test`, а полная
проверка упаковки и отчёт JaCoCo — на `verify`.

`pom.xml` фиксирует версии Maven-плагинов; в исходном Packaging используются
JUnit Jupiter 5.13.4 и JaCoCo 0.8.16. Версия JDBC должна совпадать в POM backend,
POM Attestation, `run.sh` и `verify_package.py`. Обновление версии требует
регрессии обоих приложений и нового сканирования зависимостей.

```bash
bash attestation-service/maven.sh dependency:tree \
  -Dincludes=org.postgresql:postgresql
```

Ожидаем `org.postgresql:postgresql:jar:42.7.15:runtime`. Не добавлять Tomcat и
Spring Boot в Attestation только ради оформления Maven-модуля.

### Матрица проверок

- **`bash attestation-service/run.sh test`** — 17 автономных наборов, JDK и контракты.
- **`bash attestation-service/maven.sh clean test`** — JUnit regression.
- **`bash attestation-service/maven.sh clean package`** — JAR и runtime lib.
- **`bash attestation-service/maven.sh clean verify`** — Java, disposable PostgreSQL, Flyway, JDBC
  V3, receipt JDBC и packaging; Docker.
- **`python3 attestation-service/verify_package.py`** — После package, с актуальными оригиналами
  backend.
- **`python3 attestation-service/test_permit_openbao.py --offline`** — Изолированный issuer и
  journal probes; полный backend и Maven.
- **`python3 attestation-service/test_permit_openbao.py --live`** — Offline плюс реальные disposable
  OpenBao/PostgreSQL; Docker.
- **`python3 attestation-service/stepup_live_lab.py`** — Интерактивный OIDC probe после закрытия
  блокеров.

`clean verify` не заменяет отдельные OpenBao live, браузерный Step-up и V111 E2E. Для SQL runner
отдельно доступны `--flyway`, `--jdbc-v3` (требует `--flyway` и собранные тестовые классы),
`--image`, `--java`. Использовать закреплённый образ из POM. Не запускать одновременно сборки,
очищающие общий target.

### Результаты снимка

В архивном Surefire XML: 17 тестов, 0 failures, 0 errors, 0 skipped; 1 296 внутренних проверок по
PASS-маркерам. Это архивный результат, не свежая приёмка текущего Git SHA. Подробности и
исторические отчёты — в [ACCEPTANCE_HISTORY.md](ACCEPTANCE_HISTORY.md).

Отчёты: `target/surefire-reports/`, `target/site/jacoco/`; JAR: `target/safeai-attestation-lab.jar`,
зависимости: `target/lib/`. Не распространять JAR без необходимых runtime библиотек. JaCoCo coverage
не равнозначен доказательству безопасности.

### V111 E2E

```bash
python3 attestation-service/test_inventory_v111_e2e.py <fixture> <driver> <java_home>
```

Это сигнатура, не готовая команда для копирования. Fixture должен быть `fixture.properties` внутри
временного `safeai-v111-e2e-*`, backend URL — loopback к `safeai_v106_disposable`, driver —
`postgresql-42.7.15.jar`. Runner требует отдельные disposable credentials
`SAFEAI_V111_AUTHORITY_PASSWORD` и `SAFEAI_V111_INVENTORY_PASSWORD`. Запускать через штатный backend
fixture runner; его точный путь не подтверждён снимком. Не подставлять реальные базы и пароли.
Проверяются V110/V111, receipt, trust/witness, signing revalidation, crash/restore и изоляция.
Полная команда родительского runner требует сверки в репозитории.

## 7. Диагностические сценарии

### Metadata assessment (реализованный CLI)

```mermaid
flowchart TD
  A[CLI: Binding] --> B[Read identity pair]
  B --> C[Observe V110 authority]
  C --> D[Read identity pair again]
  D --> E{Current state matches?}
  E -->|Yes| F[METADATA_MATCH_ONLY]
  E -->|No| G[DENIED]
```

Сравниваются участники, организация, версии case/resource/review, hold revision,
версии токенов, policy/authority epochs и intake digest. Любое несоответствие,
недоступный источник или истечение окна ведут к отказу. Две отдельные БД не дают
атомарной транзакции между ними: отзыв после последнего чтения остаётся риском.

### Live Step-up (синтетическая диагностика)

```mermaid
flowchart TD
  A[Owner challenge] --> B[Keycloak: owner login]
  B --> C[Verify token and record event]
  C --> D[Approver challenge]
  D --> E[Keycloak: approver login]
  E --> F[Verify token and record event]
  F --> G[Check registry and consume pair]
  G --> H[OpenBao: diagnostic signature]
  H --> I[Verify pin, signature and time]
  I --> J[Recheck registry]
  J --> K[Diagnostic PASS or DENIED]
```

В схеме токен проверяется локально в Java; Keycloak выдаёт ID token, а не
готовое доверенное доказательство SafeAI. В текущем live probe используется
синтетический Binding и legacy consume_pair; Persistent Intent здесь не подключён.

### Persistent Intent, evidence и signing

Intent регистрируется до challenge; после двух событий формируется атомарная Receipt. Candidate и
Source Evidence V3 проверяются с независимыми authority/inventory/trust источниками. Cryptographic
Evidence V3 связывает подписанные commitments; independent admission и semantic evidence не
заменяются одной проверкой подписи. External witness использует отдельный ключ, свежий challenge и
независимо измеряемый head. Signing revalidation проверяет состояние на четырёх checkpoints.
Изолированные probes проверяют журнал и результат подписи, не выпуская production PERMIT.

- **Metadata assessment** — До 15 секунд, верхняя граница исключительная.
- **Каждый OIDC challenge** — До 120 секунд.
- **OIDC token lifetime** — Не более 300 секунд по валидатору.
- **Intent** — До 300 секунд и не дольше grant.
- **Candidate** — До 120 секунд и не дольше Intent.
- **Source deadline** — До 15 секунд после consumption, не дольше Intent.
- **Diagnostic signature** — Только в действующем машинном окне.

Секундная точность auth_time учитывается при регистрации Intent. Сроки проверяются
до и после чувствительных операций. Увеличивать TTL или убирать проверку свежести
ради прохождения тестов нельзя. Человеческое окно и машинное окно разделены.

### Канонические домены

- **`SAFEAI_LAB_SYNTHETIC_OPERATION_V1`** — Полный контекст операции.
- **`SAFEAI_LAB_PREAUTH_INTENT_V1`** — Неизменяемое намерение до аутентификации.
- **`SAFEAI_LAB_STEP_UP_DIAGNOSTIC_V1`** — Диагностическое identity evidence.
- **`SAFEAI_LAB_PERMIT_HANDOFF_DIAGNOSTIC_V1`** — Диагностический handoff.

Канонизация использует DataOutputStream и SHA-256, фиксированный порядок полей,
UUID, версии и временные значения. Эталонные хеши проверяются тестами Java и
согласованы с Python-фикстурами. Lab-домены не должны приниматься production verifier.

Дополнительные домены в исходниках: `SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE`,
`SAFEAI_LAB_SOURCE_EVIDENCE_V3_TRUSTED_CONTEXT_CANDIDATE`,
`SAFEAI_LAB_SOURCE_EVIDENCE_V3_SIGNED_COMMITMENT_V1`, `SAFEAI_LAB_SOURCE_EVIDENCE_V3_CHAIN_LINK_V1`,
`SAFEAI_EXTERNAL_TRUST_WITNESS_LAB_V1`. Не смешивать домены с production. Для точных временных
границ каждого нового контракта использовать соответствующий класс и SQL.

### Metadata CLI

```bash
bash attestation-service/run.sh --help
```

После независимого provisioning двух выделенных источников:

```bash
bash attestation-service/run.sh check /path/to/candidate.properties
```

Использовать синтетические данные из `candidate.example.properties` как пример.
Адреса registry/authority должны быть loopback с разными портами, registry —
`safeai_attestation_lab`. Пароли вводятся скрыто в терминале, не в properties.
Не активировать доступ к постоянной БД SafeAI ради успешного результата.

### Keycloak и OpenBao live probe

Предварительно необходимы проверенная конфигурация realm, два отдельных тестовых
аккаунта, подтверждённая WebAuthn/LoA policy и завершённая замена скомпрометированных
секретов OpenBao. Пока ротация не подтверждена, live probe остаётся HOLD.

- **`http://localhost:18881/realms/safeai-erasure-lab`** — Фиксированный issuer.
- **`safeai-erasure-lab`** — OIDC client ID.
- **`http://localhost:18882/callback`** — Зарегистрированный redirect URI.
- **`127.0.0.1:18882`** — Временный callback server.
- **`127.0.0.1:18200`** — OpenBao Transit.
- **`127.0.0.1:<random-port>`** — Disposable PostgreSQL для live probe.

Только Authorization Code + PKCE S256, новый state/nonce, prompt=login,
max_age=0, ACR 2. Проверять policy realm независимо от токена. Использовать
отдельные браузерные сессии для двух пользователей или завершить прежнюю SSO.

После закрытия блокеров, из интерактивного терминала:

```bash
python3 attestation-service/stepup_live_lab.py
```

По умолчанию runner использует закреплённый PostgreSQL-образ.
Скрипт требует явного ввода `LAB`, затем двух различных Subject UUID.
Создаёт синтетическую организацию, привязки и одноразовые DB credentials.
Java запрашивает отдельно полученный raw Ed25519 public pin (32 байта, Base64)
ключа `lab-identity` версии 1 и краткоживущий token только на
`transit/sign/lab-identity` с `update`, без default policy. Никогда не вводить
root token или unseal shares. После диагностики ограниченный token отзывается
оператором. Нельзя присылать секреты в чат, Git или лог.

В ожидаемом успешном выводе присутствуют:

```text
STEP-UP LIVE LAB PASS: two verified OIDC events, committed consumption, external Ed25519
Synthetic operation only; no trusted SafeAI evidence or permit issued
```

При отказе проверять настройки и состояние источников, а не снижать требования.
Live launcher не использует основной SafeAI DB. Его временный PostgreSQL
удаляется в конце; он не является постоянным реестром production.

## 8. Docker и CI

Dockerfile использует multi-stage сборку от корня репозитория. Базовые образы
Temurin 21 Noble закреплены digest, runtime работает с UID/GID `10001:10001`.
Сборка включает Java-тесты, но SQL integration выполняется отдельно от Docker build.
В runtime не попадают исходники, тестовые классы, Maven cache и приватные ключи.

```bash
docker build -f attestation-service/Dockerfile \
  -t safeai-attestation-lab:local .
```

Изолированный smoke test:

```bash
docker run --rm --network none --read-only --cap-drop ALL \
  --security-opt no-new-privileges \
  --tmpfs /tmp:rw,noexec,nosuid,nodev,size=32m \
  safeai-attestation-lab:local --help
```

Контейнер должен завершиться после справки. Аргумент `production` должен
отклоняться с кодом 2 и маркером `DENIED:`. Не публиковать сетевые порты этого
образа, не использовать его в production Compose и не пытаться запускать
в нём браузерный Step-up через host networking.

CI должен проверять Java, SQL/Flyway, JDBC, упаковку, Docker smoke, запрет production режима,
vulnerability scan, CodeQL, SBOM и неизменяемость V1–V8. Отдельно проверять обязательность OpenBao и
V111 E2E в release gate. Это требования к сверке, а не утверждение о текущем workflow:
`.github/workflows` отсутствует в архиве. Прежняя конфигурация описана в истории. Требовать
результаты на одном Git SHA, не считать локальный PASS подтверждением CI.

## 9. IntelliJ IDEA

Оба Maven-проекта открываются в одном окне. `attestation-service` не должен
быть source root основного backend.

```bash
bash attestation-service/maven.sh generate-sources
find attestation-service/target/generated-sources/contracts -name '*.java'
```

Если модуль ещё не подключён, правой кнопкой на `attestation-service/pom.xml`
выбрать Add as Maven Project. Далее Reload All Maven Projects. В Maven Importing
использовать Detect automatically для Generated sources folders и фазу
`generate-sources` для folders update. Если требуется, выполнить Generate Sources
and Update Folders for All Projects и проверить регистрацию каталога `contracts`
как Generated Sources Root без package prefix.

- **`src/main/java`** — Sources Root.
- **`src/test/java`** — Test Sources Root.
- **`target/generated-sources/contracts`** — Generated Sources Root.
- **Остальной `target/`** — Excluded.
- **Module SDK / language level** — JDK 21 / Java 21.
- **Python Facet** — Существующий Python SDK, отдельно от Java SDK.

Для Java-сборки и запуска тестов рекомендуется Maven Runner: включить
`Delegate IDE build/run actions to Maven` в настройках Build Tools → Maven → Runner.
Это позволяет выполнять `generate-sources` перед компиляцией. Встроенный Rebuild
IDEA может не выполнить Antrun и не зарегистрировать generated source root.
После `clean` или изменения исходных контрактов снова выполнить `generate-sources`,
если используется встроенный компилятор IDEA. Не запускать параллельно сборки,
которые очищают один и тот же `target/`.

Проверка из корня репозитория (последовательно, JDK 21):

```bash
bash attestation-service/maven.sh clean test
# Полная приёмка вместо отдельного test:
bash attestation-service/maven.sh clean verify
```

Для `verify` нужен Docker: PostgreSQL regression и проверка упаковки обязательны.
Если не разрешаются `Binding`, `Envelope` или `Observation`, сначала проверить
наличие файлов и Maven-компиляцию; не менять импорты из-за индексации IDEA.
Красный цвет имени файла в Project View также может означать untracked Git-файл,
а не ошибку Java. Проверять `git status`.

Для SQL Resolution Scopes использовать отдельный DDL Data Source
`SafeAI Attestation Lab DDL`, dialect PostgreSQL. V1–V8 находятся в
`src/main/resources/db/migration/`, но таблица
`attestation_history.flyway_schema_history` создаётся самим Flyway и в миграциях
не объявлена. Для точной IDE-модели можно экспортировать **только структуру**
свежей одноразовой лабораторной БД после успешной реальной проверки Flyway:

```bash
python3 attestation-service/test_postgres.py --flyway \
  --ide-schema-only "$HOME/Downloads/SafeAI-Attestation-V8-IDE.sql"
```

Команда требует Docker, локального проверенного PostgreSQL-образа и Maven;
создаёт отдельный одноразовый PostgreSQL 16, применяет V1–V8, запускает
Flyway validate и проверяет точную историю, затем вызывает
`pg_dump --schema-only` для пяти схем лаборатории. Контейнер удаляется.
Не читает записи таблиц, не экспортирует роли/пароли, не меняет существующие
файлы. Указать новый путь, если файл уже существует. Это **только модель для
IDE**, не миграция и не файл восстановления. Не добавлять её в Flyway locations.
Для экспорта после полной регрессии по-прежнему есть `--ide-schema <путь>`.
Режим `--ide-schema-only` не является прохождением SQL/ACL/JDBC-тестов.

В IntelliJ: Database → New → DDL Data Source → добавить сгенерированный SQL
(не дублировать одновременно V1–V8 и снимок); Settings → Languages &
Frameworks → SQL Dialects → PostgreSQL; SQL Resolution Scopes → назначить
только `attestation-service` или отдельным лабораторным SQL-тестам и связанным
JDBC-классам. Для SQL-литералов регрессии отдельно добавить файл
`.github/scripts/test_attestation_ci.py` к тому же SQL Resolution Scope.
Не назначать lab DDL всему backend или всему каталогу `.github`.
В окне Database проверить, что в дереве источника действительно видна
`attestation_history.flyway_schema_history` со столбцами `installed_rank`,
`version`, `checksum` и `success`. Если таблица видна, но SQL-литерал
не разрешается, проверить Resolution Scope именно этого Python-файла.
Наличие SQL-файла на диске само по себе не означает, что IDE подключила модель.
SQL-построители тестируются напрямую как обычные функции `test_postgres.py`;
извлечение и выполнение AST-кода в тестах не требуется.
В `test_permit_openbao.py` JSON-ответы OpenBao проверяются как объекты до
обращения к полям; токен, число использований, TTL и список policy проверяются
по фактическим типам. Проверка lookup переиспользуется V111-стендом. Журнальные
словари типизированы, а маркеры сценариев сопоставлены с кейсами без индексирования
по переменной. Эти проверки не заменяют реальный OpenBao/PostgreSQL acceptance.

В SQL-матрице V8 используется типизированный `jsonb_to_recordset`: все
прежние UUID, digest, NULL и живой положительный контроль сохраняются в
одном SQL statement/MVCC snapshot. Массовые UPDATE/DELETE в
`deny(..., '42501', ...)` намеренны: все десять негативных проверок массовых
UPDATE/DELETE/TRUNCATE явно обёрнуты в BEGIN/ROLLBACK, чтобы даже неожиданно
разрешённая операция не могла изменить журнал. Регрессионный тест проверяет
наличие всех десяти сценариев, SQLSTATE 42501 и границы транзакции. Не добавлять WHERE и не убирать негативные
проверки ради IDE. Здесь предупреждение о массовой операции корректно.

Если IDEA не видит `argparse`, `pathlib`, `str` или другие стандартные объекты
Python, проверить Python Facet. Не устанавливать стандартную библиотеку через pip.

## 10. Модель безопасности

- **Подмена личности** — Механизм LAB: Identity binding, разделение proposer/approver, OIDC;
  Остаточный риск: Provisioning и IdP policy требуют независимой проверки.
- **Replay / гонки** — Механизм LAB: Одноразовые события, unique refs, транзакции; Остаточный риск:
  Межсистемной атомарности нет.
- **Подмена receipt / inventory** — Механизм LAB: Независимые JDBC reader и сверка состояния;
  Остаточный риск: Доверие к источникам и их администраторам.
- **Подмена evidence** — Механизм LAB: Ed25519, domain separation, pin, commitments; Остаточный
  риск: Production key lifecycle и provisioning не приняты.
- **Rollback trust** — Механизм LAB: External witness verifier, persistent witness в тестах;
  Остаточный риск: Production независимый witness и восстановление требуют приёмки.
- **TOCTOU при signing** — Механизм LAB: Четыре checkpoints, V7 deadlines/locks; Остаточный риск: Не
  заменяет атомарный execution gate.
- **Неопределённый commit / crash** — Механизм LAB: Durable journal, outcome confirmation,
  reconciliation; Остаточный риск: Нельзя автоматически повторять signing или выпускать permit.
- **Избыточные права** — Механизм LAB: SQL ACL, scoped Transit token, non-root runtime; Остаточный
  риск: Superuser/host compromise вне гарантий лаборатории.

Fail closed: при ошибке источника, времени, подписи, ACL или состоянии неопределённости не выпускать
разрешение. Не ослаблять проверки для зелёного теста. Lab HTTP/JDBC ограничены loopback; production
требует TLS, проверку имени/CA, изоляцию и secrets provider. Java String может сохранять копии
секретов; очистка char[] не гарантирует полного удаления. Connect/read timeout не равен общему
deadline. Не использовать root/unseal credentials в приложении. Разные SQL-роли не доказывают, что
за ними стоят разные люди.

## 11. Границы готовности

Реализованы лабораторные контракты V1–V8, независимые чтения, криптографические и семантические
проверки, witness verifier, signing revalidation и probes durable journal. Production HOLD
сохраняется. Не подтверждены текущим снимком: production provisioning, независимая инфраструктура и
anti-rollback witness, production issuer/release, atomic execution gate/worker, подписанные receipts
исполнения и obligations, CI на актуальном SHA. Полный backend и инфраструктура не входят в архив;
их интеграцию необходимо проверять отдельно. Новые production полномочия не выдавать по
диагностическому PASS.

### R3a.1d.4b.3 — V2 MFA source wiring and Maven inspection

LabCanonicalMfaPolicy, LabCanonicalMfaSession and LabCanonicalMfaAdmission
are now standard Attestation Maven main sources. The diagnostic runtime remains
lab-only: no new public CLI, deployment, backend dependency or PERMIT capability.
The canonical admission/floor and offline fixtures needed by the isolated issuer
harness are standard **test** sources, not in the diagnostic JAR. Import or reload
attestation-service/pom.xml in IntelliJ; no suppression of unused inspections.
Run the canonical MFA suite via both run.sh test and Maven JUnit.

The disposable test_permit_openbao.py --live gate additionally launches
LabCanonicalIdentityJdbcProbe using the actual canonical identity signer and
LabCanonicalMfaAdmission.local(). It commits a fresh strict pair via real
registry, challenge, step-up and intent JDBC writers; uses independent V6 and V8
reader credentials; issues and verifies signed **identity evidence only**; checks
wrong reader credentials and removal of reader login before expiry, and proves
that the read/denial does not modify the event/receipt or permit signing ledgers.
MFA tokens, realm observations, backend V110/V111 source observations and keys
are disposable/simulated. This does not establish real WebAuthn, external KMS
or a production runtime. The live gate is mandatory for final lab acceptance.

### V8 reader acceptance audit

Current V8 reader contract: 132 simulated JDBC checks, 61 SQL check groups,
real pgJDBC IT and existing canonical identity probe. The previous 48/44
reports are no longer sufficient. New checks include exact metadata and
deadline, resource cleanup, failed clock reads, privilege and function
configuration drift, shorter intent expiration, and a real two-session
revocation barrier. V8 remains byte-identical. See
docs/erasure/R3a.1d.4b.3-V8-reader-audit.md for limits and acceptance.

### V8 post-audit test hygiene

The MFA fixture's key material and policy construction are local variables;
the existing public happy-path constructor is also exercised by the standard
canonical MFA regression. The standalone `LabCanonicalMfaJdbcIT` in the
Maven test source root is executed on the disposable PostgreSQL instance by
`test_permit_openbao.py` before the existing actual issuer-side probe.
It requires a fresh exact admission through real V6/V8, then denies wrong
hold revision, trust pin and reader password before expiry. The actual signer
probe still independently verifies the signature and checks reader revocation.
The strict final gate requires both live markers.
The durable floor regression (15 checks) also runs via Maven JUnit and
`run.sh test`; partial writes are completed, zero or failed writes are denied
before fsync and atomic replacement. Laboratory only, not production acceptance.
V1–V8 and all 111 backend migrations are unchanged.

### Canonical receipt chronology regression

`LabCanonicalAdmission.proofsAfterReceipt` remains mandatory in the separate
`LabConfirmedPermitLifecycle` at all four checkpoints. The standard test
root now includes 16 direct boundary/invalid-list checks via JUnit and
`run.sh test`; the report gate requires their marker. Equality with the
retained consumed receipt is accepted; a proof even one nanosecond earlier
denies. Null inputs/elements, wrong list cardinality or unavailable list
deny. This gate checks chronology only; the actual issuer core independently
checks signature authenticity, purpose uniqueness, validity and trust.
No migration changes. Lab only.

### Durable floor child process test lifecycle

The 23-check floor regression now requires a bounded real restart check
and eight deterministic process-control scenarios, including timeout,
unresponsive termination, nonzero exit, interruption during either wait
and cleanup failure. No exception is explicitly thrown from a finally
block; the original interruption is propagated with its flag restored and
any cleanup fault suppressed. Try-with-resources preserves the original
exception when temporary-directory cleanup fails. Earlier 15-check reports
are rejected. No migration or runtime permission change.
