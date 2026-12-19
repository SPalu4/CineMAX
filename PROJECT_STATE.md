

---

## UPDATE #11 — 2026-12-19 (работа БЕЗ прокси; источники Zona/Kinokong; переезд в новый чат)

### Правила (решения пользователя, действуют постоянно)
1. **Главный приоритет: приложение работает с домашнего IP (стик, без VPN и прокси).** ПК имеет VPN → только диагностика; результаты с ПК могут быть ложными (и в обе стороны). Прокси — самая последняя опция, не раньше.
2. Формат работы: **одна подзадача = один чат**; в конце сессии — обновление PROJECT_STATE.md + TASKS.md. Ассистент сам подтверждает продолжение шагов (не ждать «продолжай» от пользователя).
3. **СтиК: экран 1920×1080** (не 1280×720!). adb: `tools\sdk\platform-tools\adb.exe`. Проверка UI дешевле через `uiautomator dump` + извлечение text="..." чем через скриншоты.
4. Сборка: `gradlew.bat assembleDebug` в `CineMAX-base\cinemax`, предварительно `set JAVA_HOME=I:\AI_Projects\TV_Stick\tools\jdk-17.0.13+11` (иначе JAVA_HOME not set).

### Статус источников (проверено на стике 19.12, uiautomator-дампом)
- **Rezka**: доступна, каталог 36 фильмов, постеры грузятся ✓. Но **genre-blind** (все категории идентичны) — нерешённый вопрос: честная подпись категорий vs жанровый источник.
- **Filmix**: недоступен со стика/домашнего IP (EOF при чтении ответа, та же сигнатура что у Kinobox). «Взлом» filmix昨天 был с ПК через VPN — без VPN на стике не работает.
- **Zona**: был мёртвый `zona.run` → **исправлено на `zona.mx`** (SourceManager.kt строка ~32). Статус на стике теперь «доступна» (проверено). 
- **SeasonVar**: недоступна с домашнего IP.
- **Kinokong**: **ИНТЕГРИРОВАН И РАБОТАЕТ** — каталог 24 тайтла + жанры (Боевики/Фантастика/Комедии/Драмы) с РЕАЛЬНО разным контентом (живой домен kinokong.site). Починены: race-condition переключения источника (generation-guard — старый асинхронный запрос больше не затирает новый источник) и бейдж карточек («HD · kinokong» вместо «HD · rezka»).
- **Kinobase**: недоступен.

### Kinokong-постеры — блокировка по IP (НЕ решена, без прокси)
- Постеры лежат на внешних зеркалах: kinogo-hd.moy.su / kinokong.es / kinogo.is / kinokong.day (og:image карточек = kinogo-hd.moy.su; на самом kinokong.site постеров нет).
- С домашнего IP (стик): TCP-соединение обрывается (Glide «status code: -1»), при этом ICMP/ping проходит; с ПК (иностран. IP) — 200 OK. Вывод: **CDN блокят российские IP на TCP/HTTP-уровне** (не DNS, не TLS).
- Варианты без прокси: (а) найти альтернативное живое с RU зеркало постеров; (б) серверная подкачка постеров через рабочий узел; (в) плейсхолдеры. Открытый вопрос.

### Протокол Zona (реверс-инжиниринг готов, каталог не получен)
- `zona.mx` = анти-бот шлюз: splash-страница «Enviando...» (broker.mx). JS собирает `datosVisita.extra = base64(IP|YYYYMMDDHHMMSS|домен|путь|0|User-Agent|headersJSON|botJSON|timestamp)` и POST-ит JSON на `https://zona.mx/regvis.php` (Content-Type: application/json). Прямой POST без браузерной сессии → **403**. Разрешение домена — `broker.mx/beta/eng.php?dom=zona.mx` + js/p.js (client-side, серверный GET отдаёт только spinner).
- Мёртвые домены: zona.run / zona.plus / zona.net. zona.by — parked-заглушка.
- **Сверка с HD alphabox** (та же домашняя сеть, без VPN): их «Zona — доступен» = живой домен (проверка reachability); их «Kinokong — недоступен» = они бьют в мёртвое зеркало (наш kinokong.site жив — в этом месте мы точнее их).
- Формат extra-токена полностью расшифрован (см. STATUS_zona_2026-12-19.md в корне рабочей папки — дым-тесты).

### Следующая подзадача → TASKS.md T14: Каталог Zona без прокси (реплика regvis-протокола).

---

## UPDATE #12 — 2026-12-19 (T14.1 завершена; вердикт Zona: домен продаётся, а не анти-бот шлюз)

### Результаты T14.1 (Python-прототип, без прокси)
- Протокол воспроизведён полностью: GET zona.mx/ → splash содержит **готовый server-side токен** `extra = base64(IP|YYYYMMDDHHMMSS|домен|домен/путь|0|ua_lower|headersJSON|botJSON|TS)`; токен генерируется сервером под каждый наш GET (в headers_json — ровно те заголовки, которые мы отправили; часовой пояс сервера UTC-5) → POST JSON `{ancho,alto,ancho_ventana,alto_ventana,ratio,url_origen,extra}` на `/regvis.php` (Content-Type: application/json) → **200, пустое тело**. Повторные попытки со свежим токеном — тот же результат.
- Прототип: `zona_regvis_proto.py` (корень рабочей папки): профили `pc` / `--stick` (Android TV UA + экран 1920×1080 по UPDATE #11), cookie-jar, retry, маркерный анализ каталога. Прогнан на обоих профилях — одинаковый результат.
- **Сессий нет**: cookie не выдаются ни на GET, ни на regvis POST; после regvis re-GET / → тот же splash. Разблокировки не происходит никогда.

### Вердикт: за zona.mx каталога Zona НЕ СУЩЕСТВУЕТ
- Splash — страница **продажи домена**: видимый текст «Domain leasing / purchase — Dominio disponible en compra / alquiler»; кнопка INFO → `broker.mx/beta/dom.php?dom=zona.mx`; broker.mx = «Especialistas en Dominios MX» (продажа/leasing anual через Escrow.com / карту / PayPal / Bitcoin / Mercado Pago).
- regvis.php = beacon регистрации визита (аналитика брокера), не unlock. «Enviando...» = состояние кнопки «Enviar» формы продажи (не анти-бот спиннер). botJSON в extra (`is_bot/is_allowed/bot_type/confidence`) — бот-фильтр самого брокера. js/p.js и js/c.js (broker.mx/beta/js/, относительный путь от /beta/eng.php) — **200, UI-скрипты** брокерской страницы: p.js — hide-header-on-scroll, c.js — валидация/отправка формы продажи (enviar, tosaccept). Скрытой «client-side resolution» логики в них нет.
- Гипотеза UPDATE #11 «zona.mx = анти-бот шлюз Zona» — **опровергнута**. Статус «Zona доступна» на стике = 200 от parked-домена (та же ловушка reachability-проверки, что у HD alphabox: «их Zona доступен = живой домен»). 

### Прочие домены Zona (проверено сегодня, без прокси)
- zona.tv → 200, но JS-редирект на `/lander` (parked/lander-страница).
- zona.tube (5.35.170.70) → TLS handshake timeout.
- zonahd.ru / zona.hd → нет DNS. (Ранее: zona.run/zona.plus/zona.net — мертвы, zona.by — parked.)
- Веб-поиск: от проекта «Zona» остались только комьюнити-страницы VK Видео/Okko (@appzona, @zonaserialov); живого стриминг-домена не найдено.

### Итог / следующие шаги
- **T14.2/T14.3 заблокированы решением пользователя**: (a) пометить Zona мёртвой в SourceManager (рекомендация — как Kinobase/SeasonVar); (b) оставить «доступна» reachability-only (вводит в заблуждение); (c) охота за новым зеркалом (низкая вероятность).
- Прототип и формат extra задокументированы — переиспользуемы, если встретится живой домен с тем же брокерным шлюзом (маловероятно).
- Напоминаю открытые вопросы без блокировки: T15 — постеры Kinokong с RU-IP; genre-blind Rezka.

---

## UPDATE #13 — 2026-12-19 (T14.2: Zona → UNAVAILABLE через expectedMarkers; build119)

### Решение пользователя (реализовано)
- Строку Zona в списке НЕ удалять: показывать её как «недоступен в текущей сети» (как Kinobase) через уже существующий механизм expectedMarkers (образец — `MirrorsApi.checkAllohaIframe`: 200 без ожидаемой разметки ≠ AVAILABLE). Хардкод dead-списка не потребовался.

### Реализация (SourceManager.kt)
- `Source` получил поле `expectedMarkers: List<String> = emptyList()`; `checkOne` после HTTP-пробы читает тело homepage (cap 128 КБ; gzip не распаковываем — Accept-Encoding не отправляем) и если маркеры непусты и не найдено ни одного → UNAVAILABLE + `Log.w`.
- Zona: `expectedMarkers = listOf("фильм", "сериал", "жанр")` — лексика живого русскоязычного каталога. Splash-продажа zona.mx (испанский/английский) маркеров не содержит → UNAVAILABLE. Проверено локально на реальном `zona_splash.html`: маркеров 0 → UNAVAILABLE.
- Остальные источники: маркеры пусты → поведение прежнее (чистая reachability). Kinokong/Rezka не затронуты (у Kinokong этих слов в homepage нет, но маркеры ему не заданы).

### Сборка
- versionCode 119 / versionName 1.0-build119; `gradlew.bat assembleDebug` — BUILD_OK (~44 c). APK: `app/build/outputs/apk/debug/app-debug.apk` (29.4 МБ).

### Исправление разведданных (важно для протокола)
- `broker.mx/beta/js/p.js` и `c.js` — **200, UI-скрипты** (ранее в отчётах стояло «404» — били не по тому пути: относительный `js/p.js` от `/beta/eng.php` = `/beta/js/p.js`). p.js — hide-header-on-scroll; c.js — валидация/отправка формы продажи (enviar, tosaccept, «Enviando...» = состояние её кнопки). Скрытой client-side «resolution» логики нет — вердикт UPDATE #12 не меняется.

### T14.3 (следующий чат, за стиком)
- Установить build119 на стик (домашний IP, без прокси): в селекторе Zona — красная «недоступен в текущей сети» (вместо ложного «доступен»); остальные статусы (Rezka доступна, Kinokong доступен, Filmix/SeasonVar/Kinobase недоступны) — без изменений; в logcat ожидаема строка `SourceManager: Zona: HTTP 200 без каталог-маркеров → UNAVAILABLE`.
