# R3a.1d.4b.2b — Source Evidence V3, диагностический инкремент

Дата: 07.12.2026. Статус: LAB CANDIDATE / Production NO-GO.

## Граница

V2 backend не меняется. Старый V2 использует окно аутентификации, связанное с Envelope; новый диагностический контракт сохраняет pre-auth Intent и создаёт Envelope после consumption. Не переносить лабораторный домен в production trust store.

`LabSourceEvidenceV3.prepare` принимает Intent, два event ID, отдельные порты реестра, V110 и inventory/trust, JDBC-адаптер и Clock. Контекст читается до и после погашения. Сверяются полный Binding, hold revision, привязки, grant, epoch и trust pin. `JdbcPersistentIntentLab.consumeReceipt` возвращает полную квитанцию только после успешного закрытия JDBC-ресурсов. Неопределённый результат, включая ошибку закрытия соединения, означает отказ без автоматического retry. События не освобождаются.

Формат DataOutputStream, порядок: UTF `SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE`, length-prefixed canonical context, length-prefixed canonical intent, UUID операции, UUID permit, digest, owner event, approver event, registry epoch, шесть времён (owner auth, approver auth, consumption, envelope issued, envelope expires, source deadline). UUID/digest кодируются writeUTF, epoch — long, время — long seconds + int nanos. Context и Intent используют существующую канонизацию. Source deadline не позже consumption+15s и конца Intent. Полученные байты не подписаны и не являются bearer credential.

## Проверки

231 offline-сценарий: прежние 207 + 24 V3. JDBC и источники в новом наборе симулированы; повторный пустой результат не доказывает реальную конкурентную защиту PostgreSQL. Проверены подмены binding/receipt, отзыв, изменение hold/epoch/trust, истечение, сбои источника и неоднозначное закрытие JDBC. Старые V1–V4 не меняются.

## Открытые P0

- Реальный независимый ContextSource (inventory, manifest, trust pin), не доверять данным из Intent или клиента. Сейчас это порт, а не реализация.
- Нужна независимая повторная проверка актуальности полномочий перед подписью и перед первым необратимым шагом; между БД нет атомарности. Учитывать отзыв после последнего чтения.
- Реальная PostgreSQL concurrent consumption, rollback/commit uncertainty, read-only reconciliation без повторной выдачи. Не восстанавливать допуск из неподтверждённого receipt.
- Golden vector и независимая проверка формата, полная матрица подмен, подпись отдельным production key и backend V3 verifier; V2 не должен стать обходом V3 в будущем production пути.
- Maven verify, JaCoCo, Docker, CodeQL, CI на новом точном SHA, live Keycloak/OpenBao. Ротация секретов и trust provisioning отдельно.

Этот инкремент не закрывает весь R3a.1d.4b.2b. Нет production подписи, runtime HTTP, destructive endpoints, изменения миграций или worker wiring.
