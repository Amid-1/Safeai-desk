# R3a.1d.3c.3 — Durable Step-up Events + External Signing

**Статус:** лабораторный кандидат. Production HOLD. История V1–V110 без изменений.

```mermaid
flowchart TD
  B[Independent binding pair] --> C[Durable owner challenge]
  C --> O[Keycloak OIDC / PKCE / WebAuthn]
  O --> V[Java RS256 claim validation]
  V --> E[Append-only owner event]
  E --> A[Durable approver challenge]
  A --> O2[Independent second OIDC login]
  O2 --> E2[Append-only approver event]
  E2 --> R[Consume both events atomically]
  R --> K[OpenBao lab-identity v1]
  K --> S[Verify Ed25519 against public pin]
  S --> H[Diagnostic PASS only / no permit]
```

Отдельный реестр serializes enrollment/revocation и погашение событий через существующую строку
registry_state. Никаких raw JWT или ключей в БД. Повторное погашение невозможно в текущем состоянии
БД; откат всего кластера и компрометация привилегированных операторов остаются вне гарантий.
Внешняя подпись проверяется по отдельному pin. Не используется production canonical source format.

Следующий контрольный шаг: Java + PostgreSQL, затем реальный лабораторный сценарий после замены
секретов и проверки политики Keycloak. До подключения к SafeAI нужен точный контракт Candidate,
ExternalPin, действующая authority observation, сохранённое доказательство с защитой от replay,
trust-store validation и тесты межсервисных гонок. Не выдавать trusted identity evidence сейчас.

Подробные команды и ограничения: `attestation-service/README.md`.
