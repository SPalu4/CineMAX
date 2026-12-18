package com.rezkatv

import java.util.zip.GZIPInputStream

/**
 * Анти-заглушка (T4). Rezka/Filmix могут вместо фильма отдавать ~минутную заглушку («стену»).
 * Подтверждено зондом 18.12.2026 (Rocky 91318/tid672): ajax success=true, ВСЕ качества
 * ведут на один HLS-плейлист (11 сегментов x 6 сек = 60.1 c, #EXT-X-ENDLIST),
 * premium_content=1, а HEAD-запрос ВРЁТ (показывает 7.9 МБ «video/mp4», реальный GET — 644 байта).
 *
 * ГЛАВНОЕ ПРАВИЛО: «плеер запустился» НЕ значит «фильм играет». Успех = длительность,
 * совпадающая с длительностью фильма. Здесь — абсолютный порог: <5 минут = заглушка.
 *
 * Политика: БЛОКИРУЕМ только подтверждённые заглушки. Если длительность определить
 * не удалось (сеть/нет moov в первых байтах) — поток пропускаем с логом "unverified",
 * чтобы не заблокировать стену целиком ложными срабатываниями.
 */
object StubCheck {
    private const val TAG = "StubCheck"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    const val MIN_REAL_SECONDS = 5 * 60
    private const val HEAD_BYTES = 256 * 1024
    private const val TAIL_BYTES = 512 * 1024

    data class Probe(val seconds: Long, val kind: String) // kind: "hls" | "mp4"

    /**
     * Классификация результата (Advice Астры 18.12): вместо boolean «заглушка/не заглушка» —
     * разные состояния. Длительность — только ОДИН из сигналов; премиум-флаг API и
     * повторяемость URL усиливают уверенность.
     */
    enum class StreamStatus {
        VALID_STREAM,      // длительность >= порога, открыт
        PREMIUM_REQUIRED,  // API сказал premium_content=1 И/ИЛИ короткая заглушка
        SHORT_CLIP,        // короткая длительность без премиум-признака — «подозрительно»
        EMPTY_STREAM,      // API не отдал ни одного потока
        NETWORK_ERROR,     // не сумели ни проверить, ни получить
        UNVERIFIED         // длительность определить не удалось — поток оставлен с логом
    }

    data class FilterResult(
        val kept: List<StreamQuality>,
        val checked: Int,
        val stubbed: Int,
        val status: StreamStatus,
        val allSameUrl: Boolean,
        val detail: String
    )

    /** Длительность потока в секундах; null = не удалось определить. */
    fun probe(url: String): Probe? {
        val body = try { fetchChunked(url) } catch (e: Exception) {
            android.util.Log.w(TAG, "probe: fetch failed ${urlHost(url)}: ${e.javaClass.simpleName}")
            return null
        } ?: return null
        val text = body.decodeToString()
        val hls = text.contains("#EXTM3U") || url.contains(".m3u8", true)
        val sec = if (hls) hlsDuration(text) else mp4Duration(body)
        if (sec != null) {
            android.util.Log.i(TAG, "probe ${if (hls) "hls" else "mp4"}: ${sec}s  ${urlHost(url)}")
            return Probe(sec.toLong(), if (hls) "hls" else "mp4")
        }
        // mp4: moov может быть в хвосте — пробуем последний кусок по Content-Length
        if (!hls) {
            val tail = try { fetchTail(url) } catch (e: Exception) { null }
            if (tail != null) {
                val sec2 = mp4Duration(tail)
                if (sec2 != null) {
                    android.util.Log.i(TAG, "probe mp4 (tail): ${sec2}s  ${urlHost(url)}")
                    return Probe(sec2.toLong(), "mp4")
                }
            }
        }
        android.util.Log.w(TAG, "probe UNVERIFIED (не смогли определить длительность): ${urlHost(url)}")
        return null
    }

    /**
     * Фильтр списка качеств + классификация.
     * Сигналы (Advice Астры): 1) premium_content из ajax-API — самый сильный;
     * 2) суммарная длительность (#EXTINF / mvhd) — эвристика, не доказательство;
     * 3) повторяемость: разные качества → один URL повышает вероятность заглушки.
     * Блокируем: короткие и/или премиум-помеченные. UNVERIFIED оставляем (как раньше).
     */
    fun filter(list: List<StreamQuality>, ajaxPremium: Boolean = false): FilterResult {
        if (list.isEmpty()) {
            android.util.Log.w(TAG, "classify: EMPTY_STREAM")
            return FilterResult(list, 0, 0, StreamStatus.EMPTY_STREAM, false, "пусто")
        }
        // Оптимизация: если все качества ведут на один URL — проверяем его один раз.
        val urls = list.map { it.url }.distinct()
        val allSameUrl = list.size > 1 && urls.size == 1
        val cache = HashMap<String, Long?>()
        val netFail = HashSet<String>()
        for (u in urls) {
            val p = probe(u)
            if (p == null) netFail.add(u) else cache[u] = p.seconds
        }
        val kept = ArrayList<StreamQuality>()
        var stubbed = 0
        var netErr = 0
        for (s in list) {
            when {
                netFail.contains(s.url) -> {
                    netErr++
                    android.util.Log.w(TAG, "kept UNVERIFIED (probe failed): ${s.quality} ${urlHost(s.url)}")
                    kept.add(s) // сеть не дала проверить — не блокируем стену целиком
                }
                cache[s.url] != null && cache[s.url]!! < MIN_REAL_SECONDS -> {
                    stubbed++
                    val why = if (ajaxPremium) "PREMIUM_REQUIRED (ajax prem=1 + ${cache[s.url]}s)" else "SHORT_CLIP (${cache[s.url]}s)"
                    android.util.Log.w(TAG, "STUB BLOCKED: ${s.quality} = $why — не открываем (${urlHost(s.url)})")
                }
                else -> {
                    if (cache[s.url] == null) android.util.Log.i(TAG, "kept UNVERIFIED: ${s.quality} ${urlHost(s.url)}")
                    kept.add(s)
                }
            }
        }
        val status = when {
            kept.isEmpty() && stubbed > 0 && ajaxPremium -> StreamStatus.PREMIUM_REQUIRED
            kept.isEmpty() && stubbed > 0 -> StreamStatus.SHORT_CLIP
            kept.isEmpty() && netErr > 0 -> StreamStatus.NETWORK_ERROR
            stubbed > 0 || (ajaxPremium && allSameUrl) -> StreamStatus.PREMIUM_REQUIRED
            kept.isNotEmpty() && kept.all { cache[it.url] != null && cache[it.url]!! >= MIN_REAL_SECONDS } -> StreamStatus.VALID_STREAM
            else -> StreamStatus.UNVERIFIED
        }
        val detail = buildString {
            append("потоков=${list.size}, url=${urls.size}")
            if (allSameUrl) append(", все=один URL")
            append(", премиум-флаг=$ajaxPremium, заглушек=$stubbed, net=$netErr, оставлено=${kept.size}")
        }
        android.util.Log.i(TAG, "classify: $status — $detail")
        return FilterResult(kept, list.size, stubbed, status, allSameUrl, detail)
    }

    private fun urlHost(u: String): String =
        Regex("https?://([^/]+)").find(u)?.groupValues?.get(1) ?: u.take(40)

    /** HLS: суммируем #EXTINF. Пусто/нет сегментов — null. */
    private fun hlsDuration(body: String): Long? {
        val total = Regex("#EXTINF:([\\d.]+)").findAll(body).sumOf { m ->
            (m.groupValues[1].toDoubleOrNull() ?: 0.0).toLong()
        }
        return if (total > 0) total else null
    }

    /** MP4: ищем mvhd в буфере (version 0 и 1), duration/timescale. */
    private fun mp4Duration(buf: ByteArray): Long? {
        val p = indexOfAscii(buf, "mvhd")
        if (p < 0) return null
        try {
            fun u32(i: Int): Long =
                ((buf[i].toLong() and 0xFF) shl 24) or ((buf[i + 1].toLong() and 0xFF) shl 16) or
                    ((buf[i + 2].toLong() and 0xFF) shl 8) or (buf[i + 3].toLong() and 0xFF)
            fun u64(i: Int): Long = (u32(i) shl 32) or u32(i + 4)
            // buf[p..p+4) = "mvhd", дальше payload: version+flags(4)
            val version = buf[p + 4].toInt() and 0xFF
            return if (version == 1) {
                val ts = u32(p + 8 + 8 + 8)
                val dur = u64(p + 8 + 8 + 8 + 4)
                if (ts > 0) dur / ts else null
            } else {
                val ts = u32(p + 8 + 8)
                val dur = u32(p + 8 + 8 + 4)
                if (ts > 0) dur / ts else null
            }
        } catch (e: Exception) {
            return null
        }
    }

    private fun indexOfAscii(buf: ByteArray, s: String): Int {
        outer@ for (start in 0..buf.size - s.length) {
            for (j in s.indices) if (buf[start + j] != s[j].code.toByte()) continue@outer
            return start
        }
        return -1
    }

    /** Первые HEAD_BYTES с учётом gzip и редиректов. */
    private fun fetchChunked(url: String): ByteArray? {
        val c = open(url)
        c.setRequestProperty("Range", "bytes=0-${HEAD_BYTES - 1}")
        val stream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: throw e }
        val enc = c.contentEncoding
        val raw = if (enc != null && enc.contains("gzip")) GZIPInputStream(stream).readBytes() else stream.readBytes()
        return if (raw.size > HEAD_BYTES) raw.copyOf(HEAD_BYTES) else raw
    }

    /** Хвост файла (для mp4 с moov в конце): Range от (Content-Length - TAIL_BYTES). */
    private fun fetchTail(url: String): ByteArray? {
        val h = open(url)
        h.requestMethod = "HEAD"
        val len = try { h.contentLengthLong } catch (e: Exception) { -1L }
        if (len <= HEAD_BYTES) return null
        h.disconnect()
        val c = open(url)
        c.setRequestProperty("Range", "bytes=${len - TAIL_BYTES}-")
        val stream = try { c.inputStream } catch (e: Exception) { c.errorStream ?: throw e }
        val enc = c.contentEncoding
        val raw = if (enc != null && enc.contains("gzip")) GZIPInputStream(stream).readBytes() else stream.readBytes()
        if (raw.size > TAIL_BYTES) return raw.copyOfRange(raw.size - TAIL_BYTES, raw.size)
        return raw
    }

    private fun open(url: String): java.net.HttpURLConnection {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", "https://hdrezka-tv.top/")
        c.instanceFollowRedirects = true
        return c
    }
}
