# R3a.1d.4b.3 Final — канонический независимый signer (LAB candidate)

Дата пакета: 27.12.2026. База: `56744b7d805d97781fb08a2e91aebea8c5142de8`
(PR #56, OPEN на момент экспорта). **Merge HOLD для этого кандидата / Production HOLD /
NO RELEASED PERMIT.** Это реализация части Final, а не свидетельство закрытия всех gates.

## Изменения

- Backend issuer: новый отдельный `issueConfirmed` с обязательным retained lifecycle,
  неизменяемым исходным envelope, подписями и reservation из 11 уникальных refs.
  Source query TTL не может превысить переданный deadline. Используются wall clock
  и монотонное время, отказ при прерывании, expiry, regression.
- Lab canonical bridge: строит envelope из исходного committed PREAUTH intent
  (не из diagnostic handoff после step-up). TTL challenge не более 120 секунд.
  Требует три канонических proof и отдельно подписанные Backend Source Evidence.
  На каждой контрольной точке сверяет абсолютные времена, identity event IDs,
  authority grant, исходный intent digest, pin, scope, текущую semantic admission.
  Диагностические V3 proof не конвертируются в Backend Source Evidence.
- Порядок: RESERVATION recheck → durable reservation → START commit/confirm →
  PRE_SIGN recheck → одно KMS обращение → POST_SIGN recheck → независимая
  криптографическая проверка → VERIFIED commit/confirm → OUTCOME_CONFIRMATION
  recheck → только внутренний cryptographic candidate.
- После неопределённого старта/терминального commit нет повторной подписи или
  повторной записи terminal. Если ответ KMS не наблюдался — UNKNOWN; при
  полученном, но недействительном ответе — DENIED. Последняя проверка может
  отклонить кандидата даже после VERIFIED. Журнал фиксирует наблюдение подписи,
  а не полномочие на удаление.
- Durable floor: внешне подготовленный приватный каталог и исходный head;
  атомарное обновление, fsync файла и каталога, межпроцессная блокировка,
  отказ при отсутствующем/испорченном состоянии, регрессии и equivocation.
  Подлинный новый head сохраняется и при несовпадении ожидаемого scope.
  Устойчивость после restart проверяется на отдельной JVM.
- Transit: проверка полного бинарного кадра PERMIT, включая обязательные
  поля, точное завершение, каноническое повторное кодирование, TTL, scope,
  key ID. Некорректный кадр не передаётся KMS.
- Изоляция `lab/issuer-core`: bridge, floor и тесты не входят в runnable
  Attestation JAR; в Backend нет нового Spring bean, API, worker route
  или released permit. Исторический offline issuer оставлен для прежних
  диагностических тестов. V1–V111, V1–V7 и ACL не изменены.

## Проверки

Новые обязательные offline-маркеры `test_permit_openbao.py`:

| Suite | Проверки |
| --- | ---: |
| Confirmed issuer / строгий KMS frame | 23 |
| Durable floor / новая JVM | 12 |
| Canonical bridge / actual core + signed lab contract | 5 |
| External witness / дополнительно в обычном Attestation regression | +10 (77 вместо 67) |

Добавлены также семь Backend JUnit-тестов нового пути; их Maven-прогон ещё не выполнен.

Моделируются fault injection, отсутствующая/устаревшая authority, изменение
inventory, потеря ответа KMS и подтверждения commit, expiry, clock rollback,
некорректный кадр, несовпадение identity event и source drift после терминала.
Ключи тестовых fixtures — одноразовые; их MFA assertions искусственные.

В среде подготовки выполнены JDK 21 standalone Attestation, Python CI contract
tests, новые и исторические issuer offline-проверки. Для issuer использовались
фактические исходники ядра и временные type-only проекции двух record-контейнеров,
связанных со Spring (`ChatExecutionAssessment.Binding`,
`ChatExecutionInventoryReader.Observation`), вне репозитория.
Это не заменяет Maven compile/Testcontainers, JaCoCo или реальный live-прогон.
Для JDK-компилятора в этой среде использован модуль jdk.compiler с source/target 21
(вместо отсутствующего полноценного JDK с ct.sym). CI остаётся на --release 21.

## Что остаётся обязательным для Final GO

1. Реальный источник challenge-bound identity/decision proof и подписанного
   Source Evidence с подтверждённым требуемым MFA, независимыми физлицами,
   полномочиями и происхождением ключей; не синтетические данные Keycloak LAB.
   Согласовать хронологию pre-issuer proofs и canonical source: действующий
   verifier требует pre-proof issuedAt не позже challenge, а identity
   authentication — не ранее challenge. Не ослаблять проверку молча.
2. Реальное независимое provisioning исходного floor вне restore деревьев, внешний
   trusted publisher для canonical scope, authenticated channel, отдельная
   custody. Файловый floor сам по себе не защищает от администратора,
   способного восстановить весь доверенный host, floor и witness одновременно.
   Эта реализация не распределённый consensus или multi-tenant witness.
3. Подключить canonical orchestrator к реальному isolated Transit worker,
   отдельным V6/V110/V111 read sources и V3/V7 journal writer/verifier.
   Старые live сценарии проверяют отдельные компоненты и диагностический worker;
   новые сквозные проверки используют симулированные DB и signing journal.
   Нужен единый live запуск, в том числе restore и rotation до/после KMS,
   потеря ответа commit, настоящий перезапуск, timeout и отсутствие лишнего
   KMS call. H/C policy и legal hold должны оставаться fail-closed.
4. Maven compile/verify, PostgreSQL, OpenBao, отчёты coverage и exact-SHA CI.
   Обязательный полный reviewed-source gate. Сверить main и PR #56 до Git merge.

R3a.1d.5 и дальнейший runtime/erasure gate не считаются принятыми.
Никаких изменений V102 switches, release flags и фактического удаления.
