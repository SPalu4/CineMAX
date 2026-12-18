package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T13.2 (Astra UPDATE#10 §1): критерий приёмки — полный список серий и правильные
 * пары сезон/серия; отдельные тесты: переставленные поля, отсутствующий hls,
 * blocked и current на несуществующую серию.
 */
class PlaylistParserTest {

    private fun realFixture(): String =
        javaClass.getResourceAsStream("/fixture_bb_real.html")!!.bufferedReader().readText()

    /** Синтетический плейлист в реальной форме (JS-обёртка makePlayer + seasons-массив). */
    private fun synth(
        counts: List<Int>,
        blockedSeasons: Set<Int> = emptySet(),
        reorderFields: Boolean = false,
        dropHls: Set<Pair<Int, String>> = emptySet(),
        current: Pair<Int, String> = 1 to "1"
    ): String {
        val sb = StringBuilder("makePlayer({ playlist: { id: 255, current: { season: ${current.first}, episode: \"${current.second}\" }, seasons: [")
        counts.forEachIndexed { si, count ->
            val sn = si + 1
            sb.append("{\"blocked\":").append(sn in blockedSeasons).append(",\"season\":").append(sn).append(",\"episodes\":[")
            for (n in 1..count) {
                val fields = mutableListOf(
                    "\"episode\":\"$n\"",
                    "\"id\":${778000 + sn * 100 + n}",
                    "\"videoKey\":${1182000 + n}",
                    if ((sn to n.toString()) !in dropHls) "\"hls\":\"https://cdn/x$sn-$n/master.m3u8\"" else "\"hls\":\"\"",
                    "\"dash\":\"https://cdn/x$sn-$n.mpd\"",
                    "\"dasha\":\"https://cdn/a$sn-$n.mpd\"",
                    "\"audio\":{\"names\":[\"Кубик в кубе\",\"LostFilm\"]}",
                    "\"duration\":${2400 + n}"
                )
                if (reorderFields) fields.reverse()
                sb.append("{").append(fields.joinToString(",")).append("}")
                if (n < count) sb.append(",")
            }
            sb.append("]}")
            if (sn < counts.size) sb.append(",")
        }
        sb.append("] } })")
        return sb.toString()
    }

    @Test
    fun realFixture_fullListAndPairs() {
        val r = PlaylistParser.parse(realFixture())!!
        assertEquals(63, r.episodes.size) // реальный BB: 63 серии (regex-парсер давал 55–58)
        assertEquals(setOf(1, 2, 3, 4, 5), r.episodes.map { it.season }.toSet()) // сезоны в файле: 1,3,4,5,2
        assertEquals(5, r.currentSeason)
        assertEquals("1", r.currentEpisode)
        val s5e1 = r.episodes.first { it.season == 5 && it.episode == "1" }
        assertNotNull(s5e1.hls)
        assertTrue(s5e1.audioNames.contains("Кубик в кубе"))
        assertEquals(0, r.episodes.count { it.hls == null })
        // уникальные пары сезон/серия
        assertEquals(63, r.episodes.map { "${it.season}x${it.episode}" }.toSet().size)
    }

    @Test
    fun synthetic62_fullList() {
        val r = PlaylistParser.parse(synth(listOf(12, 12, 13, 13, 12)))!!
        assertEquals(62, r.episodes.size)
        val pairs = r.episodes.map { "${it.season}x${it.episode}" }.toSet()
        assertEquals(62, pairs.size)
        assertTrue(pairs.contains("1x12")); assertTrue(pairs.contains("3x13")); assertTrue(pairs.contains("5x12"))
    }

    @Test
    fun reorderedFields_parseIdentically() {
        val a = PlaylistParser.parse(synth(listOf(5)))!!
        val b = PlaylistParser.parse(synth(listOf(5), reorderFields = true))!!
        assertEquals(5, b.episodes.size)
        assertEquals(
            a.episodes.map { Triple(it.season, it.episode, it.hls) },
            b.episodes.map { Triple(it.season, it.episode, it.hls) }
        )
    }

    @Test
    fun missingHls_episodeStaysInList() {
        val r = PlaylistParser.parse(synth(listOf(3, 3), dropHls = setOf(1 to "2", 2 to "3")))!!
        assertEquals(6, r.episodes.size) // не исчезает из списка
        val e = r.episodes.first { it.season == 1 && it.episode == "2" }
        assertNull(e.hls)
        assertNotNull(e.dash) // DASH сохранён отдельно (Astra §7)
    }

    @Test
    fun blockedSeason_flagNotDelete() {
        val r = PlaylistParser.parse(synth(listOf(3, 3), blockedSeasons = setOf(2)))!!
        assertEquals(6, r.episodes.size)
        assertTrue(r.episodes.filter { it.season == 2 }.all { it.blocked })
        assertTrue(r.episodes.filter { it.season == 1 }.none { it.blocked })
    }

    @Test
    fun topLevelBlocked_returnsNull() {
        assertNull(PlaylistParser.parse("makePlayer({ blocked: true, playlist: { seasons: [ ] } })"))
        assertNull(PlaylistParser.parse("\"blocked\":true <html> без seasons"))
    }

    @Test
    fun badCurrent_reportedAsIs_noCrash() {
        val r = PlaylistParser.parse(synth(listOf(2), current = 9 to "9"))!!
        assertEquals(9, r.currentSeason)
        assertEquals("9", r.currentEpisode)
        assertEquals(2, r.episodes.size) // серии целы; выбор — работа DetailActivity (Astra §1)
    }

    @Test
    fun jsLiteralSeasons_keyQuotingFallback() {
        // seasons как JS-литерал (ключи без кавычек) — fallback адресного кавычивания
        val html = """<html><script>makePlayer({ playlist: { seasons: [ { season: 1, blocked: false, episodes: [ { episode: "1", id: 1, hls: "https://x/m.m3u8", audio: { names: ["A"] } } ] } ] } })</script></html>"""
        val r = PlaylistParser.parse(html)!!
        assertEquals(1, r.episodes.size)
        assertEquals("https://x/m.m3u8", r.episodes[0].hls)
        assertEquals(listOf("A"), r.episodes[0].audioNames)
    }

    @Test
    fun noPlaylist_returnsNull() {
        assertNull(PlaylistParser.parse("<html><script>var makePlayer = { hls: 'x' }</script></html>"))
    }

    @Test
    fun balancedExtraction_stringAware() {
        // скобки внутри строк не должны ломать балансировку
        val s = """[{ "url": "https://x/a{b}c", "n": [1,2] }, { "url": "https://y/d]e" }]"""
        val extracted = PlaylistParser.extractBalanced(s, 0, '[', ']')
        assertNotNull(extracted)
        val arr = org.json.JSONArray(extracted)
        assertEquals(2, arr.length())
    }
}