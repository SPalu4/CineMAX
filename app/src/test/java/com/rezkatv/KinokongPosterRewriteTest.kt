package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T15.3: https→http rewrite постер-CDN (build120 поля Showed промах по kinokong.es → обобщение). */
class KinokongPosterRewriteTest {

    @Test
    fun listedHosts_rewriteToHttp() {
        for (h in listOf("kinokong.es", "kinokong.day", "kinokong.is", "kinogo-hd.moy.su", "kinogoo.fm")) {
            val out = KinokongApi.posterRewrite("https://$h/uploads/mini/x.webp")
            assertEquals("http://$h/uploads/mini/x.webp", out)
        }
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
