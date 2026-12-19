package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T15.2: регрессия цепочки воспроизведения Kinokong — реально пойманный nextembed-embed
 * (kino_emb_collaps.html, «Палач» S1, api.nextembed.ws/embed/movie/4751) должен парситься
 * PlaylistParser'ом так же, как datavex-плейлист: 10 эпизодов, 1 сезон, hls у всех,
 * current = S1E1, duration в секундах. На этом переиспользовании datavexParse стоит
 * DetailActivity.loadKinokong (Kinokong = полный источник: каталог+жанры+плеер).
 */
class KinokongPlaylistTest {

    private fun fixture(): String =
        javaClass.getResourceAsStream("/fixture_kinokong_collaps.html")!!.bufferedReader().readText()

    @Test
    fun realEmbed_parsesAllEpisodes() {
        val r = PlaylistParser.parse(fixture())
        assertNotNull("PlaylistParser должен разобрать nextembed-embed", r)
        r!!
        assertEquals(1, r.episodes.map { it.season }.distinct().size)
        assertEquals(10, r.episodes.size)
        assertEquals(10, r.episodes.count { it.hls != null })
        assertTrue(
            "hls всех эпизодов — подписанный master.m3u8 на interkh",
            r.episodes.all { ep -> val h = ep.hls; h != null && h.startsWith("https://") && h.contains("master.m3u8") }
        )
        assertEquals(listOf("NewStudio", "Eng.Original"), r.episodes.first().audioNames)
        assertEquals(1, r.currentSeason)
        assertEquals("1", r.currentEpisode)
        assertEquals(2901L, r.episodes.first().duration)
        assertFalse("сезон 1 не заблокирован", r.episodes.any { it.blocked })
    }

    @Test
    fun realEmbed_currentEpisodeResolvesToFirstWithHls() {
        // datavexParse выбирает: current → первая с hls. Для фикстуры current=S1E1 валиден.
        val r = PlaylistParser.parse(fixture())!!
        val pick = r.episodes.firstOrNull { it.season == r.currentSeason && it.episode == r.currentEpisode && it.hls != null }
        assertNotNull(pick)
        assertEquals("1", pick!!.episode)
        assertEquals(1, pick.season)
    }
}
