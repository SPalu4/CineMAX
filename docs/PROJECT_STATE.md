# PROJECT_STATE — актуальное состояние проекта

> Единственный источник правды. Обновляется в конце каждой сессии/подзадачи.
> Обновлён: 2026-12-18 (вечер/ночь, UPDATE #10 + ревью Астры + T13.1). РЕШЕНИЕ: базой работы принят хэндофф Астры.

## ТЕКУЩАЯ БАЗА (решение 2026-12-18)
**CineMAX-base** — рабочая копия проекта от точки передачи Астры:
- Репозиторий: `CineMAX-base/cinemax/.git` (создан dulwich-ом, см. «Инфраструктура»)
- Коммит `505fb642` — Baseline: Astra handover (`CineMAX-source-updated.zip`, 17.12 23:49; клон github.com/SPalu4/CineMAX + правки Астры)
- Коммит `5975819d` — Night fixes 17.12 (FilmixApi, MainActivity, SecureCredentials, Ui; local.properties в .gitignore)
- Исходники: `CineMAX-base/cinemax/app/src/main/java/com/rezkatv/` (10 файлов: MainActivity, DetailActivity, PlayerActivity, RezkaApi, FilmixApi, MirrorsApi, Ui, Models, CineMaxApplication, SecureCredentials)
- Откат к чистому хэндоффу: `git checkout 505fb642 -- .` (или распаковать `_astra_handover/`)

## Архив: RezkaTV (ветка 18.12)
`RezkaTV/` — НЕ трогаем как рабочую базу, но источник проверенного функционала и диагностики 18.12:
- Работало на стике: логин Rezka-аккаунт, каталог 36/36 + аниме 18/18, постеры (Glide в фоне), детальные карточки, определение источника
- Диагностика стены HDrezka, tid-кэш, ajax-проба, анти-заглушка — план в TASKS.md, код-заготовки в `RezkaTV/PROGRESS-2026-12-18.md`
- Егодоки: `PROGRESS-2026-12-18.md`, `SESSION-NOTES.md`, `API-RESEARCH.md`

## Что есть в базисе Астры (реко 18.12)
- Rezka-логин/авторизация: RezkaApi (31 упом.), SecureCredentials подключён в FilmixApi/MainActivity/RezkaApi
- Rezka ajax-стримы: get_cdn_series/get_stream в RezkaApi
- translator/tid-логика: RezkaApi (23), DetailActivity (18), FilmixApi (22) — проверить, есть ли уже кэширование
- Filmix auth (user_auth, sphinx_search, player-data), зеркала (SITE_MIRRORS), троттлинг/куки (54/34 упом.)
- SecureCredentials.kt — шифрованное хранилище учёток (Android Keystore AES/GCM)
- ⚠️ BUILD_STATUS_RU.md от Астры: сборка в её среде НЕ проверена (TLS Maven Central, нет SDK) — первая задача: собрать здесь

## Сборка (эта машина)
- JDK 17: `tools/jdk-17.0.13+11` ✓ | Android SDK: `tools/sdk` ✓
- `CineMAX-base/cinemax/local.properties` уже указывает `sdk.dir=I:/AI_Projects/TV_Stick/tools/sdk`
- Сборка: `gradlew.bat :app:assembleDebug` (JAVA_HOME → tools/jdk-17.0.13+11, если понадобится)
- Стенд: TV-стик (root), adb ✓ (daemon работает, стик не подключён сейчас); `adb install -r`, logcat, `adb exec-out screencap`

## Зонд CF/отпечатков 18.12 (вечер) — ГЛАВНЫЕ ВЫВОДЫ
Проба: `CineMAX-base/cinemax/experiments/utls_probe/probe.py` (python/OpenSSL vs tls-client uTLS chrome_124/120), сетап зеркал: `mirror_sweep_20261218.json`
- **Anubis-челлендж (PoW sha256) решается** и со стика-логики приложения, и из зонда — с датацентроваго IP ПК тоже. Отпечаток TLS на него не влияет.
- **TLS-отпечаток НЕ является блокирующим фактором**: python, chrome_124, chrome_120 получают идентично (anubis → login success → ajax). **ВЕРДИКТ T5: gomobile/uTLS-интеграция НЕ нужна** (по собственному правилу 18.12: «если и с uTLS заглушка → дело не в отпечатке»).
- **Логин работает**: `{"success":true}` на hdrezka.me, rezka.ag, rezka.fi, hdrezka-home.tv (пароль Mtv2026@Rezka подтверждён). hdrezka.tv → 403 (с этого IP), hdrezka.ag → 404 (мертво).
- **ajax get_cdn_series с валидным tid отдаёт ЗАГЛУШКУ**: «Рокки Это Я» (91318/tid672) → success=true, premium_content=1, все качества (360p–4K) ведут на ОДИН и тот же 60-секундный HLS-плейлист (11 сегментов × 6с, voidcrystal.org). HEAD врёт (7.9 МБ), реальный ответ 644 байта.
- **Карточки под стеной** (21К, без initCDN) → новые tid не получить; старый tid «Сияния» (18) → «Время сессии истекло» — tid протухает, валиден только свежий из HTML карточки.
- **Оставшиеся гипотезы**: (а) бесплатный аккаунт = заглушки; (б) репутация IP (датацентр = заглушка/стена, резидентный = может быть всё живо). **Решающий тест — стик с домашним IP без VPN**: если карточки грузятся и стримы полной длины — приложение работает в целевом сценарии как есть.

## Главное из диагностики 18.12 (в силе для новой базой)
- HDrezka — временная стена по IP: блокирует HTML карточек/поиска (заглушка «HDrezka Premium» ~21 КБ); категории и ajax-стрим API живы
- tid (translator_id) берётся только из HTML карточки; tid=0/1 → «Время сессии истекло»; валидный tid → стримы есть
- DetailActivity при пустых embeddedStreams падает в Filmix fallback过早 → «Поток не найден»
- ⚠️ КРИТИЧНО: ajax-стримы могут быть ЗАГЛУШКАМИ ~1 мин (премиум-призыв). Любой стрим считать рабочим только после проверки длительности (moov/atmoms из 2–3 МБ, ffprobe или Content-Length+bitrate). <5 мин = заглушка → не открывать как фильм, показать «стена/заглушка»
- Known tid: «Рокки Это Я» (91318) → 672/111/238; «Сияние» (29496) → 18

## T4 Анти-заглушка — РЕАЛИЗОВАНО 18.12 (в базе, ждёт стика)
- Новый файл `app/.../com/rezkatv/StubCheck.kt` (коммит 58716773, BUILD OK, APK 8.28 МБ от 18.12 09:35).
- HLS: сумма #EXTINF из плейлиста; MP4: mvhd (v0/v1) из первых 256 КБ + при необходимости хвост 512 КБ по Content-Length (moov в конце). Порог: <5 мин = заглушка → НЕ открывается.
- Длительность определить не удалось → поток помечается UNVERIFIED и пропускается (чтобы не блокировать всё ложными срабатываниями). Все качества = один URL → один probe-запрос.
- Интеграция: DetailActivity, ветка Rezka, перед PlayerActivity. UI: «⚠️ Стена/заглушка…» / «(заглушек отсеяно: N)». Лог-тег `StubCheck` (STUB BLOCKED / UNVERIFIED) — по нему T6 проверяет работу фильтра на стике.
- Парсеры верифицированы офлайн: пойманный плейлист 60.1s → STUB; mvhd v0/v1 7680s/60s → ok.
- Filmix/Зеркала пока НЕ фильтруются (у Filmix заглушки не подтверждены) — кандидат на T3.
- ⚠️ Правила T6: «плеер запустился» ≠ успех; минутка воспроизводится успешно. Единственный критерий — реальная длительность фильма. Тесты гонять ТОЛЬКО с этим APK (со Старым APK минутка «сыграется» и замаскирует проблему).

## T2/T3 — АУДИТ И ПОРТИРОВАНИЕ 18.12 (коммит da6e0628)
- **Аудит (T2)**: база Астры ⊇ RezkaTV по всему критичному: SecureCredentials + UI настроек учёток (предзаполнены), Chrome JA3-спеки в FilmixApi (USE_PROXY=false — прямо, без ПК-прокси), Glide-фиксы постеров (bind на UI-thread, ре-bind по tag), сетка 4×N, скругления PosterCard. PlayerActivity/MirrorsApi идентичны. Ничего из RezkaTV не утеряно.
- **tid-кэш (T3)**: RezkaApi — JSON в SharedPreferences `rezka_mirror/tid_cache`; пишется с не-стённой карточки (`cacheTids`), стённая карточка восстанавливает translators из кэша (`«walled: translators восстановлены из tid-кэша»`). tid протухает — это нормально, провал пробы → Filmix.
- **ajax-проба (T3)**: DetailActivity — если embeddedStreams пусты: проба get_cdn_* по всем известным tid (карточка → default → кэш), каждый результат через StubCheck.filter; нашлось непустое → «Качества: … (rezka-ajax)» и «Смотреть» играет через rezka; всё заглушки/пусто → авто-fallback на Filmix (как раньше).
- **isSeries**: учитывает /series/, /animation/, /cartoons/ в URL (для стённых карточек без initCDN).
- Лог-теги для T6: `RezkaTV` («tid cached», «ajax probe OK», «translators восстановлены из tid-кэша», «walled page: id from URL») + `StubCheck`.
- APK: `CineMAX-base/cinemax/app/build/outputs/apk/debug/app-debug.apk` (сборка 18.12, build57_t3.log).

## T6 — ПЕРВЫЕ РЕЗУЛЬТАТЫ НА СТИКЕ 18.12 (~09:45, IP резидентный, без VPN)
Стик 192.168.50.217 (ADB). Артефакты: `stick_tests_1218/` (скрины, логи, seed tid-кэша).
- **СТЕНА ПОДТВЕРЖДЕНА НА РЕЗИДЕНТНОМ IP**: карточка 91318 с стика → premium-wall 21122 байт (как с датацентра ПК). Вывод: стена не «временная по IP ПК», а постоянная.
- **T3 работает**: «tid cache loaded: 2 записей» → «walled: translators восстановлены из tid-кэша: [672, 111, 238]» → ajax-проба по всем трём tid.
- **T4 работает НА СТИКЕ**: ajax каждый раз success=true prem=1, 5 качеств = 1 URL (voidcrystal.org); StubCheck: «probe mp4: 60s» → «STUB BLOCKED» ×15 → 0 оставлено → Filmix fallback. Минутка НЕ открылась как фильм — главная цель T4 выполнена. (URL оказался mp4, не m3u8 — mvhd-парсер сработал.)
- **Гипотеза (а) усилена**: заглушки на резидентном IP = заглушки для БЕСПЛАТНОГО аккаунта независимо от репутации IP. Гипотеза (b) (датацентр) — фактически отброшена.
- **Блокёр №1 — Filmix CF TLS**: filmix.gg с стика → `SSLHandshakeException: Connection closed by peer` (даже с Chrome-спеками в OkHttp). Каталог на главной (Filmix-only) не грузится — висит спиннер. Это последний блокер реального просмотра на стике.
- Баг найден и починен: дефолтный ProgressBar растягивался на весь экран (MainActivity/DetailActivity) → компактные 56dp по центру (коммит f72d6ab2).
- DetailActivity exported=true для adb-деплинков (коммит b919013f).
- UI стика: карточка «Рокки Это Я» рендерится корректно (заголовок из транслита, чипы озвучек из кэша, кнопка «Смотреть», статус «Filmix: поиск…» после фолбэка).

## Ответ Астры по ASTRA_BRIEF (18.12 день) → T7 «Advice» — РЕАЛИЗОВАНО
Бриф: `ASTRA_BRIEF_1218.md` в репо (выложен на github.com/SPalu4/CineMAX, main, коммит 8c11997d — ВПЕРВЫЕ выложено на GH по просьбе пользователя).
- **A. Rezka-фолбэк главной** (MainActivity.loadSingle): Filmix → при ошибке/пусто ОДНА попытка RezkaApi.fetchCategory (пути проверены: /action/, /drama/, /fantasy/, /comedy/, /series/, /animation/ — по ~36 карточек). Источник НЕ маскируется: чип «· Rezka» + подпись «Filmix недоступен (класс)». **Проверено на стике**: Filmix умер после 10 попыток → Rezka 18 items + постеры (log7_fallback.txt, screen7).
- **B. T4.1 классификация** (StubCheck.StreamStatus: VALID_STREAM / PREMIUM_REQUIRED / SHORT_CLIP / EMPTY_STREAM / NETWORK_ERROR / UNVERIFIED). Сигналы: premium_content из ajax (RezkaApi.lastAjaxPremium) + длительность + «все качества = один URL». UI-тексты разделены.
- **C. Filmix 403**: отдельный warn-лог «CF edge rejected at HTTP level (TLS handshake OK, не ClientHello)» — 403 ≠ TLS-блока.
- Ответ Астры по h1-над-ECH: схема разумна как ДИАГНОСТИКА, но не гарантированное решение; 403 фиксировать как HTTP-отказ (сделано в C).

### ⚠️ Новый баг (найден 18.12 на стике, log7_fallback.txt)
**NPE «Attempt to read from null array» после успешного ECH dial** (filmix.gg и filmix.my): handshake OK (TLS 1.3, alpn=h2), затем OkHttp падает при чтении ответа. 10/10 попыток. Кандидат: мост чтения Go-conn / h2-кадры поверх UTlsSocket. НЕ блок для Plan B (фолбэк срабатывает после 10 попыток ≈ 2.5 мин — ДОЛГО, кандидат на сокращение: кэш «filmix dead» на сессию). Следующая задача T8.

## Сетевое окружение и тестирование (ВАЖНО, решение 18.12)
- **ЦЕЛЕВОЙ СЦЕНАРИЙ: приложение работает полностью автономно на стике — без участия компьютера, без локального VPN/прокси на ПК.** `proxy_cinemax.py` и подобные — только dev-инструменты, НЕ runtime-зависимость.
- На ПК **включён VPN** (датацентр-IP: alloha/kinobox/Cloudflare могут резать; результаты тестов с ПК — только диагностика, возможны ложные «блокировки»)
- На стике VPN **нет** (домашний/резидентный IP) — финальная приёмка ЛЮБОЙ функции: только со стика напрямую
- В каждом тесте фиксировать путь трафика (стик напрямую / ПК с VPN / через прокси): диагноз 18.12 «общий IP ПК+стик» означает, что трафик тогда шёл через ПК/прокси или VPN был выключен — эти наблюдения могут быть не representative для целевого сценария

## Учётки (ВСЕГДА авторизованы, гостевой профиль недопустим)
- **Filmix**: логин `palu4` / пароль `Mtv2026Rezka`
- **Rezka**: логин `palu4@mail.ru` / пароль `Mtv2026@Rezka` (ИСПРАВЛЕНО 18.12: в коде был неверный `Mtv2026Rezka` — исправлен в CineMAX-base (коммит 3) и RezkaTV/Models.kt)
- В CineMAX-base зашиты в `SecureCredentials.kt` (DEV_FILMIX_*/DEV_REZKA_* — fallback, если Keystore-prefs пусты); `login()/password()` сперва читает шифрованное хранилище
- В `MainActivity.kt` есть UI ввода учёток (EditText → `SecureCredentials.save`) — можно переопределить на устройстве
- В RezkaTV (архив): те же аккаунты — `FilmixApi.kt` (LOGIN/PASS), `Models.kt` (Credentials для Rezka)
- **ПРАВИЛО**: любой тест начинаем с подтверждения авторизации (logcat: Filmix `AUTHORIZED` / Rezka `success=true`). Гостевой профиль = урезанные стримы/качества/заглушки — результаты тестов невалидны
- ⚠️ Пароли открытым текстом в SecureCredentials.kt, RezkaTV-исходниках и `CineMAX_Status_for_Astra.md` — файлы не выкладывать наружу
- ⚠️ GitHub PAT (репо SPalu4/CineMAX) лежит в `gh_auth_line.txt` — не выкладывать наружу
- ❓ Нюанс: 18.12 логин Rezka в RezkaTV прошёл (success=true), хотя пароль в Models.kt был неверный — вероятно, сессия шла по cookies (rezka_login_cookies.pkl). На стике ПРОВЕРИТЬ, что логин с паролем `Mtv2026@Rezka` реально авторизует (logcat success=true, не guest)

## Самотест UPDATE #7 на стике (18.12 ~14:20, build98) — ВСЁ ПОДТВЕРЖДЕНО

**Важно:** build96 никогда не собирался (лог обрывался после запуска демона). Реальная база — `CineMAX-base\cinemax`. Собран build97 (UPDATE #7) и build98 (правки самотеста), установлены на стик.

### Результаты тестов
1. **Каталог**: Rezka-фолбэк живой — «Все фильмы 18 · Rezka», постеры ×18, ~5 сек. Filmix мёртв от стика (T8: ECH dial OK TLS1.3 h2, но чтение → EOF; STATUS 0).
2. **tid-кэш**: на стике `{"91318":[672,111,238],"29496":[18]}` — 91318 = «Рокки Это Я» (третья карточка каталога). Стённая карточка → translators восстановлены из кэша → проба пошла.
3. **AJAX SANITIZED DUMP пойман** (для Астры): `{"success":true,"message":"","premium_content":1,"url":str:len=7417,"quality":"480p","subtitle":false,"subtitle_lns":false,"subtitle_def":false,"thumbnails":"/ajax/get_cdn_tiles/0/.../…len=53"}`. Вывод: rights-информация только в `premium_content`; отдельного available/locked-поля нет; url=7417 симв. (реальный stream-field, 5 качеств, все на один хост voidcrystal.org).
4. **StubCheck**: mp4-проба 60s → PREMIUM_REQUIRED, 5/5 заглушек отсеяно, 0 оставлено — на всех 3 tid. Заглушки в streamCache НЕ кладутся → каждый «Смотреть» = свежий ajax (подтверждено: 3 новых запроса).
5. **Хост-сигнатуры**: между двумя пробами одного тайтла `[same]` (voidcrystal.org) — данные для замера TTL.
6. **Найдено и исправлено (build98)**:
   - PREMIUM_REQUIRED больше не уводит автофолбэком на Filmix (статус не маскируется, чипсы озвучек не пропадают) — по решению Астры «хранить классификацию отдельно и показывать статус»;
   - при tids=[] (wall без tid-кэша) честный вердикт «tid'ы неизвестны», а не «заглушка/стена»;
   - постер в DetailActivity берётся из extra карточки каталога (wall-страница не даёт og:image) — MainActivity передаёт f_title/f_poster всегда;
   - «Смотреть» при пустых потоках: свежий ajax по known tids → статус «⚠️ Премиум-контент... Требуется подписка или Filmix.»

### Открытые задачи
- T8: Filmix EOF после успешного ECH dial (читание ответа падает) — каталог живёт на Rezka, playback через Filmix невозможен;
- T10-цикл ошибки плеера не проверен живьём (нужен реальный поток; код-путь freshOnlyTid существует и логически верен);
- tid-кэш покрывает 2 тайтла — остальные требуют «живой» карточки.

## Ключевые решения
- База — хэндофф Астры (решение пользователя 18.12); RezkaTV — архив/донор
- UI программный (view в Ui.kt, res/ нет); фокус карточки трансформацией scale 1.055, НЕ bringToFront()
- OkHttp с явными cipherSuites; троттлинг постеров Semaphore(3); retry с прогревом куок (обход CF TLS-fingerprinting, Android 9/Conscrypt)
- Порядок воспроизведения: Rezka-ajax → Filmix fallback → зеркала
- Учётки — через SecureCredentials (Keystore), не открытым текстом

## Инфраструктура
- **MinGit установлен**: `tools/mingit` — настоящий git работает (init/commit/push). dulwich-репо открывается без проблем. Раньше здесь был dulwich — устарело.
- GitHub: push с ПК работает (через VPN, GCM-браузь). Ветки master+main = `668ac29` (UPDATE #10). Дальнейшие коммиты — по решению пользователя (Астра недоступна — копим локально).
- Сборка: `set JAVA_HOME=I:\AI_Projects\TV_Stick\tools\jdk-17.0.13+11` + `gradlew.bat assembleDebug` (без -q если нужен лог ошибок; pipe к more скрывает exit code!).
- Стенд: стик `192.168.50.217:5555` (adb по сети). `screencap` НЕ снимает hardware-video-слой — воспроизведение проверять по logcat (`play: HLS...`, отсутствие player error), не по скриншотам.
- Учётки: DEV-fallback переехал в `local.properties` (git-ignored) → BuildConfig debug-only; release — пустые строки.
- Корень проекта завален debug-артефактами — расчистка отложена (не ломать пути в доках/скриптах)
- `_astra_handover/` — распакованный чистый архив Астры (эталон для сверки)
- В `CineMAX_Status_for_Astra.md` открытым текстом логин/пароль Filmix — не выкладывать наружу

## Найденные API (детали в RezkaTV/API-RESEARCH.md)
- Alloha (токен 96b62ea8e72e7452b652e461ab8b89): api.alloha.tv/?token=...&kp=... → iframe → fileList (все озвучки) → POST /movie/{id} → HLS/DASH + субтитры
- Kinobox players: api.kinobox.tv/api/players?kinopoisk=...&ts=... (Referer/Origin kinohost.web.app)
- Collaps, Kodik (аниме) — токены в API-RESEARCH.md

## UPDATE #10 — 18.12 (вечер/ночь): фикс воспроизведения + сериалы + ревью Астры

### Корневая причина ошибки плеера 2004 — НАЙДЕНА И ИСПРАВЛЕНА
- CDN Collaps (cdnr.interkh.com) режет `.ts`-сегменты по User-Agent: Android/ExoPlayer/короткий UA → 410/503; полный desktop Chrome UA → 200. Манифест (master.m3u8) открывается при любом UA — поэтому ошибка появлялась только на сегментах. Матрица 6 UA — в `ASTRA_REPORT_18-12-2026.md`.
- Фикс: desktop Chrome UA в `DefaultHttpDataSource` PlayerActivity (билды 102-114). **Вердикт Астры §6**: перенести UA в адаптер Collaps (T13.4) — глобальная имитация браузера не общий способ доступа.
- Полевые тесты на стике: «Человек-паук: Новый день» (13 озвучек), «Интерстеллар» (HLS), «Во все тяжкие» S5E1 (17 озвучек) — играют, ноль ошибок.

### Сериалы (T12f → T13)
- Один datavex-embed содержит ВЕСЬ сериал: `playlist.seasons[].episodes[]` — hls/dash/dasha/audio/cc на серию; 5 сезонов × ~12 серий.
- Парсер `MirrorsApi.datavexParse`: строгие regex к порядку полей → 55-58 серий из 62; выбор `current` нестабилен. **Астра §1: структурный JSON-парсер** (T13.2), текущие regex — временные.
- «Во все тяжкие»: первый прогон выбрал S1-E1 вместо текущей S5-E1, второй — корректно (проявление нестабильности парсера).

### Ревью Астры UPDATE#10 (на коммите 668ac29) — ВЕРДИКТ НА СПРИНТ
1. **Прогресс по эпизодам** (T13.1) → 2. **структурный парсер** (T13.2) → 3. **D-pad UI сезонов/серий** (T13.3) → 4. **DASH + сетевые регрессии** (T13.4).
- §1: парсер — JSON/структурно; current = подсказка, не выбор; порядок: явно выбранная → последняя открытая → валидный current → первая доступная; серия без hls не исчезает из списка и не подменяется молча; критерий: фикстура 62 эпизода + тесты (переставленные поля, нет hls, blocked, невалидный current).
- §2: UI — панель в DetailActivity (кнопка «Сезоны и серии»), слева сезоны, справа серии, D-pad влево/вправо, запуск только по OK, восстановление фокуса после плеера.
- §3: ключ `v2:series:{источник}:{id}:s:{s}:e:{e}`; качество/озвучка НЕ в ключе; старые позиции не мигрировать; clearPosition — проверить _dur (ИСПРАВЛЕНО).
- §4: Alloha — поиск оставить (метаданные), iframe мёртв — выключить; «19 озвучек» = найденные метаданные, не воспроизводимые — не помечать в UI как игровые без подтверждения.
- §5: Kinobox — выключить в релизном маршруте, адаптер оставить за debug-флагом с коротким тайм-аутом.
- §6: UA — per-source политика (см. выше).
- §7: DASH — хранить в модели эпизода отдельно от HLS; dash≠dasha без подтверждения; media3-exoplayer-dash УЖЕ в зависимостях ✓; fallback один раз при проблеме формата, не при явном отказе/PREMIUM_REQUIRED.
- §8: Filmix — UNAVAILABLE_ON_STICK (не «мёртв»); убрать из релизной цепочки; вернуть после сквозной проверки (HTTP → каталог → первые сегменты).
- §10: **учётки ротировать** — старые пароли в публичной истории git (коммит `8c11997`); удаление из ветки историю не стирает.

### T13.2 — структурный парсер (готов, 18.12 18:42)
- `PlaylistParser.kt`: regex `seasons\s*:\s*\[` (в JS-плеере есть `l.seasons.forEach` и 5× `playlist` — indexOf без уточнения берёт не тот регион) → string-aware извлечение массива → JSON; JS-литерал → адресное кавычивание ключей после `{[,` (значения/URL не затрагиваются).
- Фикстура `app/src/test/resources/fixture_bb_real.html` (реальный embed, 136 КБ): **63 серии**, сезоны 1,3,4,5,2 вразнобой, поля эпизода: audio, cc, dash, dasha, download, duration, episode, hls, id, preview, sections, title, videoKey.
- Тесты (10/10): полный список 62/63 + пары сезон/серия; переставленные поля; отсутствующий hls (серия остаётся, DASH сохранён); blocked-сезон (флаг, не удаление); top-level blocked → null; current на несуществующую серию (как есть, без краша); JS-литерал; скобки в строках (балансировка).
- `DatavexEpisode` + dash/dasha/duration/blocked (§7: dash≠dasha — храним раздельно). `MirrorsApi.datavexParse` делегирует PlaylistParser (movie-ветка без изменений).
- Полевой регресс на стике: `datavex series: episodes=63 noHls=0 blocked=0 current=S5-E1 -> S5-E1 audio=8` — структура верна; старый regex также врал про озвучки (матчил чужой эпизод из-за порядка полей).

### T13.1 — прогресс по сериям (код готов, тест в процессе)
- Ключи: `v2:series:{rezka|filmix|collaps}:{id}:s:{s}:e:{e}`; указатель последней открытой: `v2:series:{source}:{id}:last` = `s:e`.
- `startCollapsPlayer`: последняя открытая → current → первая с hls; нет серии с hls → лог + статус «нет воспроизводимой серии» (не молчаливая подмена).
- Filmix-путь: серия из `fSeries[fEpisodeIndex]`; Rezka-путь: из `currentEpisode`; «Продолжить» — только по указателю текущего источника; старый `m:{id}` для сериалов осиротел (не читается).
- В `CollapsStreams` добавлены `playedSeason/playedEpisode` + хелпер `episode()`.
- **Тест на стике ПРОЙДЕН 18.12 18:31 (полный критерий Астры)**: (1) S1E1 по указателю возобновилась с посева 2:05, Position 2:39 сохранён под `v2:series:collaps:646:s:1:e:1` + `_dur`; (2) смена указателя на 5:1 → S5E1 стартовала с 0, своя позиция (9с) и своя длительность (2578633 vs 3486554), позиция S1E1 не тронута; (3) старый `m:646` не мигрирован; (4) пер-сорс изоляция: label «СМОТРЕТЬ» при пустом указателе текущего источника; (5) ноль ошибок плеера. Нюанс теста: `am start --es f_title` требует кавычек для названия с пробелами (иначе title = первое слово).

### Прочее
- Alloha-поиск: цепочка вариантов запроса (точное → без пунктуации); «Человек-паук: Новый день» найден, 19 озвучек (метаданные).
- `api.kinobox.tv` недоступен со стика (EOF) — ветка Kinobox физически мертва от стика.
- VPN на ПК перезагружен — сеть/DNS/TLS/GitHub восстановлены штатно.

## Правила работы (соглашение чатов)
1. PROJECT_STATE.md + TASKS.md — единственный источник правды; чаты одноразовые
2. Чат берёт РОВНО ОДНУ задачу из TASKS.md; брифы готовые — в `chats/T*.md`
3. Конец сессии: отметить [x] в TASKS.md, обновить этот файл, сделать коммит в CineMAX-base/cinemax
4. Итоги сессий — отдельным файлом (традиция PROGRESS-*.md)
5. Решения по API/архитектуре — сразу в этот файл
