# CineMAX — статус 2026-12-19 (этап Zona / работа без прокси)

## Приоритет (решение пользователя)
Работа БЕЗ прокси с домашнего IP. Прокси — самая последняя опция.

## Готово сегодня
1. Race-condition источника починен (generation-guard) — выбор Kinokong/Rezka держится.
2. Бейдж карточек: «HD · kinokong» вместо «HD · rezka».
3. **SourceManager: Zona `zona.run` (мёртвый) → `zona.mx` (живой, 200)**.
   На стике статус Zona стал «доступен» — как у HD alphabox (проверено uiautomator dump).
4. Подтверждено: Rezka отдаёт 36 фильмов с постерами; Kinokong — каталог+жанры работают,
   постеры блокятся по IP (внешние CDN kinogo-hd.moy.su / kinokong.es / kinogo.is — TCP status -1
   с домашнего IP, с foreign IP через VPN — 200).

## Разведка Zona (протокол)
- zona.mx отдаёт splash «Enviando...» (анти-бот шлюз).
- JS: собирает `datosVisita.extra = base64(IP|YYYYMMDDHHMMSS|домен|путь|0|User-Agent|headersJSON|botJSON|timestamp)`
  и POST-ит JSON на `https://zona.mx/regvis.php` (Content-Type: application/json).
  Прямой POST без полного потока → 403.
- Разрешение домена: `broker.mx/beta/eng.php?dom=zona.mx` (spinner-страница) + js/p.js, js/c.js — client-side.
- Старые домены zona.run/zona.plus/zona.net — мертвы. zona.by — parked.

## Следующая подзадача (подтверждена)
**Каталог Zona без прокси**: реплика regvis-протокола в OkHttp-клиенте
(GET zona.mx → парсинг extra из splash → POST regvis.php с теми же заголовками/сессией → каталог).
Альтернатива: WebView-разворачивание. Формат extra полностью расшифрован.

## Открытые вопросы
- Kinokong-постеры без прокси: найти рабочий источник постеров (возможно, через kinokong.site-прокси или другие зеркала).
- Filmix: недоступен с домашнего IP (гипотеза: блокировка) — проверить позже.
