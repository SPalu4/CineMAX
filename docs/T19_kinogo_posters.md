# T19 — постеры каталога: kinogo-hd.moy.su (бриф, 19.12 ночь)

> ⚠️ СКВОЗНОЕ УСЛОВИЕ: VPN только на ПК (диагностика). На стике VPN выкл — целевой сценарий.
> Вердикт «постеры доступны» засчитывается только на стике. Прокси НЕ использовать (решение UPDATE #19).

## Контекст (читать в порядке)
1. `CineMAX-base/cinemax/docs/PROJECT_STATE.md` — UPDATE #17, #18 (баг substringBefore), #19 (провал постеров).
2. `CineMAX-base/cinemax/app/src/main/java/com/rezkatv/KinokongApi.kt` — текущий poster-rewrite (http: работает в рантайме, но CDN режется).
3. Тесты: `KinokongPosterRewriteTest.kt` (не регрессировать).
4. Артефакты прошлых проб: `field_1912/` (t01–t08), `kino_*.html/js` в корне (разведка каталога).

## Что уже установлено
- Каталог Kinokong отдаёт ~24 позиции, но **постеры = плейсхолдеры 0/24** на обоих портах (80/443) — UPDATE #19.
- Catalog-CDN постеров недоступен со стика: http:80 режется как 443 (status -1: kinokong.es ×10, kinokong.day ×4, kinogoo.fm ×1).
- **kinogo-hd.moy.su**: TCP 443 открыт по T15.1 (блок UPDATE #11 НЕ воспроизвёлся — перепроверить).
- Рабочая гипотеза (UPDATE #19): **API-poster → fallback kinogo-hd.moy.su** (`related[].poster` в JSON карточек каталога).
- Карточка Deep-link для теста плеера: `am start -n com.rezkatv/.DetailActivity --es url "https://kinokong.site/film/830472cb-..."`.

## План
1. ПК (VPN ON): GET JSON карточек каталога kinokong.site → выцепить поля poster/related[].poster →
   проверить живость каждого хоста постеров (status + content-type + первые байты JPEG).
2. kinogo-hd.moy.su: что отдаёт корень/API? Есть ли search/poster-API? Собрать протокол в док.
3. Стик (VPN OFF): curl/ping доjudged живых хостов + полевой прогон приложения — постеры в сетке.
4. Фикс: poster-resolution цепочка (API-poster → kinogo-hd fallback → плейсхолдер) в KinokongApi.kt,
   юнит-тесты на резолвер, build124, полевой тест сетки каталога со стика.

## Критерии готовности
- [ ] Постеры видны в сетке каталога НА СТИКЕ (не плейсхолдеры) хотя бы для большинства позиций.
- [ ] Кинено-заглушки нет: картинка грузится, не 0 байт, не одна и та же заглушка на все карточки.
- [ ] Нет зависимости от ПК/прокси; KinokongPosterRewriteTest не регрессировал.
- [ ] versionCode 124, тесты зелёные, UPDATE #25 в PROJECT_STATE.md, коммит.

## Мелочи
- Если kinogo-hd.moy.su окажется мёртв с RU-IP как в UPDATE #11 — зафиксировать вердикт и
  искать альтернативу среди related[]-хостов (kinokong.es/.day, kinogoo.fm), НЕ прокси.
- Не забыть правило заглушек T3/T4 — оно про видео, но принцип «проверять, что грузится РЕАЛЬНОЕ» applies.
