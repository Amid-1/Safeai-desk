# R3a.1d.3c.2 — независимый реестр привязок личности

**Статус:** Java core и SQL registry candidate. Не production, не HTTP API, не issuer.

## Что изменилось

Новый каталог `attestation-service` не входит в Maven backend и не запускается вместе с ним.
Он компилирует новый Java 21 код и два существующих контракта backend без изменений этих файлов.
Основной JWT, Spring, frontend, V1–V110, runtime ACL и основной Docker Compose не изменены.
Нет новых Maven зависимостей. Для локальной диагностики используется существующий JDBC jar.

```mermaid
flowchart TD
  OP1[Independent proposer] --> P[Immutable proposal]
  OP2[Independent approver] --> B[Binding registry]
  P --> B
  B --> R[Read-only pair observation]
  V[V110 protected authority observation] --> S[Separate Java diagnostic]
  R --> S
  S --> M[METADATA_MATCH_ONLY or DENIED]
  M --> H[No evidence or permit]
```

Реестр хранит точное соответствие issuer + subject с UUID пользователя и организации.
Не использует email, логин, имя, токен SafeAI или данные браузера как доказательство.
Для лаборатории issuer жёстко фиксирован, subject — канонический UUID Keycloak.

## 1. Автономная приёмка Java

Из корня репозитория:

```bash
bash attestation-service/run.sh test
bash attestation-service/run.sh --help
```

Ожидаем `IDENTITY BINDING JAVA PASS: 31 tests; no evidence or permit issued`.
Тесты используют in-memory наблюдения. JDK 21, `-Xlint:all -Werror`.
Сборка во временном каталоге, автоматически удаляемом после завершения.

## 2. PostgreSQL 16 integration candidate

Убедись, что Docker Desktop запущен. Используется уже загруженный локальный образ проекта:

```bash
python3 attestation-service/test_postgres.py
```

Если тег образа отличается от стандартного, укажи фактический существующий локальный образ:

```bash
python3 attestation-service/test_postgres.py --image pgvector/pgvector:0.8.6-pg16-bookworm
```

Скрипт фиксирует ID образа, не скачивает его и требует PostgreSQL 16.
Создаётся отдельный контейнер `safeai-idbind-it-<random>`, без сети и открытых портов.
Для теста используется trust-аутентификация только через локальный сокет этого контейнера.
Никаких постоянных секретов или production данных. Скрипт удаляет только свой контейнер и его
анонимные volumes. Не использует `docker compose down`, основной проект или Identity Lab.

Проверяются реальные SQLSTATE, неизменяемая история, роль инициатора и роль утверждающего,
запреты raw SELECT/UPDATE/CREATE/TEMP, точный issuer, коллизии, replay, конкуренция двух
утверждений, отмена старой привязки, новая привязка, запрет переноса между организациями.
Ожидаем `IDENTITY BINDING POSTGRES PASS: ... checks; disposable DB only`.

Этот тест ещё не выполнен автором патча: в среде сборки нет Docker/PostgreSQL.
Если он падает, не применять bootstrap к постоянной БД и не ослаблять условия SQL.

## 3. Контракт управления привязками

В отдельном, независимо управляемом PostgreSQL-кластере должна быть создана БД
`safeai_attestation_lab`. SQL bootstrap предназначен ТОЛЬКО для новой пустой БД на этом кластере.
Он проверяет имя БД, superuser, отсутствие прежнего реестра и ролей основного приложения.
На обычной SafeAI БД выполнять его нельзя. В Flyway backend этот SQL не включается.

```text
safeai_idbind_owner       NOLOGIN, владеет схемой и функциями
safeai_idbind_proposer    NOLOGIN, proposal + revoke после независимого provisioning
safeai_idbind_approver    NOLOGIN, inspect + approve + revoke после provisioning
safeai_idbind_reader      NOLOGIN, read_pair после provisioning
```

После отдельной приёмки DBA может выполнить `sql/bootstrap-lab.sql` в транзакции:

```bash
psql -X -v ON_ERROR_STOP=1 -1 -f attestation-service/sql/bootstrap-lab.sql
```

Эта команда приведена только как контракт для DBA. Она требует заранее открытого подключения
к выделенной БД от bootstrap superuser. Не запускать без явной проверки целевого подключения.
На текущем этапе использовать автоматический одноразовый тест из раздела 2, а не эту команду.

Все роли изначально NOLOGIN, без членства в других ролях, CREATE, TEMP и прав на таблицы.
Независимый provisioning LOGIN, секретов, TLS, DB audit и сетевых ACL остаётся отдельным gate.
Сервис не имеет прав на регистрацию или изменение привязки. Он использует только read_pair.

Функции (аргументы UUID, кроме issuer):

```text
propose(id, issuer, subject, org, user, change_ref) -> expected_epoch
inspect_proposal(id) -> immutable proposal
approve(id, approval_ref) -> enrolled_epoch
revoke(binding_id, change_ref) -> revoked_epoch
read_pair(owner_binding_id, approver_binding_id) -> active metadata rows
```

Два оператора должны независимо проверить принадлежность идентификаторов живым сотрудникам,
организацию и основание изменения по защищённому процессу вне монолита. Утверждающий читает
immutable proposal перед утверждением. `change_ref` и `approval_ref` — уникальные ссылки на
разные записи внешнего журнала согласования, а не подписи или сами доказательства.
Прямой SQL-вызов не доказывает, что эту проверку реально выполнил человек.

Общие изменения сериализуются блокировкой `registry_state`; epoch увеличивается только на
успешном утверждении/отзыве. Pending proposal после любого изменения реестра теряет актуальность.
Срок proposal 24h. Отозвать активную привязку может любой из двух операторов.
История append-only, все использованные subject навсегда резервируются и не переиспользуются.
После отзыва новую привязку для того же SafeAI UUID можно создать только с новым subject и
binding ID, в той же организации. Перенос между организациями намеренно не поддерживается.
Глобальный epoch консервативно инвалидирует даже не связанные с конкретным пользователем
изменения, чтобы не допустить ABA в текущей проверке. Он не является внешним monotonic pin.

## 4. Java диагностика

`IdentityBindingService.assess` принимает текущий `ChatExecutionPermitVerifier.Binding`,
holdRevision и две ссылки на привязки owner/approver. Они пока НЕ являются проверенными
OIDC событиями. Контракт `Binding` требует трёх разных SafeAI UUID (owner/reviewer/approver).
Reviewer проверяется существующим V110 контрактом, отдельный step-up reviewer не заявлен.

Порядок проверки:

1. Чтение двух активных привязок в одном SQL snapshot, без кэша, read committed.
2. Точное сравнение issuer/subject/binding ID/enrollment epoch/org/user.
3. Независимое V110 наблюдение через уже существующий ChatExecutionAuthorityReader.
4. Сравнение case, resource, review, hold, actor, org, policy и authority версий и intake digest.
5. Повторное чтение пары с тем же registry epoch, отказ при любых изменениях.
6. Проверка срока наблюдения и общего 15s машинного окна. Исключение -> DENIED.

Возвращается только `METADATA_MATCH_ONLY` или `DENIED`. Первый результат не означает,
что предъявитель действительно владеет Keycloak аккаунтом. Сервис ничего не подписывает.
Нет permit, JWT, Spring bean, HTTP endpoint, worker wiring или удаления.
Не передавать этот результат в существующий execution path.

CLI после независимого provisioning:

```bash
bash attestation-service/run.sh check /path/to/candidate.properties
```

См. `candidate.example.properties` (искусственные UUID/версии, заведомо не реальные данные).
Пароли двух отдельных DB ролей вводятся скрыто. Только loopback JDBC без query options,
разные endpoint порты, SQL query timeout 5s, connect 5s, socket 6s. Не production TLS.
Ожидаемый отказ для пустой базы и отсутствующих привязок — `DENIED`, exit 2.
При корректных метаданных — `METADATA_MATCH_ONLY`, exit 0; никаких доказательств не выдаётся.
Не включать LOGIN `safeai_erasure_authority_source` на постоянной БД ради прохождения тестов.
В этой поставке реальный JDBC доступ к основной базе намеренно не активируется.

## 5. Threat model / открытые gates

- Монолит, его JWT и runtime DB login не считаются полномочием enrollment или approve.
- Независимые DBA/операторы, ОС/Docker и действительные IdP credentials пока доверены.
- Две роли SQL не доказывают, что за ними стоят два разных человека.
- Одновременный доступ администратора к двум DB или обоим операторам разрушает изоляцию.
- Смена subject, отзыв, повторное утверждение и гонка проверяются на уровне реестра.
- DB restore/rollback и отзыв после последнего чтения ещё не устранены атомарно.
- Нужны внешний monotonic pin, binding revision в подписанных контрактах, одноразовый durable
  step-up, проверенная привязка к операции, защищённый транспорт и atomic execution gate.
- Реальная проверка IdP claims и OpenBao signing сюда не включена; это R3a.1d.3c.3.
- Требуется финальный review LoA/WebAuthn Policy и замена раскрытых ранее KMS секретов.
- JDBC integration с двумя реальными DB, CI/staging, restore и production review не доказаны.
- V111 не добавлена: новая схема находится за отдельной границей доверия, не в main Flyway.

Production, выдача permit и удаление остаются HOLD. Не считать этот checkpoint их приёмкой.

## R3a.1d.3c.3 — Durable Step-up Events + External Signing (lab candidate)

Новый этап расширяет предыдущий реестр в отдельной лабораторной БД. V110 не изменяется.
Основной SafeAI Desk не получает токены OpenBao, права нового реестра или новые endpoints.

### Автономная приёмка

```bash
bash attestation-service/run.sh test
python3 attestation-service/test_postgres.py
```

Ожидаются прежние 31 Java и 50 PostgreSQL проверок, а также новые строки STEP-UP JAVA PASS
и STEP-UP POSTGRES PASS. PostgreSQL-тесты используют отдельный одноразовый контейнер без
опубликованных портов и без внешней сети. Для CI используется уже рассмотренный digest образа
из основного Dockerfile (как исходный upstream-образ, не production-образ SafeAI).

### Что сохраняет реестр

`sql/step-up-lab.sql` — новая отдельная SQL-схема; bootstrap предыдущего этапа не меняется.
Вход по роли `safeai_stepup_lab` по умолчанию выключен. SQL-функции проверяют сессию, текущие
привязки, общий epoch, nonce digest, subject и время. Подпись JWT проверяет только Java,
а доверенная роль SQL предполагает правильную работу независимого процесса. Не выдавать эту роль
основному приложению, оператору браузера или пользователю. Прямой доступ к таблицам отсутствует.

Запрос и событие сохраняются отдельно. Оба события одноразово погашаются до подписи.
При сбое после commit подписывать повторно нельзя: нужен новый operation UUID.
JWT, authorization code, PKCE verifier, пароль и KMS token не сохраняются в таблицах.

### Реальная лабораторная цепочка (после закрытия блокеров)

До выполнения этой части проверить LoA и WebAuthn Policy и заменить раскрытые секреты OpenBao.
Убедиться, что Keycloak и OpenBao по-прежнему изолированы и используют только loopback.
Вход с паролем и WebAuthn выполняется в браузере отдельно за каждого пользователя.
Использовать две отдельные браузерные сессии либо завершить старую SSO-сессию перед вторым входом.
Скрипт запускается из интерактивного терминала; порт 18882 должен быть свободен.
Потребуется ранее установленный JDBC jar из Maven cache (см. предыдущие разделы).

```bash
python3 attestation-service/stepup_live_lab.py
```

Вводятся два Subject UUID тестовых Keycloak-аккаунтов. Скрипт создаёт одноразовый PostgreSQL,
случайные UUID синтетических организации и пользователей и лабораторные привязки. Никаких
данных основного приложения не читает. PostgreSQL публикуется только на случайном IPv4 loopback
порту, с одноразовыми паролями. После завершения контейнер и его данные удаляются.

Java запрашивает независимо полученный публичный ключ lab-identity версии 1 (raw base64, 32 байта)
и краткоживущий ограниченный signing token. Root Token в эту программу вводить запрещено.
Оператор OpenBao должен заранее получить публичный pin из административного источника и выпустить
токен только на `transit/sign/lab-identity` с `update`, без default policy. TTL должен покрывать
оба входа (например 5 минут); затем оператор отзывает токен. Не передавать секреты в чат или Git.
Пока замена раскрытых секретов не завершена, реальный live probe оставляем HOLD.

После двух входов Java погашает события транзакционно и вызывает OpenBao с `key_version=1`.
Подпись проверяет локально по публичному pin, а не по ключу из ответа сервера.
Окно подписи 15 секунд.
Непосредственно до и после подписания проверяется epoch. Это диагностика, не атомарная защита
между двумя независимыми хранилищами и не доказательство отсутствия всех гонок.
Ожидаемый результат: `STEP-UP LIVE LAB PASS` (на текущем этапе ещё не получен).

### Безопасность и оставшиеся ограничения

- Домен `SAFEAI_LAB_STEP_UP_DIAGNOSTIC_V1` не совместим с production source evidence или Permit.
- Контекст операции включает все поля Binding, hold revision и две точные привязки с epoch.
  В live probe значения Binding синтетические, не полученные из V110. ExternalPin и доверенное
  наблюдение authority ещё не связаны с probe. Не подключать результат к исполнению удаления.
- Текущий production Candidate действует 2 минуты, два входа могут занять до 4 минут.
  SourceEvidence требует auth_time не раньше выпуска Candidate. Нужен отдельный согласованный
  challenge-to-candidate контракт; просто увеличить TTL или ослабить проверку времени нельзя.
- SQL не может проверить JWT самостоятельно. Скомпрометированный независимый writer вне гарантий
  данной лаборатории; production требует отдельного доверенного процесса и политики доступа.
- История хранится между подключениями PostgreSQL; live fixture удаляется намеренно.
  Не решена защита от восстановления всего реестра из старой резервной копии.
- OIDC использует фиксированный HTTP loopback и JWKS Keycloak. Production TLS, пин доверия,
  контроль realm policy, rotation и независимая проверка deployment ещё не приняты.
- ACR=2 не является универсальной гарантией WebAuthn; она зависит от настроенной политики IdP.
  auth_time имеет секундную точность; nonce и PKCE связывают аутентификацию с запросом.
- В live probe подпись не возвращается вызывающему приложению и не сохраняется как разрешение.
  Полное совместимое доказательство, доверенный transport, actual authority signing и Permit
  остаются закрыты до отдельной интеграционной приёмки.
- Отдельный workflow `Attestation Security CI` запускает оба набора тестов в PR к main и на main.
  Required status check на GitHub и release gate надо подтвердить отдельно. Production HOLD.
