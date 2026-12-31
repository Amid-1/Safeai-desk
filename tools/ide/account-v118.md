# SafeAI-Desk/tools/ide/account-v118.md

## IntelliJ IDEA и PostgreSQL 16

Обе модели нужны только редактору. Не выполняйте их в БД. Модель guard содержит сигнатуры функций и триггеры. Выполнение заглушек завершается исключением.

1. В Database → Data Sources and Drivers → + → DDL Data Source создайте два источника PostgreSQL с Auto sync.
2. В R6 Guard включите только account-v118-guard.sql. В R6 Lab включите account-v118-guard.sql и account-v118-lab.sql. Укажите public как схему по умолчанию для Lab.
3. В Settings → Languages & Frameworks → SQL Resolution Scopes назначьте для infra/account/acceptance.py и infra/account/crash_restore.py только R6 Lab. Сокращённые таблицы public стенда отличаются от таблиц приложения.
4. Для AccountLifecycleService.java, AccountPreparationV118IT.java и infra/account/lifecycle.sql сохраните привязку к полной Backend-схеме. Добавьте R6 Guard, только если в Backend ещё нет account_guard. Не подключайте к ним R6 Lab.
5. Проверьте переход к объявлению для account_guard.challenge, account_guard.claim_logout и freeze_consent. В acceptance.py таблица refresh_tokens должна иметь четыре столбца, а в lifecycle.sql должна разрешаться полная таблица Backend.
6. Когда IDE начнёт видеть V118 из основной модели Backend, для Java и lifecycle.sql оставьте один источник account_guard. В настройках Python сохраните R6 Lab.

Модели извлечены из каталога временной PostgreSQL. Отражают типы и имена для навигации. Права, ограничения, проверки и исполняемые тела функций проверяются по настоящей миграции и тестами.

Для R6.6 добавьте account-v119-flow.sql к источнику R6 Guard. Для сокращённого стенда V118 оставьте R6 Lab без этой добавки. Заглушки обращаются к именованным параметрам через PERFORM без записи значений и всегда завершаются исключением. Выходные столбцы сохраняют имена. Не подключайте модели как миграции и не выполняйте их на сервере.
