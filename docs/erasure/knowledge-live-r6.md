# SafeAI-Desk/docs/erasure/knowledge-live-r6.md

Только приёмка стенда. Проверка не выпускает PERMIT, не снимает карантин и не вызывает удаление.
GET /api/erasure/account-impact показывает текущему пользователю число его чатов, баз с OWNER
и статус последнего активного администратора. Это предварительная оценка без разрешения на исполнение.
Подача заявки остаётся доступной через существующий workflow. Перед исполнением потребуется
повторная проверка в транзакции, передача владения и отзыв сессий.

## Внешняя проверка с Mac

Нужны настройки PostgreSQL services и AWS profiles по контракту replica_audit.py.
Используйте копию конфигурации сверки V117 с дополнительными полями
mfa_spki (Ed25519 SPKI base64), issuer, subject, acr, probe_config (абсолютный путь
к отдельному файлу формата independent.settings), probe_sha256, journal
(объект с полями profile, bucket, owner, key, version). Ключ Transit для диагностики
отделён от ключей выдачи. Используйте отдельный токен и права только на подписание пробы.
Журнал — уже сохранённая версия экспорта JSONL из независимого S3 с COMPLIANCE,
SHA-256 экспорта должен совпасть с подписанным manifest. Укажите заранее утверждённый
SHA-256 конфигурации через PIN. Не вычисляйте его из непроверенного файла при запуске.

    python3 -B infra/knowledge/live_acceptance.py config.json manifest.json manifest.sig challenge.json --pin "$PIN"

Передайте challenge.json внешнему доверенному сервису MFA. После нового step-up
сервис должен сформировать challenge.json.mfa в JSON с полями challenge (полный объект),
issuer, subject, acr, mfa (true), auth_time (Unix seconds), и challenge.json.sig
с 64 байтами подписи Ed25519 над ASCII-префиксом SAFEAI-KNOWLEDGE-MFA-CHECK-1|
и исходными байтами файла .mfa. Без адаптера провайдера этот шаг недоступен.
Выполните в течение пяти минут из того же каталога.

    python3 -B infra/knowledge/live_acceptance.py config.json manifest.json manifest.sig challenge.json --pin "$PIN" --check

При неизвестном результате сохраните .started для расследования. Маркер локальный,
не обеспечивает распределённое погашение. Успех подтверждает доступ к версии экспорта,
сверку заявленной топологии и подпись диагностическим ключом. Публикация новых событий,
независимость администраторов и связь MFA с конкретной заявкой требуют отдельной проверки.
