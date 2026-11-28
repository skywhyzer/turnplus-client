# Формат подписки TURNPLUS (фактический, проверен 2026-11-28)

## HTTP-контракт

- URL вида `https://turnplus.xyz/sub/<hex>` (панель TURNPLUS).
- Без параметров / `?format=…(html,clash,v2ray,singbox)` отдаёт **HTML-страницу**
  (человекочитаемую). Импортер обязан это распознать.
- `?format=json` отдаёт **JSON в формате qWDTT-подписки** — это и есть
  машинный формат TURNPLUS. Content-Type: `application/json`.

Правило импорта: GET; если ответ — HTML (начинается с `<!DOCTYPE`/`<html`),
повторить запрос, добавив `format=json` к query (через `?` или `&`).
Если URL уже содержит `format=json` — не добавлять.

## JSON-схема (совместима с qWDTT SubscriptionImport)

```json
{
  "subscriptionName": "TURNPLUS+",            // или groupName
  "description": "Подписка навсегда · 0.2 GB", // или info
  "trafficUsedMb": 189.8,                     // или trafficMb
  "trafficLimitMb": 0.0,                      // или trafficLimit
  "updatedAt": "2026-11-28",                  // или updated
  "version": 1,
  "profiles": [                               // или servers
    {
      "name": "Германия #1",
      "peer": "203.0.113.10:56000",          // IP:порт DTLS (56000)
      "password": "<пароль подключения>",     // или pass
      "hashes": "<VK-хеш звонка>",            // или vkHashes
      "workersPerHash": 16,                   // или workers
      "listenPort": 9000                      // или port
    }
  ]
}
```

Алиасы полей обязательны (сервер может отдавать любой вариант):
`profiles`↔`servers`, `password`↔`pass`, `hashes`↔`vkHashes`,
`workersPerHash`↔`workers`, `listenPort`↔`port`,
`subscriptionName`↔`groupName`, `description`↔`info`,
`trafficUsedMb`↔`trafficMb`, `trafficLimitMb`↔`trafficLimit`,
`updatedAt`↔`updated`.

Дополнительно в профиле могут встречаться (поддержать, опциональны):
`diagKey`/`dk`, `rawPort`/`raw`, `directPort`/`direct` (см. ссылки
`qwdtt://config`).

Пустой `hashes` — легален: профиль использует глобальные хеши из настроек.

## Ссылки qwdtt://config (импорт вручную/QR)

```
qwdtt://config?name=..&peer=..&hashes=..&workers=9&port=9000&pass=..&dk=..&raw=..&direct=..
```
Все значения URL-encoded. Плюс legacy `wdtt://ip:dtls:wg:local:pass:hash`.

## Тестовая подписка

Пользователь предоставил реальную подписку для проверки приложения:
`https://turnplus.xyz/sub/REDACTED`
(5 WDTT-серверов: Германия×2, Финляндия, Польша, Швеция; workers=16).
Секреты подписки НЕ логировать и не коммитить в файлы репозитория.
