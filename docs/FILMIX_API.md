# Filmix API — протокол (справка, собрана 19.12.2026 из go-filmix)

Источник: https://github.com/n0madic/go-filmix (client/client.go, client/discover.go,
internal/httpx/url.go, options.go). Проверить вживую: пока заблокировано (см. проблему tooling ниже в чате).

## 1. Мобильное API v2 (основной путь, без HTML-скрапинга)

**Base URL (discovery, fallback-список):**
- `http://filmixapp.cyou/api/v2`
- `https://filmixapp.cyou/api/v2`

Оба хоста пробуются параллельно, первый ответ с `"version"` в теле побеждает.
Заметь: **http (не https)** — на старом Android TLS-проблем нет в принципе.

**Эндпоинты:**
| Путь | Метод | Назначение |
|---|---|---|
| `/search?story=<query>` | GET | Поиск (заголовок в param `story`) |
| `/post/<id>` | GET | Метаданные поста (фильм/сериал, переводы, сезоны, плеер-ссылки) |
| `/user_profile` | GET | Профиль/уровень доступа |
| `/token_request` | GET | Device-flow: 1-й вызов → `user_code`, после активации → `user_dev_token` |
| `/check_update` | GET | Health-проба; тело должно содержать `"version"` |

**Обязательные query-параметры в КАЖДОМ запросе** (без них API отдаёт 400):
```
user_dev_id      = 16-hex (напр. "abcdef0123456789" для пробы; постоянный для сессии)
user_dev_name    = "go-filmix"   (дефолт go-filmix; можно любое)
user_dev_vendor  = "Xiaomi"
user_dev_os      = "11"
user_dev_apk     = "2.0.9"
user_dev_token   = (опционально, если есть)
```

**Квоты качества (важно!):**
- Мобильное API, гость (без токена): **480p**, 720p+ возвращает короткие превью.
- Мобильное API, бесплатный токен: 720p.
- Site-сессия (пароль): 720p (Pro — 1080p через --quality).
- CDN жёстко режет по реальному уровню аккаунта.

**Livehash:** в CDN-URL есть сегмент `/s/{hash}/`; актуальный hash можно
взять из `/post/171042` (reference post), regex `/s/([^/]+)/`, TTL 2ч.
Нужен только если ссылки протухают.

## 2. Site-путь (filmix.my, запасной)

- POST `/play/{id}` → player-data; ссылки обфусцированы форматом `#2`:
  1. снять префикс `#2`;
  2. удалить все сепараторы `:<:` (декоративные);
  3. удалить пять фиксированных 24-символьных base64-мусорных чанков (могут быть разорваны пополам с реальным текстом между половинами);
  4. base64-декод остатка.
  Чанки — константы, выведенные эмпирически 11.05.2026 (см. site/decoder.go go-filmix).

## 3. Диагностика «proxyerror: use of closed network connection» (стик, build121)

Гипотезы по приоритету:
1. **Наш FilmixApi ходит на filmix.my HTML-скрапингом** (или на старый API), а
   актуальный путь — `filmixapp.cyou/api/v2`. Если хост недоступен/редиректит —
   OkHttp на старом Android может дать именно этот SocketException.
2. Переиспользование закрытого соединения из пула OkHttp (сервер закрыл keep-alive,
   мы лезем в мёртвый сокет) → лечится retry с новым соединением.
3. Гонка с закрытием response/body из фонового потока.

**План проверки (когда починим tooling):**
- `curl "http://filmixapp.cyou/api/v2/search?story=Обитель%20зла&user_dev_id=abcdef0123456789&user_dev_name=x&user_dev_vendor=X&user_dev_os=11&user_dev_apk=2.0.9"` — из PC.
- `adb shell "ping -c1 filmixapp.cyou"` + `curl` со стика — доступна ли сеть стика до хоста.
- Прочитать FilmixApi.kt: какой URL используется и где ловится «proxyerror».

## 4. Ссылки-первоисточники
- README + client/client.go + client/discover.go + internal/httpx/url.go + options.go (выдержки выше).
- Kodi-аддон: https://github.com/vlmaksime/plugin.video.filmix
- Lampac (C#): https://github.com/kosavan/Lampac_backup_18_09_2024
