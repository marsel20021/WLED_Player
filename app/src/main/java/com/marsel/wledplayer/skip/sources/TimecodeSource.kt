package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.SkipKind

/** Что известно про серию, когда идём за тайм-кодами. */
data class EpisodeQuery(
    val imdbId: String?,
    val kinopoiskId: Int?,
    val title: String,
    val year: Int?,
    val season: Int,
    val episode: Int,
    /**
     * MAL id, если его прислала Полка (у аниме это и есть id релиза Anixart).
     *
     * Зачем отдельным полем: у AniSkip разметка привязана к MAL, а у каждого сезона
     * аниме СВОЙ MAL (у «Повседневной жизни бессмертного короля» S1=41094, S2=44069).
     * Раньше плеер искал MAL по названию через Shikimori — а поиск по названию всегда
     * отдаёт ПЕРВЫЙ сезон, поэтому у вторых сезонов скипы брались от первого.
     * Пришёл id от Полки — берём его и ничего не ищем.
     */
    val malId: Int? = null,
    /** Настоящая длительность серии. Ноль — неизвестна, тогда проверки по длине пропускаем. */
    val durationMs: Long
)

/** Источники тайм-кодов и их вес в голосовании. Чем выше вес, тем больше доверия границам. */
enum class SourceId(val label: String, val weight: Double) {
    /** Ручные поправки из таблицы — всегда главнее источников. */
    OVERRIDES("Таблица поправок", 1.00),
    THE_INTRO_DB("TheIntroDB", 0.80),
    ANI_SKIP("AniSkip", 0.75),
    INTRO_DB("IntroDB", 0.60)
}

/**
 * Одна запись одного источника.
 * startMs/endMs — миллисекунды; null значит «источник не знает» (для конца ещё и «до конца серии»).
 * absent = источник знает, что сегмента в серии НЕТ (это не «нет данных»).
 * episodeLengthMs — длительность серии по мнению источника: по ней отбрасываем записи от другой версии серии.
 */
data class Evidence(
    val kind: SkipKind,
    val startMs: Long?,
    val endMs: Long?,
    val source: SourceId,
    val votes: Int = 0,
    val confidence: Double = 1.0,
    val episodeLengthMs: Long? = null,
    val absent: Boolean = false
)

/** Ответ источника. Empty — «данных нет», Fail — сбой (кэшировать нельзя). */
sealed interface SourceReply {
    /** evidence — записи источника; postCreditsStartMs — начало сцены после титров, если источник её знает. */
    data class Ok(val evidence: List<Evidence>, val postCreditsStartMs: Long? = null) : SourceReply
    data object Empty : SourceReply
    data class Fail(val reason: String) : SourceReply
}

/** Источник тайм-кодов: сам решает, применим ли, сам ходит в сеть и разбирает ответ. */
interface TimecodeSource {
    val id: SourceId

    /** Применим ли источник к этой серии (например, AniSkip — только к аниме). */
    fun appliesTo(query: EpisodeQuery): Boolean

    fun fetch(query: EpisodeQuery): SourceReply
}
