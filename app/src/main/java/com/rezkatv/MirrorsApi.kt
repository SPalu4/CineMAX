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
        val isSeries: Boolean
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
        android.util.Log.i("MirrorsApi", "kinobox players: " + out.joinToString { "${it.type}->${it.iframeUrl?.take(40)}" })
        return out
    }

    // ---------- Alloha: каталог + озвучки + потоки ----------

    /**
     * Alloha-поиск по названию: `?token=..&name=..`. kp/imdb не нужны —
     * работает для стённых rezka-карточек без внешних id (путь сторонних приложений).
     * data может прийти объектом (точное совпадение) или массивом (несколько кандидатов).
     */
    fun allohaSearch(title: String): AllohaFound? {
        val url = "https://api.alloha.tv/?token=" + ALLOHA_TOKEN +
            "&name=" + URLEncoder.encode(title, "UTF-8")
        val body = readBody(conn(url))
        android.util.Log.i("MirrorsApi", "allohaSearch('$title'): ${body.take(3000)}")
        val o = JSONObject(body)
        if (o.optString("status") != "success") return null
        var data = o.opt("data")
        if (data is org.json.JSONArray) {
            if (data.length() == 0) return null
            // при нескольких кандидатах предпочитаем точное совпадение названия
            var pick = data.optJSONObject(0)
            for (i in 0 until data.length()) {
                val e = data.optJSONObject(i)
                if (e?.optString("name")?.equals(title, ignoreCase = true) == true) { pick = e; break }
            }
            data = pick
        }
        val d = data as? JSONObject ?: return null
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
        return AllohaFound(
            name = d.optString("name", title),
            year = d.optInt("year", 0).takeIf { it > 0 },
            kpId = d.optLong("id_kp", 0L).takeIf { it > 0 },
            imdbId = d.optString("id_imdb", "").takeIf { it.isNotBlank() },
            quality = d.optString("quality", "").takeIf { it.isNotBlank() },
            iframe = d.optString("iframe", "").takeIf { it.isNotBlank() },
            translationNames = names,
            isSeries = seasons != null && seasons.length() > 0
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
    fun fetchHtml(iframeUrl: String, referer: String? = null): String {
        val c = conn(iframeUrl)
        if (referer != null) c.setRequestProperty("Referer", referer)
        return readBody(c)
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
}
