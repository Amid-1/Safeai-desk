# R3a.1d.4b.3 — V2 independent witness publication

Кандидат к PR #57 после challenge-bound V2, observed HEAD
`928eb2d3c082429fb7d4513855dfe471e07d58ba`. **MERGE HOLD / PRODUCTION HOLD /
NO RELEASED PERMIT.** Это следующий компонент независимой приёмки, а не
производственный deployment или завершённый Final.

## Независимая граница публикации

- `LabCanonicalWitnessPublisher` получает исходные retained Prepared и signed lab
  Bundle. Новое чтение через `LabTrustedSemanticEvidence` проверяет committed
  receipt, текущие identity/authority/inventory/hold и доверенный контекст.
  Отдельное чтение `IndependentTrustReader` аутентифицирует external pin и
  snapshot. Ни готовый digest, ни PERMIT key ID, ни новый sequence не приходят
  из вызывающего API. Сам signer не владеет publisher credential.
- Новый head строится из измеренного scope (V2, manifest digest и активный
  PERMIT key) и точного зарегистрированного intent digest. Sequence —
  checked increment от предыдущего head, а pin не может регрессировать или
  заменяться при неизменной ревизии. Повтор идентичного head не меняет sequence.
- До CAS и после CAS требуется свежая аутентифицированная сверка head с
  независимым durable floor. CAS принимает **точный predecessor** и новый head,
  подтверждает commit. Нет bootstrap, fallback, повторного CAS или сброса floor.
- После commit повторяется независимое измерение, проверяются абсолютные
  deadlines, монотонное время, прерывание и свежее подтверждение current head.
  Неопределённый результат или drift оставляют committed head нетронутым, но
  не возвращают его как usable. Восстановление — отдельная операция reconciliation.
- Независимость reader, publisher и witness — обязательная конфигурация
  раздельных custodians. Порты CurrentHead и Publication являются внутреннями
  trusted capability, не DTO и не пользовательским вводом. Production wiring,
  транспорт, аудит, права OS/KMS, key provisioning пока не подключены.
- Глобальный head связывает одну конкретную попытку: конкурирующие публикации
  могут лишить старый scope допуска (fail-closed). Multi-tenant sharding и
  production SLA отдельно относятся к R3a.1d.5 и Runtime.

## Проверки

Новый обязательный marker для LAB gate: 35 сценариев. Реальный отдельный
`LabPersistentWitness` JVM на каждой операции, подписанный Ed25519 CAS,
реальный локальный POSIX storage и отдельный durable floor. Положительные и
негативные проверки: неподготовленное состояние; ошибочные scope/pin;
истечение срока и отзыв; повтор и ошибочный predecessor; rollback подписанного
файла witness при сохранившемся floor; реальный commit с потерей подтверждения,
post-commit drift, недоступное финальное подтверждение, interruption.
Семантические DB-источники и ключи в тесте искусственные, подлинная MFA не
выдаётся и не подменяется фикстурой. Реальный witness child — существующий
тестовый процесс, а не production service. Все процессы работают под одной
локальной OS-identity. Внешняя custody и изоляция при полном восстановлении
host не доказаны.

Локальная подготовка: 152 сценария (10 issuer/witness suites, среди них
35 новых); 345 Python CI tests; 290/290 reviewed SHA-256. Java 21 через
модуль jdk.compiler (source/target 21) и две временные type-only проекции
точных Spring-associated records. Эти результаты не заменяют полный JDK,
Maven/JUnit, Docker или реальный V2 runtime.

Полный Maven/Docker/новый CI должен быть выполнен для нового commit SHA.
Никакие production switches, SQL migrations, ACL, destructive paths или
порог покрытия не изменены.

## Production-путь

1. Реальный источник challenge-bound pre-proofs/Source Evidence, проверенная
   phishing-resistant MFA policy и независимые keys/roles, актуальные V6/V110/V111.
2. Отдельный реально развёрнутый publisher/witness с проверенными
   инфраструктурными идентичностями, устойчивым externally provisioned floor,
   rotation/restore и bounded authenticated transport.
3. Единый живой V2 pipeline через реальный isolated Transit worker и V3/V7
   journal, подтверждения и fault injection (реальные задержки, рестарт, потеря
   commit acknowledgement, проверка количества KMS calls).
4. Exact-SHA reviewed-source/Maven/CI gates и внешняя приёмка. Только после
   Final GO продолжать formal Replay & Concurrency, Production Runtime,
   сквозную интеграцию и атомарного исполнителя удаления согласно roadmap.
