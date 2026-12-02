package com.marsel.wledplayer.skip.truth

import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.EpisodeQuery
import com.marsel.wledplayer.skip.sources.Evidence
import kotlin.math.abs
import kotlin.math.max

/**
 * Сборка одного рабочего набора из ответов источников.
 *
 * Никаких сравнений и голосований: границы задаёт первый источник, у которого есть данные
 * по этому виду, а остальные нужны только чтобы закрыть дырки (например, у титров нет конца —
 * берём у другого). Серия совсем без данных добирается сезонным профилем, но как догадка:
 * по догадке автоскип не включаем, только кнопка.
 */
object TruthFusion {

    fun fuse(
        query: EpisodeQuery,
        evidence: List<Evidence>,
        postCreditsStartMs: Long? = null,
        profile: SeasonProfile? = null
    ): EpisodeTruth {
        val byKind = evidence.groupBy { it.kind }
        val segments = ArrayList<FusedSegment>()
        var absentKinds = 0

        for (kind in SkipKind.values()) {
            val forKind = byKind[kind].orEmpty()
            val real = forKind.filter { !it.absent }
            if (real.isEmpty()) {
                if (forKind.isNotEmpty()) {
                    // источники прямо сказали: сегмента в этой серии нет
                    absentKinds++
                } else {
                    // данных нет — пробуем сезонный профиль, но только как догадку
                    profile?.let { p -> guessed(kind, p)?.let { segments.add(it) } }
                }
                continue
            }
            segments.add(merge(kind, real))
        }

        val ordered = segments.sortedBy { it.startMs }
        return EpisodeTruth(
            season = query.season,
            episode = query.episode,
            segments = ordered,
            postCreditsStartMs = postCreditsStartMs,
            coverage = Coverage(
                known = ordered.count { !it.guessed },
                guessed = ordered.count { it.guessed },
                absent = absentKinds,
                total = SkipKind.values().size
            )
        )
    }

    /**
     * Границы берём у первого по приоритету источника, ничего не сравнивая и не усредняя.
     * Если у него чего-то не хватает (например, конец титров неизвестен — «до конца серии»),
     * дырку закрывает следующий источник, у которого это поле есть.
     */
    private fun merge(kind: SkipKind, real: List<Evidence>): FusedSegment {
        // порядок в списке зависит от того, кто как ответил, поэтому опираемся на вес источника
        val ordered = real.sortedByDescending { it.source.weight }
        val base = ordered.first()
        val start = base.startMs ?: ordered.mapNotNull { it.startMs }.minOrNull() ?: 0L
        val end = base.endMs ?: ordered.firstOrNull { it.endMs != null }?.endMs
        val donors = ordered.map { it.source.label }.distinct() - base.source.label
        return FusedSegment(
            kind = kind,
            startMs = start,
            endMs = end,
            confidence = 1.0,
            sources = listOf(base.source.label) + donors,
            confirmedBy = 1,
            guessed = false
        )
    }

    /** Добор дырок: серия без данных получает границы из сезонного профиля, но как догадку. */
    private fun guessed(kind: SkipKind, profile: SeasonProfile): FusedSegment? {
        val bounds = when (kind) {
            SkipKind.INTRO -> profile.intro
            SkipKind.CREDITS -> profile.credits
            SkipKind.RECAP -> null
        } ?: return null
        return FusedSegment(
            kind = kind,
            startMs = bounds.startMs,
            endMs = bounds.endMs,
            confidence = TruthRules.GUESS_CONFIDENCE,
            sources = listOf("профиль сезона"),
            confirmedBy = 0,
            guessed = true
        )
    }

    /**
     * Сезонный профиль: типичные границы по сериям сезона, где данные есть.
     * Берём только при малом разбросе — если заставка в сезоне меняется (второй OP),
     * профиль не строим, иначе на сериях со второй заставкой подставили бы первую.
     */
    fun seasonProfile(known: List<EpisodeTruth>): SeasonProfile? {
        val intros = known.mapNotNull { t -> t.segments.firstOrNull { it.kind == SkipKind.INTRO && !it.guessed } }
        val credits = known.mapNotNull { t -> t.segments.firstOrNull { it.kind == SkipKind.CREDITS && !it.guessed } }
        val intro = profiled(intros.map { it.startMs }, intros.map { it.endMs })
        val credit = profiled(credits.map { it.startMs }, credits.map { it.endMs })
        val episodes = max(intros.size, credits.size)
        if (episodes < TruthRules.PROFILE_MIN_EPISODES) return null
        if (intro == null && credit == null) return null
        return SeasonProfile(intro, credit, episodes)
    }

    /** Медиана границ и разброс (MAD) по сериям сезона. */
    private fun profiled(starts: List<Long>, ends: List<Long?>): ProfiledBounds? {
        if (starts.size < TruthRules.PROFILE_MIN_EPISODES) return null
        val start = median(starts) ?: return null
        val spread = median(starts.map { abs(it - start) }) ?: return null
        if (spread > TruthRules.PROFILE_MAX_MAD_MS) return null
        return ProfiledBounds(start, median(ends.filterNotNull()), spread)
    }

    private fun median(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
