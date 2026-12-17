# R3a.1d.4c.1 — независимая сборка Attestation Service

Параллельная задача упаковки, не замена R3a.1d.4b.2b и R3a.1d.4b.3.
Production HOLD. Основной backend остаётся модульным монолитом.

## Источник истины и границы доверия

- Maven проект `safeai-attestation-lab`, без Spring Boot.
- Контракты ChatExecutionPermitVerifier и ChatExecutionAuthorityReader берутся из backend
  текущего checkout, без копий в Git. Отдельный артефакт не импортирует backend JAR.
- Изолированный build не означает изолированный security domain. Реальное разделение
  инфраструктуры, секретов и ролей остаётся обязательным.
- Существующие lab HTTP/loopback и synthetic-only проверки намеренно не расширены.
- Production API, доверенный signer, deployment и worker не включены.

## Приёмка

- Исходные автономные тесты: 31 + 36 + 31 + 27 = 125; также обёрнуты четырьмя JUnit методами.
- PostgreSQL: 50 + 41 + 30 + 59 = 180 ожидаемых проверок в disposable DB.
- Maven `clean verify`: строгая компиляция JDK 21, Enforcer, Surefire, SQL, JaCoCo,
  проверка упаковки. `clean package` проверяет Java и собирает JAR, но не SQL.
- Существующий Attestation Security CI сохраняет автономный прогон и добавляет Maven,
  container smoke и Trivy image gates. Не публикует образ и не развёртывает его.
- Полный backend `clean verify`: ожидаемый прежний результат 3238 / 0 failures /
  0 errors / 6 skips, если нет посторонних изменений.

## Известные ограничения

Проверено здесь: строгий javac, 125 автономных сценариев до и после адаптации,
совпадение логов, ручной JDK JAR help и fail-closed CLI, синтаксис XML/YAML/Python/Bash.
Maven Central недоступен в среде автора; Maven dependency resolution, JUnit, JaCoCo,
Docker и PostgreSQL требуют приёмки на Mac и CI. Версии сторонних плагинов закреплены,
но их разрешение и результаты актуального сканирования не подтверждены.

Текущее состояние: Persistent Intent Java принят, PostgreSQL-прогон ещё не предъявлен.
Следующие функциональные этапы: Trusted Source Evidence V3, независимый PERMIT signer,
replay/concurrency, интеграционная приёмка, атомарный consumption/worker, signed receipts.
