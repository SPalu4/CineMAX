package com.rezkatv

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import kotlin.math.ceil

/**
 * Агрегаторы-«балансеры»: Alloha (DLE-модуль, база фильмов + озвучки + HLS-потоки),
 * Kinobox (список ВСЕХ зеркал по kinopoisk id), Collaps (запасной).
 * Эндпоинты и токены выкопаны из userscript Shikiplayer 7.0.2 (июль 2026) — см. RezkaTV/API-RESEARCH.md
 */
object MirrorsApi {

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    const val ALLOHA_TOKEN = "96b62ea8e72e7452b652e461ab8b89"
    const val COLLAPS_TOKEN = "4c250f7ac0a8c8a658c789186b9a58a5"
    private const val KINOHOST_ORIGIN = "https://kinohost.web.app"

    data class MirrorPlayer(val type: String, val iframeUrl: String?)

    data class AllohaIframe(
        val origin: String,
        val iframeUrl: String,
        val user: String,
        val filmId: String,
        val translations: List<Pair<Int, String>> // (translationId, name)
    )

    data class AllohaFound(
        val name: String,
        val year: Int?,
        val kpId: Long?,
        val imdbId: String?,
        val quality: String?,
        val iframe: String?,
        val translationNames: List<String>,
        val isSeries: Boolean,
        val category: Int? = null,
        val type: ContentType = ContentType.UNKNOWN
    )

    private fun conn(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Encoding", "gzip")
        c.connectTimeout = 20000
        c.readTimeout = 25000
        c.instanceFollowRedirects = true
        return c
    }

    private fun readBody(c: HttpURLConnection): String {
        val stream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: throw e }
        val raw = if (c.contentEncoding?.contains("gzip") == true) GZIPInputStream(stream).readBytes() else stream.readBytes()
        return String(raw, Charsets.UTF_8)
    }

    // ---------- Kinobox: список всех зеркал ----------

    private fun kinoboxTs(): String {
        val s = ceil(System.currentTimeMillis() / 1000.0).toLong() % 100000
        val i = (s % 100).toInt()
        val r = i - i % 3
        return "${s - i + r}.${(0..99).random()}"
    }

    fun kinoboxPlayers(kinopoiskId: Long): List<MirrorPlayer> {
        val url = "https://api.kinobox.tv/api/players?kinopoisk=$kinopoiskId&ts=" + kinoboxTs()
        val c = conn(url)
        c.setRequestProperty("Referer", KINOHOST_ORIGIN + "/")
        c.setRequestProperty("Origin", KINOHOST_ORIGIN)
        val body = readBody(c)
        android.util.Log.i("MirrorsApi", "kinobox[$kinopoiskId]: ${body.take(300)}")
        val out = mutableListOf<MirrorPlayer>()
        val data = JSONObject(body).optJSONArray("data") ?: return out
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            out.add(MirrorPlayer(o.optString("type", "player$i"), o.optString("iframeUrl", null)))
        }
        android.util.Log.i("MirrorsApi", "kinobox players: " + out.joinToString { "${it.type}->${maskUrl(it.iframeUrl)?.take(60)}" })
        return out
    }

    // ---------- Alloha: каталог + озвучки + потоки ----------

    /**
     * Alloha-поиск по названию: `?token=..&name=..`. kp/imdb не нужны —
     * работает для стённых rezka-карточек без внешних id (путь сторонних приложений).
     * data может прийти объектом (точное совпадение) или массивом (несколько кандидатов).
     */
    fun allohaSearch(title: String): AllohaFound? {
        // T12e: цепочка вариантов запроса — точный → без пунктуации (двоеточия/кавычки/дефисы)
        val queries = buildList {
            add(title)
            val cleaned = title.replace(Regex("[\u00ab\u00bb\"'\u2018\u2019\u201c\u201d:,.!\u2014\u2013\\-]+"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (cleaned.isNotBlank() && cleaned != title) add(cleaned)
        }
        var d: JSONObject? = null
        for (q in queries) {
            val url = "https://api.alloha.tv/?token=" + ALLOHA_TOKEN +
                "&name=" + URLEncoder.encode(q, "UTF-8")
            val body = readBody(conn(url))
            android.util.Log.i("MirrorsApi", "allohaSearch('$q'): ${body.take(2000)}")
            val o = JSONObject(body)
            if (o.optString("status") != "success") continue
            var data = o.opt("data")
            if (data is org.json.JSONArray) {
                if (data.length() == 0) continue
                // при нескольких кандидатах предпочитаем точное совпадение названия
                var pick = data.optJSONObject(0)
                for (i in 0 until data.length()) {
                    val e = data.optJSONObject(i)
                    if (e?.optString("name")?.equals(q, ignoreCase = true) == true) { pick = e; break }
                }
                data = pick
            }
            d = data as? JSONObject
            if (d != null) break
        }
        d ?: return null
        val names = mutableListOf<String>()
        d.optJSONObject("translation_iframe")?.let { ti ->
            for (k in ti.keys().asSequence()) {
                val e = ti.optJSONObject(k)
                val n = e?.optString("translation").takeIf { !it.isNullOrBlank() }
                    ?: e?.optString("name").takeIf { !it.isNullOrBlank() } ?: k
                names.add(n)
            }
        }
        val seasons = d.optJSONObject("seasons")
        // T11 (Астра Q4): тип = явное поле API (category), затем структура seasons; год НЕ определяет тип
        val category = d.optInt("category", 0).takeIf { it > 0 }
        val type = when {
            seasons != null && seasons.length() > 0 -> ContentType.SERIES
            category == 1 || category == 2 -> ContentType.MOVIE   // фильм / мультфильм
            category == 3 || category == 4 -> ContentType.SERIES  // мультсериал / сериал
            else -> ContentType.UNKNOWN                           // 5=аниме и прочее — тип неясен
        }
        return AllohaFound(
            name = d.optString("name", title),
            year = d.optInt("year", 0).takeIf { it > 0 },
            kpId = d.optLong("id_kp", 0L).takeIf { it > 0 },
            imdbId = d.optString("id_imdb", "").takeIf { it.isNotBlank() },
            quality = d.optString("quality", "").takeIf { it.isNotBlank() },
            iframe = d.optString("iframe", "").takeIf { it.isNotBlank() },
            translationNames = names,
            isSeries = seasons != null && seasons.length() > 0,
            category = category,
            type = type
        )
    }

    fun allohaIndex(kinopoiskId: Long?, imdbId: String?): String? {
        if (kinopoiskId == null && imdbId.isNullOrBlank()) return null
        val sb = StringBuilder("https://api.alloha.tv/?token=").append(ALLOHA_TOKEN)
        if (kinopoiskId != null && kinopoiskId > 0) sb.append("&kp=").append(kinopoiskId)
        else sb.append("&imdb=").append(URLEncoder.encode(imdbId!!, "UTF-8"))
        val body = readBody(conn(sb.toString()))
        android.util.Log.i("MirrorsApi", "allohaIndex: ${body.take(400)}")
        val o = JSONObject(body)
        if (o.optString("status") != "success") return null
        return o.optJSONObject("data")?.optString("iframe", null)
    }

    /** Публичный fetch для диагностики: HTML iframe-страницы. */
    /** T12d: GET с Chrome-TLS-отпечатком (uTLS) — проверка JA3-гипотезы для сегментов. */
    fun probeUtls(url: String, ua: String): String {
        return try {
            val c = URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
            val f = UTlsSocketFactory()
            c.sslSocketFactory = UTlsSslSocketFactory(f)
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            c.setRequestProperty("User-Agent", ua)
            c.setConnectTimeout(8000); c.readTimeout = 8000
            val code = c.responseCode
            val head = try { c.inputStream.use { it.readNBytes(16) } } catch (e: Throwable) { ByteArray(0) }
            "http=$code type=${c.contentType} head=${head.joinToString("") { "%02x".format(it) }}"
        } catch (e: Throwable) {
            "err ${e.javaClass.simpleName}: ${e.message?.take(100)}"
        }
    }

    fun fetchHtml(iframeUrl: String, referer: String? = null): String {
        val c = conn(iframeUrl)
        if (referer != null) c.setRequestProperty("Referer", referer)
        return readBody(c)
    }

    /** T11.6 (Астра UPDATE #8): маскировка URL для logcat — токены/подписи только длина. */
    fun maskUrl(u: String?): String? {
        if (u.isNullOrBlank()) return u
        return try {
            val uri = java.net.URI(u)
            val q = uri.query?.split("&")?.joinToString("&") { p ->
                val k = p.substringBefore("=", "")
                val v = p.substringAfter("=", "")
                if (k in listOf("token", "token_movie", "hash", "sig", "exp") && v.length > 8) "$k=<len=${v.length}>" else p
            }
            buildString {
                append(uri.scheme).append("://").append(uri.host).append(uri.path ?: "")
                if (!q.isNullOrBlank()) append("?").append(q)
            }
        } catch (e: Exception) { u.take(60) }
    }

    /**
     * T11.2 (Астра Q1): проверка доступности документированного URL — ОДИН запрос,
     * классификация 200/403/404/5xx/timeout, без повторов и без перебора хостов.
     */
    fun checkAvailability(url: String): SourceStatus {
        return try {
            val c = conn(url)
            val code = c.responseCode
            android.util.Log.i("MirrorsApi", "availability ${maskUrl(url)} -> $code")
            when {
                code in 200..299 -> SourceStatus.AVAILABLE
                code == 404 -> SourceStatus.NOT_FOUND
                code in 400..499 -> SourceStatus.HTTP_ERROR
                code in 500..599 -> SourceStatus.HTTP_ERROR
                else -> SourceStatus.UNSUPPORTED
            }
        } catch (e: java.net.SocketTimeoutException) {
            android.util.Log.w("MirrorsApi", "availability ${maskUrl(url)} -> timeout")
            SourceStatus.NETWORK_ERROR
        } catch (e: Exception) {
            android.util.Log.w("MirrorsApi", "availability ${maskUrl(url)} -> ${e.javaClass.simpleName}")
            SourceStatus.NETWORK_ERROR
        }
    }

    /**
     * T11.2: Alloha-iframe = статус + признак «ожидаемой страницы» (Астра: HTTP-статус,
     * редиректы, тип ответа, наличие ожидаемой страницы). 200 без разметки плеера = UNSUPPORTED.
     */
    fun checkAllohaIframe(url: String, expectedMarkers: List<String> = listOf("fileList", "name=\"user\"", "playerjs", "hlsSource")): Pair<SourceStatus, String> {
        return try {
            val c = conn(url)
            c.setRequestProperty("Referer", KINOHOST_ORIGIN + "/")
            val code = c.responseCode
            val html = readBody(c)
            val expected = expectedMarkers.any { html.contains(it, ignoreCase = true) }
            val st = when {
                code == 404 -> SourceStatus.NOT_FOUND
                code in 200..299 && expected -> SourceStatus.AVAILABLE
                code in 200..299 -> SourceStatus.UNSUPPORTED
                code in 400..499 -> SourceStatus.HTTP_ERROR
                code in 500..599 -> SourceStatus.HTTP_ERROR
                else -> SourceStatus.UNSUPPORTED
            }
            android.util.Log.i("MirrorsApi", "iframe check ${maskUrl(url)} -> $code len=${html.length} expected=$expected => $st")
            st to html
        } catch (e: java.net.SocketTimeoutException) {
            SourceStatus.NETWORK_ERROR to "timeout"
        } catch (e: Exception) {
            android.util.Log.w("MirrorsApi", "iframe check ${maskUrl(url)} -> ${e.javaClass.simpleName}")
            SourceStatus.NETWORK_ERROR to e.javaClass.simpleName
        }
    }

    fun parseIframe(iframeUrl: String): AllohaIframe? {
        val c = conn(iframeUrl)
        c.setRequestProperty("Referer", KINOHOST_ORIGIN + "/")
        val html = readBody(c)
        val user = Regex("<meta name=\"user\" content=\"([^\"]+)\">").find(html)?.groupValues?.get(1)
        val flRaw = Regex("fileList\\s*=\\s*JSON\\.parse\\('(.+)'\\)", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
        android.util.Log.i("MirrorsApi", "iframe: user=$user, fileList=${flRaw?.length ?: 0} chars")
        if (user == null || flRaw == null) return null
        val origin = try { URL(iframeUrl).let { "${it.protocol}://${it.host}" } } catch (e: Exception) { iframeUrl }
        // fileList внутри JS-одинарных кавычек: кавычки экранированы \'
        val jsonText = flRaw.replace("\\'", "'")
        val all = try { JSONObject(jsonText).optJSONObject("all") } catch (e: Exception) {
            android.util.Log.e("MirrorsApi", "fileList parse fail", e); null
        } ?: return null
        val filmId = all.keys().asSequence().firstOrNull() ?: return null
        val episodes = all.optJSONObject(filmId)
        val translations = mutableListOf<Pair<Int, String>>()
        if (episodes != null) {
            val epKey = episodes.keys().asSequence().firstOrNull()
            val tObj = if (epKey != null) episodes.optJSONObject(epKey) else null
            if (tObj != null) {
                for (k in tObj.keys().asSequence()) {
                    val id = k.removePrefix("t").removePrefix("-").toIntOrNull() ?: continue
                    val name = tObj.optJSONObject(k)?.optString("translation", "") ?: ""
                    translations.add(id to name.ifBlank { "Дорожка $id" })
                }
            }
        }
        android.util.Log.i("MirrorsApi", "iframe parsed: film=$filmId, translations=${translations.size}: " +
            translations.take(8).joinToString { "${it.first}:${it.second}" })
        return AllohaIframe(origin, iframeUrl, user, filmId, translations)
    }

    fun allohaStreams(info: AllohaIframe, translationId: Int?): List<StreamQuality> {
        val c = conn(info.origin + "/movie/" + info.filmId)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Referer", info.iframeUrl)
        c.setRequestProperty("Origin", info.origin)
        c.setRequestProperty("Accepts-Controls", info.user)
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = "token=" + ALLOHA_TOKEN + "&av1=true&autoplay=0&audio=" +
            (translationId?.toString() ?: "") + "&subtitle="
        c.outputStream.write(body.toByteArray())
        val resp = readBody(c)
        android.util.Log.i("MirrorsApi", "allohaMovie: ${resp.take(400)}")
        val o = JSONObject(resp)
        val out = mutableListOf<StreamQuality>()
        val src = o.optJSONArray("hlsSource") ?: return out
        for (i in 0 until src.length()) {
            val e = src.optJSONObject(i) ?: continue
            val q = e.optJSONObject("quality") ?: continue
            val label = e.optString("label", "")
            for (k in q.keys().asSequence()) {
                val url = q.optString(k, "")
                if (url.isNotBlank() && url.startsWith("http")) {
                    out.add(StreamQuality(if (k.isBlank()) label else k, url, false))
                }
            }
        }
        val tracks = o.optJSONArray("tracks")
        if (tracks != null) android.util.Log.i("MirrorsApi", "alloha captions: ${tracks.length()}")
        android.util.Log.i("MirrorsApi", "alloha streams: ${out.size} -> " + out.joinToString { it.quality })
        return out
    }

    // ---------- Collaps: запасной ----------

    fun collapsList(kinopoiskId: Long): List<String> {
        val url = "https://apicollaps.cc/list?token=$COLLAPS_TOKEN&kinopoisk_id=$kinopoiskId"
        val body = readBody(conn(url))
        android.util.Log.i("MirrorsApi", "collaps: ${body.take(300)}")
        val out = mutableListOf<String>()
        val results = JSONObject(body).optJSONArray("results") ?: return out
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.optString("iframe_url", null)?.let { out.add(it) }
        }
        return out
    }

    // ---------- Collaps/datavex: каталог + воспроизведение (T11.1/T11.4, полевой тест 18.12) ----------
    // Kinobox EOF от стика => Collaps основной источник. Эмпирически: /list?kinopoisk_id=0&name=X
    // — поиск по origin_name (латиница); поля: id,name,origin_name,type,year,quality,kinopoisk_id,imdb_id,iframe_url,poster

    data class CollapsItem(
        val id: Int, val name: String, val originName: String?, val type: String?,
        val year: Int?, val quality: String?, val kpId: Long?, val imdbId: String?,
        val iframeUrl: String?, val poster: String?
    )

    data class CollapsStreams(
        val title: String, val hls: String?, val dash: String?,
        val audioNames: List<String>, val cc: List<Pair<String, String>>,
        // T12f: сериал — playlist.seasons[].episodes[] (один embed = весь сериал)
        val episodes: List<DatavexEpisode> = emptyList(),
        val currentSeason: Int? = null, val currentEpisode: String? = null,
        // Astra UPDATE#10 §1/§3: серия, реально выбранная на парсе (для ключа прогресса)
        val playedSeason: Int? = null, val playedEpisode: String? = null
    ) {
        fun episode(season: Int, episode: String): DatavexEpisode? =
            episodes.firstOrNull { it.season == season && it.episode == episode }
    }

    data class DatavexEpisode(
        val season: Int, val episode: String, val hls: String?, val audioNames: List<String>
    )

    private fun jsonStr(o: JSONObject, k: String): String? =
        o.optString(k, "").takeIf { it.isNotBlank() && it != "null" }

    /** Режимы: по kp (kinopoisk_id=N) или по названию (kinopoisk_id=0&name=...). */
    fun collapsItems(name: String? = null, kp: Long? = null): List<CollapsItem> {
        val url = if (kp != null && kp > 0) {
            "https://apicollaps.cc/list?token=$COLLAPS_TOKEN&kinopoisk_id=$kp"
        } else {
            "https://apicollaps.cc/list?token=$COLLAPS_TOKEN&kinopoisk_id=0&name=" +
                java.net.URLEncoder.encode(name ?: "", "UTF-8")
        }
        val body = readBody(conn(url))
        android.util.Log.i("MirrorsApi", "collapsItems(kp=$kp, name=$name): ${body.take(200)}")
        val out = mutableListOf<CollapsItem>()
        val results = JSONObject(body).optJSONArray("results") ?: return out
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            out.add(CollapsItem(
                id = o.optInt("id", 0),
                name = o.optString("name", ""),
                originName = jsonStr(o, "origin_name"),
                type = jsonStr(o, "type"),
                year = o.optInt("year", 0).takeIf { it > 0 },
                quality = jsonStr(o, "quality"),
                kpId = jsonStr(o, "kinopoisk_id")?.toLongOrNull(),
                imdbId = jsonStr(o, "imdb_id"),
                iframeUrl = jsonStr(o, "iframe_url"),
                poster = jsonStr(o, "poster")
            ))
        }
        return out
    }

    /** Лучшее совпадение: точное > containment по name/origin_name + год±1 (Астра §Q3: первый результат не форсим). */
    fun bestCollapsMatch(items: List<CollapsItem>, title: String, year: Int?): CollapsItem? {
        val nt = IdResolver.normalize(title)
        var best: CollapsItem? = null
        var bestScore = 0
        for (it in items) {
            var score = 0
            val nn = IdResolver.normalize(it.name)
            val on = it.originName?.let { o -> IdResolver.normalize(o) }
            when {
                nt == nn || (on != null && nt == on) -> score += 4          // точное совпадение
                nn.contains(nt) || (on != null && on.contains(nt)) -> score += 2  // частичное
            }
            if (year != null && it.year != null && kotlin.math.abs(it.year - year) <= 1) score += 1
            if (score > bestScore) { bestScore = score; best = it }
        }
        // Астра §Q3: порог = точное совпадение (>=4); частичные (containment) не форсим
        return if (bestScore >= 4) best else null
    }

    /** datavex embed → потоки (makePlayer source{hls,dash,audio,cc}; blocked => null). */
    fun datavexParse(html: String): CollapsStreams? {
        if (html.contains("blocked: true") || html.contains("\"blocked\":true")) {
            android.util.Log.w("MirrorsApi", "datavex: blocked=true")
            return null
        }
        val title = Regex("<title>([^<]+)</title>").find(html)?.groupValues?.get(1)?.trim()
        val cc = Regex("\\{\"url\":\"([^\"]+)\",\"name\":\"([^\"]+)\"\\}").findAll(html)
            .map { it.groupValues[1] to it.groupValues[2] }.toList()
        // T12f: сериал — один embed содержит playlist.seasons[].episodes[] со своим hls/dash/audio на серию
        if (html.contains("\"episodes\":[") || Regex("seasons\\s*:\\s*\\[").containsMatchIn(html)) {
            val seasonRx = Regex("\\{\"season\":(\\d+),\"blocked\":(?:true|false),\"episodes\":\\[")
            val epRx = Regex("\\{\"episode\":\"(\\d+)\",\"id\":(\\d+),\"videoKey\":(\\d+),\"dash\":\"([^\"]*)\",\"dasha\":\"([^\"]*)\",\"hls\":\"([^\"]*)\",\"audio\":\\{\"names\":\\[([^\\]]*)\\]")
            val episodes = mutableListOf<DatavexEpisode>()
            val sm = seasonRx.findAll(html).toList()
            for ((si, s) in sm.withIndex()) {
                val start = s.range.last
                val end = if (si + 1 < sm.size) sm[si + 1].range.first else html.length
                val seasonNum = s.groupValues[1].toInt()
                for (e in epRx.findAll(html.substring(start, end))) {
                    val names = e.groupValues[7].split("\"").filter { it.isNotBlank() }
                    episodes.add(DatavexEpisode(seasonNum, e.groupValues[1], e.groupValues[6], names))
                }
            }
            if (episodes.isNotEmpty()) {
                val cur = Regex("current\\s*:\\s*\\{\\s*season\\s*:\\s*(\\d+)\\s*,\\s*episode\\s*:\\s*\"?(\\d+)").find(html)
                val cs = cur?.groupValues?.get(1)?.toInt()
                val ce = cur?.groupValues?.get(2)
                val pick = episodes.firstOrNull { it.season == cs && it.episode == ce } ?: episodes.first()
                android.util.Log.i("MirrorsApi", "datavex series: title=$title seasons=${sm.size} episodes=${episodes.size} current=S$cs-E$ce -> S${pick.season}-E${pick.episode} audio=${pick.audioNames.size}")
                return CollapsStreams(title ?: "", pick.hls, null, pick.audioNames, cc, episodes, cs, ce, pick.season, pick.episode)
            }
        }
        // фильм: hls/dash/audio в JS-объекте makePlayer (ключи без кавычек) — терпим оба варианта
        val hls = Regex("[\"']?hls[\"']?\\s*:\\s*[\"']([^\"']+)").find(html)?.groupValues?.get(1)
        val dash = Regex("[\"']?dasha?[\"']?\\s*:\\s*[\"']([^\"']+)").find(html)?.groupValues?.get(1)
        val audioNames = Regex("[\"']?audio[\"']?\\s*:\\s*\\{[^}]*\"names\":\\[([^\\]]+)\\]").find(html)
            ?.groupValues?.get(1)?.split("\"")?.filter { it.isNotBlank() } ?: emptyList()
        if (hls == null) {
            android.util.Log.w("MirrorsApi", "datavex: hls not found, len=${html.length}")
            return null
        }
        android.util.Log.i("MirrorsApi", "datavex parsed: title=$title hls=${maskUrl(hls)?.take(70)} dash=${dash != null} audio=${audioNames.size} cc=${cc.size}")
        return CollapsStreams(title ?: "", hls, dash, audioNames, cc)
    }

    /** RU→латиница для поиска Collaps (поиск работает по origin_name — латинице). */
    fun translitRuToLat(s: String): String {
        val map = mapOf('а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "e",
            'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n",
            'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u", 'ф' to "f", 'х' to "kh",
            'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch", 'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e",
            'ю' to "yu", 'я' to "ya")
        val sb = StringBuilder()
        for (ch in s) {
            val v = map[ch.lowercaseChar()]
            when {
                v != null -> sb.append(if (ch.isUpperCase()) v.replaceFirstChar { it.uppercase() } else v)
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }
}
