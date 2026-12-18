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