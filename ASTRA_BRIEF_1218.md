# CineMAX — статус 18.12 вечер и вопросы к Астре

(для чата с Астрой; пароли — в SecureCredentials.kt / Models.kt, см. PROJECT_STATE.md)

## Что сделано с вашего хэндоффа
1. База принят CineMAX-base (ваш хэндофф 17.12 23:49) + все правки 18.12.
2. **T3 — tid-кэш + ajax-проба**: RezkaApi кэширует translator_id в SharedPreferences;
   стённая карточка (без initCDN) восстанавливает озвучки из кэша; DetailActivity
   пробует ajax get_cdn_* по всем известным tid до fallback на Filmix.
3. **T4 — StubCheck**: фильтр заглушек (сумма #EXTINF для HLS; mvhd v0/v1 из первых
   256 КБ + хвост по Content-Length для mp4). <5 мин = заглушка → НЕ открывается как фильм.
4. UI: компактный спиннер 56dp по центру (дефолтный ProgressBar растягивался на весь экран).

## Результаты «в бою» на TV-стике (Android 9, резидентный IP, без VPN)
- Цепочка T3+T4 подтверждена: стена → tid из кэша [672,111,238] → ajax-пробы →
  success=true prem=1 → 5 качеств = один и тот же 60-секундный mp4 → «STUB BLOCKED» ×15
  → Filmix fallback. Минутка НЕ открылась как фильм. ✅
- Стена и заглушки одинаковы на резидентном и датацентровом IP → гипотеза «репутация IP»
  отброшена; заглушки = признак БЕСПЛАТНОГО аккаунта Rezka (premium_content=1).
- Реальные стримы, видимо, только по подписке — либо через Filmix.

## Главный блокер: Filmix за Cloudflare, Android 9
- filmix.gg со стика (Conscrypt): `SSLHandshakeException: Connection closed by peer`
  ЕЩЁ С Chrome-спеками в OkHttp (cipherSuites+protocols явно заданы) — CF режет TLS
  до HTTP. С ПК (python/OpenSSL и tls-client uTLS chrome_124) тот же filmix отвечает
  anubis→login→ajax — т.е. отпечаток python проходит, Conscrypt Chrome-124-спека нет.
- Проба зонда (tls-client): python/chrome_124/chrome_120 на всех зеркалах одинаково
  проходят anubis — значит CF не банит JA3 как класс.

## Что уже проверено со стика по TLS-блокеру (лог-доказательства)
- **TSPU режет по SNI**: SNI cloudflare.com → тот же CF IP OK; SNI filmix.gg/.my/.biz
  → FAIL на всех IP; SNI cloudflare-ech.com → тоже FAIL (в блклисте!).
- **ECH сквозь TSPU проходит**: gomobile-uTLS AAR (HelloChrome_Auto, Chrome 115) с
  outer SNI=cloudflare.com + реальный ECHConfig из DNS-записи filmix.biz →
  «ECH dial OK: TLS 1.3 alpn=h2» прямо со стика.
- **Но CF-край отвечает 403 на h2-запросы через ECH-соединение** (probe с ПК: все
  комбинации edge × authority × outer-SNI → 403; plain h2 с matching authority → 301).
  Гипотеза: CF на h2 роутит по (:authority + SNI-зона), а на HTTP/1.1 — по заголовку
  Host (SNI нужен только для сертификата). Т.е. нужен пресет uTLS с ALPN только
  ["http/1.1"] на проводе + запрос «GET /… Host: filmix.gg» по ECH-туннелю.
- В OkHttp поверх нашей raw-socket-фабрики ALPN не виден → OkHttp сам говорит h1 —
  т.е. если ECH-туннель жив, приложение могло бы работать; но в логах стика после
  «ECH dial OK ×2» тишина (вероятно 403/timeout на h2-пути обёртки) — уточняется.

## Вопросы к Астре
1. Подтверждаете схему «h1 поверх ECH»? Какой пресет uTLS в wire имеет ALPN
   ["http/1.1"] (или как пропатчить ALPN-расширение Chrome-спеки: ClientHelloSpec
   из JSON / правка Extensions до UClient)?
2. Если 403 останется — какие ещё варианты: другой outer-SNI из «разрешённого»
   списка (www.cloudflare.com?), ESNI в DNS-over-HTTPS вместо публичного DNS?
3. Plan B для главной: каталог на Rezka-категориях (со стика они ГРУЗИЛИСЬ —
   18/18, стена только на карточках). Делать фолбэк главной на Rezka-каталог,
   пока Filmix не пробит?
4. По заглушкам: есть ли опыт/идеи, как отличать «премиум-заглушку» от реального
   стрима надёжнее, чем по длительности? (Сейчас: <5 мин = block.)

## Структура репо
- `app/src/main/java/com/rezkatv/` — исходники (StubCheck.kt, UTlsSocketFactory.kt — новые)
- `utls-wrapper/` — gomobile-обёртка (uTLS HelloChrome_Auto, fetchECH/dialChromeECH/resolveViaDoH)
- `app/libs/cinemautls.aar` — собранный AAR
- `experiments/utls_probe/` — зонд CF/uTLS + результаты 18.12
- `docs/` — статус проекта

---
## UPDATE 18.12 evening #2 (после build90b на стике)

### Вердикты ПК-проб (utls-wrapper/cmd + h1probe)
1. CF-edge ВСЕГДА согласует h2, даже если клиент предлагает только http/1.1
   (FetchH1Proto c ALPN=["http/1.1"] -> NegotiatedProtocol=h2). "Честный h1"
   через ECH-туннель невозможен — Edge форсирует h2 на 443.
2. Валидный h2-фрейминг (preface+SETTINGS+HEADERS) через ECH с ПК получает
   ПОЛНОЦЕННЫЙ ответ: :status 403, server cloudflare, content-length 553,
   cf-ray a6bd4f0e...-LHR (3/3 комбинации edge x authority). Туннель и h2 живы;
   403 — это WAF-блок самого запроса (минимальный набор заголовков в пробe).
3. Разгадка close-соединений на стике: стек build88b показал Http1ExchangeCodec —
   OkHttp на кастомном Socket НЕ видит ALPN и шлёт h1-текст по h2-туннелю ->
   CF закрывает. Т.е. "Filmix режется" = не TLS/ECH, а протокольный mismatch.

### Что сделано в коде
- FetchH2Page (Go, x/net/http2 framer+hpack): полный браузерный набор заголовков
  (sec-ch-ua*, sec-fetch-*, UA Chrome/126, accept-encoding gzip,deflate) через
  ECH-туннель; подключён в FilmixApi.fetchPage через reflection (работает и со
  старым AAR — метод отсутствует -> NoSuchMethod -> тихий пропуск).
- Все 12 экспортированных Go-функций обёрнуты в recover -> паника больше не
  SIGABRT-убивает процесс, а возвращается строкой "ERR panic: ...".
- Параллельная загрузка Filmix+Rezka в loadSingle (карточки ~7 с вместо ~1 мин)
  + filmixDead-кэш на сессию после "failed all attempts".

### Новые находки (вопросы к Астре)
Q1. На стике GoH2 -> "ERR handshake: EOF" (TLS-хендшейк рвётся), хотя
    UTlsSocketFactory.dialChromeECH на том же стике раннее давал
    "ECH dial filmix.gg via 104.21.14.79 OK: TLS 1.3 alpn=h2".
    Отличия GoH2: outerSNI="cloudflare-ech.com" жёстко, ECH-конфиг filmix.biz,
    вторая одновременная ECH-коннекция (DoH+ECH уже использовались).
    Гипотезы: (a) TSPU режет вторую ECH-коннекцию к тому же IP; (b) нужен
    public_name из ECH-конфига как outer SNI вместо cloudflare-ech.com;
    (c) дедлайн/тайминг. Что пробовать первым?
Q2. DoH filmix.gg -> panic "assignment to entry in nil map" (filmix.biz ок).
    У filmix.gg НЕТ ech= в HTTPS-записи (ПК-проба: ERR no-ech-param).
    Похоже на запись в nil-map при разборе ответа без Answer/ech. Где именно
    в ResolveViaDoH/dohQuery? (в текущем коде map нет — возможно в x/net v0.33
    framer/hpack при unusual frames; старый AAR этой паники не имел.)
Q3. Если GoH2 с полными заголовками всё равно 403 — какой следующий ход против
    CF WAF: (a) имитировать HTTP/2 SETTINGS-fingerprint браузера (порядок/значения
    SETTINGS frame), (b) заголовок cookie cf_clearance (нужен JS-challenge),
    (c) признать Filmix мёртвым на стике и жить на Rezka?
Q4. Сейчас Filmix на стике фактически мёртв (WAF 403 + протокольный mismatch),
    каталог живой через Rezka (18+ позиций, постеры грузятся). Есть ли смысл
    дальше вкладываться в Filmix, или приоритет — Detail/Player через rezka-ajax
    (tid-cache уже есть)?


## UPDATE #3 (18.12 evening #3): Astra Q1/Q2 applied, results on stick (build92)

### Q2 RESOLVED
Full stack via debug.Stack() in recover: panic at cinemautls.go:217 -> x/net hpack tables.go:58.
Root cause: zero-value `var dec hpack.Decoder` (nil dynamic table) in ResolveViaDoH header decoding;
filmix.gg DoH response contains literal-with-incremental-indexing field -> addEntry writes to nil map.
Fix: `dec := hpack.NewDecoder(4096, nil)`. Verified: no panic line in build92 log; ECH dial filmix.gg OK.

### Q1 applied (one param at a time, serialized stages)
GoH2 now logs stage1 (ech b64len + public_name from cfg), stage2 (ip), stage3 (status/len/cf-ray).
Result on stick: stage3 `STATUS 0 len=11` with outer=cloudflare.com (cfg has NO public_name -> empty).
Handshake OK, but CF returns no HTTP response at all on stick, while PC probe with SAME Go code
gets full 403 + cf-ray. => difference is stick-network side (TSPU interfering with h2 data after
handshake), NOT ECH params / outer SNI / parallelism. DIAG h1proto on stick now also returns
OK(102ms) alpn=h2 + SETTINGS-only (new AAR has the method; reflection found it).

### Q3/Q4 decision (per Astra)
Filmix marked unavailable on this network: filmixDead session-cache set after failed-all-attempts;
no long retries. Next task T9: Detail/Player via rezka-ajax (allowed path), premium-wall recognition,
player test on accessible stream, back-navigation to detail screen.

## UPDATE #4 — T9 implemented per Astra's rezka-ajax plan (2026-12-18)

### §1 tid selection (as advised)
- Card translators remain source of truth; cached known tids only as fallback.
- Selected (current) translator tried FIRST, then the rest; probe capped at 4 tids.
- Server-rejected tids (ajax success=false) recorded in in-memory badTids and skipped by
  later probes; network errors do NOT mark a tid (only explicit rejections).
- Quality keys still come only from server `url` field (no constructed quality params).

### §2 caching (as advised)
- Stream responses: in-memory only, TTL 3 min, key id|tid|season|episode; NO persistence,
  no cookies/URLs in prefs or long-term storage; logcat now logs host only (urlHost),
  signed URLs no longer printed (StubCheck probe lines switched to urlHost).
- Card metadata + translator ids keep their existing persistent tid_cache (metadata only).
- Detail screen shows card metadata immediately, ajax refresh runs after render (already the case).

### onPlayClick flow
- cand = [current] + card translators + cached tids (skip badTids), first 4.
- Each: fetchStreams (cache-hit fast path) -> StubCheck.filter -> keep first non-stubbed result;
  all empty -> informative status (PREMIUM_REQUIRED / NETWORK_ERROR / wall / EMPTY_STREAM),
  single Filmix fallback via onSourceToggle, no infinite retries.

### Open question for Astra (for UPDATE #5 review)
- TTL 3 min chosen as middle of your 1–3 min range; if you want, next stick test measures
  link freshness (fetch twice with N-min gap, diff fields) — no signed URLs in the brief.

## UPDATE #5 — Astra's TTL ruling applied (T9.1)

### Changed in RezkaApi.kt
1. STREAM_TTL_MS 180s -> 60s (memory-only) until measurements on a REAL stream exist;
   stale cache (>1 min) => fresh ajax on "Watch".
2. Premium stubs (premium_content=1) are NO LONGER cached at all — classification result is
   kept separately (FilterResult in DetailActivity) and shown as status; cache is for
   successful content only.
3. Link-lifetime diagnostics added (no signed URLs in log): per key id|tid|season|ep we log
   fetch time, translator, distinct URL HOSTS and change flag [first|same|CHANGED].

### Measurement plan (per Astra, when a permitted real stream appears)
- two ajax responses on same card, same session: time, status, translator, quality, URL host,
  URL-changed flag;
- re-check first link usability at 30s / 1m / 3m / 5m by diffing against a fresh request;
- raise TTL only if links proven stable longer; lower if session-bound.

### Not yet implemented (next task T10)
- "on playback error: one fresh-link request, no retry loop" — needs PlayerActivity error hook
  + cache invalidation callback from player to RezkaApi (currently player failures don't
  invalidate the stream cache).

## UPDATE #6 — T10 implemented + anonymous-ajax matrix probe (2026-12-18)

### T10 (code)
- PlayerActivity.lastPlaybackError flag set in onPlayerError; failed-URL log now host+length only.
- RezkaApi.invalidateStreams(postId): drops streamCache + host signatures for the movie.
- DetailActivity.onResume: if flag -> invalidate + clear streams + status "нажмите «Смотреть» —
  один свежий запрос"; next play does exactly ONE fresh ajax (no loop). build95, installed on stick.

### Unofficial matrix probe (PC, stick_tests_1218/matrix_probe2.py)
- Method: confirmed app ajax format (POST /ajax/get_cdn_series/, same fields), NO card HTML needed.
- urllib (python TLS fingerprint): HTTP 405 on every POST -> WAF rejects the fingerprint at HTTP level.
- tls-client chrome_124 (proven-allowed fingerprint): home 200, ajax 200 x200 combos
  (20 catalog ids x 10 tids incl. known 672/111/238/18/59/62/63) — ALL returned success=false
  with EMPTY premium_content in an ANONYMOUS session (no cookies set by the site).
- Contrast with stick (logged-in session Mtv2026@Rezka, no premium): same ajax -> success=true,
  premium_content=1, 60s stub. => wall signal is bound to the SESSION/ACCOUNT state, not only IP:
  anonymous gets hard success=false; non-premium login gets success=true + prem=1 stub.
- Implication for TTL measurement without premium: a non-premium account cannot get prem=0 via
  ajax for premium titles; prem=0 titles would need a title that is free for the account
  (unknown set — catalog HTML is walled, so free-title discovery via cards is blocked on this IP).

## UPDATE #7 — Astra's three rulings applied (build96)

1. Ajax availability: success=true only means the call worked; prem=1 = access limit; tid sweep
   cannot grant rights. PREMIUM_REQUIRED classified only by confirmed prem / explicit limit
   message (StubCheck already does this; success=false alone marks badTids, never premium).
2. One-shot SANITIZED ajax dump added (debug builds only): structure+types, strings truncated
   at 40 chars, keys matching url|token|cookie|auth|session|key -> presence+type/length only,
   no Set-Cookie/headers. Marked for removal after verification.
3. T10 refined: after playback error the next Watch does EXACTLY ONE fresh request for the
   selected tid (freshOnlyTid flag); other translators are retried only if that fresh response
   was explicitly rejected (success=false -> badTids). badTids NOT reset on player errors.

---
## UPDATE #8 — Зеркала/агрегаторы: Alloha-поиск со стика живой, iframe-хост 404 (build99, 18.12 вечер)

### Контекст
Стённые rezka-карточки не дают kp/imdb id → playback через rezka-ajax невозможен (premium_content=1).
Гипотеза из старого приложения: каталог → список зеркал (Kinobox players API) → iframe источника
(Alloha/Kinogram/Rumba) → свои потоки без стены. Реализуем этот путь.

### Что сделано (build99 на стике, diag через `am start --es diag_title`)
- `MirrorsApi.allohaSearch()`: `GET api.alloha.tv/?token={T}&name={title}` — поиск по названию, kp/imdb не нужны.
- `DetailActivity.loadMirrors()`: цепочка fallback — если у карточки нет id, поиск по названию (латиница → реверс-транслит → повтор).
- diag-режим: дамп сырого ответа поиска + translation_iframe + вариантов iframe в `/sdcard/Android/data/com.rezkatv/files/` (adb pull → `diag_stick_files/files/`).

### Эмпирические результаты (стик, резидентный IP, 18.12 ~14:38)
1. **api.alloha.tv ЖИВ со стика** (ПК получает TLS reset — совпадает с API-RESEARCH.md: датацентровый IP режет антибот; финальные тесты только со стика).
2. Поиск по названию работает: «Интерстеллар» → kp=258687, imdb=tt0816692, 8 озвучек; «Гарри Поттер и философский камень» → 11 озвучек (список совпадает со скриншотом старого приложения: Дублированный, Гланц и Королёва, SDI Media, Кравец, Киномания, Визгунов, Дольский, Сербин, Оригинальный, Субтитры).
3. `data.translation_iframe` = `{id: {name, iframe, quality, uhd, lgbt}}` — у каждой озвучки СВОЙ iframe вида `https://beggins-as.stravers.live/?token_movie={tm}&translation={id}&token={T}`.
4. **Блокер**: `beggins-as.stravers.live` отдаёт 404 на все варианты: основной iframe, +translation, path-форма `/{token_movie}/`, с Referer (alloha.to / alloha.tv / kinohost.web.app); API не ставит cookies (Set-Cookie: none). С ПК тот же 404 на тех же URL (хост жив, дело не в IP). => Либо поле `iframe` в ответе API устарело/хост ротировался, либо плееру нужен ещё какой-то параметр/заголовок.
5. «Рокки Это Я» (2026) → `{"status":"error","error_info":"not movie"}` — тайтла нет в базе Alloha (слишком новый). Для релизов 2026 нужен другой источник.
6. Полные дампы: `CineMAX-base/cinemax/diag_stick_files/files/` (alloha_search.json, translation_iframe.json, variant_*.html, iframe_*.html).

### Вопросы к Астре
**Q1.** Знаешь ли ты актуальный embed-хост Alloha? API отдаёт `beggins-as.stravers.live`, но он 404-ит на всё (см. п.4). Есть ли альтернативные домены/токены API (api.alloha.to? DLE-модуль `/engine/ajax/controller.php?mod=alloha` на сайтах-зеркалах из API-RESEARCH.md?), или iframe-страница требует доп. параметра/заголовка (например, одноразовая подпись)?

**Q2.** Приоритет Kinobox? Теперь у «Интерстеллара» есть kp=258687 — `api.kinobox.tv/api/players?kinopoisk=258687` (Referer/Origin kinohost.web.app) должен вернуть полный список зеркал (типы Alloha/Kinogram/Rumba = скриншот 2 старого приложения). Имеет смысл сначала пробовать kinoboxPlayers и брать его iframeUrl'ы, прежде чем вкладываться в Alloha iframe?

**Q3.** Для тайтлов, которых нет в Alloha («not movie», релизы 2026): какой источник реалистичен? Kodik — только аниме (shikimori), Collaps требует kp id (а если Alloha тайтл не знает, kp взять неоткуда). Есть ли рабочая со стика связка title→kp (kinopoisk-поиск / tmdb-поиск / alloha alternative_id)?

**Q4.** Ревью структуры T11 (заведена в docs/TASKS.md): T11.1 Kinobox по kp → список зеркал; T11.2 Alloha iframe — резолв живого хоста/токена; T11.3 title→kp резолвер для новинок; T11.4 StubCheck + воспроизведение потоков каждого источника (общий с T4). Верно ли разбивать именно так, или sources следует очерединять иначе (например, сначала только Kinobox как единая точка)?


---

## UPDATE #9 — накопленные вопросы (без спешки, после само-теста build100)

> Контекст: ответ на UPDATE #8 принят и реализован (SourceStatus/SourceResult, IdResolver, checkAllohaIframe, maskUrl, цепочка резолва). Ниже — вопросы, которые скопились в ходе реализации T11.0–T11.6. Часть закроется полевой тестом на стике — тогда уберём.

### Вопросы к Астре (отложенные)
1. ~~**Kinobox players — поля для сверки**~~ — **ЗАКРЫТО полевиком 18.12:** Kinobox мёртв со стика (EOF ×2, как Filmix — TSPU/блок). Дамп полей невозможен; источник отключаем без повторов. Вопрос снят.
2. ~~**Список `type` в ответе Kinobox**~~ — **ЗАКРЫТО:** Kinobox недоступен со стика; allowlist актуален только для работающих источников (Alloha `category`, Collaps `type`: подтверждены film/cartoon; serial/anime — ещё не встречались).
3. **403 от iframe-хоста** (если появится вместо 404): HTTP_ERROR (антибот/WAF) или сигнал PREMIUM_REQUIRED? Сейчас классифицируем как HTTP_ERROR.
4. **Alloha `category`**: подтверждение маппинга {1: фильм, 2: мультфильм, 3: мультсериал, 4: сериал, 5: аниме}? Аниме — MOVIE, SERIES или UNKNOWN? (Сейчас: UNKNOWN + fallback по структуре сезонов.)
5. ~~**Новинки 2026 вне базы Alloha**~~ — **ЗАКРЫТО, ДВА НАХОДКИ:** (a) «Рокки Это Я» → `not movie` был НЕсовпадением названия: Alloha требует точный тайтл с тире — «Рокки — это я» → 6 озвучек, 2026-релизы в базе ЕСТЬ; (b) Collaps (`apicollaps.cc/list`) отдаёт новинки 2026 с полным metadata (kp/imdb/type/quality) — «Рокки — это я» exact match → datavex embed → живой HLS. TMDb-ветка (вариант B) не нужна.
6. ~~**Kinobox kp vs imdb**~~ — **ЗАКРЫТО:** источник мёртв со стика (см. Q1).

### Вопросы к пользователю (не Астре)
7. **TMDb API-ключ** (вариант B из ответа Астры): получить личный ключ и хранить в настройках приложения (не вшивать в APK)? Нужен ли отдельный backend/proxy или для нашего масштаба достаточно кэша в SharedPreferences?

### Новые находки полевого теста (для отчёта, вопросов не требует)
8. **Прорыв воспроизведения — Collaps:** `apicollaps.cc/list` (полный metadata: name/origin_name/year/kp/imdb/type/quality/poster) → точный match по name+origin_name → datavex embed (200 AVAILABLE, `datavexParse: hls + audio=5 + cc=3`) → подписанный master.m3u8. Подтверждено: «Интерстеллар» 169.1 мин / 1005 сегментов / ENDLIST / 14 аудио-рендиций. Осталось: UI-прогон на стике (T11.4).
9. **Alloha: точность запроса критична.** «Рокки Это Я» → `not movie`, но «Рокки — это я» (с тире) → 6 озвучек. Вывод: перед «not movie» ретраить с нормализованным/уточнённым тайтлом (тире, ё/е) прежде чем помечать фильм отсутствующим.
10. **Kinobox мёртв со стика** (EOF ×2) — статус как у Filmix: UNAVAILABLE без повторов.
11. **Краш «сразу вылетает» — корень найден (T12):** Go≥1.24 runtime на arm32 использует `futex_time64` (ARM syscall 422), seccomp-политика Android 9 его не разрешает → SIGSYS → SIGABRT. На стике пойма 3 tombstone (12:00 — сырой SIGSYS в runtime.startup; 12:14/13:03 — SIGSYS внутри Go sighandler → gopanic). Фикс: сборка Go-обёртки на Go 1.22 (`cinemautls_go122.aar`); текущий build100 (15:16) стартует и грузит каталог штатно. Правило на будущее: обёртку не пересобирать Go≥1.24, пока целевой Android ≤9; альтернатива — CGO или рантайм-детект.

### Решения, принятые по ответу Астры (зафиксированы в коде)
- iframe используется ровно как пришёл из API; перебор доменов/токенов/DLE-модулей — ЗАПРЕЩЁН без доков владельца.
- NOT_FOUND → источник помечен UNAVAILABLE, без повторов; переход к следующему источнику.
- Kinobox = metadata adapter (список зеркал), НЕ авто-поток; воспроизведение только после проверки доступности.
- Тип контента: явное поле API → метаданные → структура сезонов → URL (последний fallback); год тип НЕ определяет.
- Резолв ID: карточка → локальный кэш (подсказка) → Alloha-поиск → «не удалось однозначно определить фильм»; HTML-скрейпинг Кинопоиска не делаем.
- logcat: URL с token/sig/hash → `<len=N>` (maskUrl).
