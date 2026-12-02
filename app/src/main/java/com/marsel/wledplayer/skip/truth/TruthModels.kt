package com.marsel.wledplayer.skip.truth

import com.marsel.wledplayer.skip.SkipKind

/** Итог по одному виду сегмента: границы, кто подтвердил, насколько уверены. */
data class FusedSegment(
    val kind: SkipKind,
    val startMs: Long,
    val endMs: Long?,
    val confidence: Double,
    /** Кто подтвердил границы — по этим именам видно, откуда взялась истина. */
    val sources: List<String>,
    val confirmedBy: Int,
    /** Догадка (переносили с других серий) — автоскип по ней не делаем. */
    val guessed: Boolean,
    /** Источники уверены, что сегмента в серии нет. */
    val absent: Boolean = false
)

/** Сколько серий сезона знаем точно, сколько догадками, где точно нет. */
data class Coverage(val known: Int, val guessed: Int, val absent: Int, val total: Int)

/** Истина по серии: сегменты и начало сцены после титров. */
data class EpisodeTruth(
    val season: Int,
    val episode: Int,
    val segments: List<FusedSegment>,
    val postCreditsStartMs: Long? = null,
    val coverage: Coverage = Coverage(0, 0, 0, 1)
)

/** Типичные границы вида по сезону: считаем по сериям, где данные есть. */
data class ProfiledBounds(val startMs: Long, val endMs: Long?, val spreadMs: Long)

/** Сезонный профиль: одна заставка на сезон (ситкомы, аниме с одним OP). */
data class SeasonProfile(val intro: ProfiledBounds?, val credits: ProfiledBounds?, val episodes: Int)

/** Один кластер — записи источников, у которых границы совпали в пределах допуска. */
data class SegmentCluster(val members: List<com.marsel.wledplayer.skip.sources.Evidence>)
