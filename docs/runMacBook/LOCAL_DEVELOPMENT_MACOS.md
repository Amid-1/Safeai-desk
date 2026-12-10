# SafeAI Desk — шпаргалка разработчика на macOS

Java 21 · Spring Boot · React · PostgreSQL 16 · Redis · MinIO · Keycloak · OpenBao.

Перед запуском открой Docker Desktop и дождись готовности Docker Engine.
Все команды предназначены для локальной разработки. Каждый блок выполняется отдельно.

## 1. Адреса и доступы

| Сервис | Адрес |
|---|---|
| Backend (REST API) | http://localhost:8080 |
| Actuator (готовность) | http://localhost:9091/actuator/health/readiness |
| Frontend (разработка) | http://localhost:5173 |
| Frontend (предпросмотр и E2E) | http://127.0.0.1:4173 |
| PostgreSQL | localhost:5432, база `safeai` |
| Redis | localhost:6379 |
| MinIO (S3 API) | http://localhost:9000 |
| MinIO (панель управления) | http://localhost:9001 |
| Keycloak (панель управления) | http://localhost:18881/admin/ |
| OpenBao (состояние сервера) | http://127.0.0.1:18200/v1/sys/health |

### Быстрый вход в Keycloak

Логин: `lab-admin`. Рабочая область (Realm): `safeai-erasure-lab`.
Пароль первоначального администратора находится в `~/.safeai-identity-lab/compose.env`.
Команды откроют панель управления и скопируют пароль в буфер обмена. Вставь его через Cmd+V.

```bash
open http://localhost:18881/admin/
sed -n 's/^LAB_ADMIN_PASSWORD=//p' \
  "$HOME/.safeai-identity-lab/compose.env" | tr -d '\n' | pbcopy
```

Посмотреть пароль в терминале (только локально):

```bash
grep '^LAB_ADMIN_PASSWORD=' "$HOME/.safeai-identity-lab/compose.env"
```

Если пароль изменён в Keycloak, файл может содержать старое значение.

### Доступ к PostgreSQL из IntelliJ IDEA

Открой Database → New Data Source → PostgreSQL.

| Параметр | Значение |
|---|---|
| Host | localhost |
| Port | 5432 |
| Database | safeai |
| User | safeai_app |
| Password | `SPRING_DATASOURCE_PASSWORD` из `backend/.env` |

Для локального администрирования используй `POSTGRES_USER` (обычно `safeai`)
и `POSTGRES_PASSWORD`. Роль `safeai_migrator` предназначена для миграций, а не обычной работы.

В MinIO используются `MINIO_ROOT_USER` и `MINIO_ROOT_PASSWORD` из `backend/.env`.
Если значения не заданы, проверь локальные defaults в `infra/docker-compose.local.yml`.
Основной bucket для документов: `safeai-knowledge`.

## 2. Ежедневный запуск проекта

Штатный скрипт запускает основное окружение. Identity Lab запускается отдельно.
Поддержку MinIO и загрузку JWT-ключей в старом скрипте нужно проверять отдельно.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
./scripts/start-local.sh
```

Если скрипты не имеют права на выполнение, один раз выполни:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
chmod +x scripts/start-local.sh scripts/stop-local.sh backend/mvnw
```

Проверка готовности backend. Ожидаемый ответ: `{"status":"UP"}`.

```bash
curl -fsS http://localhost:9091/actuator/health/readiness
```

Просмотр лога backend:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
tail -f .local-run/backend.log
```

Просмотр лога frontend в другой вкладке терминала:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
tail -f .local-run/frontend.log
```

Остановка основного проекта:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
./scripts/stop-local.sh
```

## 3. Ручной запуск проекта

### Терминал 1 — PostgreSQL, Redis и MinIO

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
docker compose --env-file backend/.env -f infra/docker-compose.local.yml \
  up -d postgres redis minio
docker compose --env-file backend/.env -f infra/docker-compose.local.yml ps
```

Дождись запуска контейнеров и состояния `healthy` у сервисов с проверкой здоровья.

### Терминал 2 — backend

Команды загружают настройки из `.env` и RSA-ключи JWT, показывают выбранные роли БД
и состояние Erasure-функций, после чего запускают Spring Boot.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/backend
unset SAFEAI_JWT_SECRET
set -a
source ./.env
set +a
export SAFEAI_JWT_PUBLIC_KEY="$(cat .local-secrets/jwt-public.pem)"
export SAFEAI_JWT_PRIVATE_KEY="$(cat .local-secrets/jwt-private.pem)"
echo "Requests: $SAFEAI_ERASURE_REQUESTS_ENABLED"
echo "Approvals: $SAFEAI_ERASURE_APPROVALS_ENABLED"
echo "Migrator: $SPRING_FLYWAY_USER"
echo "Runtime: $SPRING_DATASOURCE_USERNAME"
./mvnw spring-boot:run
```

### Терминал 3 — frontend

Установка зависимостей при первом запуске или изменении `package-lock.json`:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/frontend
npm ci
```

Запуск Vite в режиме разработки:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/frontend
npm run dev
```

Альтернатива для проверки собранного frontend и E2E-тестов. Не требуется при обычной разработке.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/frontend
npm run build && npm run preview -- --host 127.0.0.1 --port 4173 --strictPort
```

Для остановки вручную запущенного backend или frontend нажми Ctrl+C в его терминале.

## 4. Identity Lab — Keycloak и OpenBao

Keycloak проверяет личность пользователя (OIDC, WebAuthn, повторная аутентификация).
OpenBao хранит ключи и выполняет цифровое подписание через Transit API.
Стенд независим от основной БД и пока не выдаёт разрешения на удаление данных.

### Запуск и остановка стенда

Первичная подготовка уже выполнена. `prepare` нужен только при создании нового стенда:
он скачивает образы и фиксирует их digest, а также создаёт пароль администратора Keycloak.

Обычный запуск с сохранёнными настройками и данными:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py up
python3 lab.py ps
```

Остановка без удаления данных:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py stop
```

### Проверка Keycloak и WebAuthn

В Realm `safeai-erasure-lab` создай тестовых пользователей `lab-owner` и `lab-approver`.
Установи разные локальные пароли (Credentials → Set password, Temporary выключен)
и обязательное действие `Webauthn Register`. Административные роли им не нужны.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py oidc-probe
```

После регистрации WebAuthn повтори команду для каждого пользователя. При повторном входе
должно запрашиваться новое подтверждение WebAuthn. При отмене проверки успеха быть не должно.
Ожидаемый результат после регистрации: `OIDC PROBE PASS`. Первая регистрация не считается приёмкой.

### Первичная настройка OpenBao

Сначала проверь состояние хранилища:

```bash
curl -sS http://127.0.0.1:18200/v1/sys/health
```

Инициализация выполняется только один раз, когда `initialized: false`.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py init-kms
```

Сохрани три доли ключа разблокировки (Unseal Key) и Root Token в менеджере паролей вне Git.
Для разблокировки нужно ввести две разные доли, по одной на каждый вызов.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py unseal-kms && python3 lab.py unseal-kms
```

Проверка создания ключей Ed25519, подписи и ограничений доступа. Введи Root Token по запросу.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 lab.py kms-probe
```

Ожидаемый результат: `KMS PROBE PASS`. После перезапуска OpenBao при `sealed: true`
повтори только разблокировку. Повторно инициализировать хранилище не нужно.

## 5. Docker — диагностика и хранение данных

Образы содержат программы, контейнеры запускают эти программы, а тома (volumes)
сохраняют данные между перезапусками и пересозданием контейнеров.

```bash
docker ps -a
docker images
docker volume ls
docker network ls
docker system df
```

Логи основной инфраструктуры:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
docker compose --env-file backend/.env -f infra/docker-compose.local.yml \
  logs --tail=100 postgres redis minio
```

Остановка основной инфраструктуры без удаления данных:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
docker compose --env-file backend/.env -f infra/docker-compose.local.yml \
  stop postgres redis minio
```

Повторный запуск основной инфраструктуры описан в разделе 3.

### Где хранятся данные

| Данные | Файл или Docker volume |
|---|---|
| Исходники проекта | `~/Workspace/Projects/Products/SafeAI-Desk` |
| Секреты backend | `backend/.env`, `backend/.local-secrets/` |
| Пароль Keycloak и digest образов | `~/.safeai-identity-lab/compose.env` |
| PostgreSQL | `safeai_postgres_local_data` |
| Redis | `safeai_redis_local_data` |
| MinIO | `safeai_minio_local_data` |
| Keycloak | `safeai-identity-lab_kc-data` |
| OpenBao | `safeai-identity-lab_bao-data` |

PostgreSQL хранит пользователей, метаданные и индексы документов, MinIO — сами файлы.
Keycloak хранит свои учётные записи и настройки, OpenBao — зашифрованные ключи и политики.
Docker хранит образы и тома внутри Linux VM. Путь к виртуальному диску можно посмотреть
в Docker Desktop → Settings → Resources → Advanced → Disk image location.

> Внимание: `docker compose down -v` удаляет тома выбранного проекта вместе с данными.
> Для обычной остановки используй `stop`. Команда `down` без `-v` сохраняет именованные тома.

## 6. Тесты, сборка и миграции

Backend-тесты:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/backend
./mvnw clean test
```

Полная сборка без пропуска нагрузочных тестов:
```bash
./mvnw clean verify \
  -Dsafeai.erasure.load-tests=true \
  -Dsafeai.usage.performance=true
```

Полная проверка с тестами, сборкой JAR и отчётом JaCoCo:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/backend
./mvnw clean verify
```

покрытие JaCoCo:
```bash
open target/site/jacoco/index.html
```

Статическая проверка Java, последовательности миграций и изменений Git:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
python3 .github/scripts/check-java-style.py
python3 .github/scripts/check-flyway-migrations.py
git diff --check
```

Офлайн-тесты Identity Lab:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk/infra/identity-lab
python3 -B -m unittest -v test_lab.py
```

Последняя подтверждённая база: V110. Регрессия: 3205 тестов, 0 ошибок, 6 пропущено.
Перед новой миграцией: тесты, резервная копия, обновление БД, Runtime ACL и проверка готовности.
Production-мигратор не подходит для локальной БД с repeatable seed `R__seed_local_demo_data.sql`.

Проверка последних пяти версионных миграций в постоянной PostgreSQL:

```bash
docker exec -i safeai-local-postgres-1 sh -c \
  'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d safeai' <<'SQL'
SELECT version, checksum, installed_by, success
FROM public.flyway_schema_history
WHERE version IS NOT NULL
ORDER BY installed_rank DESC LIMIT 5;
SQL
```

Резервная копия перед обновлением БД. Проверяется читаемость оглавления, а не полный restore.

```bash
umask 077
backup="$HOME/SafeAI_before_upgrade_$(date +%Y%m%d_%H%M%S).dump"
docker exec safeai-local-postgres-1 sh -c \
  'exec pg_dump -U "$POSTGRES_USER" -d safeai -Fc' > "$backup" &&
docker exec -i safeai-local-postgres-1 pg_restore -l < "$backup" > /dev/null &&
ls -lh "$backup"
```

Применение проверенной политики прав после успешной миграции, при остановленном backend:

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
bash infra/scripts/apply-local-runtime-acl.sh
```

## 7. IntelliJ IDEA и инструменты

Открывай весь проект, чтобы одновременно работать с backend, frontend и инфраструктурой.

```bash
open -a "IntelliJ IDEA" ~/Workspace/Projects/Products/SafeAI-Desk
```

Проверка установленных инструментов:

```bash
docker --version
java -version
node --version
npm --version
python3 --version
git --version
```

## 8. Git — новая задача и Pull Request

Правильный процесс разработки: создай отдельную ветку от актуальной `main`, внеси изменения,
сделай commit и push, создай Pull Request. Объединяй с `main` после успешного CI и review.

Перед переключением ветки проверь, что текущие изменения сохранены.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
git status
```

Если рабочее дерево чистое, создай новую ветку. Замени `nazvanie-zadachi` названием задачи.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
git switch main &&
git pull --ff-only origin main &&
git switch -c feature/nazvanie-zadachi
```

## 9. Git — сообщение коммита и отправка изменений

### Готовый запрос для ChatGPT

Скопируй этот запрос в чат после завершения очередного этапа разработки:

```text
Напиши полное сообщение коммита по всем последним изменениям SafeAI Desk для файла
commit-message.txt, который лежит в корне проекта. Пиши на русском языке, в прошедшем времени.
Добавь краткий заголовок и структурированное описание фактических изменений backend,
frontend, миграций, безопасности, инфраструктуры и тестов, если они были затронуты.
Укажи подтверждённые результаты проверок, не выдумывай выполненные задачи.
Выведи только содержимое файла для команды git commit -F commit-message.txt.
```

### Подготовка коммита

Сохрани полученный текст в `commit-message.txt`. Добавь изменения и исключи сам файл сообщения
из будущего коммита. Затем просмотри список и содержимое подготовленных изменений.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
git status
git add -A
if ! git diff --cached --quiet -- commit-message.txt; then
  git restore --staged commit-message.txt
fi
git --no-pager diff --cached --stat
git --no-pager diff --cached
```

Перед коммитом проверь, что среди изменений нет `.env`, приватных ключей, паролей, дампов
и личных файлов. Коммит выполняется отдельным блоком только после этой проверки.

```bash
cd ~/Workspace/Projects/Products/SafeAI-Desk
git commit -F commit-message.txt && git --no-pager log -1 --stat
```

Отправка существующей ветки на GitHub:

```bash
git push
```

Для первого push новой ветки, если upstream ещё не задан:

```bash
git push -u origin HEAD
```

После push создай Pull Request и дождись успешных проверок backend и frontend.

---

Личные инструкции удобнее хранить вне Git: `~/SafeAI_Desk_Local_Cheatsheet.md`.
