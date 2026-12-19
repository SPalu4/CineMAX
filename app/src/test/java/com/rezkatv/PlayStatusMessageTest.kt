package com.rezkatv

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayStatusMessageTest {

    @Test
    fun premiumRequired() {
        assertEquals(
            "⚠️ Премиум-контент: Rezka отдаёт заглушку (premium_content=1). Требуется подписка или Filmix.",
            PlayStatusMessage.forBlockedOutcome(0, 5, 5, StubCheck.StreamStatus.PREMIUM_REQUIRED, listOf("360p", "480p"))
        )
    }

    @Test
    fun networkError() {
        assertEquals(
            "⚠️ Сеть не дала проверить потоки (NETWORK_ERROR). Попробуйте позже.",
            PlayStatusMessage.forBlockedOutcome(0, 0, 0, StubCheck.StreamStatus.NETWORK_ERROR, emptyList())
        )
    }

    @Test
    fun clipInsteadOfMovie() {
        assertEquals(
            "⚠️ Стена/заглушка: вместо фильма пришёл клип. Попробуйте другое зеркало/озвучку.",
            PlayStatusMessage.forBlockedOutcome(0, 5, 0, StubCheck.StreamStatus.SHORT_CLIP, emptyList())
        )
    }

    @Test
    fun emptyStream() {
        assertEquals(
            "Поток не найден (EMPTY_STREAM). Попробуйте другое зеркало/позже.",
            PlayStatusMessage.forBlockedOutcome(0, 0, 0, StubCheck.StreamStatus.EMPTY_STREAM, emptyList())
        )
    }

    @Test
    fun qualitiesWithStubsFiltered() {
        assertEquals(
            "Качества: 720p, 1080p  (заглушек отсеяно: 3)",
            PlayStatusMessage.forBlockedOutcome(2, 5, 3, StubCheck.StreamStatus.VALID_STREAM, listOf("720p", "1080p"))
        )
    }

    @Test
    fun qualitiesClean() {
        assertEquals(
            "Качества: 720p, 1080p",
            PlayStatusMessage.forBlockedOutcome(2, 2, 0, StubCheck.StreamStatus.VALID_STREAM, listOf("720p", "1080p"))
        )
    }
}
