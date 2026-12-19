package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T19 (решение диспетчера 1): хост-статистика постеров — ground truth живости хостов. */
class PosterHostStatsTest {

    @Test
    fun emptySummary() {
        PosterHostStats.clear()
        assertEquals("(no poster loads)", PosterHostStats.summary())
    }

    @Test
    fun okAndDeadVerdicts() {
        PosterHostStats.clear()
        PosterHostStats.record("https://kinogo-hd.moy.su/_ld/39/1.webp", true)
        PosterHostStats.record("http://kinokong.es/uploads/a.webp", false)
        PosterHostStats.record("http://kinokong.es/uploads/b.webp", false)
        val s = PosterHostStats.summary()
        assertTrue(s.contains("kinogo-hd.moy.su: ok=1 fail=0 OK"))
        assertTrue(s.contains("kinokong.es: ok=0 fail=2 DEAD"))
    }

    @Test
    fun mixedVerdict() {
        PosterHostStats.clear()
        PosterHostStats.record("https://kinogo.is/a.webp", true)
        PosterHostStats.record("https://kinogo.is/b.webp", false)
        assertTrue(PosterHostStats.summary().contains("kinogo.is: ok=1 fail=1 MIXED"))
    }

    @Test
    fun hostOfLowercasesAndParses() {
        assertEquals("kinokong.es", PosterHostStats.hostOf("HTTPS://KINOKONG.ES:443/uploads/x.webp"))
        // битый URL — fallback на саму строку (обрезанную), без исключения
        assertEquals("not a url", PosterHostStats.hostOf("not a url"))
    }
}