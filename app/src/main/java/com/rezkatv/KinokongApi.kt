package com.rezkatv

import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Kinokong (kinokong.site) — источник с РАБОЧИМИ жанрами (Фаза 2).
 * В отличие от genre-blind rezka.fi, здесь жанровые страницы /genre/{slug}/
 * отдают реально отфильтрованный контент. Без регистрации.
 *
 * Структура карточки:
 *   <a class="card" href="/film/{uuid}" aria-label="{Название} ({год})">
 *     <span class="card-poster"><img class="card-image" src="{poster}"></span>
 *     <span class="card-title">{Название} ({год})</span>
 *     <span class="card-year">{описание}</span>
 *   </a>
 * Пагинация: ?page=2
 */
object KinokongApi {
    private const val BASE = "https://kinokong.site"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    // ---------- T15.2: карточка + плееры из JSON API ----------
    // GET /api/films/{uuid} отдаёт players[] (label/url/providerKey/kind), poster,
    // description, metadata, playbackBlocked. DOM-iframe парсить не нужно (UPDATE #16).

    data class KinokongPlayer(
        val label: String, val url: String,
        val providerKey: String, val kind: String
    )

    data class KinokongMovie(
        val uuid: String,
        val title: String,          // как в API: «Палач (2015)»
        val year: Int?,
        val genres: List<String>,
        val description: String,
        val poster: String,         // уже после posterRewrite (T15.3)
        val blocked: Boolean,       // playbackBlocked из API
        val players: List<KinokongPlayer>
    )

    /**
     * T15.3: постер-CDN (kinogo-hd.moy.su / kinokong.day|.es|.is) блокируется на TLS/SNI
     * (SSL handshake timeout), а http:80 отдаёт валидный JPEG (poster_http_check.txt).
     * Rewrite https→http только для этих хостов; usesCleartextTraffic=true в манифесте.
     */
    private val POSTER_CDN_HOSTS = setOf(
        "kinokong.day", "kinokong.es", "kinokong.is", "kinogoo.fm"
    )

    // T19 (решение диспетчера 3): kinogo-hd.moy.su ИСКЛЮЧЁН из https→http rewrite.
    // TCP 443 у него открыт (T15.1: 185.86.95.66, UPDATE #11 не воспроизвёлся),
    // а build123 гнал его в http:80 непроверенно. Держим https; живость со стика —
    // через PosterHostStats (хост-статистика в логах, решение диспетчера 1).
    // T20: + kinogo.is — в build124 регекс-обобщение гнало его в http:80 (UPDATE #25:
    // вердикт «kinogo.is DEAD» ПРЕЖДЕВРЕМЕННЫЙ, https со стика не тестировался).
    // Cloudflare (104.21.28.79), ICMP ~28.6 мс; 443 почти наверняка жив — проверим
    // хост-статистикой после перепрогона сетки.
    private val NO_REWRITE_HOSTS = setOf("kinogo-hd.moy.su", "kinogo.is")

    // build120 полевой прогон: точное совпадение промахнулось на kinokong.es (причина не установлена —
    // байткод и <clinit> корректны), плюс нашёлся хост kinogoo.fm вне списка.
    // Обход: санитизация невидимых символов + обобщение на любые kinokong*/kinogo* хосты, кроме .site (он жив по https).
    private val invisibleRe = Regex("[\\u200B-\\u200D\\uFEFF\\u00A0\\s]")
    private val posterHostRe = Regex("^(kinokong|kinogo)[a-z0-9.-]*$")

    fun posterRewrite(url: String): String {
        if (!url.startsWith("https://", true)) return url
        val clean = invisibleRe.replace(url, "")
        val rest = clean.substring(8)
        // ВАЖНО: missingDelimiterValue по умолчанию = receiver; явный "" ломал host при отсутствии порта/слэша
        val host = rest.substringBefore('/').substringBefore(':').lowercase()
        if (host in NO_REWRITE_HOSTS) return clean
        if (host in POSTER_CDN_HOSTS) return "http://" + rest
        return if (posterHostRe.matches(host) && !host.endsWith(".site")) "http://" + rest else clean
    }

    /** Карточка + плееры. uuid из пути /film/{uuid}. Null — сеть/JSON/404. */
    fun fetchMovie(uuid: String): KinokongMovie? = try {
        val body = readBody(conn("$BASE/api/films/$uuid"))
        val o = org.json.JSONObject(body)
        val meta = o.optJSONObject("metadata")
        val genres = meta?.optJSONArray("genres")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it, "").takeIf { g -> g.isNotBlank() } }
        } ?: emptyList()
        val players = mutableListOf<KinokongPlayer>()
        o.optJSONArray("players")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                val u = p.optString("url", "")
                if (u.isBlank()) continue
                players.add(KinokongPlayer(
                    label = p.optString("label", ""), url = u,
                    providerKey = p.optString("providerKey", ""), kind = p.optString("kind", "")
                ))
            }
        }
        KinokongMovie(
            uuid = uuid,
            title = o.optString("title", "").takeIf { it.isNotBlank() } ?: uuid,
            year = meta?.optInt("year", 0)?.takeIf { it > 0 },
            genres = genres,
            description = o.optString("description", ""),
            poster = posterRewrite(o.optString("poster", "")),
            blocked = o.optBoolean("playbackBlocked", false),
            players = players
        )
    } catch (e: Exception) {
        android.util.Log.w("KinokongApi", "fetchMovie($uuid): ${e.javaClass.simpleName}: ${e.message?.take(80)}")
        null
    }

    /**
     * T15.1: из players[] живой только Collaps (api.nextembed.ws/embed/... → подписанный
     * master.m3u8 на interkh.com, t≈10 сут). Alloha/HDVB/lumex мертвы глобально —
     * не пробуем (экономия тайм-аутов). Трейлеры (kind=trailer) исключены.
     */
    fun pickCollapsPlayer(m: KinokongMovie): KinokongPlayer? =
        m.players.firstOrNull { p ->
            p.kind == "iframe" &&
                (p.providerKey.contains("collaps", true) || p.label.contains("collaps", true) ||
                    p.url.contains("nextembed", true))
        } ?: m.players.firstOrNull { it.kind == "iframe" && it.url.contains("nextembed.ws", true) }

    /** HTML embed-страницы Collaps/nextembed (та же структура makePlayer/playlist, что datavex). */
    fun fetchEmbedHtml(url: String): String? = try {
        val c = conn(url)
        c.setRequestProperty("Referer", "$BASE/")
        readBody(c)
    } catch (e: Exception) {
        android.util.Log.w("KinokongApi", "fetchEmbed: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
        null
    }

    // Слаг жанра Kinokong для путёв Filmix-категорий приложения.
    // Null = категория не поддерживается Kinokong (сериалы/новинки) -> фолбэк.
    fun genreSlugFor(filmixPath: String): String? = when (filmixPath) {
        "" -> ""                    // Все фильмы -> главная
        "film/boevik/" -> "boevik"
        "film/drama/" -> "drama"
        "film/fantastiks/" -> "fantastika"
        "film/komedia/" -> "komediya"
        "film/animes/" -> "anime"
        "seria/" -> null            // сериалов у Kinokong нет
        "premiere/" -> null         // новинок нет -> фолбэк на Rezka/Filmix
        else -> null
    }

    private fun conn(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Encoding", "gzip")
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.instanceFollowRedirects = true
        return c
    }

    private fun readBody(c: HttpURLConnection): String {
        val stream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: throw e }
        val enc = c.contentEncoding
        val raw = if (enc != null && enc.contains("gzip")) GZIPInputStream(stream).readBytes() else stream.readBytes()
        return String(raw, Charsets.UTF_8)
    }

    private val CARD_RE = Regex(
        """<a\s+class="card"\s+href="(/film/[^"]+)"\s+aria-label="([^"]*)">(.*?)</a>""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val IMG_RE = Regex("""<img\s+class="card-image"\s+src="([^"]+)"""")
    private val LABEL_RE = Regex("""^(.*?)\s*\((\d{4})\)\s*$""")

    private fun parseCards(html: String, out: MutableList<RezkaItem>, seen: MutableSet<String>) {
        for (m in CARD_RE.findAll(html)) {
            val href = m.groupValues[1]
            val label = m.groupValues[2]
            val inner = m.groupValues[3]
            if (!seen.add(href)) continue
            val lm = LABEL_RE.find(label)
            val title = (lm?.groupValues?.get(1) ?: label).trim()
            if (title.isEmpty()) continue
            val poster = IMG_RE.find(inner)?.groupValues?.get(1) ?: ""
            out.add(RezkaItem(title, BASE + href, poster))
        }
    }

    /** Загрузить категории. genreSlug="" -> главная; иначе /genre/{slug}/. */
    fun fetchCategory(genreSlug: String, maxPages: Int = 2): List<RezkaItem> {
        val out = mutableListOf<RezkaItem>()
        val seen = HashSet<String>()
        val path = if (genreSlug.isEmpty()) "/" else "/genre/$genreSlug/"
        for (page in 1..maxPages) {
            val url = if (page == 1) BASE + path else "$BASE$path?page=$page"
            try {
                val html = readBody(conn(url))
                val before = out.size
                parseCards(html, out, seen)
                if (out.size == before) break   // новых карточек нет — пагинация кончилась
            } catch (e: Exception) {
                android.util.Log.w("KinokongApi", "page $page '$genreSlug' failed: ${e.javaClass.simpleName}")
                break
            }
        }
        android.util.Log.i("KinokongApi", "category '$genreSlug': ${out.size} items, first=${out.firstOrNull()?.url}")
        return out
    }

    /** Проверка доступности (для SourceManager). */
    fun isAvailable(): Boolean = try {
        val c = conn(BASE + "/")
        c.responseCode in 200..399
    } catch (e: Exception) { false }

    /** uuid из URL карточки /film/{uuid} (null — не kinokong-URL). */
    fun uuidFromUrl(url: String): String? =
        Regex("""kinokong\.site/film/([^/?#]+)""").find(url)?.groupValues?.get(1)
}

/**
 * T19 (решение диспетчера 1): хост-статистика постер-загрузок — ground truth,
 * какие хосты постеров ЖИВЫ со стика (kinogo.is / kinogo-hd.moy.su — незондированы).
 * Критерий готовности понижен: «все доступные хосты + хост-статистика в логах»
 * (большинство позиций недостижимо без прокси — прокси запрещён, UPDATE #19).
 * Объект чистый (без android.util.Log) — юнит-тестируем; summary() логирует вызывающий.
 * Счётчики копятся за жизнь приложения — logcat и так хранит историю прогонов.
 */
object PosterHostStats {
    private val okHosts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val failHosts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun hostOf(url: String): String =
        runCatching { java.net.URL(url).host.lowercase() }.getOrNull()?.take(60) ?: url.take(60)

    fun record(url: String, success: Boolean) {
        val h = hostOf(url)
        if (success) okHosts.merge(h, 1, Int::plus) else failHosts.merge(h, 1, Int::plus)
    }

    /** «host: ok=N fail=M VERDICT; …» — VERDICT: OK (все ok) / DEAD (все fail) / MIXED. */
    fun summary(): String {
        if (okHosts.isEmpty() && failHosts.isEmpty()) return "(no poster loads)"
        return (okHosts.keys + failHosts.keys).sorted().joinToString("; ") { h ->
            val o = okHosts[h] ?: 0
            val f = failHosts[h] ?: 0
            val verdict = if (o > 0 && f == 0) "OK" else if (o == 0) "DEAD" else "MIXED"
            "$h: ok=$o fail=$f $verdict"
        }
    }

    fun clear() { okHosts.clear(); failHosts.clear() }
}
