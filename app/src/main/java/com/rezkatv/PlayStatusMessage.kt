package com.rezkatv

/**
 * T17.3: единая карта «исход блокировки → сообщение пользователю».
 * Чистая функция (без Android-зависимостей) — покрыта юнит-тестом PlayStatusMessageTest.
 */
internal object PlayStatusMessage {
    fun forBlockedOutcome(
        keptCount: Int,
        rawCount: Int,
        stubbed: Int,
        status: StubCheck.StreamStatus,
        qualities: List<String>,
    ): String = when {
        keptCount == 0 && status == StubCheck.StreamStatus.PREMIUM_REQUIRED ->
            "⚠️ Премиум-контент: Rezka отдаёт заглушку (premium_content=1). Требуется подписка или Filmix."
        keptCount == 0 && status == StubCheck.StreamStatus.NETWORK_ERROR ->
            "⚠️ Сеть не дала проверить потоки (NETWORK_ERROR). Попробуйте позже."
        keptCount == 0 && rawCount > 0 ->
            "⚠️ Стена/заглушка: вместо фильма пришёл клип. Попробуйте другое зеркало/озвучку."
        keptCount == 0 ->
            "Поток не найден (EMPTY_STREAM). Попробуйте другое зеркало/позже."
        stubbed > 0 ->
            "Качества: " + qualities.joinToString(", ") + "  (заглушек отсеяно: $stubbed)"
        else ->
            "Качества: " + qualities.joinToString(", ")
    }
}
