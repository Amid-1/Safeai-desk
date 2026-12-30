# R3a.1d.4b.3 — strict independent MFA and V2 identity Source Evidence

Кандидат к PR #57. Cumulative patch: предыдущий V2 witness publisher +
этот strict MFA/identity source. Observed HEAD
`928eb2d3c082429fb7d4513855dfe471e07d58ba`. **MERGE HOLD / PRODUCTION HOLD /
NO RELEASED PERMIT.** Не является production runtime, deployment или
подтверждением живого IdP/KMS/JDBC.

## Дефект

Исторический StepUpOidc фиксировал `acr=2` и криптографическое OIDC
подтверждение, но диагностическое значение ACR само по себе не доказывает
phishing-resistant MFA. Диагностический V6 receipt также не возвращает
token_digest и nonce_digest. Переносить его непосредственно в assurance
PHISHING_RESISTANT_MFA без новой независимой проверки нельзя.

## Новый строгий путь

1. StepUpOidc сохраняет в private-minted Verified метаданные подписанного AMR,
   фактический RSA SPKI SHA-256, kid, token iat/exp и прежние digest. Сырые
   JWT не сохраняются. Исторический диагностический ACR outcome не меняется.
2. LabCanonicalMfaPolicy проверяет отдельную Ed25519 подпись утверждённого
   deployment-specific policy, revision/digest, отдельный current pin,
   independently measured effective realm digest и подпись IdP-ключа по
   точному kid/SPKI pin. Требуется явно утверждённая конфигурация
   password + user-verified WebAuthn и точный подписанный AMR
   `["mfa","pwd","webauthn"]` (custom reviewed mapper; не предполагается
   автоматически в текущем Keycloak). Отсутствие mapper/policy/pin,
   неизвестный ключ, generic ACR или OTP вместо WebAuthn дают отказ.
   Сам policy reader не является IdP или независимым аудитом realm.
3. LabCanonicalMfaSession.local соединяет существующий реальный
   LabBrowserOidc (OIDC/PKCE/signature/nonce/subject) и JdbcStepUpLab.
   Исходный retained PREAUTH определяет operation, акторов, scope и TTL.
   Два уникальных challenge/event создаются и записываются один раз.
   Проверяется policy до/после записи, нет retry после ambiguous commit.
   Legacy diagnostic Verified нельзя напрямую превратить в strict Pair.
4. LabCanonicalMfaAdmission требует retained pair, независимую V6 receipt +
   semantic admission (V110/V111 и trust), **отдельное чтение committed
   token/nonce digests двух event rows** через обязательный EventReader.
   Точно сверяются operation, intent digest, event IDs, role, subject, token
   и nonce digest, auth times; policy и источники проверяются заново. Никакого
   fallback на Prepared, сохранённый pair или синтетическую V6 строку.
5. LabCanonicalIdentitySource формирует подписанный канонический V2 Identity
   только из private-minted observation, не из клиентского DTO. Проверяются
   trust pin, активный identity key, срок, source nonce, результат Ed25519;
   один signing call и повторная независимая проверка после него. Требуется
   отдельный внешний identity signer; не PERMIT ключ. Существующий
   ChatExecutionAuthorityAttestor остаётся отдельной границей V110/manifest.
6. LabConfirmedPermitLifecycle.strict добавляет повторную strict MFA admission
   на всех четырёх checkpoints: reservation, pre-sign, post-sign и
   outcome-confirmation. Отзыв после START/KMS/VERIFIED отклоняет внутренний
   candidate; неизвестный/отклонённый исход остаётся в журнале. Старый
   конструктор оставлен исключительно для исторических LAB diagnostics.
   Нельзя подключать его к production-пути.

## Границы и приёмка

- Новые обязательные markers: 22 MFA admission и 14 identity source проверки;
  RSA/Ed25519 реальные подписи disposable keys, но simulated realm, event
  rows, DB и KMS. В том числе strict pipeline с authority attestor и
  journal: положительный внутренний candidate (no released PERMIT), потеря
  политики до KMS, после KMS и после подтверждённого терминала.
- Текущий Keycloak realm не был изменён, проверен в реальном браузере или
  объявлен настроенным для указанного custom AMR. Утверждение realm policy
  требует независимого административного аудита WebAuthn user verification,
  LoA, mapper, enrollment/recovery, current reviewer pin и key rotation.
- EventReader требует отдельного авторизованного read-only адаптера
  committed event rows. V6 ACL намеренно разрешает только существующую
  функцию и запрещает любые другие executable функции для receipt_reader.
  Не расширять V6 ACL и не доверять writer. Следующий шаг — additive
  V8 read-only projection с новой независимой ролью, строгими ACL/restore
  gates и реальным JDBC/Pg16 тестом точных digest. V1–V7 не изменяются.
- Source signer ports пока не являются production KMS и live external
  custody. LabCanonicalMfaSession.local использует существующий реальный
  browser/JDBC путь, но в этой среде он не запускался. Новый package не
  подключён к HTTP/Spring/worker/runtime, не включает production flags и
  не запускает удаление. Раздельные credentials и реальные источники,
  isolated Transit V2/V3/V7 journal, runtime transport/deadlines, restore
  и полный exact-SHA CI остаются обязательными для Final GO.

Результаты локальной подготовки: 188 issuer/witness/MFA/identity checks
(12 наборов, 36 новых), 18 standalone Attestation suites, 345 Python CI
contract tests, 297/297 reviewed SHA-256. Java 21 через модуль jdk.compiler
(source/target 21) и две временные type-only проекции точных
Spring-associated record-деклараций; полный Maven/JUnit, Docker/реальные
источники и новый GitHub CI не выполнены в среде подготовки.

Следующий этап roadmap не принимается до завершения real source, witness,
KMS и journal integration, нового CI и документированной приёмки.
