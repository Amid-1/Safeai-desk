# IntelliJ IDEA: таблицы лаборатории V106

## Назначение

`ChatExecutionV106MigrationIT` создаёт три дополнительные таблицы
в одноразовом контейнере PostgreSQL после настоящих миграций.
Они не входят в схему приложения и не нужны работающему Backend.

* `lab_replay_slot` — единственная лабораторная резервация для permit,
  запроса и версии ресурса.
* `lab_execution_target` — изолированная проекция сообщения для проверки
  атомарного изменения. Настоящие данные V86 не изменяются.
* `lab_receipt_obligations` — обязательства лабораторной квитанции и подпись.
  Квитанция не является разрешением на production-удаление.

```mermaid
flowchart TD
    P["erasure_execution_permits_v106"]
    R["lab_replay_slot"]
    T["lab_execution_target"]
    O["lab_receipt_obligations"]
    P -->|permit_id| R
    R -->|applied_permit| T
    R -->|permit_id| O
```

`tools/ide/chat-execution-lab.sql` повторяет определения (включая типы,
ограничения и внешние ключи) из метода `exerciseReplayFence`. Это модель
для анализа SQL в IDE, а не исполняемый SQL-скрипт.
При изменении CREATE TABLE в тесте нужно сверять и обновлять модель.

## Однократная настройка IntelliJ

1. Открыть **Database → Data Sources and Drivers**.
2. Создать отдельный **DDL Data Source** с именем
   `SafeAI Backend V106 Lab`. В Sources добавить DDL-файл
   `tools/ide/chat-execution-lab.sql`, диалект PostgreSQL.
3. В Sources выбрать **+ → Extend Data Source**, если доступно,
   и подключить существующий локальный источник Backend,
   содержащий настоящие таблицы и функции V106–V111 в схеме public.
   Не подключать production. Если нет подходящего источника,
   включить в новую DDL-модель папку
   `backend/src/main/resources/db/migration/` и проверить, что IDE
   корректно построила схему. Не добавлять одновременно полную копию
   схемы и те же миграции: это приводит к дублированию определений.
4. Apply → OK, обновить DDL Data Source. В public проверить наличие
   всех трёх lab-таблиц, их столбцов, а также
   `erasure_execution_permits_v106`.
5. **Settings → Languages & Frameworks → SQL Resolution Scopes**:
   добавить точный путь к файлу
   `backend/src/test/java/ru/safeai/gateway/common/db/ChatExecutionV106MigrationIT.java`.
   Назначить созданную модель. Если базовые таблицы не видны,
   проверить Extend Data Source или включить также исходный локальный
   Backend-источник в scope этого файла.
6. В SQL Dialects проверить PostgreSQL для этого Java-файла
   и вспомогательного SQL-файла. SQL language injection должна
   быть включена. После индексации проверить переход к определению
   (Cmd+B) из SQL-строки на каждую lab-таблицу и её столбцы.

Не менять Project mapping для всех модулей, не затрагивать существующий
SafeAI Attestation Lab, не отключать инспекции. Модель не нужно
запускать через SQL Console, создавать в реальной БД или добавлять
в Flyway locations. Не экспортировать реальные данные.

Официальные инструкции:
[DDL data sources](https://www.jetbrains.com/help/idea/ddl-data-sources.html),
[SQL Resolution Scopes](https://www.jetbrains.com/help/idea/settings-languages-sql-resolution-scopes.html).

## Проверка после рефакторинга

Из корня репозитория:

```bash
git diff --check
(cd backend && ./mvnw -ntp -Dtest=ChatExecutionV106MigrationIT test)
python3 -B -m unittest discover -s .github/scripts -p 'test_*.py'
```

Затем проверить trusted-source manifest и после отдельного коммита
запустить независимые Gitleaks и Semgrep для нового снимка.
DDL-модель не заменяет выполнение интеграционного теста и не доказывает
готовность production.
