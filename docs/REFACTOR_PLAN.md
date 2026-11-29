# Refactor Plan & Audit Reference (`turnplus-server` ↔ `turnplus-client`)

Полные инженерные артефакты аудита, контрактов, тикетов и Anti-Ban/v2 RFC находятся в соседнем репозитории [`turnplus-server`](../../turnplus-server/docs/refactor/):

- [`01_AUDIT_REPORT.md`](../../turnplus-server/docs/refactor/01_AUDIT_REPORT.md) — baseline тестов/сборки и сводный реестр багов P0/P1/P2 по обоим репозиториям.
- [`02_CONTRACTS.md`](../../turnplus-server/docs/refactor/02_CONTRACTS.md) — wire/CLI контракты, спецификация O(1) `ReplayWindow`, расчёт мобильного MTU и матрица владения файлами.
- [`03_TICKETS_ROADMAP.md`](../../turnplus-server/docs/refactor/03_TICKETS_ROADMAP.md) — атомарные тикеты (`T01`–`T13`) по волнам для параллельной работы.
- [`04_ANTIBAN_AND_V2_RFC.md`](../../turnplus-server/docs/refactor/04_ANTIBAN_AND_V2_RFC.md) — меры стелса/Anti-Ban (Этап A без поломки клиентов и Этап B RFC v2).
