package com.rezkatv

import android.content.Context

/**
 * T11.3 (Astra UPDATE #8/Q3): локальный кэш title->id как ПОДСКАЗКА, не источник истины.
 * Цепочка резолва: id карточки -> этот кэш -> Alloha title-search (каталог с id) ->
 * состояние «не удалось однозначно определить».
 * Сверка: нормализованное название + год с допуском +/-1 + тип; первый результат не форсим.
 */
object IdResolver {
    private const val PREFS = "id_cache"
    private const val KEY = "entries"

    /** Нормализация для сверки названий (Astra: нормализованное название). */
    fun normalize(s: String): String =
        s.lowercase()
            .replace('\u0451', '\u0435')
            .replace(Regex("[^a-z\u0430-\u044f0-9 ]"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    /** Точное совпадение после нормализации или containment (одно имя включает другое). */
    fun namesMatch(a: String, b: String): Boolean {
        val na = normalize(a); val nb = normalize(b)
        if (na.isBlank() || nb.isBlank()) return false
        return na == nb || na.contains(nb) || nb.contains(na)
    }

    data class CachedIds(val kp: Long, val imdb: String, val type: ContentType, val year: Int)

    fun find(ctx: Context, title: String, year: Int?): CachedIds? {
        return try {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val all = org.json.JSONObject(prefs.getString(KEY, "{}") ?: "{}")
            // Astra §Q3: кэш = подсказка; смешение ремейков недопустимо => ТОЛЬКО точное совпадение
            val nt = normalize(title)
            var best: CachedIds? = null
            for (k in all.keys().asSequence()) {
                val e = all.optJSONObject(k) ?: continue
                if (normalize(e.optString("name")) != nt) continue
                val eYear = e.optInt("year", 0)
                val yearOk = year == null || eYear == 0 || kotlin.math.abs(eYear - year) <= 1
                if (!yearOk) continue
                val type = try { ContentType.valueOf(e.optString("type", "UNKNOWN")) } catch (x: Exception) { ContentType.UNKNOWN }
                val cand = CachedIds(e.optLong("kp", 0), e.optString("imdb", ""), type, eYear)
                // при нескольких записях (старый кэш) preferring более свежий год
                if (best == null) best = cand
                else if (year != null && eYear > 0 && cand.year > best.year) best = cand
            }
            best
        } catch (e: Exception) {
            android.util.Log.w("IdResolver", "find failed", e); null
        }
    }

    fun put(ctx: Context, title: String, year: Int?, kp: Long?, imdb: String?, type: ContentType) {
        // не сохраняем пустышки (нет ни kp, ни imdb) — иначе кэш мусора путает резолв
        if ((kp == null || kp <= 0L) && imdb.isNullOrBlank()) {
            android.util.Log.i("IdResolver", "skip put '$title': no ids")
            return
        }
        try {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val all = org.json.JSONObject(prefs.getString(KEY, "{}") ?: "{}")
            val norm = normalize(title)
            // одна запись на нормализованное имя: удаляем старые версии (включая другой год/написание)
            val keys = all.keys().asSequence().toList()
            for (k in keys) {
                val old = all.optJSONObject(k)
                if (old != null && normalize(old.optString("name")) == norm) all.remove(k)
            }
            all.put(norm, org.json.JSONObject()
                .put("name", title).put("year", year ?: 0)
                .put("kp", kp ?: 0).put("imdb", imdb ?: "").put("type", type.name))
            prefs.edit().putString(KEY, all.toString()).apply()
            android.util.Log.i("IdResolver", "cached '$title' -> kp=${kp ?: 0} imdb=${imdb ?: "-"} type=$type")
        } catch (e: Exception) {
            android.util.Log.w("IdResolver", "put failed", e)
        }
    }
}
