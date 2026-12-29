# R3b — PostgreSQL 16: локальная DDL-модель для IntelliJ IDEA

## Что является источником истины

- Постоянные `public.message_admission_r3b` и `public.message_journal_r3b`:
  опубликованные V112 и V113 либо каталог отдельной disposable PostgreSQL 16
  с этими миграциями.
- Временные таблицы с такими же именами в `pg_temp`: эталонный блок
  `$shape113$` из V113 и `db/acl/runtime-v90.sql`.
- `pg_catalog.trigger`: настоящий системный псевдотип PostgreSQL, не
  пользовательский тип.

`tools/ide/message-erasure-r3b.sql` — дополнение для DDL Data Source,
а не копия всей схемы Backend. Оно содержит только две итоговые структуры
в виртуальной схеме `pg_temp`: колонки, порядок, типы, NOT NULL, DEFAULT,
CHECK, UNIQUE, PK и оба составных FK из V112 и V113.
Итоговые CREATE TABLE вместо последовательных ALTER нужны для статического
анализа IDE. Таким образом, постоянные public-таблицы не дублируются.

В настоящем PostgreSQL `pg_temp` — псевдоним временной схемы текущей сессии.
В IDE декларация `CREATE SCHEMA pg_temp` моделирует только это имя. Она
не предназначена для исполнения; PostgreSQL резервирует имена схем с
префиксом `pg_`. Триггеры, владельцы, права, транзакционное поведение
и реальные индексы проверяются настоящей миграцией и ACL, а не IDE-моделью.

**Не выполнять модель через SQL Console, не добавлять в Flyway locations,
не копировать в bootstrap или production.** Не выдавать дополнительных
прав runtime-ролям ради IDE. Не создавать пользовательский тип trigger.

## Однократная локальная настройка

1. **Database → Data Sources and Drivers → DDL Data Sources → +**:
   создать `SafeAI Backend R3b IDE` с диалектом PostgreSQL.
2. В **Sources** добавить только
   `tools/ide/message-erasure-r3b.sql`.
3. В **Extend** выбрать существующий локальный Backend DDL Data Source
   с настоящими миграциями V1–V113. Если он не настроен, создать
   отдельный родительский DDL Data Source из
   `backend/src/main/resources/db/migration/` (только миграции, без ACL
   и без самой R3b-модели). Если миграции не полностью распознаются IDE,
   использовать в качестве родителя локальный disposable PostgreSQL 16,
   уже мигрированный до V113. Не подключать production или старую БД до V112.
   Если Extend недоступен, выбрать оба источника в Resolution Scope:
   авторитетный Backend и R3b IDE. Не добавлять полный schema dump поверх
   миграций и не включать одновременно два источника с одинаковыми
   public-определениями.
4. **Apply → OK**, обновить источник. В Database проверить:
   - public → обе R3b-таблицы, включая signed-колонки V113;
   - pg_temp → обе R3b-таблицы, включая request_id и permit_digest.
5. **Settings → Languages & Frameworks → SQL Resolution Scopes**:
   добавить точные пути, назначить `SafeAI Backend R3b IDE`:

   | Path | Назначение |
   | --- | --- |
   | `backend/src/main/resources/db/acl/runtime-v90.sql` | Проверка итоговой схемы |
   | `backend/src/main/resources/db/migration/V113__message_erasure_signed_admission.sql` | Проверка эталона V113 |

   V112 содержит свои собственные CREATE TABLE и не требует дополнительного
   scope. Не изменять project-wide mapping, Attestation Lab либо V106 Lab.
   В V113 итоговый scope помогает разрешению имён, но не является снимком
   схемы на промежуточном шаге V112→V113.
6. В **SQL Dialects** проверить PostgreSQL для этих двух файлов и модели.
   Для pg_catalog оставить системные объекты IDE включёнными.
   Для локального live-источника при необходимости обновить интроспекцию
   public и pg_catalog. Не создавать псевдотип вручную.
7. Проверить Cmd+B / Go to Declaration отдельно на
   `public.message_admission_r3b`, `pg_temp.message_admission_r3b`,
   `pg_temp.message_journal_r3b`, `request_id`, `permit_digest`
   и `pg_catalog.trigger`.

Если конкретная версия IDE всё ещё не распознаёт временную схему внутри
PL/pgSQL, сначала убедиться, что таблицы видны в DDL Data Source и правильный
scope назначен. Не менять миграции и не отключать SQL-инспекции глобально.
Обязательная ручная проверка в IntelliJ нужна: CLI не запускает парсер IDE.
Локальные настройки .idea, подключения и учётные данные не коммитить.

## Проверка модели и изменения

Из корня репозитория:

```bash
python3 -B tools/ide/check-message-erasure-r3b.py
python3 -B -m unittest discover -s .github/scripts -p 'test_message_erasure_ide.py'
python3 -B -m unittest discover -s .github/scripts -p 'test_message_erasure_v113.py'
```

Первый скрипт только читает указанные файлы. Он не подключается к БД,
не изменяет рабочее дерево и не обновляет lock. Прямо сверяет определения
CREATE из V112 и ADD из V113 с эталонными определениями V113, требует
точного совпадения эталонного блока V113 с runtime ACL, затем проверяет
содержимое модели. CI policy содержит обе группы регрессий, включая
отрицательные проверки изменений типов, DEFAULT, NOT NULL, FK и полей.
Это специально ограниченный проверенный формат известных миграций,
а не универсальный SQL-парсер.

Для ручного review можно получить кандидат в новый файл вне репозитория:

```bash
CANDIDATE="$(mktemp "$HOME/SafeAI-R3b-IDE-DDL-XXXXXX")"
python3 -B tools/ide/check-message-erasure-r3b.py --print > "$CANDIDATE" &&
diff -u tools/ide/message-erasure-r3b.sql "$CANDIDATE"
```

В будущей миграции изменить контракт модели только после review новой
схемы и проверки на disposable PostgreSQL. Не исправлять опубликованные
миграции и не синхронизировать модель по непроверенному production dump.

## Реальная PostgreSQL-приёмка

Сравнение модели с исходниками не заменяет проверку каталога на сервере.
Существующий интеграционный тест `pendingMessageWorkerMasksOnlyAdmittedContent`
применяет настоящие миграции, проверяет sealed-режим, ACL и выполняет
`$shape113$` на реальном PostgreSQL; двумя EXCEPT ALL сравниваются фактические
колонки, ограничения, индексы и внутренние триггеры с эталоном.
Новая офлайн-проверка связывает IDE-модель с этим эталоном, но сама не
исполняет DDL-модель на сервере. Для свежего подтверждения из корня:

```bash
(
  set -e
  cd backend
  ./mvnw --batch-mode --no-transfer-progress \
    -Dtest=ChatExecutionV106MigrationIT#pendingMessageWorkerMasksOnlyAdmittedContent test
)
```

Тест использует существующую одноразовую Testcontainers PostgreSQL-лабораторию.
Не указывать URL постоянной БД и не отключать failIfNoSpecifiedTests.
После фиксации изменений обычные security CI, Flyway immutability,
trusted-source gate и production HOLD остаются обязательными.

Документация:
- [DDL data sources](https://www.jetbrains.com/help/idea/ddl-data-sources.html)
- [Data Sources and Drivers](https://www.jetbrains.com/help/idea/data-sources-and-drivers-dialog.html)
- [SQL Resolution Scopes](https://www.jetbrains.com/help/idea/settings-languages-sql-resolution-scopes.html)
- [Pre-introspected system catalogs](https://www.jetbrains.com/help/idea/pre-introspected-objects-from-system-catalogs.html)
- [PostgreSQL 16 pseudo-types](https://www.postgresql.org/docs/16/datatype-pseudo.html)
