package com.rezkatv

import android.util.Log

/**
 * Менеджер источников контента (Фаза 1 — селектор + статусы доступности).
 * Каждый источник проверяется HTTP-пробом homepage; если у источника заданы
 * expectedMarkers (по образцу MirrorsApi.checkAllohaIframe), то 200 без
 * каталог-маркеров в теле = UNAVAILABLE (parked/мёртвый домен). Статусы:
 *   AVAILABLE   — «доступен»
 *   UNAVAILABLE — «недоступен в текущей сети» (красный)
 *   PENDING     — «проверка не завершена»
 */
object SourceManager {

    enum class Availability { AVAILABLE, UNAVAILABLE, PENDING }

    class Source(
        val name: String,
        val url: String,
        val type: String,
        val expectedMarkers: List<String> = emptyList()
    ) {
        @Volatile var status: Availability = Availability.PENDING
        @Volatile var lastCheck: Long = 0
    }

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    @Volatile var activeIndex = 0

    val sources = listOf(
        Source("Rezka", "https://rezka.fi", "rezka"),
        Source("Filmix", "https://filmix.gg", "filmix"),
        // T14.2 (UPDATE #12): zona.mx — страница продажи домена (broker.mx), каталога нет.
        // Маркеры живого Zona-каталога; absence → UNAVAILABLE, как у Kinobase.
        Source("Zona", "https://zona.mx", "zona",
            expectedMarkers = listOf("фильм", "сериал", "жанр")),
        Source("SeasonVar", "https://seasonvar.ru", "seasonvar"),
        Source("Kinokong", "https://kinokong.site", "kinokong"),
        Source("Kinobase", "https://kinobase.tv", "kinobase")
    )

    fun activeSource(): Source = sources[activeIndex]

    fun setActive(index: Int) {
        if (index in sources.indices) activeIndex = index
    }

    fun checkOne(source: Source, onDone: () -> Unit) {
        source.status = Availability.PENDING
        Thread({
            source.status = try {
                val c = java.net.URL(source.url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.setRequestProperty("User-Agent", UA)
                c.instanceFollowRedirects = true
                val code = c.responseCode
                var status = if (code in 200..399) Availability.AVAILABLE else Availability.UNAVAILABLE
                // Ожидаемые каталог-маркеры (как в MirrorsApi.checkAllohaIframe):
                // 200 без маркеров = parked/мёртвый домен → UNAVAILABLE.
                if (status == Availability.AVAILABLE && source.expectedMarkers.isNotEmpty()) {
                    val html = readBodyCapped(c, 131072)
                    val found = source.expectedMarkers.any { html.contains(it, true) }
                    if (!found) {
                        Log.w("SourceManager", "${source.name}: HTTP $code без каталог-маркеров → UNAVAILABLE")
                        status = Availability.UNAVAILABLE
                    }
                }
                status
            } catch (e: Exception) {
                Log.w("SourceManager", "${source.name} check failed: ${e.javaClass.simpleName}")
                Availability.UNAVAILABLE
            }
            source.lastCheck = System.currentTimeMillis()
            onDone()
        }, "src-check-${source.name}").start()
    }

    /** Читает до cap байт тела ответа (UTF-8); gzip не распаковываем (Accept-Encoding не шлём). */
    private fun readBodyCapped(c: java.net.HttpURLConnection, cap: Int): String {
        return try {
            val stream = c.inputStream
            val buf = ByteArray(16384)
            val sb = StringBuilder()
            while (sb.length < cap) {
                val n = stream.read(buf)
                if (n <= 0) break
                sb.append(String(buf, 0, n, Charsets.UTF_8))
            }
            stream.close()
            sb.toString()
        } catch (e: Exception) {
            ""
        }
    }

    fun checkAll(onDone: () -> Unit) {
        val remaining = java.util.concurrent.atomic.AtomicInteger(sources.size)
        for (s in sources) {
            s.status = Availability.PENDING
            checkOne(s) {
                if (remaining.decrementAndGet() == 0) onDone()
            }
        }
    }

    fun statusText(s: Source): String = when (s.status) {
        Availability.AVAILABLE -> "доступен"
        Availability.UNAVAILABLE -> "недоступен в текущей сети"
        Availability.PENDING -> "проверка не завершена"
    }

    fun statusColor(s: Source): Int = when (s.status) {
        Availability.AVAILABLE -> Ui.TEXT
        Availability.UNAVAILABLE -> 0xFFEF4444.toInt()
        Availability.PENDING -> Ui.MUTED
    }
}
