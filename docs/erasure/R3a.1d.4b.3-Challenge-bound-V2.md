# R3a.1d.4b.3 — challenge-bound V2 chronology (LAB candidate)
27.12.2026 · дополнительный кандидат к PR #57. MERGE HOLD / PRODUCTION HOLD /
NO RELEASED PERMIT. Не является закрытием Final или подтверждением exact-SHA CI.

## Дефект и минимальная граница изменений

Существующий протокол V1 трактует envelope как уже собранного кандидата и
требует issuedAt предварительных proofs не позже envelope.issuedAt.
Новый canonical bridge трактует envelope.issuedAt как момент committed PREAUTH
challenge, до MFA. Поэтому V1-правило невозможно выполнить честно для подписей
по событиям MFA, произошедшим после challenge; старый bridge fixture подписывал
proofs задним числом. Просто поменять знак сравнения в V1 означало бы изменение
принятого криптографического контракта.

Новый внутренний profile CHALLENGE_BOUND использует отдельный signed domain
SAFEAI_CHAT_EXECUTION_PERMIT_CHALLENGE_BOUND_V2. V1-формат, публичный verify,
исторический issuer и их правила времени остаются прежними. Профиль выбирается
внутренним подтверждаемым issuer, не входной строкой/DTO и не посредством
автоматического fallback. Профиль подписывается во всех четырех proofs и
source query (отдельные identity/authority source domains). Два формата не
взаимозаменяемы даже при совпадающем ключе.

## Новый инвариант

- PREAUTH challenge не позднее событий MFA; TTL challenge не более 120 секунд.
- Все 3 V2 pre-proofs имеют issuedAt не раньше обоих подписанных MFA events,
  не раньше committed receipt в canonical LAB bridge и не позже исходного
  source query. Одинаковое значение времени допускается при совпадении
  разрешения часов; операция всё равно должна быть после подтверждения receipt.
- Все 4 V2 proofs имеют точный expiresAt challenge; PERMIT не раньше всех
  предварительных proofs. Никакого расширения окна source query или таймера.
- Authority attestor имеет отдельный явно выбранный V2 вход, проверяет
  V2 pre-proofs и identity source до подписания. Старый вход не принимает V2.
- Новый Transit LAB profile принимает только точный канонический V2 frame;
  старый profile — только V1. Проверка внешнего Ed25519 и журнал привязаны
  к фактическому формату request, без retry или downgrade.
- Новый witness signing scope имеет новый domain V2. Старый V1 head
  нельзя переиспользовать как V2. Переход на действительном внешнем witness
  требует новой независимо опубликованной последовательности/head с
  сохранением прежнего floor; нельзя удалять/сбрасывать floor ради прохода теста.

Ни миграции, ни ACL, ни production flags, ни Maven/coverage thresholds,
ни workflows, ни реальные destructive paths не изменяются. Marker allow-list
отражает добавленные обязательные проверки, не исключает старые проверки.

## Проверки и ограничения

Подготовлены regression checks: 27 confirmed-issuer и 12 canonical bridge
offline checks, включая backdated MFA proof, proof до receipt, future,
expiry extension, смешение V1/V2, legacy Source Evidence, раздельные Transit
profiles, положительный V2 и прежние fault/replay сценарии.
Два формата подписываются раздельно, старый V1 verify должен отклонять
V2 candidate. Добавлен Backend JUnit-тест взаимного отклонения V1/V2.

В среде подготовки выполнен дополнительный standalone прогон реального
issuer/bridge/crypto на Java 21 (source/target 21; нет полного JDK с ct.sym).
Для двух Spring-associated record-контейнеров использованы только временные
type-only проекции точных record-деклараций; не заменяют Maven compile,
Testcontainers, JaCoCo, реальный PostgreSQL/OpenBao или MFA. Все keys/events
в новых offline tests искусственные. Полный backend JUnit и live V2 не
подтверждены. Исторический live CI не является доказательством реального
V2 end-to-end. Патч следует сверить с фактическим HEAD PR #57, затем получить
новый exact-SHA CI.

Локальный результат: 117 offline-проверок в 9 issuer/bridge suites;
17 standalone Attestation suites; 345 Python CI contract tests; 288/288
reviewed-source SHA-256. Полный Maven/JUnit, Docker и реальные сервисы
остаются непроверенными.

## Оставшиеся критерии Final GO

1. Реальные независимые источники V2 pre-proofs/Source Evidence, подтверждённое
   MFA, current grants, реальная custody, живое чтение V6/V110/V111.
2. Независимый trust publisher V2, externally provisioned durable floor и
   restore/rotation/restart; не подменять fixture настоящим свидетельством.
3. Реальный V2 isolated Transit worker + V3/V7 journal writer/verifier,
   единый live сценарий и fault tests (timeout, ambiguous commit, KMS call
   count, drift, hold and fail-closed).
4. Reviewed-source gate + Maven/coverage + весь CI на новом commit SHA;
   документированный integration review и active Ruleset. Production HOLD
   независимо от результата.
