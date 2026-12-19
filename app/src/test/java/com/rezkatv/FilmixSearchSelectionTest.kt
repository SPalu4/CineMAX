package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * T21 (19.12): выбор кандидата поиска Filmix + синтетические URL.
 * Фикстура — живой ответ mobile search?story=Кухня: точных «Кухня» несколько,
 * films идут раньше сериала (search() склеивает movies+series):
 * 170380 (2023, фильм), 70124 (2005), 117035 (2017), сериал 112528 (section=7).
 */
class FilmixSearchSelectionTest {

    private fun kuhnyaResults(): List<FilmixApi.FilmixItem> = listOf(
        FilmixApi.FilmixItem(170380, "Кухня", 2023, 1, "https://filmix.gg/film/170380-kuhnya-2023-x.html"),
        FilmixApi.FilmixItem(70124, "Кухня", 2005, 1, "https://filmix.gg/film/70124-kuhnya-2005-x.html"),
        FilmixApi.FilmixItem(117035, "Кухня", 2017, 1, "https://filmix.gg/film/117035-kuhnya-2017-x.html"),
        FilmixApi.FilmixItem(112528, "Кухня", 2012, 7, ""),  // сериал: post_url пуст (R1)
    )

    @Test
    fun bestMatch_exactTie_preferSeries() {
        // R2: карточка сериала Rezka -> должен выиграть 112528, а не фильм 2023 года
        val best = FilmixApi.bestMatch("Кухня", kuhnyaResults(), preferSeries = true)
        assertEquals(112528, best?.id)
        assertEquals(7, best?.section)
    }

    @Test
    fun bestMatch_exactTie_preferMovie() {
        // карточка фильма Rezka -> фильм (первый точный), сериал не подменяет
        val best = FilmixApi.bestMatch("Кухня", kuhnyaResults(), preferSeries = false)
        assertEquals(170380, best?.id)
    }

    @Test
    fun bestMatch_nullPrefer_keepsLegacyFirstMax() {
        // совместимость: без типа — старое поведение (первый максимум)
        val best = FilmixApi.bestMatch("Кухня", kuhnyaResults())
        assertEquals(170380, best?.id)
    }

    @Test
    fun bestMatch_tiebreakDoesNotAffectStrictlyBetter() {
        // неточный кандидат не подменяется типом (score строго больше решает)
        val results = listOf(
            FilmixApi.FilmixItem(1, "Кухня", 2012, 1),            // точное, фильм
            FilmixApi.FilmixItem(2, "Кухня 2012", 2012, 7),       // startsWith, score=2
        )
        val best = FilmixApi.bestMatch("Кухня", results, preferSeries = true)
        assertEquals(1, best?.id)
    }

    @Test
    fun synthItemUrl_matchesDetailActivityIdRegex() {
        val seria = FilmixApi.synthItemUrl(112528, 7)
        val film = FilmixApi.synthItemUrl(170380, 1)
        assertEquals("https://filmix.gg/seria/112528-x.html", seria)
        assertEquals("https://filmix.gg/film/170380-x.html", film)
        // R1-цепочка: openDetail ставит f_direct по contains("filmix.")
        assertTrue(seria.contains("filmix.")); assertTrue(film.contains("filmix."))
        // DetailActivity вытаскивает id тем же regex'ом
        val re = Regex("/(\\d{2,7})-[a-z]")
        assertEquals("112528", re.find(seria)?.groupValues?.get(1))
        assertEquals("170380", re.find(film)?.groupValues?.get(1))
    }

    @Test
    fun kuhnyaFixture_synthUrlForBlankPostUrl() {
        // R1: у сериала фикстуры post_url пуст — единственный путь клика теперь синтетический
        val series = kuhnyaResults().first { it.section == 7 }
        assertEquals("", series.url)
        val fixed = series.copy(url = FilmixApi.synthItemUrl(series.id, series.section))
        assertTrue(fixed.url.endsWith("112528-x.html"))
        assertFalse("id не должен теряться", fixed.id != series.id)
    }
}