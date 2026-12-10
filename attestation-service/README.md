# SafeAI Attestation Service

Независимый компонент проверки личности, полномочий и контекста операций
необратимого удаления данных в SafeAI Desk.

**Версия Maven:** `0.0.1-SNAPSHOT`
**Этап:** R3a.1d.4b.2b — Source Evidence V3 Lab Fix2 (кандидат на приёмку)
**Актуализация документации:** 09.12.2026
**Статус:** диагностическая лаборатория, Production HOLD.

**R3a.1d.4b.2b / Fix1:** диагностический кандидат Source Evidence V3 связывает
Persistent Intent и атомарную Receipt. На Mac владельца 09.12.2026 подтверждены
231 Java, 202 PostgreSQL, 19 Flyway, Maven clean verify и packaging. Это не
доверенное подписанное evidence и не PERMIT. CI на новом SHA не подтверждён.

**Fix2 (кандидат):** 236 автономных Java-проверок, в том числе 29 V3;
добавлен обязательный набор из 12 сценариев реального pgJDBC/PostgreSQL 16
в Maven verify, с read-only сверкой зафиксированного состояния после завершения
тестовых JVM. Интеграционный набор ещё требует фактического прогона Docker/Maven.
Authority и Inventory/Trust в нём синтетические, события аутентификации — SQL-фикстуры.
Новые SQL-права и миграции не вводятся; production reconciliation API, подпись
V3, PERMIT и execution отсутствуют. См. `docs/erasure/R3a.1d.4b.2b-v3-lab-fix2.md`
от корня репозитория.

Java 21 · Maven 3.9.x · PostgreSQL 16 · pgJDBC 42.7.15 · Keycloak · OpenBao ·
JUnit 5 · JaCoCo · Python 3 · Docker · GitHub Actions

> Модуль не является production issuer, не выдаёт доверенный Execution Permit,
> не предоставляет постоянный HTTP API и не выполняет удаление данных.
> Лабораторные подписи несовместимы с production-доказательствами.

## Содержание

- [Назначение и архитектура](#1-назначение-и-архитектура)
- [Структура файлов](#2-структура-файлов)
- [Назначение каждого файла](#3-назначение-каждого-файла)
- [Контракты с backend](#4-контракты-с-backend)
- [Независимая база данных](#5-независимая-база-данных)
- [Сценарии работы](#6-сценарии-работы)
- [Требования и сборка](#7-требования-и-сборка)
- [Тестирование и приёмка](#8-тестирование-и-приёмка)
- [Локальная диагностика](#9-локальная-диагностика)
- [Docker и CI](#10-docker-и-ci)
- [IntelliJ IDEA](#11-intellij-idea)
- [Модель угроз и ограничения](#12-модель-угроз-и-ограничения)
- [Дорожная карта](#13-дорожная-карта)

## 1. Назначение и архитектура

SafeAI Desk использует модульный монолит Spring Boot. Обычные бизнес-операции
остаются в backend. Для необратимых операций одного признака `ADMIN` или JWT
основного приложения недостаточно: требуется независимая проверка личности,
разделение полномочий, актуальное состояние запроса и криптографическое
связывание доказательств с конкретной операцией.

`attestation-service` развивается как отдельная граница доверия, а не как ещё
один функциональный пакет монолита. Один Git-репозиторий содержит два Maven-проекта:
`backend/pom.xml` и `attestation-service/pom.xml`. Корневого Maven-агрегатора нет.
Модуль имеет собственные зависимости, тесты, JAR, Dockerfile и workflow CI.
Он не зависит от всего Spring Boot JAR и не запускается автоматически с backend.

### Архитектурная схема

```mermaid
flowchart TB
    subgraph Main[SafeAI Backend]
        Case[Erasure case and frozen manifest]
        V110[V110 protected authority observation]
        Gate[Future atomic execution gate and worker]
    end
    subgraph Lab[Attestation Service - diagnostic only]
        Assess[IdentityBindingService]
        Step[OIDC Step-up verification]
        Intent[Persistent Intent and atomic receipt]
        Handoff[Candidate Handoff]
        Sign[Diagnostic signature verification]
    end
    subgraph External[Independent lab dependencies]
        KC[Keycloak]
        PG[(PostgreSQL lab)]
        BAO[OpenBao Transit]
    end
    Case --> Assess
    V110 --> Assess
    PG --> Assess
    KC --> Step
    Step --> PG
    Intent --> PG
    PG --> Handoff
    Intent --> Handoff
    BAO --> Sign
    Step --> Sign
    Handoff -. unwired adapter .-> Sign
    Sign -. future trusted integration only .-> Gate
```

Сплошные линии показывают реализованные взаимодействия компонентов или их
контракты. Это не один уже работающий E2E-процесс: persistent intent и PERMIT
adapter пока не включены в браузерный live probe. Пунктир показывает будущую
интеграцию. Основной worker не принимает результаты лаборатории как разрешение.

### Ключевые принципы

- Separation of Duties: регистрация, утверждение, чтение, погашение и подпись
  разделены по полномочиям.
- Fail closed: ошибка источника, времени, подписи или состояния означает отказ.
- Append-only: история привязок, событий, резерваций и квитанций неизменяема
  для прикладных ролей; отзыв не удаляет предыдущую запись.
- Replay protection: уникальные идентификаторы и атомарное погашение событий.
- Domain separation: подпись одного назначения не заменяет подпись другого.
- Минимальные зависимости: Java SE и JDBC, без Spring, Hibernate, Redis и Tomcat.

## 2. Структура файлов

Актуальное дерево исходников (без файлов сборки и локальных настроек IDE):

```text
attestation-service/
├── .gitignore
├── README.md
├── candidate.example.properties
├── pom.xml
├── Dockerfile
├── Dockerfile.dockerignore
├── maven.sh
├── run.sh
├── stepup_live_lab.py
├── test_postgres.py
├── lab_migrations.py
├── verify_package.py
├── sql/
│   └── bootstrap/
│       └── bootstrap-roles.sql
└── src/
    ├── main/resources/db/migration/
    │   ├── V1__identity_binding.sql
    │   ├── V2__step_up.sql
    │   ├── V3__permit_issuance.sql
    │   └── V4__persistent_intent.sql
    ├── main/java/ru/safeai/attestation/
    │   ├── AttestationLabMain.java
    │   ├── IdentityBindingService.java
    │   ├── JdbcIdentityRegistry.java
    │   ├── JdbcPersistentIntentLab.java
    │   ├── JdbcStepUpLab.java
    │   ├── LabBrowserOidc.java
    │   ├── LabCandidateHandoff.java
    │   ├── LabEd25519.java
    │   ├── LabEvidence.java
    │   ├── LabHttp.java
    │   ├── LabPermitTransit.java
    │   ├── LabTransitSigner.java
    │   ├── LocalDataSource.java
    │   ├── StepUpLabMain.java
    │   ├── StepUpOidc.java
    │   └── StrictJson.java
    └── test/java/ru/safeai/attestation/
        ├── AttestationHardeningChecks.java
        ├── LabSourceEvidenceV3Test.java
        ├── LabSourceEvidenceV3JdbcIT.java
        ├── AttestationRegressionTest.java
        ├── IdentityBindingServiceTest.java
        ├── LabCandidateHandoffTest.java
        ├── LabPersistentIntentTest.java
        └── StepUpLabTest.java
```

17 основных Java-файлов, 8 тестовых Java-файлов и 5 SQL-файлов.

### Генерируемые файлы (не входят в Git)

```text
attestation-service/
├── safeai-attestation-lab.iml             # локальная конфигурация IDEA
├── __pycache__/                         # кэш Python, при наличии
└── target/
    ├── generated-sources/contracts/ru/safeai/gateway/erasure/
    │   ├── ChatExecutionAuthorityReader.java
    │   └── ChatExecutionPermitVerifier.java
    ├── classes/                         # скомпилированный основной код
    ├── test-classes/                    # скомпилированные тесты
    ├── lib/                             # runtime JAR зависимостей
    ├── safeai-attestation-lab.jar       # диагностический JAR
    ├── surefire-reports/                # результаты JUnit
    ├── jacoco.exec                      # данные покрытия
    └── site/jacoco/index.html           # HTML-отчёт покрытия
```

Каталоги появляются на соответствующих фазах Maven. Не редактировать
`target/generated-sources`: при следующей генерации они создаются заново.
Локальные `.iml`, `target`, `__pycache__`, `.venv`, реальные секреты исключаются
корневым `.gitignore`. В Git хранятся исходники, тесты, SQL и конфигурация сборки.

## 3. Назначение каждого файла

### 3.1. Основные Java-классы

Все файлы находятся в [`src/main/java/ru/safeai/attestation/`](src/main/java/ru/safeai/attestation/).

| Файл | Назначение |
| --- | --- |
| `AttestationLabMain.java` | Главный CLI: справка и интерактивная диагностика `check`. |
| `IdentityBindingService.java` | Сверка привязок личности и независимого наблюдения V110. |
| `JdbcIdentityRegistry.java` | Чтение двух привязок из SQL-реестра. |
| `JdbcPersistentIntentLab.java` | Регистрация Intent и чтение квитанции атомарного погашения. |
| `JdbcStepUpLab.java` | Создание challenge, запись события, погашение пары событий. |
| `LabBrowserOidc.java` | Браузерный Authorization Code + PKCE и loopback callback. |
| `LabCandidateHandoff.java` | Неизменяемый Intent, короткоживущий Candidate и handoff. |
| `LabEd25519.java` | Общий код проверки pin и Ed25519-подписей OpenBao. |
| `LabEvidence.java` | Канонические байты контекста и диагностического доказательства. |
| `LabHttp.java` | Ограниченный HTTP-клиент для фиксированных маршрутов lab. |
| `LabPermitTransit.java` | Неподключённый диагностический PERMIT adapter. |
| `LabTransitSigner.java` | Подписание и проверка диагностического Identity Evidence. |
| `LocalDataSource.java` | Ограниченный локальный JDBC DataSource. |
| `StepUpLabMain.java` | Интерактивный сценарий двух независимых входов и подписи. |
| `StepUpOidc.java` | Строгая криптографическая проверка OIDC ID Token. |
| `StrictJson.java` | Ограниченный JSON-парсер без неоднозначных полей. |

#### AttestationLabMain.java

Точка входа диагностического JAR. Принимает `--help` или `check <candidate.properties>`.
В режиме `check` читает конфигурацию без паролей, проверяет UUID и отдельные локальные
JDBC endpoints, запрашивает два пароля через интерактивную консоль и создаёт
`IdentityBindingService`. Разные порты не доказывают физическую изоляцию БД.
Возвращает код 0 для совпадения метаданных, 2 при отказе. Никакие разрешения не выдаёт.

#### IdentityBindingService.java

Содержит модели `Reference`, `Active`, `Pair`, интерфейсы `Registry`, `Authority`
и результат `METADATA_MATCH_ONLY` / `DENIED`. Сопоставляет owner и approver с
конкретными UUID SafeAI, организацией, issuer, subject и enrollment epoch.
Читает реестр до и после независимого наблюдения V110, проверяет версии и общее
15-секундное окно. Совпадение метаданных не доказывает владение аккаунтом.

#### JdbcIdentityRegistry.java

Использует `identity_binding.read_pair(?,?)` через подготовленный запрос.
Проверяет autocommit, количество и принадлежность строк, NULL, UUID и согласованность
registry epoch. SQL timeout 5 секунд. Не читает таблицы напрямую и не регистрирует
пользователей. Закрывает JDBC-ресурсы через try-with-resources.

#### JdbcPersistentIntentLab.java

Принимает два DataSource с разными полномочиями: author и verifier.
`register(intent)` сохраняет канонические байты и хеш до challenge; время регистрации
передаётся с точностью до секунды. `consumer(intent)` предоставляет callback для
handoff. Сверяет возвращённую квитанцию с operation, permit, digest, событиями,
epoch и временем. Некорректные идентификаторы событий отклоняются до БД.
Квитанция не является подписанным Source Evidence и не служит bearer credential.

#### JdbcStepUpLab.java

Тонкий JDBC-адаптер к `start_challenge`, `record_event` и `consume_pair`.
Каждая операция использует отдельное autocommit-подключение. Записывает только
проверенный `StepUpOidc.Verified` и хеши, а не исходный JWT. Проверяет форму SQL-ответа,
NULL, epoch, временную последовательность. Модель `Consumed` описывает результат
погашения, но не является разрешением на исполнение.

#### LabBrowserOidc.java

Создаёт случайные state и PKCE verifier, использует SHA-256 challenge, фиксированный
Keycloak client и временный HTTP callback на `127.0.0.1:18882`. Проверяет Host,
маршрут, метод, state, issuer и уникальность параметров. Запрашивает fresh login
и ACR 2, обменивает authorization code на токен и передаёт его `StepUpOidc`.
Ограничивает ожидание браузера и закрывает callback server. Не является постоянным API.

#### LabCandidateHandoff.java

Модели `State`, `Intent`, `Diagnostic` фиксируют контекст, grant, registry epoch,
trust pin, hold revision и сроки. Канонизация обеспечивает стабильный SHA-256.
Проверяет уникальность UUID, состояние до и после погашения, временные границы
и откат часов. `Current` и `Consume` задают порты независимого наблюдения и
погашения. Диагностический Candidate не превращается в доверенный Permit.

#### LabEd25519.java

Общий криптографический код для двух адаптеров: разбирает raw Ed25519 public pin,
проверяет канонический Base64 и длину ключа/подписи, формирует Transit-запрос,
проверяет ответ `vault:v1:` локально. Не содержит приватных ключей и сетевого
выбора произвольного ключа. Домены и полномочия identity/permit остаются раздельными.

#### LabEvidence.java

Record диагностического evidence с operation, context digest, двумя событиями,
consumption и временем подписи. Канонизирует полный `Binding`, обе привязки,
registry epoch и hold revision. Использует отдельный домен `SAFEAI_LAB_STEP_UP_DIAGNOSTIC_V1`.
Контекст операции и доказательство имеют различные канонические представления.

#### LabHttp.java

HTTP-клиент с точным allowlist URL, методов, content type и допустимых токенов.
Не использует proxy, redirects или глобальные CookieHandler/Authenticator.
Connect timeout 3 с, read timeout 4 с, тело запроса и ответа до 128 KiB.
Эти ограничения не эквивалентны строгому общему deadline всего HTTP-вызова.

#### LabPermitTransit.java

Использует только `lab-permit`, версию ключа 1, отдельно полученный public pin
и диагностический домен handoff. Метод `isSigningRejected` проверяет отказ при
невалидном токене, изменении состояния, времени или подписи. Адаптер пока
не подключён к live flow и не подписывает production PERMIT.

#### LabTransitSigner.java

Использует только `lab-identity`, версию 1 и независимо полученный public pin.
`signAndVerify` вызывает OpenBao после погашения событий, сверяет полученную
подпись и временное окно; при нарушении бросает исключение. Не возвращает подпись
как разрешение пользователю и не имеет доступа к административным API OpenBao.

#### LocalDataSource.java

Разрешает только канонические URL вида `jdbc:postgresql://127.0.0.1:PORT/database`.
Порт 1–65535, без ведущих нулей и query options. Проверяет логин и пароль,
отклоняет пустые и NUL-содержащие credentials. Connect timeout 5 с, socket timeout 6 с.
`sslmode=disable` допустим исключительно для данного loopback lab, не для production.
Нет пула соединений и production credential provider.

#### StepUpLabMain.java

CLI для `stepup_live_lab.py`. Читает одноразовые reader/writer credentials из
окружения, запрашивает public pin и ограниченный signing token через консоль.
Аутентифицирует owner и approver, сохраняет подтверждения, проверяет реестр,
погашает события и проверяет внешнюю Ed25519-подпись. Использует синтетический Binding,
а не реальное наблюдение V110. Этот сценарий пока использует legacy consume_pair,
а не Persistent Intent. После завершения не выпускает доверенные доказательства.

#### StepUpOidc.java

Проверяет RS256, kid и параметры RSA из JWKS, подпись, точный issuer, subject,
audience, azp при наличии, nonce, ACR, auth_time, iat, exp и nbf при наличии.
Отклоняет подмену алгоритма и внедрение ключа через заголовки. Принимает только
канонический Base64URL, целочисленные claims времени и свежее challenge.
`Verified` создаётся только после успешной проверки; хранит subject, время и хеши.
ACR 2 имеет смысл только в рамках независимо проверенной политики конкретного realm.

#### StrictJson.java

JSON-парсер для ограниченного лабораторного протокола. Проверяет UTF-8,
максимальный размер, вложенность, дублирующиеся поля (включая escaped keys),
строки, surrogate pairs и синтаксис чисел. Отклоняет лишние данные за объектом.
Не заменяет полноценную JSON Schema или валидацию OIDC claims.

### 3.2. Тестовые Java-файлы

Каталог: [`src/test/java/ru/safeai/attestation/`](src/test/java/ru/safeai/attestation/).

| Файл | Назначение | Сценариев |
| --- | --- | ---: |
| `IdentityBindingServiceTest.java` | Привязки, версии, отзыв, ошибки источника и время. | 31 |
| `StepUpLabTest.java` | RSA JWT, claims, JSON, Ed25519 и контекст операции. | 36 |
| `LabCandidateHandoffTest.java` | Intent, handoff, replay, смена состояния и PERMIT domain. | 31 |
| `LabPersistentIntentTest.java` | Эталонные хеши, JDBC-параметры и подмена квитанции. | 27 |
| `AttestationHardeningChecks.java` | JDBC, HTTP allowlist, callback, UUID, время и JSON. | 82 |
| `LabSourceEvidenceV3Test.java` | Диагностический V3, подмены, независимые наблюдения, время. | 29 |
| `LabSourceEvidenceV3JdbcIT.java` | Реальный JDBC в одноразовой PostgreSQL; запускается Python runner, не JUnit. | 12 интеграционных сценариев |
| `AttestationRegressionTest.java` | JUnit-адаптер шести автономных наборов. | 6 методов |

Шесть автономных наборов можно запускать без Maven и сторонних тестовых библиотек.
`AttestationRegressionTest` не добавляет шесть независимых сценариев к 236:
он запускает эти же наборы внутри JUnit. JDBC IT запускается отдельно в Maven verify.

### 3.3. SQL-файлы

Отдельный bootstrap ролей и независимые Flyway V1–V4. Это не миграции основной БД.

| Файл | Назначение |
| --- | --- |
| `sql/bootstrap/bootstrap-roles.sql` | Одноразовые роли, владельцы схем и CONNECT; без паролей. |
| `V1__identity_binding.sql` | Identity registry, аудит, привязки и отзыв. |
| `V2__step_up.sql` | Challenges, события аутентификации и атомарное погашение. |
| `V3__permit_issuance.sql` | Неизменяемый журнал резерваций permit и использованных UUID. |
| `V4__persistent_intent.sql` | Реестр Intent до аутентификации и транзакционные receipts. |

### 3.4. Сборка, конфигурация и скрипты

| Файл | Назначение |
| --- | --- |
| [`pom.xml`](pom.xml) | Независимая Maven-сборка, Java 21, зависимости, JUnit, JaCoCo и verify. |
| [`maven.sh`](maven.sh) | Запускает существующий `backend/mvnw` с POM этого модуля. |
| [`run.sh`](run.sh) | Автономная строгая компиляция javac и запуск тестов/диагностики. |
| [`Dockerfile`](Dockerfile) | Multi-stage сборка диагностического JAR и non-root runtime. |
| [`Dockerfile.dockerignore`](Dockerfile.dockerignore) | Ограничивает контекст именно этой Docker-сборки. |
| [`lab_migrations.py`](lab_migrations.py) | Общие пути V1–V4 и запуск Flyway только на disposable loopback. |
| [`test_postgres.py`](test_postgres.py) | Реальные SQL security tests в одноразовом контейнере. |
| [`stepup_live_lab.py`](stepup_live_lab.py) | Одноразовый PostgreSQL и интерактивный Keycloak/OpenBao probe. |
| [`verify_package.py`](verify_package.py) | Проверяет байты контрактов, состав JAR, runtime JAR и CLI. |
| [`candidate.example.properties`](candidate.example.properties) | Пример синтетических UUID, версий и адресов без секретов. |
| [`.gitignore`](.gitignore) | Локальное исключение `/target/`; остальные правила наследуются. |
| [`README.md`](README.md) | Описание архитектуры, эксплуатации лаборатории и приёмки. |

Python-скрипты используют стандартную библиотеку; установка через pip не требуется.
`verify_package.py` не подключается к БД и не выполняет сетевые запросы сам.
Проверка не является криптографической аттестацией всей цепочки сборки.

## 4. Контракты с backend

Единый источник истины находится в `backend/src/main/java/ru/safeai/gateway/erasure/`.
Модуль компилирует ровно два исходника из этого каталога:

| Контракт | Назначение |
| --- | --- |
| `ChatExecutionPermitVerifier.java` | Общие Binding, Envelope и контракт проверки доказательств. |
| `ChatExecutionAuthorityReader.java` | Чтение защищённого V110 observation и сверка актуальных версий. |

На фазе Maven `generate-sources` Antrun удаляет прежний staging-каталог и копирует
оба исходника в `target/generated-sources/contracts`. Build Helper регистрирует
этот каталог как source root. Автономный `run.sh` компилирует оригиналы напрямую.
`verify_package.py` проверяет побайтовое совпадение копий с оригиналами.

Не создавать ручные дубликаты, не добавлять зависимость на весь backend JAR
и не коммитить generated-sources. Сборка независима по артефактам, но требует
соседнего исходного дерева backend; это осознанная связь на этапе сборки.

Связанные файлы вне модуля:

| Файл относительно корня репозитория | Назначение |
| --- | --- |
| `backend/mvnw`, `backend/.mvn/wrapper/` | Общий Maven Wrapper. |
| `.github/workflows/attestation-security-ci.yml` | Отдельная проверка безопасности и упаковки. |
| `backend/.../erasure/ChatExecutionPermitIssuer.java` | Ядро будущей выдачи Permit. |
| `backend/.../erasure/ChatExecutionPermitJournalLab.java` | JDBC-адаптер журнала резерваций. |
| `backend/.../erasure/ChatExecutionTrustStore.java` | Проверка закреплённого trust snapshot. |
| `backend/.../erasure/ChatExecutionSourceEvidence.java` | Проверка независимых source evidence. |
| `backend/.../erasure/ChatExecutionAuthorityAttestor.java` | Независимое наблюдение и контракт authority signing. |
| `infra/identity-lab/` | Локальный стенд Keycloak/OpenBao и его конфигурация. |

Сокращение `backend/.../erasure/` обозначает указанный выше Java-пакет.
Сервис не заменяет эти backend-классы. Production trust и исполнение остаются
под отдельной приёмкой. Миграции V1–V110 не изменяются; V111 для lab не нужна.

## 5. Независимая база данных

Лабораторная БД: `safeai_attestation_lab`, PostgreSQL 16. Схемы устанавливаются
только в выделенный disposable-контейнер. Не подключать к основной БД SafeAI,
не добавлять в её Flyway и не включать LOGIN production-ролям ради тестов.

```mermaid
flowchart LR
    R[bootstrap-roles.sql] --> B[V1__identity_binding.sql]
    B --> S[V2__step_up.sql]
    S --> J[V3__permit_issuance.sql]
    J --> I[V4__persistent_intent.sql]
```

История Flyway находится в `attestation_history.flyway_schema_history`. Владелец
DDL — `safeai_idbind_owner` (NOLOGIN). Отдельный `safeai_attestation_migrator`
имеет только явное SET ROLE, без наследования и ADMIN OPTION; после запуска
миграций снова NOLOGIN. Runtime-роли не имеют доступа к истории. Flyway 12.4.0
совпадает с BOM Spring Boot 4.1.1, используется только в Maven plugin, не в JAR.
`cleanDisabled=true`, `baselineOnMigrate=false`, `createSchemas=false`,
`validateOnMigrate=true`, `outOfOrder=false`. Миграции применяются транзакционно.
Не изменять V1–V4 после применения. Следующее изменение — V5. SQL-файлы ещё
содержат lab-issuer, lab-роли и диагностические контракты, production HOLD.
Для существующей постоянной БД нужен отдельный reviewed upgrade, не baseline.


### 5.1. Таблицы и их назначение

| Схема | Таблица | Назначение |
| --- | --- | --- |
| `identity_binding` | `registry_state` | Глобальная версия реестра (epoch). |
| `identity_binding` | `audit_refs` | Уникальные ссылки на внешние согласования. |
| `identity_binding` | `proposals` | Неизменяемые предложения привязок. |
| `identity_binding` | `bindings` | История утверждённых привязок. |
| `identity_binding` | `revocations` | История отзывов. |
| `step_up_lab` | `challenges` | Одноразовые запросы подтверждения. |
| `step_up_lab` | `events` | Проверенные события с хешами nonce/token. |
| `step_up_lab` | `consumptions` | Записи однократного погашения пары событий. |
| `permit_issuance_lab` | `reservations` | Резервации выдачи и канонический digest. |
| `permit_issuance_lab` | `used_refs` | Глобально уникальные ссылки резерваций. |
| `persistent_intent_lab` | `intents` | Канонические байты Intent и его контекста. |
| `persistent_intent_lab` | `receipts` | Квитанции погашения, связанные с Intent. |

### 5.2. Роли и полномочия

| Роль | Разрешённый прикладной контракт |
| --- | --- |
| `safeai_idbind_owner` | Владелец схем и функций, не прикладной LOGIN. |
| `safeai_idbind_proposer` | Предложить привязку, отозвать активную. |
| `safeai_idbind_approver` | Прочитать предложение, утвердить или отозвать. |
| `safeai_idbind_reader` | Прочитать пару активных привязок. |
| `safeai_stepup_lab` | Создать challenge, записать и погасить события. |
| `safeai_permit_reserver` | Зарезервировать permit и связанные UUID. |
| `safeai_intent_lab` | Зарегистрировать неизменяемый Intent. |

Все семь ролей создаются с NOLOGIN и NOINHERIT, без административных привилегий.
Прикладные роли не получают прямой доступ к таблицам; операции проходят через
разрешённые SQL-функции и проверки текущего состояния. Тестовый runner временно
включает LOGIN в собственной одноразовой БД. Не переносить этот provisioning
на постоянный сервер. Основная роль `safeai_app` не является лабораторным actor.

`safeai_erasure_authority_source` существует отдельно в основном V110-контракте.
Она предназначена для ограниченного чтения полномочий, а не для управления
реестром или выполнения удаления. Реальная активация этой роли не входит в lab.

### 5.3. SQL API

```text
identity_binding.propose(id, issuer, subject, org, user, change_ref)
identity_binding.inspect_proposal(id)
identity_binding.approve(id, approval_ref)
identity_binding.revoke(binding_id, change_ref)
identity_binding.read_pair(owner_binding_id, approver_binding_id)

step_up_lab.start_challenge(id, operation, context_digest, owner_binding,
                            approver_binding, actor, nonce_digest, epoch)
step_up_lab.record_event(id, subject, nonce_digest, token_digest, auth_time)
step_up_lab.consume_pair(operation, context_digest, owner_event, approver_event)

permit_issuance_lab.reserve(permit, digest, refs, deadline)

persistent_intent_lab.register_intent(operation, permit, digest, intent_bytes,
                                     context_bytes, owner_binding, approver_binding,
                                     epoch, created_at, expires_at)
persistent_intent_lab.consume(operation, permit, digest, owner_event, approver_event)
```

Реестр сериализует изменения через `registry_state`. Утверждение и отзыв
повышают epoch; незавершённое предложение после изменения epoch становится
неактуальным. Subject и идентификаторы старых привязок не переиспользуются.
Повторное enrollment требует нового binding ID и subject в той же организации.
Proposal действует до 24 часов. Внешние audit refs не являются цифровыми подписями.

Журнал резерваций использует 11 уникальных UUID на резервацию, включая permit ID,
и проверяет digest и срок. Действие резервирования не означает выдачу permit.
Повторная резервация или повторное погашение отклоняются. Успешно зафиксированные
события нельзя использовать заново после ошибки подписания.

Persistent Intent регистрируется до начала challenge. В одной транзакции
погашаются оба события и создаётся квитанция. Принудительный synchronous commit
действует для регистрации, погашения с receipt и журнала резерваций. Rollback
не должен оставлять частично зафиксированные строки. Старый путь consume_pair
может погасить события, но не может создать persistent receipt.

SQL проверяет явные поля и хеши, а не независимо интерпретирует весь Java Binding,
JWT или trust snapshot. Доверенная writer-роль должна принадлежать независимому
верификатору; её компрометация находится за пределами текущих гарантий.

## 6. Сценарии работы

### 6.1. Metadata assessment (реализованный CLI)

```mermaid
sequenceDiagram
    participant CLI as AttestationLabMain
    participant S as IdentityBindingService
    participant R as Identity registry
    participant A as V110 authority source
    CLI->>S: Binding and identity references
    S->>R: Read pair
    R-->>S: Active identities and epoch
    S->>A: Observe authority
    A-->>S: Current grant and versions
    S->>R: Read pair again
    R-->>S: Rechecked identities and epoch
    S-->>CLI: METADATA_MATCH_ONLY or DENIED
```

Сравниваются участники, организация, версии case/resource/review, hold revision,
версии токенов, policy/authority epochs и intake digest. Любое несоответствие,
недоступный источник или истечение окна ведут к отказу. Две отдельные БД не дают
атомарной транзакции между ними: отзыв после последнего чтения остаётся риском.

### 6.2. Live Step-up (синтетическая диагностика)

```mermaid
sequenceDiagram
    participant U as Two lab users
    participant J as StepUpLabMain
    participant K as Keycloak
    participant DB as Disposable PostgreSQL
    participant B as OpenBao lab-identity
    J->>DB: Start owner challenge
    U->>K: Owner password and WebAuthn
    K-->>J: Authorization code and verified ID token
    J->>DB: Record owner event
    J->>DB: Start approver challenge
    U->>K: Approver password and WebAuthn
    K-->>J: Authorization code and verified ID token
    J->>DB: Record approver event
    J->>DB: Check registry and consume pair
    DB-->>J: Committed consumption
    J->>B: Sign diagnostic bytes
    B-->>J: Ed25519 signature v1
    J->>J: Verify signature, pin and time
    J->>DB: Recheck registry
    J-->>U: Diagnostic PASS or DENIED
```

В схеме токен проверяется локально в Java; Keycloak выдаёт ID token, а не
готовое доверенное доказательство SafeAI. В текущем live probe используется
синтетический Binding и legacy consume_pair; Persistent Intent здесь не подключён.

### 6.3. Persistent Intent и Candidate (автономный контракт)

```mermaid
flowchart TD
    P[Canonical Intent] --> R[Register before challenge]
    R --> H[Two authentication events]
    H --> C[Atomic consumption and receipt]
    C --> V[Recheck independent state]
    V --> D[Diagnostic Candidate]
    D -. not wired .-> S[LabPermitTransit]
    S -. future only .-> T[Trusted Source Evidence and production signer]
```

| Временной интервал | Ограничение |
| --- | --- |
| Metadata assessment | До 15 секунд, верхняя граница исключительная. |
| Каждый OIDC challenge | До 120 секунд. |
| OIDC token lifetime | Не более 300 секунд по валидатору. |
| Intent | До 300 секунд и не дольше grant. |
| Candidate | До 120 секунд и не дольше Intent. |
| Source deadline | До 15 секунд после consumption, не дольше Intent. |
| Diagnostic signature | Только в действующем машинном окне. |

Секундная точность auth_time учитывается при регистрации Intent. Сроки проверяются
до и после чувствительных операций. Увеличивать TTL или убирать проверку свежести
ради прохождения тестов нельзя. Человеческое окно и машинное окно разделены.

### 6.4. Канонические домены

| Домен | Назначение |
| --- | --- |
| `SAFEAI_LAB_SYNTHETIC_OPERATION_V1` | Полный контекст операции. |
| `SAFEAI_LAB_PREAUTH_INTENT_V1` | Неизменяемое намерение до аутентификации. |
| `SAFEAI_LAB_STEP_UP_DIAGNOSTIC_V1` | Диагностическое identity evidence. |
| `SAFEAI_LAB_PERMIT_HANDOFF_DIAGNOSTIC_V1` | Диагностический handoff. |

Канонизация использует DataOutputStream и SHA-256, фиксированный порядок полей,
UUID, версии и временные значения. Эталонные хеши проверяются тестами Java и
согласованы с Python-фикстурами. Lab-домены не должны приниматься production verifier.

## 7. Требования и сборка

| Компонент | Требование |
| --- | --- |
| JDK | 21; Maven Enforcer допускает диапазон `[21,22)`. |
| Maven | Wrapper backend; диапазон `[3.9,4)`. |
| PostgreSQL JDBC | Согласованная версия 42.7.15. |
| Python | Python 3, стандартная библиотека. |
| Docker | Для SQL integration и проверки контейнерного образа. |
| PostgreSQL | 16; лабораторный образ pgvector 0.8.7. |
| Keycloak / OpenBao | Только для интерактивного live probe. |

Команды ниже выполняются из корня `SafeAI-Desk`, если не указано иное.

```bash
java -version
python3 --version
bash attestation-service/maven.sh --version
```

### 7.1. Автономная сборка

```bash
bash attestation-service/run.sh test
bash attestation-service/run.sh --help
```

Компиляция выполняется через `javac --release 21 -Xlint:all -Werror` во временном
каталоге, который удаляется при завершении скрипта. JDBC jar не нужен для offline
тестов, но требуется для реальных JDBC CLI. `SAFEAI_ATTESTATION_JDBC_JAR` задаёт
путь к проверенному локальному драйверу, если он отличается от Maven cache.

### 7.2. Maven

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

## 8. Тестирование и приёмка

### 8.1. Java: 236 автономных сценариев

| Набор | Проверок |
| --- | ---: |
| Identity Binding | 31 |
| Step-up | 36 |
| Candidate Handoff | 31 |
| Persistent Intent | 27 |
| Attestation Hardening | 82 |
| Source Evidence V3 (diagnostic) | 29 |
| **Всего** | **236** |

```bash
bash attestation-service/run.sh test
```

Ожидаемые итоговые маркеры:

```text
IDENTITY BINDING JAVA PASS: 31 tests
STEP-UP JAVA PASS: 36 checks
CANDIDATE HANDOFF JAVA PASS: 31 checks
PERSISTENT INTENT JAVA PASS: 27 checks
SOURCE EVIDENCE V3 JAVA PASS: 29 checks; diagnostic only
ATTESTATION HARDENING JAVA PASS: 82 checks
```

В JUnit ожидаются шесть методов `AttestationRegressionTest`, выполняющих те же
236 внутренних сценариев. Не складывать 6 и 236 как независимые проверки.
Криптографические тесты используют реальные операции JCA RSA/Ed25519, а JDBC
проверки — симулированные ответы драйвера. Это не проверка реального сетевого E2E.

### 8.2. PostgreSQL: 202 прежних сценария + проверки миграций + V3 JDBC IT

| Набор | Ожидается |
| --- | ---: |
| Identity Binding | 54 |
| Step-up | 49 |
| Permit Journal | 30 |
| Persistent Intent | 69 |
| **Всего** | **202** |

Количество — критерий приёмки предыдущего плана; сверять с фактическими итоговыми
маркерами актуального runner. Проверяются реальные SQLSTATE (в частности 42501,
23505, 23514), ACL, append-only, replay, отзыв, epoch, конкурентные запросы,
rollback и synchronous commit. Опасные UPDATE/DELETE в отрицательных тестах
намеренны и выполняются только в disposable БД; не добавлять фиктивный WHERE.

Загрузить закреплённый образ (обновлять digest только после review):

```bash
PG_IMAGE='pgvector/pgvector:0.8.7-pg16-trixie'
PG_DIGEST='sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a'
docker pull "$PG_IMAGE@$PG_DIGEST"
```

```bash
python3 attestation-service/test_postgres.py --image "$PG_IMAGE@$PG_DIGEST"
```

В режиме без `--flyway` runner получает локальный image ID, запускает контейнер с `--pull never`,
`--network none` и без опубликованных портов. Trust-аутентификация допустима
только внутри этой изолированной одноразовой БД. Удаляется только контейнер
теста и его анонимные volumes, не основной Compose и не постоянные данные.

```bash
python3 attestation-service/test_postgres.py --flyway
```

Режим Flyway (также обязателен в Maven verify) применяет V1–V4 по очереди,
выполняет прежние SQL-проверки и проверяет историю, ownership, запрет clean,
checksum drift, no-op migrate и rollback искусственной V5. Порт публикуется
только на 127.0.0.1; host auth SCRAM и одноразовые случайные пароли. Исходники
миграций не изменяются: отрицательный тест использует временную копию.
Ни один режим не работает с существующей БД. Целевые дополнительные проверки:
9 в psql-режиме, 19 в Flyway-режиме. Результаты нового прогона ожидаются.


### 8.3. Полная локальная приёмка

```bash
python3 -m py_compile \
  attestation-service/lab_migrations.py \
  attestation-service/verify_package.py \
  attestation-service/test_postgres.py \
  attestation-service/stepup_live_lab.py

bash attestation-service/run.sh test
bash attestation-service/maven.sh clean verify
```

`verify` требует работающий Docker и заранее загруженный закреплённый образ.
Отсутствие интеграционной среды — ошибка, а не успешный пропуск.
Для отдельно проверенного локального образа можно использовать параметр
`-Dattestation.postgres.image=...`; не менять CI digest без review.

### 8.4. Отчёты и основной backend

```bash
open attestation-service/target/site/jacoco/index.html
```

На macOS `open` открывает отчёт в браузере. XML и текстовые отчёты находятся в
`attestation-service/target/surefire-reports/`. JaCoCo измеряет покрытие кода,
а обязательные пороги проверяет `.github/scripts/check-attestation-reports.py` в CI.
Fix2 поднимает/добавляет пороги собственного пакета Attestation: LINE 681/927,
BRANCH 558/911 (не ниже прежнего 528/863), INSTRUCTION 4639/6116. Сгенерированные
контракты остаются в общем отчёте и проверяются на наличие, без новых исключений.
Покрытие Fix2 ещё предстоит измерить. Отдельные JDBC test JVM не включаются
в отчёт Surefire JaCoCo.

```bash
(cd backend && ./mvnw --batch-mode --no-transfer-progress clean verify)
```

Последний предоставленный успешный backend-прогон до дальнейших изменений:
3238 тестов, 0 failures, 0 errors, 6 skipped. Это исторический baseline, а не
гарантия результата после последующих обновлений Tomcat и JDBC.

### 8.4a. Обязательный реальный JDBC V3 (Fix2)

При работающем Docker и загруженном закреплённом образе PostgreSQL:

```bash
bash attestation-service/maven.sh clean verify
```

Фаза `integration-test` передаёт `--flyway --jdbc-v3` существующему runner.
Он создаёт одноразовый PostgreSQL 16, публикует только случайный IPv4 loopback
порт, применяет V1–V4 через Flyway и использует случайные временные SCRAM
credentials трёх отдельных ролей. Тестовый JVM регистрирует Intent через
`JdbcPersistentIntentLab`, читает Registry через `JdbcIdentityRegistry`,
вызывает `LabSourceEvidenceV3.prepare` и реальный `consume`. В SQL-фикстурах
создаются события (это не Keycloak/OIDC E2E). Параллельные 2/10 попыток,
повторное использование, отказ подключения, rollback, смена контекста,
legacy path, исключение после закрытия соединения и аварийное завершение
тестового JVM проверяются по зафиксированным строкам. Привилегированная
read-only сверка принадлежит только disposable runner, не runtime API.

Ожидаемый отдельный маркер:

```text
SOURCE EVIDENCE V3 JDBC POSTGRES PASS: 12 checks; disposable DB only
```

Отсутствие классов/драйвера, неверный результат, потерянный маркер или ошибки
runner блокируют CI. Старый psql-прогон без сети сохраняет 202 + 9 проверок;
Maven verify должен завершить 202 + 19 SQL/Flyway и дополнительно 12 JDBC V3.
Это ожидаемые результаты Fix2, не утверждение о пройденной приёмке.

### 8.5. Что подтверждено на момент актуализации

| Проверка | Статус |
| --- | --- |
| Persistent Intent: автономная Java-приёмка на Mac | 125/125 до Hardening. |
| Hardening: журнал автономных тестов патча | 207/207. |
| Maven generate-sources на Mac | BUILD SUCCESS; оба файла найдены. |
| Maven clean verify на Mac, Fix1 | BUILD SUCCESS 09.12.2026. |
| PostgreSQL/Flyway Fix1 | 202 + 19 PASS. |
| Fix2 JDBC IT | Кандидат, 12 сценариев ожидают реального прогона. |
| JaCoCo Fix1 | 5092/7431 instructions, 604/1077 branches (включая контракты). |
| JaCoCo Fix2 | Требуется измерение. |
| Docker, Trivy и новый CI | Требуется подтверждение. |
| Живой Step-up E2E после ротации секретов | Требуется подтверждение. |

Прохождение тестов не означает 100% покрытия или production readiness.

## 9. Локальная диагностика

### 9.1. Metadata CLI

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

### 9.2. Keycloak и OpenBao live probe

Предварительно необходимы проверенная конфигурация realm, два отдельных тестовых
аккаунта, подтверждённая WebAuthn/LoA policy и завершённая замена скомпрометированных
секретов OpenBao. Пока ротация не подтверждена, live probe остаётся HOLD.

| Локальная точка | Назначение |
| --- | --- |
| `http://localhost:18881/realms/safeai-erasure-lab` | Фиксированный issuer. |
| `safeai-erasure-lab` | OIDC client ID. |
| `http://localhost:18882/callback` | Зарегистрированный redirect URI. |
| `127.0.0.1:18882` | Временный callback server. |
| `127.0.0.1:18200` | OpenBao Transit. |
| `127.0.0.1:<random-port>` | Disposable PostgreSQL для live probe. |

Только Authorization Code + PKCE S256, новый state/nonce, prompt=login,
max_age=0, ACR 2. Проверять policy realm независимо от токена. Использовать
отдельные браузерные сессии для двух пользователей или завершить прежнюю SSO.

После закрытия блокеров, из интерактивного терминала:

```bash
python3 attestation-service/stepup_live_lab.py --image "$PG_IMAGE@$PG_DIGEST"
```

Переменные `PG_IMAGE` и `PG_DIGEST` определены в разделе 8.2.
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

## 10. Docker и CI

Dockerfile использует multi-stage сборку от корня репозитория. Базовые образы
Temurin 21 Noble закреплены digest, runtime работает с UID/GID `10001:10001`.
Сборка включает Java-тесты, но SQL integration выполняется отдельно в CI.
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

Workflow [`Attestation Security CI`](../.github/workflows/attestation-security-ci.yml)
запускается для PR к main, push в main, еженедельно и вручную. В него входят:

1. Автономная Java-регрессия.
2. Загрузка закреплённого PostgreSQL-образа.
3. Maven verify, SQL tests, JaCoCo и package verification.
4. Docker build и smoke test без сети, от non-root, с read-only filesystem.
5. Проверка отказа от production-режима.
6. Trivy: все CRITICAL (включая unfixed) и исправляемые HIGH/CRITICAL.
7. Отдельный прогон PostgreSQL без сети через psql, затем реальный Flyway в Maven verify.
8. Append-only контроль V1–V4 и будущих миграций относительно Git base.
9. Проверка всех пяти JUnit-методов, Java/SQL/Flyway-маркеров и покрытия JaCoCo.
10. Генерация CycloneDX SBOM диагностического образа.
11. Публикация Maven test/coverage reports, логов и SBOM как CI artifacts (30 дней).

В `security-ci.yml` добавлен отдельный CodeQL job `CodeQL / attestation-java`,
без смешивания одноимённых сгенерированных контрактов с базой анализа backend.
Dependabot отслеживает Maven и Docker модуля; обновления проходят обычный review.
В release gate основного продукта включены `Attestation Java and PostgreSQL security`
и `CodeQL / attestation-java` для того же Git SHA. Это не публикует лабораторный образ.
Начальный baseline только пакета `ru.safeai.attestation`: 607/846 строк,
528/863 ветвей (присланный JaCoCo-отчёт 29.11.2026). Сгенерированные контракты
не входят в baseline; все исходные Java-файлы должны присутствовать в отчёте.
При добавлении V5+ необходимо расширить `lab_migrations.py`, SQL runner и
CI-инвентарь сценариев, а не отключать проверки.

CI проверяет лабораторную упаковку. Required status checks на GitHub и защищённые
release полномочия необходимо подтвердить в настройках репозитория. Production HOLD.

## 11. IntelliJ IDEA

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

| Каталог / настройка | Значение |
| --- | --- |
| `src/main/java` | Sources Root. |
| `src/test/java` | Test Sources Root. |
| `target/generated-sources/contracts` | Generated Sources Root. |
| Остальной `target/` | Excluded. |
| Module SDK / language level | JDK 21 / Java 21. |
| Python Facet | Существующий Python SDK, отдельно от Java SDK. |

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
`SafeAI Attestation Lab DDL` с четырьмя V1–V4 из `src/main/resources/db/migration/`, dialect PostgreSQL. Bootstrap ролей можно добавить отдельно.
Назначать его JDBC-классам и соответствующим SQL-тестам (`test_postgres.py`,
`LabPersistentIntentTest`, `AttestationHardeningChecks`, backend journal adapter).
Не назначать lab DDL всему backend. Динамические SQL-строки и PL/pgSQL могут
оставлять отдельные инспекции даже при корректной реальной SQL-приёмке.

Если IDEA не видит `argparse`, `pathlib`, `str` или другие стандартные объекты
Python, проверить Python Facet. Не устанавливать стандартную библиотеку через pip.

## 12. Модель угроз и ограничения

| Защита | Текущий уровень |
| --- | --- |
| Разделение SQL-ролей | Реализовано в lab, нужна реальная инфраструктурная изоляция. |
| Неизменяемый журнал | Append-only для прикладных ролей, не защита от superuser. |
| Replay/concurrency | Локальные уникальные ограничения, транзакции и тесты. |
| OIDC | Фиксированный профиль, проверка RS256 и claims. |
| Подпись | Независимый public pin, Ed25519 v1, диагностические домены. |
| Сеть | Loopback allowlist, ограничения параметров и ответов. |
| Runtime | Диагностический CLI, без production API. |

Основной JWT и runtime DB login монолита не являются полномочием регистрации
личности, подтверждения или независимого подписания. Однако модель lab доверяет
ОС/Docker, администраторам выделенных систем, корректному provisioning,
IdP credentials и независимому процессу проверки JWT. Две SQL-роли сами по себе
не доказывают, что операции выполняют два разных человека.

Открытые риски и обязательные ограничения:

- Restore всего реестра или одновременно trust snapshot и pin может вернуть
  старое состояние. Нужен независимый монотонный checkpoint (anti-rollback).
- Между PostgreSQL, Keycloak и OpenBao нет общей атомарной транзакции. Отзыв
  после последней проверки требует отдельного атомарного execution gate.
- Lab HTTP и JDBC без TLS ограничены локальным стендом; для production нужны
  TLS с проверкой имени и доверенного CA, при необходимости mTLS и закрытая сеть.
- Пароли и токены частично преобразуются в Java String; очистка char[] не
  гарантирует очистку всех копий. Production требует отдельного secrets provider.
- Connect/read timeout не гарантируют общий дедлайн всех сетевых фаз.
- Независимый signer должен иметь минимальные права на один ключ и назначение.
  Root/unseal не передаются приложению; ротация и отзыв должны быть проверены.
- Скомпрометированный SQL superuser, host или независимый verifier находятся
  за пределами гарантий lab. Одна машина или один администратор могут разрушить
  независимость компонентов даже при разных контейнерах и паролях.
- Не завершены доверенный Source Evidence V3, production PERMIT signer,
  atomic worker и подписанные receipts исполнения/obligations.

Нельзя считать диагностический PASS достаточным основанием для удаления данных.
В случае неопределённого результата commit нельзя автоматически использовать
те же события заново. Требуется новый согласованный Intent и новая аутентификация.

## 13. Дорожная карта

| Этап | Содержание | Статус |
| --- | --- | --- |
| V110 | Database Security Hardening | Принят ранее. |
| R3a.1d.3c.1 | Identity Lab | Конфигурационная приёмка ранее 15/15. |
| R3a.1d.3c.2 | Identity Binding | Реализован, ранее 31 Java + 50 SQL. |
| R3a.1d.3c.3 | Durable Step-up + External Signing | Live E2E требует подтверждения. |
| R3a.1d.4a | Permit Issuer Core + Journal | Ядро и journal lab; интеграция не завершена. |
| R3a.1d.4b.1 | Candidate Handoff + Lab PERMIT | Автономный диагностический контракт. |
| R3a.1d.4b.2a | Persistent Intent + Atomic Receipt | Java и SQL приёмка Fix1 пройдена. |
| R3a.1d.4c.1 | Maven Packaging + Hardening | 207 offline; полная приёмка ожидается. |
| R3a.1d.4b.2b | Trusted Source Evidence V3 | Fix1 локально принят; Fix2 JDBC IT кандидат; Fix3/4 и доверенная подпись предстоят. |
| R3a.1d.4b.3 | Independent PERMIT Signer | Предстоит. |
| R3a.1d.5 | Replay, Concurrency & Security | Предстоит сквозная проверка. |
| R3a.1d.4c.2 | SQL Hardening | 202 SQL-проверки Fix1 пройдены. |
| R3a.1d.4c.3 | Independent Flyway migrations | 19 Flyway-проверок Fix1 пройдены; CI нового SHA предстоит. |
| R3a.1d.4c.4 | Production TLS, Secrets & Isolation | Предстоит. |
| R3a.1d.6 | Интеграционная приёмка | Предстоит. |
| R3a.2 | Atomic Consumption + Worker | Предстоит. |
| R3a.3 | Signed Receipts + Obligation Registry | Предстоит. |
| R3b–R8 | Остальные защищённые сценарии удаления | Предстоит. |
| R9 | Production GO | HOLD. |

Исторические этапы и архитектурные решения:

- [Permit Issuer Core](../docs/erasure/R3a.1d.4a-permit-issuer-core.md)
- [Candidate Handoff](../docs/erasure/R3a.1d.4b.1-candidate-handoff-lab.md)
- [Persistent Intent](../docs/erasure/R3a.1d.4b.2a-persistent-intent-lab.md)

Перед каждым изменением доверенного контракта необходимо сохранить прежние
положительные и отрицательные проверки, добавить сценарии регрессии, выполнить
Java + PostgreSQL + Maven backend, а при изменении упаковки также Docker/Trivy.
Для релиза потребуются отдельные review SBOM, секретов, резервного копирования,
rollback policy, deployment и обязательных CI checks.

**Production HOLD: лаборатория не выдаёт доверенные разрешения и не исполняет
необратимые операции.**

### R3a.1d.4b.2b Fix3.1 — Authority JDBC hardening

See `docs/erasure/R3a.1d.4b.2b-v3-lab-fix3.1.md`. Fix3.1a offline suite now
expects 327 Java checks (V3: 120, including 91 Authority JDBC checks). Fix3.1b
adds nine real backend V110 integration methods, pending full Docker/Maven
acceptance. V3 still diagnostic-only; real two-database integration is pending.

### Fix3.2a–d: independent Inventory contract (diagnostic)

The module stages **four exact backend source files**: the existing PermitVerifier
and AuthorityReader, plus `ChatExecutionFrozenManifest` and `ChatErasureLimits`.
The existing wire format and row limits are unchanged. `JdbcInventorySource`
expects `observe_execution_inventory_v111(uuid,uuid)` on an independently
provisioned source login. This patch deliberately does **not** install V111 or
provision that login. No Spring datasource, application role, direct table query,
content disclosure, signing or execution is introduced. `prepareWithInventory`
recomputes the canonical V1 manifest on every context read (four reads per valid
handoff); missing/invalid/stale results deny with no retry, no fallback and no
undo of a consumed receipt. Existing synthetic diagnostic fixtures are retained;
they are not trusted runtime entry points.

The mandatory offline suite now contains 457 checks, including 130 Inventory
checks. Its JDBC doubles do not establish PostgreSQL function semantics. The
report gate requires seven JUnit wrapper methods, exact Inventory markers,
unchanged previous PostgreSQL/Flyway/JDBC suites, Fix3.1 coverage floors, and
additional source-specific Inventory/Manifest coverage thresholds. Actual Maven,
JaCoCo, Docker and GitHub acceptance remains required. See
`docs/erasure/R3a.1d.4b.2b-v3-lab-fix3.2a-d.md` for the SQL boundary and next stage.
