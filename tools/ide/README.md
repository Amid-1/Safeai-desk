# SafeAI-Desk — локальная настройка IDE

Этот каталог хранит только переносимые вспомогательные файлы разработчика.
Он не является миграцией, частью приложения, источником доверия или заменой CI.

* `attestation-history.sql` — дополнение к настоящим миграциям V1–V8 для виртуальной DDL-модели
  IntelliJ. Столбцы взяты из показанного schema-only экспорта Attestation V8. Индексы, ACL и
  служебные свойства Flyway здесь намеренно не моделируются.
* `setup-ide.sh` / `setup_ide.py` — проверки окружения, опциональное создание отдельного
  игнорируемого Python venv. Не изменяют настройки IDE, миграции, манифест хешей или Git-индекс.
* `test_setup_ide.py` — локальные регрессии инструмента, без Docker и PostgreSQL.

Полная инструкция: [docs/development/ide-setup.md](../../docs/development/ide-setup.md).

## Зависимости SQL-файла message-unified-worker.sql

Эта настройка нужна только для
`backend/src/test/resources/erasure-pending/message-unified-worker.sql`.
В лаборатории сначала загружаются определения из `message-review-source.sql`
и `message-worker.sql`. IntelliJ может не видеть эти зависимости из Java-теста.

1. В окне **Database → Data Sources and Drivers → + → DDL Data Source** создайте
   `SafeAI Message Worker Lab`. В **Sources → + → DDL Files** укажите только
   `tools/ide/message-worker-prerequisites.sql`, выберите PostgreSQL и включите **Auto sync**.
2. В **Settings → Languages & Frameworks → SQL Resolution Scopes** выберите
   указанный SQL-файл worker. Сохраните источник Backend, который уже разрешает
   таблицы V113, историю Flyway и остальные таблицы блокировки. Если привязка
   наследовалась от каталога, явно выберите её и для этого файла.
   Добавьте в тот же scope `SafeAI Message Worker Lab`.
3. Проверьте переход к объявлению для `message_review_cases_lab`,
   `message_review_grants_lab` и `apply_message_r3b`. В обеих таблицах
   `operation_id` имеет тип UUID. Запустите из корня проекта
   `python3 -B -m unittest discover -s .github/scripts -p 'test_message_erasure_ide.py'`.

Модель содержит четыре таблицы проверки и сигнатуру функции с заглушкой, которая
всегда выдаёт ошибку. Не выполняйте её в БД. Сохраните отдельные привязки для Java,
миграций и ACL. Не подключайте к worker модель `message-unified-lab.sql`, она
повторно объявляет `message_candidate_lab` и часть таблиц Backend.




Как я предлагаю сделать по-промышленному
Я бы завершил работу над переносимым окружением разработчика отдельным небольшим этапом.
Developer Environment Bootstrap
Организовать единую структуру:
tools/
├── dev/
│   ├── check-environment.py
│   └── README.md
└── ide/
    ├── attestation-history.sql
    ├── chat-execution-lab.sql
    ├── message-erasure-r3b.sql
    ├── message-permit-lab-triggers.sql
    ├── setup-ide.py
    ├── setup-ide.sh
    ├── check-message-erasure-r3b.py
    ├── ide-models.json
    └── README.md

Часть этих файлов у нас уже реализована.

Дополнительно предусмотреть:
- Единый реестр DDL-моделей.
- Автоматическую проверку всех моделей.
- Относительные пути без привязки к компьютеру.
- Переносимую настройку IntelliJ IDEA с учётом совместимости версий.
- Документацию для IntelliJ IDEA, DataGrip и VS Code.
- Отсутствие паролей, токенов и персональных подключений в Git.
- Независимость CI и production от IDE.
Целевой сценарий после клонирования проекта:
python3 -B tools/ide/setup-ide.py --check

И отдельный будущий режим автоматической настройки:
python3 -B tools/ide/setup-ide.py --configure-intellij

Второй режим ещё предстоит реализовать и проверить.
