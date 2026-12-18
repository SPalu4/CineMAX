package com.rezkatv

data class RezkaItem(
    val title: String,
    val url: String,
    val poster: String
)

data class StreamQuality(val quality: String, val url: String, val isPro: Boolean = false)

/** Тип контента (T11: решение Астры UPDATE #8/Q4 — год НЕ определяет тип). */
enum class ContentType { MOVIE, SERIES, UNKNOWN }

/**
 * Единый статус источника (T11.2/T11.5, спека Астры UPDATE #8/Q4).
 * NOT_FOUND без бесконечных повторов; UNSUPPORTED — тип не поддерживается нами.
 */
enum class SourceStatus {
    AVAILABLE,
    PREMIUM_REQUIRED,
    SHORT_CLIP,
    NOT_FOUND,
    EMPTY_STREAM,
    HTTP_ERROR,
    NETWORK_ERROR,
    UNSUPPORTED
}

/**
 * Единый результат источника (T11.4/T11.5, data class из ответа Астры UPDATE #8/Q4).
 * catalog != playback: запись в агрегаторе = наличие ссылки, но не гарантия живого потока.
 */
data class SourceResult(
    val source: String,
    val status: SourceStatus,
    val title: String? = null,
    val year: Int? = null,
    val type: ContentType = ContentType.UNKNOWN,
    val qualities: List<StreamQuality> = emptyList(),
    val expiresAt: Long? = null,
    val errorCode: String? = null
)

data class Translator(val id: Int, val name: String, val isPremium: Boolean = false)

data class Episode(val season: Int, val number: Int, val title: String)

data class MovieInfo(
    val id: Long,
    val title: String,
    val poster: String,
    val description: String,
    val isSeries: Boolean,
    val defaultTranslatorId: Int,
    val translators: List<Translator>,
    val episodes: List<Episode>,
    val embeddedStreams: List<StreamQuality> = emptyList(),
    val imdbId: String = "",
    val kinopoiskId: Long = 0
)
