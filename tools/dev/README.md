# SafeAI-Desk — проверка среды разработки

Единая проверка версий инструментов всего проекта. Не зависит от редактора или IDE.
Запускается из корня репозитория на macOS/Linux:

```bash
python3 -B tools/dev/check-environment.py
```

На Windows при установленном Python:

```powershell
python -B tools/dev/check-environment.py
```

Требуется Python 3.10+ для самого проверяющего инструмента. Нативная Windows не гарантирует
совместимость Unix-скриптов Attestation; для полной лаборатории нужен совместимый Unix runtime.

## Что проверяется

| Инструмент | Источник требований |
|---|---|
| Java и javac | Compiler release и Enforcer обоих `pom.xml` |
| Maven Wrapper | `backend/.mvn/wrapper/maven-wrapper.properties` |
| Системный Maven (необязательно) | Enforcer обоих `pom.xml` |
| Python | Минимум 3.10 из документации проекта |
| Node.js | `frontend/package.json` → `engines.node` |
| npm | `engines.npm` и `packageManager` того же файла |
| Docker CLI | Наличие и распознаваемая версия |
| Docker Compose | V2, как указано в корневом README |
| Git | Наличие и распознаваемая версия |
| Bash (macOS/Linux) | Наличие для Unix-скриптов лаборатории |

На момент внедрения: JDK 21, Maven 3.9.x (Wrapper 3.9.12), Node.js 24.x, npm 11.x
(pin 11.17.0) и Python 3.10+. Динамические требования считываются из текущих манифестов.
Неизвестный формат диапазона, повторяющиеся JSON-ключи и неверные типы полей
отклоняются с диагностикой, а не угадываются.

Проверяются `java` и `javac` в PATH и отдельно в `JAVA_HOME`, если он задан: Maven и
Unix-скрипты могут использовать разные способы выбора JDK. Наличие одного JRE недостаточно.
Отсутствие системного Maven само по себе нормально: Backend и Attestation используют Wrapper.
Проверка Wrapper сверяет declared distribution и наличие launcher, но не запускает его и
не проверяет кэш скачанного Maven. При первом запуске Wrapper может требовать сеть.

Для Docker/Git/Bash проект не объявляет конкретных минимальных номеров; проверка не
придумывает их. Docker Compose проверяется через `docker compose version --short`, не
через устаревший отдельный `docker-compose`. Compose V5 выводит WARN: Docker объявляет
его функционально совместимым с V2, но текущий README проекта указывает V2.
Другие главные версии требуют review, а не автоматического обновления или отката.

## Результат

* PASS — проверка пройдена.
* WARN — например, npm находится в допустимом диапазоне, но отличается от pin.
* FAIL — несовместимая/отсутствующая обязательная версия или некорректный манифест.
* INFO — информационная строка, например отсутствие необязательного системного Maven.

Код возврата: 0 без FAIL, 1 при FAIL. Для автоматизированной строгой проверки,
где WARN также делает запуск неуспешным:

```bash
python3 -B tools/dev/check-environment.py --strict
```

JSON-отчёт для автоматизации:

```bash
python3 -B tools/dev/check-environment.py --json
```

Регрессионные тесты самого инструмента
```bash
python3 -B -m unittest discover -s tools/dev -p 'test_*.py'
```

Скрипт не сохраняет отчёт сам; перенаправление вывода в файл — решение пользователя.
В отчёт попадают версии и фиксированные сообщения, не подробный вывод внешних утилит,
не переменные окружения, секреты, адреса Docker, настройки соединений или пути SDK.

## Границы проверки

Это проверка версий локальных команд, а не установка или полноценная сборка.
Инструмент не запускает Maven Wrapper, npm ci, Docker daemon, container/pull, базы,
миграции, тесты приложения и не читает .env, не меняет настройки IDE, CI или Git.

Доступность Docker daemon и его context, наличие загруженных образов, зависимости Maven/npm,
PostgreSQL/Redis/Keycloak/OpenBao и реальные интеграционные тесты проверяются отдельно по
проектным runbook и CI. PASS не заменяет security gates и не снимает Production HOLD.
Команды версий ограничены тайм-аутом и не получают ввод с клавиатуры.
Запускаемые системные утилиты version могут иметь собственное поведение при старте.

Настройка IDE/DDL Attestation: [tools/ide/README.md](../ide/README.md) (если установлен
соответствующий комплект).

## Регрессионные тесты

```bash
python3 -B -m unittest discover -s tools/dev -p 'test_*.py'
```

Тесты используют временные файлы и имитацию ответов CLI, не запускают Docker и Maven.

Документация команд Docker:
[Docker CLI version](https://docs.docker.com/reference/cli/docker/version/) и
[Compose version](https://docs.docker.com/reference/cli/docker/compose/version/) и
[Compose V2/V5](https://docs.docker.com/compose/intro/history/).
