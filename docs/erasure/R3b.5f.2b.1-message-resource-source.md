# R3b.5f.2b.1 — реальный независимый источник ресурса сообщения

Статус: кандидат для отдельной лабораторной приёмки. Не выдаёт PERMIT.
V112, V113 и Attestation V1–V8 неизменны; постоянные таблицы SEALED.

## Почему отдельная граница

V103/V105 и Authority/Inventory V109–V111 описывают дело типа CHAT,
scope FULL_CHAT_CONTENT. Одобрение целого чата нельзя использовать как
Review/Approval конкретного сообщения. R3b.5f.2a доказал постоянный журнал
с синтетическим источником; этот шаг подключает к отдельному JDBC reader
реальные таблицы Backend. Это только наблюдение ресурса, **не манифест,
не подпись, не полномочия на удаление и не публикация в журнал**.

## Схема

```mermaid
flowchart TD
    A["Tenant, chat, message, scope — только селектор"] --> B["Независимый read-only JDBC"]
    B --> C["observe_message_resource_lab — PG16, V113"]
    D["Реальные users / organizations / roles"] --> C
    E["chat_sessions / chat_messages / dependencies"] --> C
    F["Policy / authority epoch / holds epoch / actual holds"] --> C
    C --> G["Приватное наблюдение: owner, версии, зависимости, digest"]
    C --> H["DENIED при отсутствии, drift или hold"]
    G --> I["STOP — message-specific Review, MFA, trust и publisher предстоят"]
```

- SQL только в `backend/src/test/resources/erasure-pending/message-resource-source.sql`.
  Установка исключительно мигратором в одноразовой БД
  `safeai_message_source_disposable`, в одной транзакции после V113.
- `MessageExecutionResourceReader` — чистый JDBC, без Spring bean или runtime
  конфигурации. Один read-only READ COMMITTED запрос в свежем соединении.
  Нет fallback на application datasource. Возвращает пустой результат при
  отсутствии, ошибке, несовпадении селектора, дубликате или превышении времени.
- Изоляция: отдельный LOGIN без членства, raw table/column grants, TEMP,
  CREATE, дополнительных пользовательских функций и grant option. Проверка
  эффективных ACL и метаданных SECURITY DEFINER при каждом запросе.
- В SQL владельца, токен, auth/policy/catalog/authority/holds epochs,
  принадлежность сообщения, его роль и зависимости получают из реальных
  таблиц. Тип запроса не является разрешением на действие.
- Блокируются недоступный/архивированный чат, чужой tenant/чат, несовместимый
  тип сообщения, уже маскированное или не завершённое сообщение, выключенный
  субъект/организация/политика, SUPER_ADMIN, активное или неоднозначное
  выполнение, незавершённое legacy-удаление, удержания V86 и V105.
- Списки UUID связей ограничены 10 000 на вид, без возврата усечённого
  результата. Ответы, turns, retrievals, passports, citations, факт
  передачи провайдеру отдельно видимы в приватной проекции.
- Приватный SHA-256 включает точное содержимое **внутри** SQL и контекст,
  версии, идентификаторы зависимостей/немаскированных запросов.
  Не возвращаются текст сообщения, query text или provider IDs. Digest
  потенциально чувствителен, не писать в лог, не экспортировать.
  Это локальная PG16-кандидатная канонизация; она ещё не окончательный
  подписываемый manifest и не доказывает физического удаления.

## Приёмка

```bash
cd backend
./mvnw --batch-mode --no-transfer-progress \
  -Dtest=MessageIndependentResourceIT,MessageExecutionResourceReaderTest test
cd ..
python3 -B .github/scripts/check-message-resource-reports.py backend/target/surefire-reports
```

JUnit использует реальный Testcontainers PostgreSQL, настоящие миграции
V1–V113, fixture-сообщения и настоящие таблицы политики/удержаний, а не
подставные строки JDBC. Проверяются изменённый граф ответа, неверный tenant
и scope, запрет прямых прав, read-only и READ COMMITTED, drift колоночных
ACL, rollback и commit политики/удержания, смена токен-версии, отсутствие
PERMIT и неизменность содержимого. Отдельный gate требует точный testcase
и маркер, без пропусков. Полная историческая приёмка остаётся обязательной.

## Что ещё нужно до отключения SEALED

R3b.5f.2b.2: собственные неизменяемые request/review/approval для сообщения;
привязка двух независимых MFA событий (и при необходимости reviewer proof)
к точной операции и resource digest; настоящие grants и Legal Hold epochs,
полный канонический manifest (включая зависимые доказательства),
независимая публикация источника в журнал и повторные проверки.

Далее: изолированные ключи и внешняя ревизия доверия с защитой от отката,
reconciliation неопределённых исходов, production provisioning/Flyway,
проверки восстановления, ACL и изоляции процессов. В этом шаге нет
фактической IdP/MFA-интеграции, message-specific approvals или публикации
в PostgreSQL-журнал 5f.2a. Инвентарь не должен самостоятельно создавать
Observation подписанта. Никакого production worker до полной приёмки.
