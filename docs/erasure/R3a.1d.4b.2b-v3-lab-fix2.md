# R3a.1d.4b.2b — Source Evidence V3 Lab Fix2

Дата: 09.12.2026. Статус: кандидат на интеграционную приёмку, Production NO-GO.
Основа: предоставленный Fix1 source ZIP; все восемь файлов Fix1 побайтово
совпали с манифестом предыдущего установщика. HEAD владельца — `dee32a59955d827121f8b46d49134dd995be4ba0`, Fix1 не закоммичен.

## Граница изменений

Не изменены production/main Java, backend-контракты, миграции V1–V4,
bootstrap SQL, runtime ACL, сроки, подписи, worker и destructive flags.
Никакой новый Evidence не может использоваться как разрешение. Сценарии
Fix2 дополняют, а не заменяют исходный набор 207 + 24 проверок.

Тестовый harness находится только в `src/test/java`. Maven `integration-test`
вызовет существующий disposable PostgreSQL runner с `--flyway --jdbc-v3`.
Packaging gate дополнительно запрещает попадание `JdbcIT` в runtime JAR.
Без `--flyway` новый режим запрещён; прежний psql-прогон остаётся без сети.

## Реальные границы тестирования

* PostgreSQL 16, Flyway V1–V4, pgJDBC 42.7.15, `LocalDataSource`, `JdbcIdentityRegistry`,
  `JdbcPersistentIntentLab` и `LabSourceEvidenceV3.prepare` — реальные компоненты.
* Intent регистрируется Java-адаптером; Python отдельно проверяет совпадение
  канонического digest. SQL-фикстуры создают challenge/event, не реальные OIDC JWT.
* Authority и Inventory/Trust — синтетические callback-фикстуры. Это не V110,
  Keycloak, OpenBao live E2E, не доверенный источник и не production подпись.
* Временные пароли SCRAM отдельны для author, verifier и registry reader;
  передаются только через окружение тестового JVM. Порт создаёт существующий
  одноразовый Docker runner; `LocalDataSource` ограничен IPv4 loopback, а harness
  дополнительно ограничен именем `safeai_attestation_lab`.
* Read-only reconciliation выполняется только disposable runner с существующей
  административной ролью. Runtime-ролям не добавлены SELECT/GRANT. Никакого
  автоматического повтора, восстановления допуска или превращения Receipt в PERMIT.

## Критерии интеграционной приёмки

`C|R|M` — число consumptions, receipts и совпавших записей после JOIN по
operation/permit/digest/event IDs и consumed_at. Проверка проводится в отдельной
read-only транзакции после завершения всех тестовых потоков или процесса.

| Сценарий | Кандидатов | Долговечное состояние |
| --- | ---: | --- |
| valid | 1 | 1\|1\|1 |
| race2 | 1 из 2 | 1\|1\|1 |
| race10 | 1 из 10 | 1\|1\|1 |
| close-fault | 0 | 1\|1\|1 |
| unavailable | 0 | 0\|0\|0 |
| nonautocommit | 0 | 0\|0\|0 |
| drift | 0 | 1\|1\|1 |
| swapped | 0 | 0\|0\|0 |
| legacy | 0 | 1\|0\|0 |
| rollback | 1 после отдельной новой тестовой попытки | 0\|0\|0 до неё, затем 1\|1\|1 |
| crash-after-close | JVM halt(73), результат не возвращён | 1\|1\|1, затем отдельный replay отказан |
| login-denied | 0 | 0\|0\|0 |

Два конкурентных режима синхронизируют попытки перед получением настоящего
соединения и требуют, чтобы все попытки достигли точки JDBC. Повторный вызов
проверяется на уже погашенном событии; это отрицательный тест, не runtime retry.
`close-fault` — детерминированная инъекция ошибки после физического close,
а не реальный сетевой разрыв в момент COMMIT. `unavailable` — инъекция отказа
до подключения. `login-denied` — реальный отказ PostgreSQL при NOLOGIN роли
в одноразовой БД. `rollback` — реальный явный ROLLBACK в SQL-фикстуре; не
тест разрыва TCP до COMMIT. `crash-after-close` — настоящее принудительное
завершение отдельного JVM после close; родитель требует exit 73, отсутствие
выданного результата и независимо проверяет строки. Это не сетевой chaos test.

Неизвестный исход остаётся безопасным отказом. Пустой результат read-only
сверки не означает, что в production допустимо повторить операцию: отсутствует
независимый anti-rollback witness и подтверждение отсутствия in-flight транзакции.

## CI / JaCoCo

Старый CI-валидатор принимал ровно пять JUnit wrapper методов и 207 Java checks;
Fix1 добавил шестой. Fix2 обновляет allowlist, требует 236 Java checks,
все 12 JDBC-маркеров с ожидаемыми состояниями и суммарный маркер. Старые
202/9/19 и packaging gates сохраняются. Проверяется каждый автономный маркер
как в offline, так и в Maven log.

Пакет Attestation (из Fix1 XML): instruction 4639/6116, line 681/927,
branch 556/911. Последний показатель ниже прежнего CI floor 528/863.
Новый gate: 558/911 branch (не ниже старой пропорции), 681/927 line и
4639/6116 instruction. Добавлены пять отрицательных тестов V3, а не снижены
пороги. Обязательны исходники нового V3 и отсутствие сокращения знаменателя.
Контрактный пакет остаётся в JaCoCo XML; отдельные JDBC JVM не инструментируются
Surefire JaCoCo. Фактическое новое покрытие должно быть получено на Mac.

## Фактическая проверка подготовки патча

* Java 21, строгая автономная компиляция с `-Xlint:all -Werror`: PASS, 236/236.
* Новый JDBC harness компилируется с теми же флагами: PASS.
* Python CI-validator unit tests: 30/30; синтаксис runner/scripts: PASS.
* Здесь отсутствуют Maven и Docker, поэтому реальный новый JDBC/Flyway/Maven,
  JaCoCo, packaging, Docker, CodeQL, Trivy, Qodana и новый GitHub Actions
  не запускались. 12 JDBC проверок — критерии ожидаемого прогона, не результат.

## Открытые P0 до завершения этапа

Приёмка Fix2 в реальной одноразовой БД и CI; фактический сетевой commit-uncertainty
fault test; отдельный минимально привилегированный read-only reconciliation
контракт, если он требуется runtime (только новая миграция после аудита, без
переписывания V1–V4). Независимые Inventory/Authority/Trust Reader, golden vectors,
криптографическое связывание и backend verifier, независимый anti-rollback witness.
PERMIT signer и worker не подключать до отдельной приёмки.
