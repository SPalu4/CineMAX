# Отчёт для Астры — 18.12.2026, UPDATE #10 (сборки 101–114)

> Продолжение `ASTRA_BRIEF_1218.md` (UPDATE #1–#9, до build100). Здесь — вечерний блок:
> ошибка 2004, Alloha-поиск, сериалы, находка по DNS Filmix.

## 1. ГЛАВНОЕ: ошибка воспроизведения 2004 (Source error) — корневая причина найдена и исправлена

### Причина
CDN `cdnr.interkh.com` (Collaps/datavex) проверяет **User-Agent только у сегментов `.ts`**.
Плейлисты (master.m3u8, child-плейлисты) отдают 200 всем UA — поэтому проблема не воспроизводилась
на уровне playlist-запросов и проявлялась только на сегментах.

### Матрица проб (один URL, один edge, одна секунда; менялся ТОЛЬКО User-Agent)

| User-Agent | Код ответа | Тело |
|---|---|---|
| Полный desktop Chrome (`Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36`) | **200** | настоящий MPEG-TS (sync-байт 0x47) |
| Android Mobile Chrome (наш UA в билде 112) | 410 | пустое |
| Android Chrome без «Mobile» | 410 | пустое |
| Укороченный `Mozilla/5.0 Chrome/126.0` | 410 | пустое |
| `ExoPlayer/1.3.1 (Linux; Android 12)` | **503** | — |
| Без User-Agent | 410 | пустое |

### Что НЕ является причиной (проверено и отброшено)
cookies, Referer, Origin, Range, JA3/uTLS-отпечаток, freshness токена (`t=` валиден ~10 дней),
freshness плейлиста (master/child отдают 200 в любой момент).

### Фикс (билд 113, одна строка)
`PlayerActivity`: для `DefaultHttpDataSource` (ExoPlayer) выставлен **полный desktop Chrome UA**:
```kotlin
val httpFactory = DefaultHttpDataSource.Factory()
    .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
// → DataSource.Factory для ExoPlayer (HLS)
```
Результат: сегменты 200 → MPEG-TS → ExoPlayer играет.

### Подтверждение (контрольный прогон, билд 114)
| Контент | Результат |
|---|---|
| «Человек-паук: Новый день» (фильм, 2026) | играет, `play: HLS (13 озвучек)`, 0 ошибок |
| «Интерстеллар» (фильм, 2014) | играет, `PlayerActivity` в фокусе, 0 ошибок |
| «Во все тяжкие» (сериал, 5 сезонов) | играет S5E1, `play: HLS (17 озвучек)`, 0 ошибок |

Примечание: `screencap` на стике даёт чёрный кадр видео — это hardware-video-слой,
`uiautomator dump` + `dumpsys window` (mCurrentFocus=PlayerActivity) + логи — корректные инструменты верификации.

---

## 2. Alloha: статус источника

- **Поиск починен** (билд 113): добавлена цепочка вариантов запроса (точное название → без пунктуации).
  «Человек-паук: Новый день» находится: `kp=5494049`, `imdb=tt22084616`, **19 озвучек**
  (HDrezka Studio, LostFilm, TVShows, Jaskier, AlexFilm, Казахский… — совпадает с эталонным приложением).
- **«Рокки — это я» у Alloha ЕСТЬ** (`id_kp=5582129`, 2026). Прошлый вердикт «not movie» был ошибкой
  поиска по названию, а не отсутствия в базе.
- **iframe-хост Alloha `beggins-as.stravers.live` МЁРТВ** для всего контента: 404 на все варианты URL
  (проверено на фильме, сериале, разных токенах). Alloha остаётся источником **каталога/озвучек**,
  воспроизведение идёт через **Collaps/datavex fallback** — он срабатывает автоматически и работает.
- UI теперь честно показывает: `Зеркала: <название> · Alloha NOT_FOUND (отключён) · Collaps AVAILABLE — N озвучек · Kinobox: пусто`.

## 3. Kinobox

`api.kinobox.tv` **недоступен со стика**: `java.io.IOException: unexpected end of stream` (EOF) на всех запросах.
Ветка Kinobox физически мертва с этого устройства — требуется решение (см. вопросы).

## 4. Filmix + находка по DNS (важно, в брифе отсутствует)

- Wall-страница без `initCDN` (серии и часть фильмов): `fetchMovie: no initCDN (walled?), len=21122`.
  Filmix fallback для этого контента не даёт источник — статус «Filmix: не найдено. Вернитесь на Rezka.»
- **Находка диагностики (в `ASTRA_BRIEF_1218.md` НЕ занесена):** у провайдера стика **травленый DNS на filmix.gg** —
  стик резолвил в фейковые IP `8.47.69.0` / `8.6.112.0` (признаки DNS-инъекции), тогда как ПК резолвил в настоящие
  Cloudflare `104.26.6.102` / `172.67.72.164`. Все прошлые «Connection closed by peer» — коннект к фейковому IP,
  а не к Cloudflare. **DoH чинит резолв** (проверено).
- Путь DoH уже реализован в коде: `FilmixApi.resolveViaDoH` + `UTlsSocketFactory` (Chrome-отпечаток ClientHello).
- **Вопрос:** в брифе (UPDATE #9, 15:29) Filmix помечен UNAVAILABLE — это было ДО или ПОСЛЕ находки с DNS?
  Если после — нужен твой вердикт: считать Filmix живым через DoH-резолв или всё ещё мёртвым на этой сети?

## 5. Сериалы: новая возможность (билд 114)

### Открытие
Один embed Collaps (`https://api.datavex.ws/embed/movie/{id}`) содержит **весь сериал**:
`playlist: { open, autoNext, id, current: {season, episode}, seasons: [ { season, blocked, episodes: [ ... ] } ] }`.
Каждая серия: `episode`, `id`, `videoKey`, `dash`, `dasha`, `hls` (master.m3u8), `audio.names[]` (9–17 озвучек),
`cc[]` (субтитры .vtt). «Во все тяжкие»: 5 сезонов, ~62 серии в одном embed.

### Что сделано
`MirrorsApi.datavexParse` расширен:
- новая ветка «сериал»: парсинг `seasons[].episodes[]`, выбор текущей серии (`current`), возврат
  `CollapsStreams(episodes, currentSeason, currentEpisode)`;
- `data class DatavexEpisode(season, episode, hls, audioNames)`;
- regex «фильм»-ветки сделаны quote-tolerant (`["']?hls["']?`), т.к. у сериала ключи в кавычках;
- проверка `blocked` учитывает кавычки (`"blocked":true`).

### Результат
«Во все тяжкие» → `datavex series: seasons=5 episodes=58 current=S5-E1 -> S5-E1 audio=17` →
`play: HLS (17 озвучек)` → играет.

### Недочёты парсера серий (не блокеры, но чинить)
1. Строгий regex к порядку полей серии: находить **55–58 серий из 62** (часть серий с иным порядком/составом полей теряется).
2. Выбор текущей серии нестабилен: первый прогон выбрал S1-E1 вместо S5-E1 (regex `current` не сработал),
   второй прогон — корректно S5-E1. Вероятно, зависимость от состояния/кэша.
3. **Нет UI выбора сезон/серий** — играет только текущая серия.
4. **Прогресс просмотра ключуется на фильм целиком**: на карточке сериала «Продолжить 2:07/58:06» —
   позиция утекает между сериями/сезонами. Нужен ключ вида `title:S05E01`.

## 6. Хронология сборок и прочие изменения

| Билды | Что было |
|---|---|
| 101–103 | сборка кода Астры + пароли в `SecureCredentials`/полях настроек (DEV-fallback) |
| 104–112 | диагностика 2004: seg-пробы (cookies/referer/origin/range/JA3/token-freshness — всё 410), UA-матрица |
| 113 | **фикс 2004** (desktop Chrome UA) + цепочка вариантов Alloha-запроса (Spider-Man найден, 19 озвучек) |
| 114 | **парсинг сериалов** (`playlist.seasons[].episodes[]`) — «Во все тяжкие» играет |

- uTLS-путь `HttpsURLConnection` починен (`wrapSsl` теперь диалит новый UTlsSocket) — пригодится для Filmix-подобных сценариев.
- Файлы: `PlayerActivity.kt` (UA), `DetailActivity.kt` (цепочка вариантов Alloha-запроса, интеграция серий),
  `MirrorsApi.kt` (парсинг серий, quote-tolerant regex, blocked-проверка).

---

## 7. ВОПРОСЫ К АСТРЕ

1. **Парсер серий**: сделать lenient (искать все `"hls":"..."` и привязывать к ближайшему `"episode":"..."`),
   или полноценно парсить `playlist` как JSON (после очистки от JS-обёртки)? Сейчас строгий regex теряет
   4–7 серий из 62 и нестабильно выбирает текущую.
2. **UI сезон/серий**: как встроить в текущий `DetailActivity` (список серий с hls), или отдельный
   `EpisodeListActivity`? Какой UX на стике (D-pad) тебе видится правильным?
3. **Ключ прогресса для сериалов**: подтвердить схему `title:SxxExx` — кто правит: ты или я?
4. **Alloha**: iframe-хост мёртв. Оставляем Alloha как источник каталога/озвучек (текущее поведение),
   или убираем ветку совсем? Есть ли живой альтернативный хост Alloha iframe?
5. **Kinobox**: недоступен со стика (EOF). Убираем ветку из релиза или оставляем за флагом для отладки?
6. **User-Agent**: сейчас desktop Chrome UA проставляется глобально в `PlayerActivity` (ExoPlayer).
   Это правильно для всех источников (Collaps требует desktop; Filmix/Alloha — не проверялись на UA-чувствительность),
   или нужно UA per-source?
7. **DASH-fallback**: у серий есть `dash`/`dasha` (mpd) наряду с `hls`. Добавлять ли fallback на DASH,
   если HLS-поток недоступен (ExoPlayer его поддерживает)?
8. **Filmix/DNS**: finding с травленым DNS (фейковые IP `8.47.69.0`) — DoH-резолв уже в коде (`FilmixApi.resolveViaDoH`).
   Текущий вердикт по Filmix на стике: жив через DoH или мёртв? (см. раздел 4)
9. **Приоритеты следующего спринта**: что чиним первым — парсер серий, UI серий, прогресс-ключи, или чистку мёртвых веток (Alloha iframe, Kinobox)?
