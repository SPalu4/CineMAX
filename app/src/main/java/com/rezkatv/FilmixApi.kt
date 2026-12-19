package com.rezkatv
import cinemautls.Cinemautls

import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

/**
 * Filmix — независимый источник (не стена HDrezka).
 * Пайплайн (выверен живьём 17.12.2026, порт filmix_client.py, 100% на 6 прогонах):
 *  1. POST /engine/ajax/sphinx_search.php   — поиск {story,q} -> <article data-id + href>
 *  2. GET  {page_url}                        — warm-up (страница сама ставит куки)
 *  3. POST /api/movies/player-data (post_id, showfull=true, Referer=page_url)
 *     -> message.translations.video: { "Имя перевода": "#2..." | [части] }
 *  4. декодировать #2: 5 фикс. base64-мусорных чанков, МОГУТ БЫТЬ РАЗРЕЗАНЫ (2-3 way),
 *     раскладка рандомизируется сервером на КАЖДЫЙ запрос -> best-of-3 попыток.
 *     Декодер: longest-fragment удаление + resilience (сироты 1-2 chars) + fallback.
 *  5. фильм: "[480p]url,[720p]url,..." или http-манифест; сериал: http .txt манифест
 *     -> GET -> декод (#2) -> JSON плейлист (сезоны->folder->file).
 * Логин DLE — fallback, если сессия не греется.
 */
object FilmixApi {

    // OkHttp вместо HttpURLConnection: Conscrypt+ALPN проходят TLS-фильтрацию Cloudflare,
    // тогда как стек HttpURLConnection на stick получал "Connection closed by peer" (17.12).
    private val http: OkHttpClient by lazy {
        // Имитируем JA3-отпечаток Chrome >= 100 для обхода Cloudflare на Android 9
        val chromeSpecs = listOf(
            okhttp3.ConnectionSpec.Builder(okhttp3.ConnectionSpec.MODERN_TLS)
                .cipherSuites(
                    // TLS 1.3 (Conscrypt на A9)
                    okhttp3.CipherSuite.TLS_AES_128_GCM_SHA256,
                    okhttp3.CipherSuite.TLS_AES_256_GCM_SHA384,
                    okhttp3.CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                    // TLS 1.2 — порядок как у Chrome
                    okhttp3.CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                    okhttp3.CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                    okhttp3.CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
                    okhttp3.CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                    okhttp3.CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
                    okhttp3.CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256
                )
                .tlsVersions(
                    okhttp3.TlsVersion.TLS_1_3,
                    okhttp3.TlsVersion.TLS_1_2
                )
                .supportsTlsExtensions(true) // ALPN h2 обязательно
                .build(),
            okhttp3.ConnectionSpec.CLEARTEXT
        )
        // uTLS-сокет-фабрика: полный Chrome ClientHello (Go+gomobile) вместо
        // «полу-Chrome» Conscrypt — CF на filmix.gg рубит handshake по JA3-расширениям.
        // Проверено 18.12: с того же IP uTLS(chrome) проходит, Conscrypt — «Connection closed by peer».
        val uTlsFactory = UTlsSocketFactory()
        OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionSpecs(chromeSpecs)
            .socketFactory(uTlsFactory)
            .sslSocketFactory(UTlsSslSocketFactory(uTlsFactory), uTlsFactory)
            // T8: OkHttp по умолчанию зовёт OkHostnameVerifier.verify(host, peerCertificates),
            // а NoopSSLSession отдаёт null-массив сертификатов → NPE «Attempt to read from
            // null array» сразу после успешного ECH dial. Go-обёртка и так InsecureSkipVerify —
            // верификацию делает край CF (CF-фильтр смотрит только на ClientHello).
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private fun reqBuilder(url: String, referer: String? = null, extra: Map<String, String> = emptyMap()): Request.Builder {
        val b = Request.Builder().url(toProxy(url))
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
        if (cookies.isNotEmpty())
            b.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        if (referer != null) b.header("Referer", referer)
        for ((k, v) in extra) b.header(k, v)
        return b
    }

    private fun collectCookies(resp: Response) {
        for ((name, values) in resp.headers.toMultimap()) {
            if (!name.equals("set-cookie", true)) continue
            for (v in values) {
                val kv = v.split(";")[0].trim()
                val idx = kv.indexOf('=')
                if (idx > 0) cookies[kv.substring(0, idx)] = kv.substring(idx + 1)
            }
        }
    }
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val BASE = "https://filmix.gg"

    // === ЛОКАЛЬНЫЙ ПРОКСИ (вариант 3 из отчёта Астры) ===
    // Стик (Android 9) не проходит TLS-отпечаток Cloudflare на filmix,
    // а ПК в той же сети качает сайт без проблем. Все запросы filmix
    // идут через прокси на ПК (HTTP по LAN), он делает современные HTTPS-запросы.
    // Для отключения: USE_PROXY = false (или прокси недоступен -> 502 -> фолбэк на зеркала).
    private const val PROXY_BASE = "http://192.168.50.36:8787/filmix"
    private const val USE_PROXY = false
    private fun toProxy(url: String): String =
        if (USE_PROXY && url.startsWith(BASE)) PROXY_BASE + url.removePrefix(BASE) else url

    // CDN постеров (thumbs.filmix.*) тоже за Cloudflare — 18.12: тот же сетевой блок,
    // поэтому гоняем и картинки через прокси на ПК (/thumbs -> https://thumbs.filmix.gg).
    private const val PROXY_THUMBS = "http://192.168.50.36:8787/thumbs"
    fun proxyPoster(url: String): String =
        if (USE_PROXY && url.startsWith("https://thumbs.filmix.")) {
            val host = url.substringAfter("://").substringBefore('/')
            PROXY_THUMBS + url.removePrefix("https://$host")
        } else url
    // === END ЛОКАЛЬНЫЙ ПРОКСИ ===

    val SITE_MIRRORS = listOf("https://filmix.gg", "https://filmix.my")

    // === МОБИЛЬНОЕ API v2 (filmixapp.cyou) — основной путь Filmix (19.12) ===
    // Протокол выверен живьём 19.12 (см. docs/FILMIX_API.md): чистый JSON, plain HTTP,
    // без Cloudflare/uTLS — обходит TSPU-блок filmix.* и gomobile-глюк «proxyerror».
    // ЖИВЫЕ ссылки (проверка 19.12): поиск, сериалы (playlist -> mp4 с %s=качество).
    // МЁРТВЫЕ: player_links.movie (404/«заблокировано правообладателем») — фильмы
    // пока идут через site-sphinx-путь (17.12).
    private const val MOBILE_API = "http://filmixapp.cyou/api/v2"
    private val MOBILE_DEV = mapOf(
        "user_dev_id" to "c1nemax00000001",
        "user_dev_name" to "go-filmix",
        "user_dev_vendor" to "Xiaomi",
        "user_dev_os" to "11",
        "user_dev_apk" to "2.0.9"
    )
    // T18 (19.12, корень №1): для браузерных UA мобильное API отдаёт «веб-вариант» с пустым
    // player_links (movie:[], playlist:[], relates:false). Свип на одном IP (185.80.234.68):
    // Chrome UA -> 4596b/movie=0; не-браузерный (FilmixApp/okhttp/curl/empty) -> 8186b/ссылки.
    // Десктопный Chrome UA в старом mobileGet() и давал «0 translations» со стика.
    private const val MOBILE_UA = "FilmixApp/2.0.9"
    // T18 (гостевой кап): без токена = PlanGuest (go-filmix models/quality.go) — максимум 480p;
    // 720p+ у гостя = «короткие превью» (FILMIX_API.md §1) — риск минутки-заглушки (антипаттерн T3/T4).
    private const val GUEST_QUALITY_CAP = 480
    // OkHttp без uTLS-фабрики: API работает по http, TLS-отпечаток не проверяется.
    private val httpPlain: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val cookies = HashMap<String, String>()
    private val pageCache = java.util.concurrent.ConcurrentHashMap<Int, String>()
    @Volatile private var loggedIn = false
    fun clearAuthentication() { synchronized(cookies) { cookies.clear(); loggedIn = false } }

    data class FilmixItem(val id: Int, val title: String, val year: Int, val section: Int, val url: String = "", val poster: String = "")
    data class MovieTranslation(val name: String, val qualities: List<StreamQuality>)
    data class SeriesEpisode(val season: Int, val number: Int, val title: String, val qualities: List<StreamQuality>)
    data class SeriesData(val translations: List<String>, val episodes: List<SeriesEpisode>)

    // ---------- HTTP ----------




    // ---------- Декодер #2 (порт filmix_client.py, проверен 100% на 6 прогонах) ----------

    private val GARBAGE = listOf(
        "MTluMWlLQnI4OXVic2tTNXpU",
        "Mm93S0RVb0d6c3VMTkV5aE54",
        "SURhQnQwOEM5V2Y3bFlyMGVI",
        "bE5qSTlWNVUxZ01uc3h0NFFy",
        "bzl3UHQwaWk0MkdXZVM3TDdB"
    )

    /** Удаляет чанк g из s: contiguous, затем итеративно самый длинный фрагмент g (>= minlen),
     *  presente в s (покрывает 2-way и N-way разрывы). */
    private fun removeChunk(s: String, g: String, minlen: Int): String {
        var t = s
        val n = g.length
        for (iter in 0 until n) {
            if (t.contains(g)) { t = t.replaceFirst(g, ""); continue }
            var bestIdx = -1; var bestLen = 0
            for (st in 0 until n) {
                for (en in st + minlen..n) {
                    val len = en - st
                    if (len <= bestLen) continue
                    val idx = t.indexOf(g.substring(st, en))
                    if (idx >= 0) { bestIdx = idx; bestLen = len }
                }
            }
            if (bestLen == 0) break
            t = t.substring(0, bestIdx) + t.substring(bestIdx + bestLen)
        }
        return t
    }

    /** Base64 в стиле Python b64decode(validate=False): не-алфавитные символы молча отбрасываются. */
    private fun b64decodeLenient(s: String): ByteArray? {
        val sb = StringBuilder(s.length)
        for (ch in s) if (ch.isLetterOrDigit() || ch == '+' || ch == '/') sb.append(ch)
        val t = sb.toString()
        val pad = (4 - t.length % 4) % 4
        return try { java.util.Base64.getDecoder().decode(t + "=".repeat(pad)) } catch (e: Exception) { null }
    }

    private fun tryDecode(s: String): String? {
        val raw = b64decodeLenient(s.trimEnd('=')) ?: return null
        if (raw.any { (it < 0x20 && it != 9.toByte() && it != 10.toByte() && it != 13.toByte()) || it == 0x7F.toByte() }) return null
        return String(raw, Charsets.UTF_8)
    }

    /** Толерантность к сиротам: разрывы 23+1 оставляют 1-2 висящих base64-символа,
     *  которые fragment-матчинг (>= minlen) снять не может. Брутфорс-удаление. */
    private fun decodeResilient(s: String): String? {
        tryDecode(s)?.let { return it }
        for (i in s.indices) tryDecode(s.removeRange(i, i + 1))?.let { return it }
        for (i in s.indices) {
            for (j in i + 1 until minOf(i + 4, s.length))
                tryDecode(s.substring(0, i) + s.substring(i + 1, j) + s.substring(j + 1))?.let { return it }
        }
        return null
    }

    fun decode2(encoded: String, minlen: Int = 6): String? {
        var s = if (encoded.startsWith("#2")) encoded.substring(2) else encoded
        s = s.replace(":<:", "").replace(": <:", "")
        for (g in GARBAGE) s = removeChunk(s, g, minlen)
        return decodeResilient(s)
    }

    /** Fallback для 3+ way разрывов: вырезать все фрагменты чанков >= minlen, longest-first. */
    private fun decode2Fallback(encoded: String): String? {
        var s = if (encoded.startsWith("#2")) encoded.substring(2) else encoded
        s = s.replace(":<:", "").replace(": <:", "")
        val frags = sortedSetOf(compareByDescending<String> { it.length }.thenBy { it })
        for (g in GARBAGE) for (k in 4 until g.length) { frags.add(g.substring(0, k)); frags.add(g.substring(k)) }
        for (minlen in intArrayOf(10, 8, 6, 5, 4)) {
            var cand = s
            for (f in frags) if (f.length >= minlen) cand = cand.replace(f, "")
            decodeResilient(cand)?.let { return it }
        }
        return null
    }

    /** Лучшая попытка декода: minlen 8->6->4, затем fallback. */
    private fun decodeBest(encoded: String): String? {
        for (ml in intArrayOf(8, 6, 4)) decode2(encoded, ml)?.let { return it }
        return decode2Fallback(encoded)
    }

    // ---------- Поиск (sphinx_search.php) ----------

    /**
     * Поиск (19.12): основной — мобильное API v2 (чистый JSON, plain HTTP).
     * СЕРИАЛЫ (section=7): mobile-идентификаторы + живые playlist-ссылки.
     * ФИЛЬМЫ: mobile player_links.movie мертвы (404, проверка 19.12) — для фильмов
     * берём site-sphinx (рабочий пайплайн 17.12, site-id + player-data);
     * если sphinx недоступен — last resort mobile-фильмы (явный отказ вместо тишины).
     */
    fun search(query: String): List<FilmixItem> {
        val mobile = runCatching { mobileSearch(query) }.getOrElse {
            android.util.Log.w("FilmixApi", "mobile search failed: ${it.javaClass.simpleName}: ${it.message}")
            emptyList()
        }
        val series = mobile.filter { it.section == 7 }
        val siteAll = runCatching { searchSite(query) }.getOrElse {
            android.util.Log.w("FilmixApi", "site search failed: ${it.javaClass.simpleName}: ${it.message}")
            emptyList()
        }
        val movies = siteAll.filter { it.section != 7 }
            .ifEmpty { mobile.filter { it.section != 7 } }
        val out = (movies + series).take(15)
        android.util.Log.i("FilmixApi", "search '$query': ${out.size} (movies=${movies.size}, series=${series.size}; site=${siteAll.size}, mobile=${mobile.size})")
        return out
    }

    private fun searchSite(query: String): List<FilmixItem> {
        return try {
            val body = postForm("$BASE/engine/ajax/sphinx_search.php",
                "story=" + URLEncoder.encode(query, "UTF-8") + "&q=" + URLEncoder.encode(query, "UTF-8"),
                referer = "$BASE/",
                extra = mapOf("X-Requested-With" to "XMLHttpRequest",
                              "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                              "Origin" to BASE))
            val out = mutableListOf<FilmixItem>()
            val seen = HashSet<String>()
            for (art in body.split("<article ").drop(1)) {
                val id = Regex("""data-id="(\d+)"""").find(art)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val url = Regex("""href="(https://filmix\.[a-z]+/(?:film|seria)/[^"]+)"""").find(art)?.groupValues?.get(1) ?: continue
                if (!seen.add(url)) continue
                val tm = Regex("""title="(.+?)(?:, (\d{4}))? смотреть онлайн"""").find(art)
                val rawT = (tm?.groupValues?.get(1) ?: "").let { unescapeHtml(it).trim() }
            val title = if (rawT.isNotBlank() && rawT.any { it in 'а'..'я' || it in 'А'..'Я' }) rawT.take(120)
                        else slugToRuTitle(url.substringAfterLast('/')).take(120)
                val year = tm?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                val section = if (url.contains("/seria/")) 7 else 1
                out.add(FilmixItem(id, title, year, section, url))
                pageCache[id] = url
            }
            out.take(15)
        } catch (e: Throwable) {
            android.util.Log.w("FilmixApi", "search failed: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    // ---------- Каталог категорий (film/<slug>/, seria/, premiere/) ----------

    /** Слаг URL "188651-v-mstiteli-doktor-dum-2026" -> "Мстители Доктор Дум". */
    fun slugToRuTitle(raw: String): String {
        val s = raw.removeSuffix(".html")
            .replace(Regex("^\\d+-"), "")
            .removePrefix("v-")
            .replace(Regex("-\\d{4}$"), "")
        return s.split("-").filter { it.isNotEmpty() }.joinToString(" ") { w ->
            translitToRu(w).replaceFirstChar { it.uppercase() }
        }
    }

    fun fetchCategory(path: String): List<RezkaItem> {
        val out = mutableListOf<RezkaItem>()
        val seen = HashSet<Int>()
        parseCategory(fetchPage(path), out, seen)
        // Пагинация DLE: /film/boevik/pages/2/ (ссылки pages/N есть в HTML, проверено 17.12)
        if (path.isNotEmpty()) parseCategory(fetchPage("${path.trimEnd('/')}/pages/2/"), out, seen)
        android.util.Log.i("FilmixApi", "category /$path: ${out.size} items, first: ${out.firstOrNull()?.url}")
        return out
    }

    private var catCookies = false

    // T8c: после первой полной неудачи каталога не тратим минуту на повторные
    // попытки (DoH+ECH+sleep × N) — домашняя страница сразу идёт через Rezka.
    @Volatile var filmixDead = false
        private set

    private fun fetchPage(path: String): String {
        if (filmixDead) return ""
        val url = if (path.startsWith("http")) path else "$BASE/$path"
        var lastErr = ""

        // T8-d: h2-клиент на Go-стороне через ECH-туннель. Вердикт ПК-пробы 18.12:
        // CF-edge ВСЕГДА согласует h2 (даже при ALPN-only http/1.1), а OkHttp на
        // кастомном сокете не видит ALPN и шлёт h1-текст → CF закрывает соединение.
        // Reflection: со старым AAR метод отсутствует — молча пропускаем.
        runCatching {
            val reqPath = if (path.startsWith("http")) (java.net.URI(path).path ?: "/") else if (path.isBlank()) "/" else path
            // Q1 (Астра): outer SNI = public_name из САМОГО ECH-конфига (согласованность
            // параметров成功的 dialChromeECH), а не захардкоженный cloudflare-ech.com.
            val echFull = Cinemautls.fetchECH("filmix.biz") ?: ""
            val ech = echFull.substringBefore(",")
            val outerFromCfg = echFull.substringAfter(",", "").trim()
            val outer = outerFromCfg.ifBlank { "cloudflare.com" }
            android.util.Log.e("FilmixApi", "GoH2 stage1 ech: b64len=${ech.length} outerFromCfg=$outerFromCfg")
            val ip = Cinemautls.resolveHost("filmix.biz")?.substringBefore(",")?.trim() ?: ""
            android.util.Log.e("FilmixApi", "GoH2 stage2 ip: $ip")
            if (!ech.isNullOrBlank() && ip.isNotBlank()) {
                val m = Cinemautls::class.java.getMethod("fetchH2Page",
                    String::class.java, String::class.java, String::class.java,
                    String::class.java, String::class.java, String::class.java)
                val out = m.invoke(null, "$ip:443", ech, outer, "filmix.biz", reqPath,
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36") as String
                val st = out.lineSequence().firstOrNull()?.take(24) ?: "?"
                val cfRay = out.lineSequence().firstOrNull { it.startsWith("cf-ray:") } ?: ""
                android.util.Log.e("FilmixApi", "GoH2 stage3 $reqPath -> $st len=${out.length} $cfRay")
                if (out.contains("shortstory")) return out
                lastErr = "goH2:$st"
            }
        }.getOrElse {
            android.util.Log.w("FilmixApi", "GoH2 unavailable: ${(it.cause ?: it).javaClass.simpleName}")
        }

        // --- 1. Попытка через прокси (если включен) ---
        if (USE_PROXY) {
            for (attempt in 1..3) {
                try {
                    if (!catCookies) {
                        try {
                            http.newCall(reqBuilder("$BASE/").get().build()).execute().use { collectCookies(it) }
                            catCookies = true
                        } catch (_: Exception) {}
                    }
                    http.newCall(reqBuilder(url, extra = mapOf("X-Requested-With" to "XMLHttpRequest")).get().build())
                        .execute().use { resp ->
                            collectCookies(resp)
                            val body = resp.body?.string() ?: ""
                            if (body.contains("shortstory")) return body
                            lastErr = "code=${resp.code} len=${body.length}"
                        }
                } catch (e: Throwable) {
                    lastErr = e.javaClass.simpleName + ": " + e.message?.take(60)
                    android.util.Log.w("FilmixApi", "category proxy /$path try$attempt: $lastErr")
                }
                Thread.sleep(600)
            }
        }

        // --- 2. Фолбэк: прямое соединение ---
        val directUrl = if (path.startsWith("http")) path else "$BASE/$path"
        for (attempt in 1..3) {
            try {
                if (!catCookies) {
                    try {
                        http.newCall(reqBuilder(directUrl).get().build()).execute().use { collectCookies(it) }
                        catCookies = true
                    } catch (_: Exception) {}
                }
                http.newCall(reqBuilder(directUrl, extra = mapOf("X-Requested-With" to "XMLHttpRequest")).get().build())
                    .execute().use { resp ->
                        collectCookies(resp)
                        val body = resp.body?.string() ?: ""
                        if (body.contains("shortstory")) return body
                        lastErr = "code=${resp.code} len=${body.length}"
                    }
            } catch (e: Throwable) {
                lastErr = e.javaClass.simpleName + ": " + e.message?.take(60)
                // T8: полный стек NPE после ECH dial — диагностика моста чтения uTLS
                android.util.Log.w("FilmixApi", "category direct /$path try$attempt: $lastErr", e)
            }
            Thread.sleep(600)
        }

        // --- 3. Фолбэки: filmix.biz (SNI=его же ECH-конфиг — гипотеза T8 про
        // authority-несоответствие) и filmix.my ---
        for (mirror in listOf("filmix.biz", "filmix.my")) {
            val myUrl = if (path.startsWith("http")) path.replace("filmix.gg", mirror) else "https://$mirror/$path"
            for (attempt in 1..2) {
                try {
                    http.newCall(reqBuilder(myUrl, extra = mapOf("X-Requested-With" to "XMLHttpRequest")).get().build())
                        .execute().use { resp ->
                            collectCookies(resp)
                            val body = resp.body?.string() ?: ""
                            if (body.contains("shortstory")) return body
                            lastErr = "[$mirror] code=${resp.code} len=${body.length}"
                        }
                } catch (e: Throwable) {
                    lastErr = "[$mirror] " + e.javaClass.simpleName + ": " + e.message?.take(60)
                    android.util.Log.w("FilmixApi", "category $mirror /$path try$attempt: $lastErr")
                }
                Thread.sleep(600)
            }
        }

        android.util.Log.w("FilmixApi", "category /$path failed all attempts: $lastErr")
        filmixDead = true
        return ""
    }

    private fun parseCategory(body: String, out: MutableList<RezkaItem>, seen: MutableSet<Int>) {
        if (body.isEmpty()) return
        for (art in body.split("<article class=\"shortstory").drop(1)) {
            val id = Regex("""data-id="(\d+)"""").find(art)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (!seen.add(id)) continue
            // 18.12: filmix добавил сегмент жанра в URL (/film/drama/188584-...html) — делаем его опциональным
            val url = Regex("""href="(https://filmix\.[a-z]+/(?:film|seria)(?:/[a-z0-9-]+)?/\d+-[^"]+\.html)"""").find(art)?.groupValues?.get(1) ?: continue
            val poster = Regex("""href="(https://thumbs\.filmix\.[a-z]+/posters/[^"]+/orig/[^"]+)"""").find(art)?.groupValues?.get(1)
                ?: Regex("""src="(https://thumbs\.filmix\.[a-z]+/posters/[^"]+)"""").find(art)?.groupValues?.get(1) ?: ""
            // Шаблон Filmix прячет имя фильма даже под логином — если в h2 пусто,
            // заголовок собираем из slug'а URL.
            val raw = Regex("""<h2 class="name"[^>]*>.*?<a[^>]*>([^<]{3,120})</a>""", RegexOption.DOT_MATCHES_ALL)
                .find(art)?.groupValues?.get(1)?.trim() ?: ""
            val title = if (raw.isNotBlank() && raw.any { it in 'а'..'я' || it in 'А'..'Я' }) raw.take(80)
                else slugToRuTitle(url.substringAfterLast('/')).take(80)
            out.add(RezkaItem(title.ifBlank { url }, url, proxyPoster(poster)))
            if (out.size >= 32) return
        }
    }

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")

    // ---------- HTTP с ретраями (503/429 -> backoff) ----------

    // Cloudflare-челлендж / пустой 200 — типичный сбой с stick (проверено 17.12):
    // вместо данных приходит challenge-страница или пустое тело.
    private val CF_MARKERS = listOf("challenge-platform", "cf_chl_opt", "Just a moment", "checking your browser")

    private fun suspicious(body: String): Boolean =
        body.isBlank() || CF_MARKERS.any { body.contains(it, true) }

    // Те же пути на резервном зеркале (filmix.my) — failover при SSL/челленджах.
    private fun mirrorVariants(url: String): List<String> =
        if (url.startsWith(BASE)) listOf(url) + SITE_MIRRORS.filter { it != BASE }.map { url.replaceFirst(BASE, it) }
        else listOf(url)

    private fun postForm(url: String, body: String, referer: String? = null,
                         extra: Map<String, String> = emptyMap()): String {
        var lastErr: java.io.IOException? = null
        for (mUrl in mirrorVariants(url)) {
            val mReferer = referer?.replaceFirst(BASE, mUrl)
            repeat(2) { attempt ->
                try {
                    val ct = extra["Content-Type"] ?: "application/x-www-form-urlencoded; charset=UTF-8"
                    val req = reqBuilder(mUrl, mReferer, extra)
                        .post(body.toByteArray().toRequestBody(ct.toMediaTypeOrNull()))
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val code = resp.code
                        if (code != 200) android.util.Log.i("FilmixApi", "HTTP $code: $mUrl")
                        // Фиксация (Advice Астры 18.12): 403/503 на CF — это ОТКАЗ НА HTTP-УРОВНЕ,
                        // handshake при этом прошёл. Не смешивать с TLS-блокировкой в diagnose.
                        if (code == 403 || code == 503) android.util.Log.w("FilmixApi",
                            "HTTP $code — CF edge rejected at HTTP level (TLS handshake OK, не проблема ClientHello): $mUrl")
                        if (code == 503 || code == 429) { Thread.sleep(2000L + attempt * 2000L); return@repeat }
                        val text = resp.body?.string() ?: ""
                        collectCookies(resp)
                        if (!suspicious(text)) return text
                        android.util.Log.w("FilmixApi", "suspicious 200 (len=${text.length}) from $mUrl, retrying")
                        Thread.sleep(1500L)
                    }
                } catch (e: java.io.IOException) {
                    android.util.Log.w("FilmixApi", "postForm ${e.javaClass.simpleName} on $mUrl: ${e.message?.take(60)}")
                    lastErr = e
                    if (attempt == 0) Thread.sleep(2000L)
                }
            }
        }
        throw lastErr ?: java.io.IOException("retries exhausted: $url")
    }

    // ---------- Логин DLE (fallback) ----------

    private fun login(warmUrl: String? = null): Boolean {
        if (loggedIn) return true
        val login = SecureCredentials.login("filmix")
        val password = SecureCredentials.password("filmix")
        if (login.isBlank() || password.isBlank()) return false
        val data = "login_name=${URLEncoder.encode(login, "UTF-8")}&login_password=${URLEncoder.encode(password, "UTF-8")}&login=submit"
        repeat(2) {
            try {
                // Тёплый GET страницы поста перед логином: на stick без security-куок
                // (x-a-key/minotaurs) user_auth.php отвечает 503/пусто (проверено 17.12).
                if (warmUrl != null) { try { http.newCall(reqBuilder(warmUrl).get().build()).execute().use { collectCookies(it) } } catch (_: Exception) {} }
                // Старые dle_* куки заставляют user_auth.php отвечать 200 с пустым телом
                // (сервер считает сессию существующей). Чистим перед логином.
                listOf("dle_password", "dle_user_id", "dle_hash", "remember_me").forEach { cookies.remove(it) }
                android.util.Log.i("FilmixApi", "login cookies: ${cookies.keys.joinToString()}")
                val req = reqBuilder("$BASE/engine/ajax/user_auth.php", warmUrl ?: "$BASE/",
                    mapOf("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"))
                    .post(data.toByteArray().toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaTypeOrNull()))
                    .build()
                var code = 0; var body = ""
                http.newCall(req).execute().use { resp ->
                    code = resp.code
                    body = resp.body?.string() ?: ""
                    collectCookies(resp)
                }
                android.util.Log.i("FilmixApi", "login: code=$code len=${body.length} body=${body.take(80)}")
                if (body.contains("AUTHORIZED", true)) { loggedIn = true; return true }
            } catch (e: Throwable) {
                android.util.Log.w("FilmixApi", "login attempt: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            }
            Thread.sleep(2000)
        }
        return false
    }

    // ---------- player-data ----------

    private fun pageUrlFor(postId: Int): String {
        pageCache[postId]?.let { return it }
        return "$BASE/film/x/$postId-x.html"
    }

    /**
     * Возвращает video-переводы: name -> склеенная #2-строка.
     * Раскладка #2 рандомизируется сервером на каждый запрос: best-of-3 попыток,
     * оставляем результат с минимумом декод-ошибок ( errs считается выше, по decoded ).
     */
    private fun playerDataDecoded(postId: Int): Map<String, String?> {
        val pageUrl = pageUrlFor(postId)
        // Сначала пробуем гостем: логин на слабом stick может висеть минутами,
        // а у части постов player-data отдаётся и без логина.
        var best: Map<String, String?>? = null
        var bestErrs = Int.MAX_VALUE
        var loginTried = false // не более одного логина на вызов — иначе 429 от Filmix
        for (attempt in 0..2) {
            try {
                http.newCall(reqBuilder(pageUrl).get().build()).execute().use { collectCookies(it) } // warm-up
                var vid: JSONObject? = null
                for (inner in 0..3) {
                    val body = postForm("$BASE/api/movies/player-data?t=" + System.currentTimeMillis(),
                        "post_id=$postId&showfull=true", referer = pageUrl,
                        extra = mapOf("X-Requested-With" to "XMLHttpRequest", "Accept" to "application/json"))
                    val obj = if (body.trimStart().startsWith("{")) JSONObject(body) else null
                    if (obj == null) {
                        if (!loggedIn) login()
                        continue
                    }
                    if (obj.optString("type") != "success") break
                    val v = obj.optJSONObject("message")?.optJSONObject("translations")?.opt("video")
                    if (v is JSONObject && v.length() > 0) { vid = v; break }
                    // пусто: если ещё не залогинены — логинимся один раз и продолжаем
                    if (!loggedIn && !loginTried) {
                        loginTried = true
                        android.util.Log.i("FilmixApi", "player-data пусто как гость -> пробую логин")
                        if (login(pageUrl)) Thread.sleep(500)
                        else Thread.sleep(3000)
                    }
                    Thread.sleep(1500) // пусто — сессия ещё не тёплая
                }
                if (vid == null) continue
                // decode all
                val names = vid.keys()
                val map = LinkedHashMap<String, String?>()
                var errs = 0
                while (names.hasNext()) {
                    val name = names.next()
                    val raw = vid.opt(name)
                    val s = when (raw) {
                        is org.json.JSONArray -> (0 until raw.length()).joinToString("") { raw.optString(it) }
                        else -> raw?.toString() ?: ""
                    }
                    val dec = if (s.startsWith("#2")) decodeBest(s) else s
                    if (dec == null) errs++
                    map[name] = dec
                }
                if (errs < bestErrs) { bestErrs = errs; best = map }
                if (errs == 0) break
                Thread.sleep(1000)
            } catch (e: Throwable) {
                android.util.Log.w("FilmixApi", "playerData $postId attempt$attempt: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            }
        }
        val res = best
        android.util.Log.i("FilmixApi", "player-data $postId: ${res?.size ?: 0} translations, errs=$bestErrs")
        return res ?: emptyMap()
    }

    /** Манифест .txt для сериала (тоже #2-обфусцирован). */
    private fun fetchManifest(url: String, referer: String): String? {
        return try {
            val body = http.newCall(reqBuilder(url, referer).get().build()).execute().use { resp ->
                collectCookies(resp)
                resp.body?.string()?.trim() ?: ""
            }
            decodeBest(body)
        } catch (e: Throwable) {
            android.util.Log.w("FilmixApi", "manifest failed: ${e.javaClass.simpleName}")
            null
        }
    }

    // ---------- Парсеры ----------

    private val FILE_RE = Regex("""\[([^\]]+)\]([^\s,\[]+)""")

    private fun parseFileField(raw: String): List<StreamQuality> {
        val out = mutableListOf<StreamQuality>()
        for (mt in FILE_RE.findAll(raw)) {
            val label = mt.groupValues[1].trim()
            val url = mt.groupValues[2].trim()
            if (url.isEmpty()) continue
            val q = labelToQuality(label) ?: continue
            out.add(StreamQuality("${q}p", url))
        }
        return out
    }

    private fun labelToQuality(label: String): Int? {
        val norm = label.uppercase()
        if (norm.contains("4K") || norm.contains("UHD")) return 2160
        val digits = Regex("\\d+").find(norm)?.value ?: return null
        return digits.toIntOrNull()
    }

    // ---------- Мобильное API v2 (filmixapp.cyou) ----------

    /** id из мобильного поиска — отдельное адресное пространство (не путать с site-id). */
    private val mobileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val mobilePostCache = java.util.concurrent.ConcurrentHashMap<Int, org.json.JSONObject>()

    private fun mobileGet(path: String, extra: Map<String, String> = emptyMap()): String {
        val q = StringBuilder()
        for ((k, v) in MOBILE_DEV + extra) {
            if (q.isNotEmpty()) q.append('&')
            q.append(k).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        // T18: не-браузерный UA (см. MOBILE_UA) — иначе API вернёт пустой «веб-вариант».
        val req = Request.Builder().url("$MOBILE_API/$path?$q").header("User-Agent", MOBILE_UA).build()
        // T18: один повтор на 5xx — API нестабилен на отдельных запросах
        // (напр. search «Игра перстней» -> стабильный 500, соседние — 200); без повтора
        // playback валялся бы выборочно.
        var resp = httpPlain.newCall(req).execute()
        if (resp.code >= 500) {
            resp.close()
            resp = httpPlain.newCall(req).execute()
        }
        resp.use { r ->
            if (!r.isSuccessful) throw java.io.IOException("mobile $path: HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun mobileSearch(query: String): List<FilmixItem> {
        val arr = org.json.JSONArray(mobileGet("search", mapOf("story" to query)))
        val out = mutableListOf<FilmixItem>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optInt("id")
            if (id <= 0) continue
            val title = o.optString("title").ifBlank { slugToRuTitle(o.optString("alt_name")) }
            val section = if (o.optInt("section") == 7) 7 else 1
            mobileIds.add(id)
            // T21/R1: пустой post_url -> синтетика (иначе клик по карточке сломан структурно)
            val postUrl = o.optString("post_url").ifBlank { synthItemUrl(id, section) }
            out.add(FilmixItem(id, title, o.optInt("year"), section, postUrl, o.optString("poster")))
        }
        return out
    }

    private fun mobilePost(postId: Int): org.json.JSONObject? {
        mobilePostCache[postId]?.let { return it }
        return try {
            val o = org.json.JSONObject(mobileGet("post/$postId"))
            mobilePostCache[postId] = o
            o
        } catch (e: Throwable) {
            android.util.Log.w("FilmixApi", "mobile post $postId: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    // ---------- T18: плейсхолдеры качеств в ссылках мобильного API ----------
    // Фильм: кортеж _[2160,,1080,720,480,].mp4 (go-filmix models/quality.go,
    // qualitiesRe = _\[([0-9,]+)\]\.mp4); сериал: _%s.mp4. Сырой кортеж/%s даёт на CDN
    // 404/400 — проверено живьём 19.12: raw -> 404 nginx; _480.mp4 -> 206 video/mp4 (ftyp isom).

    private val MOBILE_QUALITIES_RE = Regex("""_\[([0-9,]+)\]\.mp4""")

    /** go-filmix models.ParseQualities: список качеств из кортежа в ссылке (пустые позиции — пропуск). */
    fun parseQualities(link: String): List<Int> {
        val m = MOBILE_QUALITIES_RE.find(link) ?: return emptyList()
        return m.groupValues[1].split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }
    }

    /** go-filmix models.ApplyQuality: кортеж (или %s) -> _<q>.mp4; ни того, ни другого — ссылка без изменений. */
    fun applyQuality(link: String, q: Int): String =
        if (MOBILE_QUALITIES_RE.containsMatchIn(link)) MOBILE_QUALITIES_RE.replace(link) { "_$q.mp4" }
        else link.replace("_%s.mp4", "_$q.mp4")

    /** Семантика go-filmix models.PickBest: всё, что влезает в кап (по убыванию); пусто — ничего не годится. */
    fun qualitiesWithinCap(link: String, cap: Int): List<Int> =
        parseQualities(link).filter { it <= cap }.sortedDescending()

    /** T18: качества эпизода из playlist сериала с guest-капом; пусто => эпизод не годен (не провоцируем превью). */
    fun parseEpisodeQualities(quals: org.json.JSONArray?, link: String): List<StreamQuality> {
        val out = mutableListOf<StreamQuality>()
        if (quals != null) {
            for (qi in 0 until quals.length()) {
                val q = quals.optInt(qi)
                if (q in 1..GUEST_QUALITY_CAP) out.add(StreamQuality("${q}p", applyQuality(link, q)))
            }
        } else if ("%s" !in link) {
            out.add(StreamQuality("auto", link))
        }
        return out
    }

    /** Фильм: mobile player_links.movie. T18: кортеж -> _<q>.mp4, гостевой кап 480p. */
    private fun fetchMovieMobile(postId: Int): List<MovieTranslation> {
        val post = mobilePost(postId) ?: return emptyList()
        val arr = post.optJSONObject("player_links")?.optJSONArray("movie") ?: return emptyList()
        val out = parseMovieTranslations(arr)
        android.util.Log.i("FilmixApi", "movie $postId (mobile): ${out.size} translations")
        return out
    }

    /** T18: парсинг player_links.movie — тестируемый шов (фикстуры без сети). */
    fun parseMovieTranslations(arr: org.json.JSONArray): List<MovieTranslation> {
        val out = mutableListOf<MovieTranslation>()
        for (i in 0 until arr.length()) {
            val tr = arr.getJSONObject(i)
            val link = tr.optString("link")
            if (link.isBlank()) continue
            val name = tr.optString("translation").ifBlank { "Перевод ${i + 1}" }
            val capped = qualitiesWithinCap(link, GUEST_QUALITY_CAP)
            val qlist = when {
                capped.isNotEmpty() -> capped.map { StreamQuality("${it}p", applyQuality(link, it)) }
                // Ни кортежа, ни %s — ссылка уже финальная (go-filmix: "returned unchanged").
                !MOBILE_QUALITIES_RE.containsMatchIn(link) && "%s" !in link -> listOf(StreamQuality("auto", link))
                // Кортеж есть, но под guest-кап ничего не годится (напр. _[2160,,,,,]) -> перевод
                // пропускаем: 720p+ у гостя = превью/минутка-заглушка (T3/T4), плеер не провоцируем.
                else -> emptyList()
            }
            if (qlist.isNotEmpty()) out.add(MovieTranslation(name, qlist))
        }
        return out
    }

    /** Сериал: mobile playlist — {сезон: {перевод: {эпизод: {link с %s, qualities}}}}. */
    private fun fetchSeriesMobile(postId: Int): org.json.JSONObject? =
        mobilePost(postId)?.optJSONObject("player_links")?.optJSONObject("playlist")

    private fun fetchSeriesTranslationsMobile(postId: Int): List<String> {
        val pl = fetchSeriesMobile(postId) ?: return emptyList()
        val names = LinkedHashSet<String>()
        for (sk in pl.keys().asSequence()) {
            val season = pl.optJSONObject(sk) ?: continue
            for (tk in season.keys().asSequence()) names.add(tk)
        }
        return names.toList()
    }

    private fun fetchSeriesEpisodesMobile(postId: Int, translation: String): List<SeriesEpisode> {
        val pl = fetchSeriesMobile(postId) ?: return emptyList()
        val out = mutableListOf<SeriesEpisode>()
        for (sk in pl.keys().asSequence()) {
            val seasonNum = sk.toIntOrNull() ?: continue
            val season = pl.optJSONObject(sk) ?: continue
            val tr = season.optJSONObject(translation) ?: continue
            for (ek in tr.keys().asSequence()) {
                val ep = tr.optJSONObject(ek) ?: continue
                val link = ep.optString("link")
                if (link.isBlank()) continue
                val epNum = ek.toIntOrNull() ?: (out.size + 1)
                // T18: guest-кап — 720p+ из playlist = «короткие превью»; пусто после фильтра
                // => эпизод пропускаем (лучше явный отказ T17, чем минутка-заглушка в плеере).
                val qlist = parseEpisodeQualities(ep.optJSONArray("qualities"), link)
                if (qlist.isEmpty()) continue
                out.add(SeriesEpisode(seasonNum, epNum, "Серия $epNum", qlist))
            }
        }
        android.util.Log.i("FilmixApi", "series $postId (mobile) [$translation]: ${out.size} episodes")
        return out
    }

    // ---------- Публичное API ----------

    /** Фильм: список переводов с качествами. */
    fun fetchMovie(postId: Int): List<MovieTranslation> {
        if (postId in mobileIds) {
            // T18: mobile-ссылки ЖИВЫ (кортеж -> _<q>.mp4 + не-браузерный UA, проверено 206 video/mp4).
            // Пустой результат = дорожек под guest-кап нет ИЛИ API вернул «веб-вариант» (см. MOBILE_UA).
            val mob = fetchMovieMobile(postId)
            if (mob.isNotEmpty()) return mob
            android.util.Log.w("FilmixApi", "movie $postId (mobile): потоков нет (дорожек под кап ${GUEST_QUALITY_CAP}p нет или пустой вариант API)")
            return emptyList() // явный отказ -> T17-сообщение, а не тишина
        }
        val pageUrl = pageUrlFor(postId)
        val out = mutableListOf<MovieTranslation>()
        for ((name, dec) in playerDataDecoded(postId)) {
            if (dec == null) continue
            val trimmed = dec.trim()
            val qualities = when {
                trimmed.startsWith("[") -> parseFileField(trimmed)
                trimmed.startsWith("http") -> {
                    // фильм-манифест: берём первый сезон
                    val pl = fetchManifest(trimmed, pageUrl)
                    if (pl != null) {
                        try {
                            val arr = org.json.JSONArray(pl)
                            if (arr.length() > 0) parseFileField(arr.getJSONObject(0).optString("file")) else emptyList()
                        } catch (e: Throwable) { emptyList() }
                    } else emptyList()
                }
                else -> emptyList()
            }
            if (qualities.isNotEmpty()) out.add(MovieTranslation(name, qualities))
        }
        android.util.Log.i("FilmixApi", "movie $postId: ${out.size} translations: " +
            out.joinToString { "${it.name}=[${it.qualities.joinToString { q -> q.quality }}]" })
        return out
    }

    /** Сериал: имена переводов. */
    fun fetchSeriesTranslations(postId: Int): List<String> {
        if (postId in mobileIds) {
            val names = fetchSeriesTranslationsMobile(postId)
            if (names.isNotEmpty()) return names
        }
        return playerDataDecoded(postId).filter { it.value != null }.keys.toList()
    }

    /** Сериал: эпизоды выбранного перевода (перевод = http-манифест -> JSON плейлист). */
    fun fetchSeriesEpisodes(postId: Int, translation: String): List<SeriesEpisode> {
        if (postId in mobileIds) {
            val mob = fetchSeriesEpisodesMobile(postId, translation)
            if (mob.isNotEmpty()) return mob
        }
        val pageUrl = pageUrlFor(postId)
        val dec = playerDataDecoded(postId)[translation] ?: return emptyList()
        val trimmed = dec.trim()
        if (!trimmed.startsWith("http") || ".txt" !in trimmed) return emptyList()
        val pl = fetchManifest(trimmed, pageUrl) ?: return emptyList()
        val out = mutableListOf<SeriesEpisode>()
        try {
            val arr = org.json.JSONArray(pl)
            for (si in 0 until arr.length()) {
                val season = arr.getJSONObject(si)
                val sNum = Regex("\\d+").find(season.optString("title"))?.value?.toIntOrNull() ?: (si + 1)
                val folder = season.optJSONArray("folder") ?: continue
                for (ei in 0 until folder.length()) {
                    val ep = folder.getJSONObject(ei)
                    val epId = ep.optString("id") // s1e3
                    val epNum = Regex("e(\\d+)$").find(epId)?.groupValues?.get(1)?.toIntOrNull()
                        ?: (ei + 1)
                    val quals = parseFileField(ep.optString("file"))
                    if (quals.isNotEmpty())
                        out.add(SeriesEpisode(sNum, epNum, ep.optString("title", "Серия $epNum"), quals))
                }
            }
        } catch (e: Throwable) {
            android.util.Log.w("FilmixApi", "series parse failed: ${e.javaClass.simpleName}")
        }
        android.util.Log.i("FilmixApi", "series $postId [$translation]: ${out.size} episodes")
        return out
    }

    /** Жадный реверс-транслит Rezka-стиля: "Rokki Eto Ya" -> "рокки это я". */
    fun translitToRu(s: String): String {
        val multi = listOf(
            "shch" to "щ", "tsya" to "ться", "sya" to "сья", "zya" to "зья",
            "zhyo" to "жьо", "shha" to "ща",
            "zh" to "ж", "kh" to "х", "ts" to "ц", "ch" to "ч", "sh" to "ш",
            "ya" to "я", "yu" to "ю", "yo" to "ё", "ie" to "е", "eto" to "это",
            "yy" to "ый", "iy" to "ий", "aya" to "ая", "oye" to "ое"
        )
        val single = mapOf(
            'a' to "а", 'b' to "б", 'v' to "в", 'g' to "г", 'd' to "д", 'e' to "е",
            'z' to "з", 'i' to "и", 'y' to "й", 'k' to "к", 'l' to "л", 'm' to "м",
            'n' to "н", 'o' to "о", 'p' to "п", 'r' to "р", 's' to "с", 't' to "т",
            'u' to "у", 'f' to "ф", 'h' to "х", 'w' to "в", 'j' to "дж", 'c' to "к"
        )
        val sb = StringBuilder()
        var i = 0
        val lower = s.lowercase()
        while (i < lower.length) {
            var matched = false
            for ((k, v) in multi) {
                if (lower.startsWith(k, i)) {
                    // если исходная заглавная — капим весь результат правила
                    sb.append(if (s[i].isUpperCase()) v.replaceFirstChar { it.uppercase() } else v)
                    i += k.length; matched = true; break
                }
            }
            if (matched) continue
            val ch = lower[i]
            val rep = single[ch]
            if (rep != null) {
                sb.append(if (s[i].isUpperCase()) rep.uppercase() else rep)
            } else {
                sb.append(s[i])
            }
            i++
        }
        return sb.toString()
    }

    /**
     * Лучший кандидат поиска под заголовок (нормализация + вхождение).
     * T21/R2: при равных score — тай-брейк по ожидаемому типу (preferSeries):
     * search() склеивает (movies + series), поэтому точный «Кухня»-фильм (170380)
     * шёл РАНЬШЕ сериала (112528) и bestMatch держал первый score=3 -> «потоков нет».
     * preferSeries=null — старое поведение (первый максимум), для совместимости.
     */
    fun bestMatch(query: String, results: List<FilmixItem>, preferSeries: Boolean? = null): FilmixItem? {
        if (results.isEmpty()) return null
        fun norm(s: String) = s.lowercase().replace(Regex("[^a-zа-яё0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        val q = norm(query)
        var best: FilmixItem? = null
        var bestScore = 0
        for (r in results) {
            val t = norm(r.title)
            val score = when {
                t == q -> 3
                t.startsWith(q) || q.startsWith(t) -> 2
                q.contains(t) -> 1
                else -> 0
            }
            if (score > bestScore) { bestScore = score; best = r; continue }
            if (score == bestScore && score > 0 && preferSeries != null && best != null) {
                val wantSeries = (best.section == 7) == preferSeries
                val candSeries = (r.section == 7) == preferSeries
                if (candSeries && !wantSeries) best = r
            }
        }
        return best ?: results.first()
    }

    /**
     * T21/R1: у мобильных search-элементов нет post_url -> url="" -> карточка в сетке
     * результатов не получает f_direct и DetailActivity уходит в Rezka-путь (смерть T8).
     * Синтетический URL: id уже в mobileIds, а DetailActivity вытаскивает его regex'ом
     * /(\\d{2,7})-[a-z] — «-x»-суффикс достаточно.
     */
    fun synthItemUrl(id: Int, section: Int): String =
        if (section == 7) "https://filmix.gg/seria/${id}-x.html" else "https://filmix.gg/film/${id}-x.html"
}