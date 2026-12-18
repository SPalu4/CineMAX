package com.rezkatv

import org.json.JSONArray
import org.json.JSONObject

/**
 * Astra UPDATE#10 §1: структурный разбор datavex-плейлиста серий.
 * Две отдельные операции: (1) извлечение массива seasons из JS-обёртки
 * (string-aware балансировка скобок), (2) структурный разбор полей — порядок
 * полей не важен (реальный плейлист BB: сезоны в массиве 1,3,4,5,2 — regex-парсер терял серии).
 * Если seasons — JS-литерал (ключи без кавычек): адресное кавычивание ключей,
 * без глобальной замены кавычек и без исполнения скрипта.
 * Серия без hls НЕ исчезает из списка (может быть DASH или быть недоступной);
 * blocked сезона — флаг, а не удаление.
 */
object PlaylistParser {
    data class Ep(
        val season: Int, val episode: String, val id: Long?, val videoKey: Long?,
        val hls: String?, val dash: String?, val dasha: String?,
        val audioNames: List<String>,
        val duration: Long?,   // длительность в секундах (данные источника: S5E1=2578s, сверено с замером)
        val title: String?,
        val blocked: Boolean
    )

    data class Result(
        val episodes: List<Ep>,
        val currentSeason: Int?, val currentEpisode: String?
    )

    /** null — если плейлиста/seasons нет или весь ответ заблокирован (blocked до seasons). */
    fun parse(html: String): Result? {
        // Ключ seasons с двоеточием и скобкой: в JS-плеере есть l.seasons.forEach
        // и opts.playlist — indexOf без уточнения catches не тот регион.
        val sMatch = Regex("""seasons\s*:\s*\[""").find(html) ?: return null
        // Полный блок — только если маркер blocked ДО массива seasons (top-level).
        // Season-level "blocked":true внутри массива — это флаг сезона, не блока ответа.
        val head = html.substring(0, sMatch.range.first)
        if (head.contains("blocked: true") || head.contains("\"blocked\":true")) return null
        val raw = extractBalanced(html, sMatch.range.last, '[', ']') ?: return null
        val seasons = toJsonArray(raw) ?: return null
        val episodes = mutableListOf<Ep>()
        for (si in 0 until seasons.length()) {
            val s = seasons.optJSONObject(si) ?: continue
            val seasonNum = s.optInt("season", -1)
            val seasonBlocked = s.optBoolean("blocked", false)
            val eps = s.optJSONArray("episodes") ?: continue
            for (ei in 0 until eps.length()) {
                val e = eps.optJSONObject(ei) ?: continue
                episodes.add(
                    Ep(
                        season = seasonNum,
                        episode = e.opt("episode")?.toString() ?: "",
                        id = e.optLongOrNull("id"),
                        videoKey = e.optLongOrNull("videoKey"),
                        hls = e.optStringOrNull("hls"),
                        dash = e.optStringOrNull("dash"),
                        dasha = e.optStringOrNull("dasha"),
                        // audio — объект {"names":[...]} (не массив)
                        audioNames = e.optJSONObject("audio")?.optJSONArray("names")?.let { a ->
                            (0 until a.length()).mapNotNull { a.optString(it, "").takeIf { n -> n.isNotBlank() } }
                        } ?: emptyList(),
                        duration = e.optLongOrNull("duration"),
                        title = e.optStringOrNull("title"),
                        blocked = seasonBlocked || e.optBoolean("blocked", false)
                    )
                )
            }
        }
        if (episodes.isEmpty()) return null
        val cur = parseCurrent(html)
        return Result(episodes, cur?.first, cur?.second)
    }

    /** current — подсказка источника (Astra §1), не выбор пользователя. Возвращается как есть. */
    private fun parseCurrent(html: String): Pair<Int, String>? {
        val cMatch = Regex("""current\s*:\s*\{""").find(html) ?: return null
        val raw = extractBalanced(html, cMatch.range.last, '{', '}') ?: return null
        val o = try { JSONObject(raw) } catch (_: Exception) {
            try { JSONObject(quoteKeys(raw)) } catch (_: Exception) { null }
        } ?: return null
        val s = o.optInt("season", -1)
        val e = o.opt("episode")?.toString()
        return if (s >= 0 && !e.isNullOrBlank()) s to e else null
    }

    /** String-aware балансировка скобок: скобки внутри строк не учитываются. */
    fun extractBalanced(s: String, from: Int, openCh: Char, closeCh: Char): String? {
        if (from >= s.length || s[from] != openCh) return null
        var depth = 0; var k = from; var inStr = false; var esc = false
        while (k < s.length) {
            val c = s[k]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else when (c) {
                '"' -> inStr = true
                openCh -> depth++
                closeCh -> {
                    depth--
                    if (depth == 0) return s.substring(from, k + 1)
                }
            }
            k++
        }
        return null
    }

    /** JSONArray из строки: валидный JSON → сразу; JS-литерал → адресное кавычивание ключей. */
    private fun toJsonArray(raw: String): JSONArray? {
        try { return JSONArray(raw) } catch (_: Exception) { }
        return try { JSONArray(quoteKeys(raw)) } catch (_: Exception) { null }
    }

    /** Ключи без кавычек после { [ , → в кавычки. Значения/URL не затрагиваются. */
    private fun quoteKeys(raw: String): String =
        Regex("""([\{\[,]\s*)([A-Za-z_$][A-Za-z0-9_$]*)(\s*:)""")
            .replace(raw) { m -> "${m.groupValues[1]}\"${m.groupValues[2]}\"${m.groupValues[3]}" }

    private fun JSONObject.optLongOrNull(k: String): Long? =
        if (has(k) && !isNull(k)) optLong(k, 0L).takeIf { it != 0L } else opt(k)?.toString()?.toLongOrNull()

    private fun JSONObject.optStringOrNull(k: String): String? =
        optString(k, "").takeIf { it.isNotBlank() && it != "null" }
}
