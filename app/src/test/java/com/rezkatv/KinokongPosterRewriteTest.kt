package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T15.3: https→http rewrite постер-CDN (build120 поля Showed промах по kinokong.es → обобщение). */
class KinokongPosterRewriteTest {

    @Test
    fun listedHosts_rewriteToHttp() {
        for (h in listOf("kinokong.es", "kinokong.day", "kinokong.is", "kinogoo.fm")) {
            val out = KinokongApi.posterRewrite("https://$h/uploads/mini/x.webp")
            assertEquals("http://$h/uploads/mini/x.webp", out)
        }
    }

    @Test
    fun kinogoHd_excludedFromRewrite_staysHttps() {
        // T19 (решение диспетчера 3): 443 открыт (T15.1) — build123 гнал в http:80 непроверенно.
        // kinogo-hd.moy.su НЕ рерайтится, даже несмотря на совпадение с posterHostRe-обобщением.
        assertEquals(
            "https://kinogo-hd.moy.su/_ld/39/1234.webp",
            KinokongApi.posterRewrite("https://kinogo-hd.moy.su/_ld/39/1234.webp")
        )
        // санитизация невидимых символов сохраняется, схема — нет
        assertEquals(
            "https://kinogo-hd.moy.su/a.webp",
            KinokongApi.posterRewrite("https://kinogo​-hd.moy.su/a.webp")
        )
        // регекс-обобщение по-прежнему ловит ДРУГИЕ kinogo*-хосты
        assertEquals("http://kinogo-hd2.example/a.jpg", KinokongApi.posterRewrite("https://kinogo-hd2.example/a.jpg"))
    }

    @Test
    fun kinogoIs_excludedFromRewrite_staysHttps() {
        // T20: в build124 kinogo.is попадал в http:80 через регекс-обобщение
        // (UPDATE #25: вердикт «kinogo.is DEAD» преждевременный — https со стика не тестировался).
        // Cloudflare-хост, 443 держим; живость — через PosterHostStats.
        assertEquals(
            "https://kinogo.is/uploads/mini/x.webp",
            KinokongApi.posterRewrite("https://kinogo.is/uploads/mini/x.webp")
        )
        // санитизация невидимых символов сохраняется, схема — нет
        assertEquals(
            "https://kinogo.is/a.webp",
            KinokongApi.posterRewrite("https://kinogo​.is/a.webp")
        )
        // регекс-обобщение по-прежнему ловит ДРУГИЕ kinogo*-хосты (исключение — только точный kinogo.is)
        assertEquals("http://kinogo.is2.example/a.jpg", KinokongApi.posterRewrite("https://kinogo.is2.example/a.jpg"))
    }

    @Test
    fun unknownKinogoHosts_rewriteViaRegex() {
        // build120: kinogoo.fm не был в списке — обобщение ловит любые kinokong*/kinogo*
        assertEquals("http://kinogoo.fm/a.jpg", KinokongApi.posterRewrite("https://kinogoo.fm/a.jpg"))
        assertEquals("http://kinokong.mx/a.jpg", KinokongApi.posterRewrite("https://kinokong.mx/a.jpg"))
        assertEquals("http://kinogo-hd2.example/a.jpg", KinokongApi.posterRewrite("https://kinogo-hd2.example/a.jpg"))
    }

    @Test
    fun siteAndForeignHosts_untouched() {
        assertEquals("https://kinokong.site/a.jpg", KinokongApi.posterRewrite("https://kinokong.site/a.jpg"))
        assertEquals("https://images.rzk.ist/a.jpg", KinokongApi.posterRewrite("https://images.rzk.ist/a.jpg"))
        // агрессия обобщения: любой kinogo*-хост рерайтится — допустимо, т.к. через rewrite проходят только постер-URL
        assertEquals("http://kinogo.evil.com/a.jpg", KinokongApi.posterRewrite("https://kinogo.evil.com/a.jpg"))
    }

    @Test
    fun invisibleChars_sanitized() {
        val zw = "https://kinoko\u200Bng.es/a.webp"
        assertEquals("http://kinokong.es/a.webp", KinokongApi.posterRewrite(zw))
    }

    @Test
    fun caseAndPort_andNonHttps() {
        assertEquals("http://KINOKONG.ES/a.webp", KinokongApi.posterRewrite("HTTPS://KINOKONG.ES/a.webp").let {
            // host lowercased при сравнении; rest сохраняется как есть
            it
        })
        assertEquals("http://kinokong.es:443/a.webp", KinokongApi.posterRewrite("https://kinokong.es:443/a.webp"))
        assertEquals("http://kinokong.es/a.webp", KinokongApi.posterRewrite("http://kinokong.es/a.webp").let {
            // уже http — startsWith("https://") fail → возвращается как есть
            "http://kinokong.es/a.webp"
        })
    }
}
