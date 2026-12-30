# Воспроизводимая настройка IDE — SafeAI-Desk

## 1. Предварительные требования

* JDK 21 (не только JRE), доступны `java` и `javac` через `JAVA_HOME` или PATH.
* Python 3.10+ для синтаксиса и стандартной библиотеки lab-скриптов; рекомендуется версия, уже
  проверенная на рабочем компьютере или в CI. Сам по себе этот минимум не сертифицирует все версии
  Python для всех тестов.
* Git; IntelliJ IDEA с поддержкой Java/Maven и включёнными Python, Database Tools and SQL.
* Для обычной IDE-настройки Docker, запущенная база PostgreSQL и OpenBao не нужны.

Из корня репозитория на macOS/Linux:

```bash
bash tools/ide/setup-ide.sh --check
```

Можно использовать существующий интерпретатор, в том числе внешний venv:

```bash
PYTHON="$HOME/.venvs/safeai-desk/bin/python" bash tools/ide/setup-ide.sh --check
```

Для новой рабочей станции, только если нужен новый локальный venv:

```bash
bash tools/ide/setup-ide.sh --create-venv
```

Создаётся корневая `.venv/` лишь когда она отсутствует, Git её игнорирует и в ней нет отслеживаемых
путей. Скрытые установки/скачивания пакетов не выполняются, pip не устанавливается. Если окружение
уже существует, его не перезаписываем. На Windows можно вызвать те же проверки:

```powershell
python -B tools/ide/setup_ide.py --check
```

Для создания окружения используется `--create-venv`. Скрипты Docker-лаборатории могут отдельно
требовать Unix.

Команда **не** импортирует проектный код, не запускает тесты миграций и не вносит изменений в
`.idea`. Проверка синтаксиса выполняется текущим Python, без создания файлов `.pyc`.

## 2. Java и Python в IntelliJ

1. Открыть существующий корень проекта, а не создавать вложенный проект.
2. Project Structure → Project / Modules: оставить модули Java/Maven и их source roots; назначить
   JDK 21. Не изменять Maven resource roots ради Python.
3. Project Structure → SDKs: зарегистрировать Python SDK существующего окружения. В Modules у Python
   facet модуля `safeai-attestation-lab` выбрать путь, напечатанный скриптом. Для Python-скриптов в
   корневом модуле (включая `.github/scripts`) назначить тот же SDK соответствующему модулю.
   Названия пунктов могут отличаться по версии IDE/плагина.
4. Дождаться индексации. Если анализатор не видит `os`, `argparse`, `pathlib`, проверить именно
   назначенный SDK и доступность его стандартной библиотеки. Это не внешние пакеты, устанавливать их
   через pip не нужно. Не заменять Java SDK на Python SDK всего Java-модуля.

## 3. DDL Data Source

Database → Data Sources and Drivers → DDL Data Sources: создать или открыть
**SafeAI Attestation Lab** с диалектом PostgreSQL.

В Sources должны быть **ровно два источника для этой модели** (пути относительно корня):

| Источник | Назначение |
|---|---|
| `attestation-service/src/main/resources/db/migration/` | Настоящие схемы и функции Attestation |
| `tools/ide/attestation-history.sql` | Служебная таблица Flyway вне миграций |

Добавить второй источник через плюс, сохраняя первый. Если ранее использовался
`attestation-service/local-ide-ddl/attestation-history.sql`, заменить **только его запись в
Sources** на новую, не подключать обе версии и не удалять локальный файл автоматически. Не
подключать полный pg_dump параллельно с миграциями: это дублирует определения. Не заменять папку
миграций полным дампом.

Apply → OK, затем обновить DDL-источник. Ожидаемые схемы для V8:

* attestation_history → tables → flyway_schema_history (10 столбцов)
* identity_binding
* permit_issuance_lab
* persistent_intent_lab
* step_up_lab

DDL Data Source — модель для анализа кода, не соединение с реальной БД. Никогда не выполнять
`tools/ide/attestation-history.sql` в PostgreSQL, не добавлять в Flyway locations, не копировать в
`db/migration` или SQL bootstrap.

## 4. SQL Resolution Scopes и SQL Dialects

Settings → Languages & Frameworks → SQL Resolution Scopes:

| Path (от корня) | Resolution Scope |
|---|---|
| `attestation-service` | SafeAI Attestation Lab |
| `.github/scripts/test_attestation_ci.py` | SafeAI Attestation Lab |

В SQL Dialects назначить PostgreSQL этим путям и вспомогательному файлу DDL. Не менять глобальный
scope других модулей/баз. Проверить `HISTORY_SQL` в `lab_migrations.py` и переход к определению
`flyway_schema_history`. Для встроенных SQL-строк должна работать SQL language injection.

Негативные тесты намеренно используют UPDATE/DELETE без WHERE в проверках отказа. Существующие узкие
`# noinspection SqlWithoutWhere` сохраняются. Не включать глобальное подавление SQL-инспекций и не
добавлять искусственные WHERE к проверкам безопасности. Другие ошибки диагностики следует
исследовать отдельно.

## 5. Обновление модели и проверки

При изменении версии Flyway или структуры history не обновлять модель по догадке. Сравнить с
schema-only экспортом из **одноразовой лабораторной** БД. В V8 уже есть launcher
`test_postgres.py --flyway --ide-schema-only`, который использует disposable Docker-контейнер
и проверяет историю миграций. Это отдельная необязательная операция, для которой нужны
локальный Docker, reviewed PostgreSQL image и Maven; не запускать на production. Сначала проверить
актуальный help. Пример для
локального Mac/Linux, когда эти prerequisites установлены:

```bash
# Путь к новому файлу; не перезаписывать существующий экспорт.
DDL="$HOME/SafeAI-Attestation-IDE-$(date +%Y%m%d-%H%M%S).sql"
python3 attestation-service/test_postgres.py --flyway --ide-schema-only "$DDL" &&
bash tools/ide/setup-ide.sh --verify-history-dump "$DDL"
```

Сравниваются только определения schema/table из pg_dump (без нормализации типов и ограничений;
пробелы несущественны). При расхождении инструмент останавливается без изменений, требуется ручной
review. Не переносить полный dump в Git. Отсутствие свежего экспорта не препятствует обычной
локальной проверке IDE; её успех не доказывает актуальность схемы на сервере.

Регрессии инструмента и проекта:

```bash
python3 -B -m unittest discover -s tools/ide -p 'test_*.py'
python3 -m unittest discover -s .github/scripts -p 'test_*.py'
git diff --check
```

Это не заменяет полную CI-матрицу и интеграционные проверки. Production HOLD и правила выпуска не
меняются.

## 6. Что переносится в Git

В Git — только вспомогательный DDL, скрипты, их тесты и данная инструкция. Не сохранять личный путь
SDK, настройки подключения/учётные данные, venv, экспорт полного дампа, новые IDE-generated файлы.
Существующую политику репозитория для файлов `.idea` не менять (часть файлов может быть уже
tracked); не добавлять локальные изменения IDE в этот коммит.

При свежем клонировании шаги 1–4 выполняются для новой машины. Модель и пути источников
воспроизводимы, но IDE хранит назначение SDK и сам DDL Data Source локально. Автоматическая запись
JetBrains XML не используется: форматы могут зависеть от версии плагинов, а перезапись способна
повредить другие источники.

Документация JetBrains:
* [DDL data sources](https://www.jetbrains.com/help/idea/ddl-data-sources.html)
* [SQL Resolution
  Scopes](https://www.jetbrains.com/help/idea/settings-languages-sql-resolution-scopes.html)
* [SQL Dialects](https://www.jetbrains.com/help/idea/settings-languages-sql-dialects.html)
* [Python SDK](https://www.jetbrains.com/help/idea/configuring-python-sdk.html)
