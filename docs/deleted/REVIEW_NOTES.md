# Проверка документации 1.6.1 от 25.12.2026

Исходный коммит [a79c7b7d](https://github.com/Amid-1/Safeai-desk/commit/a79c7b7deae82cabe3025e2e650f20012f4cf909) содержит дорожную карту и OpenAPI версии 1.6.
Вложения совпадают с этими файлами после снятия внешней Markdown-обёртки и лишней пустой строки.
Прежний README ссылался на версию 1.1 и другой путь установки.
Прежний SHA256SUMS не охватывал OpenAPI и аудит. Новый охватывает все пять документов.

## Результаты проверки

- Разделы 0–24 дорожной карты сохранены; в §10.2 имя scope сообщения уточнено по OpenAPI. В §25 разделены локальный результат и открытая приёмка PERMIT.
- YAML разобран. Сохранены все 33 пути и 49 схем.
  Проверены внутренние ссылки (475). Блок от `paths` до конца файла совпадает побайтно.
  Полная проверка контракта на работающем сервере не проводилась.
- Сверены 13 файлов из исходного аудита. Подробности в [SOURCE_AUDIT.md](SOURCE_AUDIT.md).
- Изменения касаются только документации. Миграции, разрешения, конфигурация и данные не изменены.

## GitHub Actions на исходном коммите

| Проверка | Результат |
| --- | --- |
| Политика CI/CD | [Успешно · 51818331389](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331389) |
| Проверка фронтенда | [Успешно · 51818331430](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331430) |
| Provider data assurance | [Успешно · 51818331494](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331494) |
| SafeAI PostgreSQL Noble candidate (native amd64) | [Успешно · 51818331504](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331504) |
| Security и зависимости | [Успешно · 51818331381](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331381) |
| Qodana | [Успешно · 51818331473](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331473) |
| Browser UI и staging E2E | [Успешно · 51818331382](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331382) |
| Проверка бэкенда | [Успешно · 51818331375](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331375) |
| Attestation Security CI | [Успешно · 51818331424](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331424) |
| Docker и Compose | [Успешно · 51818331385](https://github.com/Amid-1/Safeai-desk/actions/runs/51818331385) |

Все 10 запусков завершились успешно. Состав обязательных проверок ветки, 12 проверок перед
релизом и запуск на развёрнутом staging требуют отдельного подтверждения. После изменения
документов проверить CI на новом SHA. Решение о слиянии и production остаётся открытым.
