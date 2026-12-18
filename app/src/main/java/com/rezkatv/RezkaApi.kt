package com.rezkatv

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

object RezkaApi {

    const val BASE = "https://rezka.fi"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    // Зеркала: бэкенд отдаёт ссылки только при совпадении Host с одним из этих
    val MIRRORS = listOf("hdrezka.me", "hdrezka.tv", "hdrezka.ag", "rezka.ag")

    // Зеркала сайта для перебора при блокировке основного по IP (geo-block)
    val SITE_MIRRORS = listOf(
        "https://hdrezka-home.tv",
        "https://rezka.fi",
        "https://hdrezka.me",
        "https://rezka.ag",
        "https://hdrezka.vip",
        // build118: домены hdrezka-семейства (план build118) — больше шансов найти
        // зеркало с живыми жанрами в сетях, где rezka.fi blind и часть зеркал режет TLS
        "https://hdrezka.life",
        "https://rezka.lv",
        "https://hdrezka.so"
    )

    // Пробная карточка: живое зеркало обязано отдавать initCDN, а не премиум-стенку.
    // На rezka.fi все карточки редиректятся на /premium/ (лендинг 21248 байт, initCDN нет).
    val PROBE_PATH = "/animation/adventures/88265-dorohedoro-tv-2-2026.html"

    @Volatile
    var activeBase = BASE
        private set

    /** premium_content из последнего ajax-ответа get_cdn_* — сигнал для StubCheck-классификации (T4.1). */
    @Volatile
    var lastAjaxPremium: Boolean = false

    // === T9 (Advice Астры 18.12): кэш стрим-ответов — ТОЛЬКО в памяти, без персиста.
    // URL могут быть подписаны / привязаны к сессии / быстро истекать, поэтому:
    // TTL 1 минута (Astra UPDATE #5, до замеров на реальном потоке), персист запрещён,
    // при ошибке сети старая ссылка не считается гарантированной.
    private data class CachedStreams(val at: Long, val list: List<StreamQuality>)
    private val streamCache = HashMap<String, CachedStreams>()
    // T9.1 (Astra UPDATE #5): пока нет замеров на РЕАЛЬНОМ потоке — короткий memory-only TTL 1 мин.
    // Когда появится валидный стрим: замерить пригодность на 30с/1м/3м/5м и скорректировать.
    private const val STREAM_TTL_MS = 60_000L
    // Диагностика для замера жизни ссылок (Astra): подпись хостов на ключ, признак смены URL.
    private val lastHostSignatures = HashMap<String, String>()

    private fun urlHostOf(u: String): String =
        try { java.net.URI(u).host ?: "?" } catch (_: Throwable) { u.takeWhile { it != '/' } }

    // T9: tid'ы, которые сервер ЯВНО отверг (success=false). Только явные отказы;
    // сетевые ошибки tid не помечают. In-memory, живут до конца сессии приложения.
    private val badTids = HashMap<Long, MutableSet<Int>>()

    fun isBadTid(postId: Long, tid: Int): Boolean = badTids[postId]?.contains(tid) == true

    // Astra UPDATE #6.2: one-shot sanitized dump ajax-JSON (debug-сборки). Структура + типы;
    // чувствительные ключи (url/token/cookie/auth/session/key) -> наличие + тип/длина.
    // УДАЛИТЬ диагностический код после проверки.
    private val ajaxDumped = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun typeLen(v: Any?): String = when (v) {
        null -> "null"
        is String -> "str:len=${v.length}"
        is org.json.JSONArray -> "arr:len=${v.length()}"
        is JSONObject -> "obj:keys=" + v.keys().asSequence().toList()
        else -> v.javaClass.simpleName
    }
    private fun sanitizeJson(v: Any?, depth: Int): String {
        if (depth > 4) return "…"
        return when (v) {
            null -> "null"
            is Boolean, is Number -> v.toString()
            is String -> if (v.length > 40) "\"" + v.take(40) + "…len=" + v.length + "\"" else "\"" + v + "\""
            is JSONObject -> v.keys().asSequence().joinToString(",", "{", "}") { k ->
                val sv = v.opt(k)
                val sensitive = Regex("(?i)(url|token|cookie|auth|session|key)").containsMatchIn(k)
                "\"" + k + "\":" + (if (sensitive) typeLen(sv) else sanitizeJson(sv, depth + 1))
            }
            is org.json.JSONArray -> "[" + (0 until v.length()).joinToString(",") { sanitizeJson(v.opt(it), depth + 1) } + "]"
            else -> v.toString()
        }
    }

    /** T10 (Astra): после ошибки воспроизведения сбрасываем кэш/подписи хостов фильма —
     *  следующий «Смотреть» получает ОДИН свежий ajax-ответ, повторных петель нет. */
    fun invalidateStreams(postId: Long) {
        streamCache.keys.removeIf { it.startsWith("$postId|") }
        lastHostSignatures.keys.removeIf { it.startsWith("$postId|") }
        android.util.Log.i("RezkaTV", "streams invalidated for id=$postId (playback error)")
    }

    private val cookies = HashMap<String, String>()
    private var sessionReady = false

    /** SharedPreferences через ActivityThread (как в diagnoseTls) — для запоминания зеркала */
    private fun appPrefs(): android.content.SharedPreferences? = try {
        val at = Class.forName("android.app.ActivityThread")
        val app = at.getMethod("currentApplication").invoke(null) as? android.app.Application
        app?.getSharedPreferences("rezka_mirror", 0)
    } catch (_: Throwable) { null }

    private fun saveMirror(base: String) {
        try { appPrefs()?.edit()?.putString("mirror", base)?.apply() } catch (_: Throwable) {}
    }

    /** build118: host из base-URL — ключ для genre-blind вердикта в prefs. */
    private fun hostOf(base: String): String =
        try { java.net.URL(base).host } catch (_: Throwable) { base }

    /** build118: зеркала, признанные «жанрово-слепыми» (персистятся между запусками,
     *  чтобы rezka.fi не гонял жанровую проверку каждый старт — план build118 п.2). */
    private fun genreBlindHosts(): Set<String> = try {
        appPrefs()?.getStringSet("genre_blind_hosts", null)?.toSet() ?: emptySet()
    } catch (_: Throwable) { emptySet() }

    private fun markGenreBlind(host: String) {
        try {
            val s = HashSet(genreBlindHosts()); s.add(host)
            appPrefs()?.edit()?.putStringSet("genre_blind_hosts", s)?.apply()
        } catch (_: Throwable) {}
    }

    /** build118: жанровая проверка В ФОНЕ — не блокирует стартовый каталог (план п.3).
     *  Принятое зеркало уже живое и уже активно; здесь лишь уточняем жанры. Если blind —
     *  персистим вердикт и сканируем остальные кандидаты в поисках зеркала с живыми
     *  жанрами (self-heal для сетей, где есть не только rezka.fi). В конце восстанавливаем
     *  сессию на принятом зеркале, чтобы фоновый проб не оставил чужие куки. */
    private fun launchGenreCheck(candidates: List<String>, accepted: String) {
        Thread({
            try {
                Thread.sleep(1500) // даём стартовому каталогу отгрузиться до куки-проб
                if (checkGenreSupport(accepted)) {
                    android.util.Log.i("RezkaTV", "bg genre-check $accepted: категории живые")
                    return@Thread
                }
                markGenreBlind(hostOf(accepted))
                android.util.Log.w("RezkaTV", "bg: $accepted genre-blind -> вердикт персист")
                for (base in candidates) {
                    if (base == accepted) continue
                    try {
                        if (trySession(base) && checkGenreSupport(base)) {
                            activeBase = base; saveMirror(base)
                            android.util.Log.i("RezkaTV", "bg: зеркало с жанрами $base — переключаюсь")
                            return@Thread
                        }
                    } catch (_: Throwable) {}
                }
                // ничего лучше нет — возвращаем сессию на принятое зеркало (чилим куки от проб)
                trySession(accepted); activeBase = accepted
                android.util.Log.w("RezkaTV", "bg: зеркул с жанрами нет — сессия на $accepted")
            } catch (_: Throwable) {}
        }, "genre-check").start()
    }

    // === T3: кэш tid (translator_id) по id фильма.
    // Стена карточки tid не отдаёт, а ajax с tid=0/1 отвечает «Время сессии истекло».
    // Сохраняем tid'ы, полученные с живой карточки, и переиспользуем для стённых.
    // Валидность не гарантируется (tid протухает) — поэтому пробные ошибки ajax
    // не критичны: DetailActivity при провале всё равно уходит в Filmix-фолбэк.
    private val tidCache = HashMap<Long, MutableList<Int>>()
    private var tidCacheLoaded = false

    private fun loadTidCache() {
        if (tidCacheLoaded) return
        tidCacheLoaded = true
        val json = try { appPrefs()?.getString("tid_cache", null) } catch (_: Throwable) { null } ?: return
        try {
            val obj = org.json.JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val id = k.toLongOrNull() ?: continue
                val arr = obj.optJSONArray(k) ?: continue
                val l = ArrayList<Int>()
                for (i in 0 until arr.length()) arr.optInt(i).takeIf { it > 0 }?.let { l.add(it) }
                if (l.isNotEmpty()) tidCache[id] = l
            }
            android.util.Log.i("RezkaTV", "tid cache loaded: ${tidCache.size} записей")
        } catch (_: Throwable) {}
    }

    private fun cacheTids(postId: Long, tids: List<Int>) {
        if (postId <= 0 || tids.isEmpty()) return
        loadTidCache()
        tidCache[postId] = tids.toMutableList()
        try {
            val obj = org.json.JSONObject()
            for ((k, v) in tidCache) {
                val arr = org.json.JSONArray()
                v.forEach { arr.put(it) }
                obj.put(k.toString(), arr)
            }
            appPrefs()?.edit()?.putString("tid_cache", obj.toString())?.apply()
        } catch (_: Throwable) {}
        android.util.Log.i("RezkaTV", "tid cached: $postId -> $tids (всего ${tidCache.size})")
    }

    fun cachedTids(postId: Long): List<Int> {
        loadTidCache()
        return tidCache[postId] ?: emptyList()
    }

    /** true = зеркало отдаёт каталог, но карточки закрыты премиум-стенкой (нет initCDN) */
    @Volatile var wallMode = false

    @Volatile
    private var sslStrategy = 0

    private val CURATED_SUITES = listOf(
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_RSA_WITH_AES_256_GCM_SHA384"
    )

    // ---------- HTTP ----------

    private fun conn(url: String, host: String? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Encoding", "gzip")
        if (host != null) c.setRequestProperty("Host", host)
        if (cookies.isNotEmpty()) {
            c.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        c.connectTimeout = 20000
        c.readTimeout = 25000
        c.instanceFollowRedirects = true
        if (url.startsWith("https") && sslStrategy > 0) {
            try {
                val ctx = javax.net.ssl.SSLContext.getInstance(if (sslStrategy == 3) "TLSv1.2" else "TLS")
                if (sslStrategy == 1) ctx.init(null, null, null)
                if (sslStrategy >= 2) {
                    val tm = object : javax.net.ssl.X509TrustManager {
                        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String?) {}
                        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String?) {}
                        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                    }
                    ctx.init(null, arrayOf(tm), null)
                }
                val base = ctx.socketFactory
                val factory = if (sslStrategy == 1) object : javax.net.ssl.SSLSocketFactory() {
                    override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
                    override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
                    private fun wrap(s: java.net.Socket): java.net.Socket {
                        if (s is javax.net.ssl.SSLSocket) {
                            val curated = CURATED_SUITES.filter { it in s.supportedCipherSuites }
                            if (curated.isNotEmpty()) s.enabledCipherSuites = curated.toTypedArray()
                        }
                        return s
                    }
                    override fun createSocket(): java.net.Socket = wrap(base.createSocket())
                    override fun createSocket(host: String, port: Int): java.net.Socket = wrap(base.createSocket(host, port))
                    override fun createSocket(host: String, port: Int, lh: java.net.InetAddress, lp: Int): java.net.Socket = wrap(base.createSocket(host, port, lh, lp))
                    override fun createSocket(addr: java.net.InetAddress, port: Int): java.net.Socket = wrap(base.createSocket(addr, port))
                    override fun createSocket(addr: java.net.InetAddress, port: Int, la: java.net.InetAddress, lp: Int): java.net.Socket = wrap(base.createSocket(addr, port, la, lp))
                    override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket = wrap(base.createSocket(s, host, port, autoClose))
                } else base
                val https = c as javax.net.ssl.HttpsURLConnection
                https.sslSocketFactory = factory
            } catch (e: Exception) {
                android.util.Log.w("RezkaTV", "ssl config failed", e)
            }
        }
        return c
    }

    private fun readBody(c: HttpURLConnection): String {
        val stream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: throw e }
        val encoding = c.contentEncoding
        val raw = if (encoding != null && encoding.contains("gzip")) GZIPInputStream(stream).readBytes() else stream.readBytes()
        return String(raw, Charsets.UTF_8)
    }

    private fun collectCookies(c: HttpURLConnection) {
        for ((name, values) in c.headerFields) {
            if (name.equals("Set-Cookie", true)) {
                for (v in values) {
                    val kv = v.split(";")[0].trim()
                    val idx = kv.indexOf('=')
                    if (idx > 0) cookies[kv.substring(0, idx)] = kv.substring(idx + 1)
                }
            }
        }
    }

    // ---------- Anubis PoW ----------

    private fun sha256Hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun solveAnubis(html: String, base: String = activeBase) {
        val m = Regex("id=\"anubis_challenge\" type=\"application/json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html) ?: return
        val obj = JSONObject(m.groupValues[1])
        val ch = obj.getJSONObject("challenge")
        val rules = obj.getJSONObject("rules")
        val rd = ch.getString("randomData")
        val diff = rules.optInt("difficulty", 2)
        val cid = ch.getString("id")
        val target = "0".repeat(diff)
        var nonce = 0L
        var h = ""
        while (true) {
            h = sha256Hex(rd + nonce)
            if (h.startsWith(target)) break
            nonce++
        }
        val qs = "id=" + URLEncoder.encode(cid, "UTF-8") +
                "&response=" + h +
                "&nonce=" + nonce +
                "&redir=" + URLEncoder.encode(base + "/", "UTF-8") +
                "&elapsedTime=500"
        val c = conn(base + "/.within.website/x/cmd/anubis/api/pass-challenge?" + qs)
        try { readBody(c) } catch (_: Exception) {}
        collectCookies(c)
    }

    // ---------- Диагностика TLS ----------

    @Volatile private var tlsDiagnosed = false

    fun diagnoseTls() {
        if (tlsDiagnosed) return
        tlsDiagnosed = true
        // Один раз на установку: иначе каждый старт приложения ~2 мин простоя
        val flag = try {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? android.app.Application
            app?.filesDir?.let { java.io.File(it, "tls_diag_done") }
        } catch (_: Throwable) { null }
        if (flag != null && flag.exists()) {
            android.util.Log.i("RezkaTV", "TLS diagnostic уже выполнена, пропускаю")
            return
        }
        fun test(name: String, host: String = "hdrezka-home.tv", cfg: (javax.net.ssl.SSLSocket) -> Unit) {
            try {
                val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
                val tm = object : javax.net.ssl.X509TrustManager {
                    override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>, a: String?) {}
                    override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>, a: String?) {}
                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                }
                ctx.init(null, arrayOf(tm), null)
                val s = ctx.socketFactory.createSocket(host, 443) as javax.net.ssl.SSLSocket
                cfg(s)
                s.soTimeout = 8000
                s.startHandshake()
                val sess = s.session
                android.util.Log.i("RezkaTV", "TLS[$name] OK: ${sess.protocol}/${sess.cipherSuite}")
                s.close()
            } catch (e: Throwable) {
                android.util.Log.w("RezkaTV", "TLS[$name] FAIL: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            }
        }
        fun suites(s: javax.net.ssl.SSLSocket, list: List<String>) {
            s.enabledCipherSuites = list.filter { it in s.supportedCipherSuites }.toTypedArray()
        }
        android.util.Log.i("RezkaTV", "=== TLS DIAGNOSTIC START ===")
        test("default") {}
        test("tls12-only") { it.enabledProtocols = arrayOf("TLSv1.2") }
        test("curated-suites") { suites(it, CURATED_SUITES) }
        test("rsa-keyx-only") { suites(it, listOf("TLS_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_256_GCM_SHA384")) }
        test("no-sni") { val p = it.sslParameters; p.serverNames = emptyList(); it.sslParameters = p }
        test("ecdhe-only") { suites(it, listOf("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256")) }
        test("chacha20") { suites(it, listOf("TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256")) }
        android.util.Log.i("RezkaTV", "=== MIRROR PROBE ===")
        for (m in SITE_MIRRORS) {
            val host = m.removePrefix("https://")
            test("mirror:$host", host) {}
        }
        android.util.Log.i("RezkaTV", "=== TLS DIAGNOSTIC END ===")
        try { flag?.writeText("1") } catch (_: Throwable) {}
    }

    // ---------- Сессия ----------

    @Synchronized
    fun ensureSession() {
        if (sessionReady && cookies.isNotEmpty()) return
        // T12b: диагностика TLS/ECH НЕ блокирует выбор сессии — на свежей установке
        // она выполняла ~90 с (7 тестов + 5 зеркал × 8 с) и убивала 15-секундное
        // окно рендера каталога. Исследование ECH завершено, гоняем её демоном.
        Thread({ try { diagnoseTls() } catch (_: Throwable) {} }, "tls-diag").start()
        val candidates = ArrayList<String>()
        // сохранённое с прошлого запуска — пробуем первым (быстрый старт)
        val saved = try { appPrefs()?.getString("mirror", null) } catch (_: Throwable) { null }
        if (saved != null) candidates.add(saved)
        candidates.add(activeBase)
        for (m in SITE_MIRRORS) if (!candidates.contains(m)) candidates.add(m)
        var lastErr: Throwable? = null
        for (base in candidates) {
            try {
                if (trySession(base)) {
                    // build118 (план п.3): принимаем ПЕРВОЕ живое зеркало сразу — раньше
                    // checkGenreSupport + SSL-таймауты мёртвых зеркал блокировали стартовый
                    // каталог («category '' failed both sources»). Жанры — теперь в фоне.
                    activeBase = base
                    sessionReady = true
                    saveMirror(base)
                    val host = hostOf(base)
                    if (wallMode) android.util.Log.w("RezkaTV", "session OK on $base (wall — каталог живой)")
                    else android.util.Log.i("RezkaTV", "session OK on $base (быстрый старт)")
                    if (host in genreBlindHosts()) {
                        // вердикт уже в prefs — не гоняем проверку заново (план п.2)
                        android.util.Log.w("RezkaTV", "mirror $base: genre-blind (из prefs) — старт без перепроверки")
                    } else {
                        android.util.Log.i("RezkaTV", "mirror $base: жанры проверяю в фоне")
                        launchGenreCheck(candidates, base)
                    }
                    return
                }
                lastErr = java.io.IOException("session rejected on $base")
                android.util.Log.w("RezkaTV", "mirror $base: session rejected (anubis/probe)")
            } catch (e: Throwable) {
                // TLS-отвал: пробуем альтернативные cipher-стратегии прежде чем ронять зеркало
                var ok = false
                if (e is javax.net.ssl.SSLHandshakeException || e.cause is javax.net.ssl.SSLHandshakeException) {
                    for (s in 1..3) {
                        try {
                            val saved = sslStrategy; sslStrategy = s
                            ok = trySession(base)
                            sslStrategy = saved
                            if (ok) {
                                android.util.Log.i("RezkaTV", "mirror $base: SSL OK со стратегией $s")
                                break
                            }
                        } catch (e2: Throwable) {
                            android.util.Log.w("RezkaTV", "mirror $base strategy=$s: ${e2.javaClass.simpleName}")
                        } finally { sslStrategy = 0 }
                    }
                }
                if (ok) {
                    activeBase = base
                    sessionReady = true
                    saveMirror(base)
                    android.util.Log.i("RezkaTV", "session OK on $base (fallback ssl)")
                    if (hostOf(base) !in genreBlindHosts()) launchGenreCheck(candidates, base)
                    return
                }
                lastErr = e
                android.util.Log.w("RezkaTV", "mirror $base failed: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            }
        }
        // build118: живых зеркал не нашлось. Раньше здесь был жанрово-слепой/wall
        // fallback — теперь первое живое принимается сразу в цикле (возврат внутри),
        // так что до сюда доходит только полный провал перебора.
        sessionReady = false
        throw RuntimeException("all mirrors failed", lastErr)
    }

    /** HTML главной страницы последнего успешного trySession — для сверки жанров (UI#4). */
    private var sessionHomeHtml = ""

    private fun trySession(base: String): Boolean {
        cookies.clear()
        wallMode = false
        var c = conn(base + "/")
        var html = readBody(c)
        collectCookies(c)
        if (html.contains("anubis_challenge")) {
            solveAnubis(html, base)
            c = conn(base + "/")
            html = readBody(c)
            collectCookies(c)
        }
        sessionHomeHtml = html
        // логин (тихо, если не выйдет)
        try {
            val lc = conn(base + "/ajax/login/")
            lc.requestMethod = "POST"
            lc.doOutput = true
            lc.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            lc.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            val body = "login_name=" + URLEncoder.encode(SecureCredentials.login("rezka"), "UTF-8") +
                    "&login_password=" + URLEncoder.encode(SecureCredentials.password("rezka"), "UTF-8") +
                    "&login_not_save="
            lc.outputStream.write(body.toByteArray())
            readBody(lc)
            collectCookies(lc)
        } catch (_: Exception) {}
        if (html.contains("anubis_challenge")) return false
        // Проба карточки: зеркало считается рабочим только если отдаёт живую карточку с initCDN.
        // Иначе (премиум-стенка rezka.fi) — отказ, чтобы ensureSession пошёл дальше по списку.
        try {
            val pc = conn(base + PROBE_PATH)
            val page = readBody(pc)
            collectCookies(pc)
            val hasInit = page.contains("initCDN")
            android.util.Log.i("RezkaTV", "probe $base: len=${page.length} initCDN=$hasInit")
            if (!hasInit) {
                val code = try { pc.responseCode } catch (_: Exception) { -1 }
                if (code == 404) {
                    android.util.Log.w("RezkaTV", "probe $base: 404 (фильма нет на этом зеркале), но пропускаем")
                    return true
                }
                // Премиум-стенка: карточка не рендерится, но каталог живой — принимаем сессию
                // в режиме «стены», DetailActivity сам переключится на Filmix.
                wallMode = true
                android.util.Log.w("RezkaTV", "probe $base: PREMIUM WALL (no initCDN), принимаю как источник каталога")
                return true
            }
            wallMode = false
            return true
        } catch (e: Exception) {
            android.util.Log.w("RezkaTV", "probe $base failed: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            return false
        }
    }

    private fun rewriteToActive(url: String): String {
        val h = try { URL(url).host } catch (_: Exception) { return url }
        val ah = try { URL(activeBase).host } catch (_: Exception) { return url }
        if (h == ah) return url
        return activeBase + url.substringAfter(h)
    }

    private fun get(url: String): String {
        ensureSession()
        val realUrl = rewriteToActive(url)
        var c = conn(realUrl)
        var body = readBody(c)
        collectCookies(c)
        if (body.contains("anubis_challenge")) {
            solveAnubis(body, activeBase)
            c = conn(realUrl)
            body = readBody(c)
            collectCookies(c)
        }
        return body
    }

    // ---------- Каталог ----------

    private val ITEM_RE = Regex("<a[^>]+href=\"(https?://[^/\"]+/(?:films|series|animation|cartoons|tv|film)/[^\"]+\\.html)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
    private val IMG_RE = Regex("<img[^>]+src=\"([^\"]+)\"")
    private val DATA_IMG_RE = Regex("""data-(?:lazy-)?src="([^"]+)"""")
    private val ALT_TITLE_RE = Regex("""alt="Смотреть\s+(.+?)\s+онлайн""")
    private val TITLE_FROM_NAME_RE = Regex("""/(?:\d+)-([a-z0-9\-]+?)(?:-\d{4})?(?:-latest)?\.html""")

    private fun parseItems(html: String): List<RezkaItem> {
        val seen = HashSet<String>()
        val out = mutableListOf<RezkaItem>()
        for (m in ITEM_RE.findAll(html)) {
            val url = m.groupValues[1]
            if (!seen.add(url)) continue
            val inner = m.groupValues[2]
            // постер: src или ленивый data-src; протокол-относительные -> https
            val imgRaw = IMG_RE.find(inner)?.groupValues?.get(1)
                ?: DATA_IMG_RE.find(inner)?.groupValues?.get(1) ?: ""
            val img = if (imgRaw.startsWith("//")) "https:" + imgRaw else imgRaw
            // название: русское из alt-атрибута, иначе слаг URL -> кириллица
            val slug = titleFromUrl(url)
            val ru = ALT_TITLE_RE.find(inner)?.groupValues?.get(1)?.trim()
            val title = when {
                !ru.isNullOrBlank() && ru.length <= 100 -> ru
                slug.any { it.isUpperCase() } && Regex("[A-Za-z]{2}").containsMatchIn(slug) ->
                    FilmixApi.translitToRu(slug)
                else -> slug
            }
            out.add(RezkaItem(title, url, img))
            if (out.size == 1) android.util.Log.i("RezkaTV", "card1: title='$title' img='$img'")
            if (out.size >= 40) break
        }
        return out
    }

    private fun titleFromUrl(url: String): String {
        val name = TITLE_FROM_NAME_RE.find(url)?.groupValues?.get(1) ?: return url
        return name.split("-").joinToString(" ") { w ->
            if (w.isEmpty()) "" else w.replaceFirstChar { it.uppercase() }
        }
    }

    /** Сигнатура карточек главной страницы — для детекции «жанр == главная» (UI#4). */
    @Volatile private var homeSignature: Set<String>? = null

    /** UI#4: есть ли у зеркала живые жанровые страницы? Карточки /comedy/ должны
     *  отличаться от карточек главной; пустой или совпадающий набор = зеркало
     *  «жанрово-слепое» (лендинг/стена типа rezka.fi редиректит жанры на главную). */
    private fun checkGenreSupport(base: String): Boolean {
        return try {
            // UI#4 fix: сравниваем ДВЕ РАЗНЫЕ жанровые страницы между собой —
            // лендинги типа rezka.fi отдают одну и ту же страницу на все пути,
            // а главная на момент сессии может отдавать стену (0 карточек) и
            // сравнивать с ней не с чем. genre-vs-genre не зависит от главной.
            val comedy = parseItems(get(base + "/comedy/"))
            val action = parseItems(get(base + "/action/"))
            val cU = comedy.map { it.url }.toSet()
            val aU = action.map { it.url }.toSet()
            // доп. сигнал: если жанр совпал с главной (когда она парсится) — тоже blind
            val hU = homeSignature
            val homeSame = hU != null && hU.isNotEmpty() && (cU == hU || aU == hU)
            val blind = (cU.isEmpty() && aU.isEmpty()) || (cU.isNotEmpty() && cU == aU) || homeSame
            android.util.Log.i("RezkaTV", "genre check $base: comedy=${cU.size}, action=${aU.size}, blind=$blind")
            !blind
        } catch (e: Throwable) {
            // проверку не удалось — зеркало не отвергаем (старое поведение)
            android.util.Log.w("RezkaTV", "genre check $base failed: ${e.javaClass.simpleName} — зеркало не отвергаю")
            true
        }
    }

    fun fetchCategory(path: String): List<RezkaItem> {
        val items = parseItems(get(activeBase + path))
        // UI#4: кэш сигнатуры главной + громкий лог, если категория «отдала» главную
        if (path.isEmpty()) {
            homeSignature = items.map { it.url }.toSet().ifEmpty { null }
        } else if (items.isNotEmpty()) {
            val home = homeSignature
            if (home != null) {
                val iu = items.map { it.url }.toSet()
                if (iu.intersect(home).size >= minOf(home.size, iu.size) * 0.9) {
                    android.util.Log.w("RezkaTV", "category '$path' == HOME on $activeBase — у зеркала нет живых категорий")
                }
            }
        }
        android.util.Log.i("RezkaTV", "category $path: ${items.size}, first: ${items.take(2).joinToString { it.url }}")
        return items
    }

    fun search(query: String): List<RezkaItem> {
        val q = URLEncoder.encode(query, "UTF-8")
        return parseItems(get(activeBase + "/search/?do=search&subaction=search&q=" + q))
    }

    // ---------- Карточка ----------

    fun fetchMovie(url: String): MovieInfo {
        val page = get(url)
        val walled = !page.contains("initCDN")
        if (walled) android.util.Log.w("RezkaTV", "fetchMovie: no initCDN (walled?), len=${page.length}, url=$url")
        val initM = Regex("sof\\.tv\\.initCDN(?:Movies|Series)Events\\((\\d+),\\s*(\\d+)").find(page)
        var id = initM?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val tid = initM?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val isSeries = if (initM != null) page.contains("initCDNSeriesEvents")
            else url.contains("/series/") || url.contains("/animation/") || url.contains("/cartoons/")
        if (walled && id == 0L) {
            Regex("/(\\d{2,7})-[a-z0-9-]*\\.html", RegexOption.IGNORE_CASE).find(url)?.let { m ->
                id = m.groupValues[1].toLongOrNull() ?: 0L
            }
            android.util.Log.i("RezkaTV", "walled page: id from URL = $id, series=$isSeries")
        }
        val title = if (walled) FilmixApi.translitToRu(titleFromUrl(url)) else Regex("<h1[^>]*>(.*?)</h1>").find(page)?.groupValues?.get(1)
            ?.replace("<[^>]+>", "")?.trim()
            ?: Regex("og:title\" content=\"([^\"]+)").find(page)?.groupValues?.get(1) ?: "Без названия"
        val poster = if (walled) "" else Regex("og:image\" content=\"([^\"]+)").find(page)?.groupValues?.get(1) ?: ""
        val desc = if (walled) "" else Regex("og:description\" content=\"([^\"]+)").find(page)?.groupValues?.get(1) ?: ""

        val translators = mutableListOf<Translator>()
        val tSeen = HashSet<Int>()
        for (m in Regex("(<[^>]*data-translator_id=\"(\\d+)\"[^>]*>)\\s*([^<]{1,80})").findAll(page)) {
            val tid2 = m.groupValues[2].toIntOrNull() ?: continue
            if (!tSeen.add(tid2)) continue
            val isPrem = m.groupValues[1].contains("b-prem_translator")
            val name = m.groupValues[3].trim().ifEmpty { "Озвучка $tid2" }
            translators.add(Translator(tid2, name, isPrem))
        }
        if (translators.isEmpty() && tid > 0) translators.add(Translator(tid, "Озвучка 1"))
        // T3: кэш tid с живой карточки / восстановление tid из кэша для стённой
        if (!walled && id > 0 && translators.isNotEmpty()) {
            cacheTids(id, translators.map { it.id })
        } else if (walled) {
            val ct = cachedTids(id)
            if (ct.isNotEmpty() && translators.isEmpty()) {
                ct.forEach { translators.add(Translator(it, "Озвучка $it")) }
                android.util.Log.i("RezkaTV", "walled: translators восстановлены из tid-кэша: $ct")
            }
        }
        android.util.Log.i("RezkaTV", "translators: " + translators.joinToString { "${it.id}:${it.name}${if (it.isPremium) "(PREM)" else ""}" })

        val episodes = mutableListOf<Episode>()
        for (m in Regex("<li[^>]*b-simple_episode__item[^>]*>").findAll(page)) {
            val tag = m.groupValues[0]
            val season = Regex("data-season_id=\"(\\d+)\"").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val ep = Regex("data-episode_id=\"(\\d+)\"").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (ep > 0) episodes.add(Episode(season, ep, "Серия $ep"))
        }

        // IMDb / Kinopoisk id из base64-ссылок /help/... (для агрегаторов Alloha/Kinobox)
        var imdbId = ""
        var kpId = 0L
        for (m in Regex("/help/([A-Za-z0-9+/=%]{10,})").findAll(page)) {
            val dec = try {
                val b64 = String(android.util.Base64.decode(m.groupValues[1], android.util.Base64.DEFAULT), Charsets.UTF_8)
                java.net.URLDecoder.decode(b64, "UTF-8")
            } catch (e: Exception) { continue }
            if (imdbId.isEmpty()) Regex("imdb\\.com/title/(tt\\d+)").find(dec)?.let { imdbId = it.groupValues[1] }
            if (kpId == 0L) Regex("kinopoisk\\.ru/(?:film|movie|series|tv)/?(\\d+)").find(dec)?.let { kpId = it.groupValues[1].toLongOrNull() ?: 0L }
        }
        if (kpId == 0L) Regex("kinopoisk\\.ru/(?:film|movie|series|tv)/(\\d+)").find(page)?.let { kpId = it.groupValues[1].toLongOrNull() ?: 0L }
        android.util.Log.i("RezkaTV", "external ids: imdb=$imdbId, kp=$kpId")

        val defTid = if (tid > 0) tid else (translators.firstOrNull()?.id ?: 0)
        return MovieInfo(id, title, poster, desc, isSeries, defTid, translators, episodes, parseEmbeddedStreams(page), imdbId, kpId)
    }

    private fun parseEmbeddedStreams(page: String): List<StreamQuality> {
        val sm = Regex("\"streams\":\"(.*?)\"").find(page) ?: return emptyList()
        val out = parseStreamField(sm.groupValues[1])
        android.util.Log.i("RezkaTV", "embedded: ${out.size} " + out.joinToString { it.quality + if (it.isPro) "(PRO)" else "" })
        return out
    }

    private fun parseStreamField(s0: String): List<StreamQuality> {
        val out = mutableListOf<StreamQuality>()
        val s = s0.replace("\\/", "/")
        for (raw in s.split(",")) {
            var block = raw.trim()
            if (!block.startsWith("[")) block = "[$block"
            val qEnd = block.indexOf(']')
            if (qEnd <= 1) continue
            var label = block.substring(1, qEnd)
            val isPro = label.contains("prem-quality") || label.contains("PRO")
            label = label.replace(Regex("<[^>]+>"), "").trim()
            if (!Regex("^\\d+p").containsMatchIn(label)) continue
            val um = Regex("https://[^\\s,\"]+").find(block.substring(qEnd + 1)) ?: continue
            out.add(StreamQuality(label, um.groupValues[0].removeSuffix(":hls:manifest.m3u8"), isPro))
        }
        return out
    }

    // ---------- Потоки ----------

    fun fetchStreams(info: MovieInfo, translatorId: Int, season: Int = 0, episode: Int = 0): List<StreamQuality> {
        if (!info.isSeries && info.embeddedStreams.isNotEmpty()) {
            val free = info.embeddedStreams.filter { !it.isPro }
            val chosen = if (free.isNotEmpty()) free else info.embeddedStreams
            android.util.Log.i("RezkaTV", "embedded: total=${info.embeddedStreams.size}, free=${free.size}, chosen=${chosen.size}")
            return chosen
        }
        // T9: свежий кэш (TTL 1 мин, Astra UPDATE #5) — если старше, «Смотреть» берёт свежий ajax.
        val ck = "${info.id}|$translatorId|$season|$episode"
        streamCache[ck]?.let { cs ->
            val age = System.currentTimeMillis() - cs.at
            if (age < STREAM_TTL_MS && cs.list.isNotEmpty()) {
                android.util.Log.i("RezkaTV", "streams cache HIT (age=${age/1000}s, TTL=60s): ${cs.list.size} качеств, tid=$translatorId")
                return cs.list
            }
        }
        try { ensureSession() } catch (e: Throwable) {
            android.util.Log.e("RezkaTV", "ensureSession failed in fetchStreams", e)
            return emptyList()
        }
        var reLogged = false
        for (strategy in 0..3) {
        sslStrategy = strategy
        for (mirror in MIRRORS) {
            try {
                val params = StringBuilder("id=").append(info.id)
                    .append("&translator_id=").append(translatorId)
                    .append("&favs=0")
                if (info.isSeries) {
                    params.append("&season=").append(season).append("&episode=").append(episode).append("&action=get_stream")
                } else {
                    params.append("&is_camrip=0&is_ads=0&is_director=0&action=get_movie")
                }
                val c = conn(activeBase + "/ajax/get_cdn_series/?t=" + System.currentTimeMillis(), host = mirror)
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
                c.setRequestProperty("Origin", activeBase)
                c.outputStream.write(params.toString().toByteArray())
                val resp = readBody(c)
                collectCookies(c)
                val obj = JSONObject(resp)
                // Astra UPDATE #6.2: один очищенный дамп структуры в debug-сборке (без значений url/токенов).
                if (BuildConfig.DEBUG && ajaxDumped.compareAndSet(false, true)) {
                    android.util.Log.i("RezkaTV", "AJAX SANITIZED DUMP (one-shot): " + sanitizeJson(obj, 0))
                }
                val aMsg = obj.optString("message")
                val prem = obj.optInt("premium_content") == 1
                lastAjaxPremium = prem
                android.util.Log.i("RezkaTV", "ajax: success=${obj.optBoolean("success")} prem=$prem msg=${aMsg.take(40)}")
                if (!obj.optBoolean("success")) {
                    // T9: явный отказ сервера на этот tid — помечаем, чтобы пробующие петли его пропустили.
                    badTids.getOrPut(info.id) { mutableSetOf() }.add(translatorId)
                    android.util.Log.w("RezkaTV", "ajax rejected tid=$translatorId for id=${info.id} (msg=${aMsg.take(40)})")
                    if (aMsg.contains("сессии") && !reLogged) { reLogged = true; sessionReady = false; try { ensureSession() } catch (_: Throwable) {} }
                    continue
                }
                val urlField = obj.optString("url", "")
                val list = parseStreamField(urlField)
                if (list.isNotEmpty()) {
                    // T9.1 (Astra UPDATE #5): заглушки (prem=1) в кэш НЕ кладём — результат
                    // классификации храним отдельно, статус показываем. Кэш только для успешного контента.
                    if (!prem) streamCache[ck] = CachedStreams(System.currentTimeMillis(), list)
                    else streamCache.remove(ck)
                    // Замер для Астры: время, tid, хосты, признак смены URL (без подписанных ссылок).
                    val hosts = list.map { urlHostOf(it.url) }.distinct().sorted().joinToString(",")
                    val prev = lastHostSignatures[ck]
                    lastHostSignatures[ck] = hosts
                    val change = if (prev == null) "first" else if (prev == hosts) "same" else "CHANGED"
                    android.util.Log.i("RezkaTV", "streams OK via $mirror (strategy $strategy) t=${System.currentTimeMillis()/1000} tid=$translatorId prem=$prem hosts=$hosts [$change]: " + list.joinToString { it.quality + if (it.isPro) "(PRO)" else "" })
                    return list
                }
            } catch (e: Throwable) {
                android.util.Log.w("RezkaTV", "stream $mirror strategy=$strategy: ${e.javaClass.simpleName}")
                continue
            }
        }
        }
        sslStrategy = 0
        return emptyList()
    }
}
