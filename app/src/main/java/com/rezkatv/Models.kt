package com.rezkatv

data class RezkaItem(
    val title: String,
    val url: String,
    val poster: String
)

data class StreamQuality(val quality: String, val url: String, val isPro: Boolean = false)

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
