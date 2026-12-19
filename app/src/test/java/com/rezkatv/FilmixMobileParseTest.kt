package com.rezkatv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T18 (19.12): парсинг мобильного API v2 (filmixapp.cyou). Фикстуры — живые ответы
 * того же дня: post/187636 «Рокки — это я» (app-вариант под не-браузерным UA: 4 дорожки,
 * кортежи _[2160,,1080,720,480,].mp4 / _[2160,,,,,]) и «веб-вариант» браузерного UA
 * (player_links.movie = []). Семантика кортежей — go-filmix models/quality.go
 * (qualitiesRe / ApplyQuality / PickBest). CDN проверен живьём: сырой кортеж -> 404 nginx,
 * подстановка _<q>.mp4 -> 206 video/mp4 (ftyp isom), в т.ч. guest-qualities 480/720.
 */
class FilmixMobileParseTest {

    /** Фикстура: player_links.movie из post/187636 (app-вариант, hash-сегменты сокращены). */
    private fun rockyMovieArray(): JSONArray = JSONArray().apply {
        put(JSONObject()
            .put("translation", "Дубляж [4K, SDR, Rus, HDrezka]")
            .put("link", "https://nl221.werkecdn.me/s/FHWjxxMuI9/UHD_1313/I.Play.Rocky.2026.Dub.Rus.HDRezka_[2160,,1080,720,480,].mp4"))
        put(JSONObject()
            .put("translation", "MVO [4K, SDR, Rus, HDrezka]")
            .put("link", "https://nl215.werkecdn.me/s/FHWjxxMuI9/UHD_1313/I.Play.Rocky.2026.MVO.Rus.HDRezka_[2160,,1080,720,480,].mp4"))
        put(JSONObject()
            .put("translation", "Дубляж [1080, Rus, Чистый звук, AD]")
            .put("link", "https://nl225.werkecdn.me/s/FHWjxxMuI9/HD_56/I.Play.Rocky.2026.D.WEB-DL.1O8Op_[,,1080,720,480,].mp4"))
        put(JSONObject()
            .put("translation", "Дубляж [4K, HDR10+, Rus]")
            .put("link", "https://nl225.werkecdn.me/s/FHWjxxMuI9/HDR10p/I.Play.Rocky.2026.Dub.Rus.HDRezka_[2160,,,,,].mp4"))
    }

    @Test
    fun parseQualities_tupleForms() {
        assertEquals(
            listOf(2160, 1080, 720, 480),
            FilmixApi.parseQualities("https://x/Obitel.Sla.2002.BDRip.2160p.4K.SDR_[2160,,1080,720,480,].mp4")
        )
        assertEquals(
            listOf(2160),
            FilmixApi.parseQualities("https://x/I.Play.Rocky.2026.Dub.Rus.HDR10p_[2160,,,,,].mp4")
        )
        assertEquals(emptyList<Int>(), FilmixApi.parseQualities("https://x/s01e01_%s.mp4?vs3-origin"))
    }

    @Test
    fun applyQuality_bothForms() {
        // кортеж (фильмы): весь _[...].mp4 -> _<q>.mp4
        assertEquals(
            "https://x/video_480.mp4",
            FilmixApi.applyQuality("https://x/video_[2160,,1080,720,480,].mp4", 480)
        )
        // %s (сериалы): только первое вхождение
        assertEquals(
            "https://x/kuhnya.rus-nf19/s01e01_720.mp4?vs3-origin",
            FilmixApi.applyQuality("https://x/kuhnya.rus-nf19/s01e01_%s.mp4?vs3-origin", 720)
        )
        // ни того, ни другого — ссылка без изменений (go-filmix: "returned unchanged")
        assertEquals("https://x/video.mp4", FilmixApi.applyQuality("https://x/video.mp4", 480))
    }

    @Test
    fun qualitiesWithinCap_guest() {
        // guest-кап 480p (PlanGuest): старшие качества отсекаются
        assertEquals(listOf(480), FilmixApi.qualitiesWithinCap("x_[2160,,1080,720,480,].mp4", 480))
        // кортеж только из 2160 -> под кап ничего не годится -> PickBest unavailable
        assertEquals(emptyList<Int>(), FilmixApi.qualitiesWithinCap("x_[2160,,,,,].mp4", 480))
        // кортеж без 480 (напр. [1080,720]) -> тоже пусто: 720p у гостя = превью
        assertEquals(emptyList<Int>(), FilmixApi.qualitiesWithinCap("x_[,,1080,720,].mp4", 480))
    }

    @Test
    fun parseMovieTranslations_appVariant_guestCap() {
        val out = FilmixApi.parseMovieTranslations(rockyMovieArray())
        // 4 дорожки, но 4-я (только 2160) отсевается guest-капом — не провоцируем превью
        assertEquals(3, out.size)
        assertEquals("Дубляж [4K, SDR, Rus, HDrezka]", out[0].name)
        assertEquals(listOf("480p"), out[0].qualities.map { it.quality })
        val url = out[0].qualities[0].url
        assertTrue("URL должен содержать подставленное качество, а не кортеж: $url",
            url.endsWith("_480.mp4") && "_[" !in url)
        // 3-я дорожка: кортеж [,,1080,720,480,] -> тоже 480p
        assertEquals(listOf("480p"), out[2].qualities.map { it.quality })
    }

    @Test
    fun parseMovieTranslations_browserVariant_empty() {
        // «веб-вариант» браузерного UA (корень №1 T18): player_links.movie = [] -> пусто
        val post = JSONObject().put("id", 187636)
            .put("player_links", JSONObject().put("movie", JSONArray()).put("playlist", JSONArray()))
        assertEquals(0, FilmixApi.parseMovieTranslations(post.getJSONObject("player_links").getJSONArray("movie")).size)
    }

    @Test
    fun parseMovieTranslations_blankLinkSkipped() {
        val arr = JSONArray().put(JSONObject().put("translation", "X").put("link", ""))
        assertEquals(0, FilmixApi.parseMovieTranslations(arr).size)
    }

    @Test
    fun parseMovieTranslations_finalLinkWithoutPlaceholder() {
        // ссылка без кортежа и без %s — финальная, идёт как auto (go-filmix: unchanged)
        val arr = JSONArray().put(JSONObject()
            .put("translation", "Дубляж")
            .put("link", "https://x/movie/video_1080.mp4"))
        val out = FilmixApi.parseMovieTranslations(arr)
        assertEquals(1, out.size)
        assertEquals(listOf("auto"), out[0].qualities.map { it.quality })
        assertEquals("https://x/movie/video_1080.mp4", out[0].qualities[0].url)
    }

    @Test
    fun parseEpisodeQualities_seriesGuestCap() {
        val link = "https://nl03.werkecdn.me/s/FHS7hVix/kuhnya.rus-nf19/s01e01_%s.mp4?vs3-origin"
        // playlist «Кухни»: qualities [480, 720] — под guest-кап остаётся только 480p
        val out = FilmixApi.parseEpisodeQualities(JSONArray().put(480).put(720), link)
        assertEquals(listOf("480p"), out.map { it.quality })
        assertTrue(out[0].url.endsWith("s01e01_480.mp4?vs3-origin"))
        // qualities нет, но %s в ссылке -> пусто (сырой %s на CDN = 400)
        assertEquals(0, FilmixApi.parseEpisodeQualities(null, link).size)
        // qualities нет и %s нет -> auto (финальная ссылка)
        val auto = FilmixApi.parseEpisodeQualities(null, "https://x/s01e01.mp4")
        assertEquals(listOf("auto"), auto.map { it.quality })
    }

    @Test
    fun parseEpisodeQualities_only720p_dropped() {
        // эпизод, где под кап ничего нет (только 720p) -> пусто: плеер не должен получить превью
        val link = "https://x/s02e05_%s.mp4"
        assertEquals(0, FilmixApi.parseEpisodeQualities(JSONArray().put(720).put(1080), link).size)
    }
}
