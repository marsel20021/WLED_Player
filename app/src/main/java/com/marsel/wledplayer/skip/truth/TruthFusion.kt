package com.marsel.wledplayer.skip.truth

import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.EpisodeQuery
import com.marsel.wledplayer.skip.sources.Evidence
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Сборка истины: из записей источников получаем один непротиворечивый набор сегментов.
 *
 * Стадии: канон (отбрасываем неправдоподобное) -> согласование (кластеры по близости границ)
 * -> голосование (вес источника, голоса, сколько источников сошлось) -> ремонт (порядок видов)
 * -> добор дырок (сезонный профиль, с пометкой «догадка»).
 *
 * Цена ошибки выше цены пропуска: лучше не показать скип, чем прыгнуть в середину серии.
 * Поэтому у всего, что не подтверждено источниками, confidence ниже порога автоскипа.
 */
object TruthFusion {

    fun fuse(
        query: EpisodeQuery,
        evidence: List<Evidence>,
        postCreditsStartMs: Long? = null,
        profile: SeasonProfile? = null
    ): EpisodeTruth {
        val duration = query.durationMs
        val canon = evidence.filter { plausible(it, duration) }
        val fused = ArrayList<FusedSegment>()
        var absentKinds = 0

        for (kind in SkipKind.values()) {
            val forKind = canon.filter { it.kind == kind }
            if (forKind.isEmpty()) {
                // данных по виду нет — пробуем сезонный профиль, но только как догадку
                profile?.let { p -> guessed(kind, p)?.let { fused.add(it) } }
                continue
            }
            // «сегмента в серии нет» — это ответ, а не отсутствие данных: вида в таймлайне не будет
            val absent = forKind.filter { it.absent }
            if (absent.size == forKind.size) {
                absentKinds++
                continue
            }
            val clusters = cluster(forKind.filter { !it.absent }, duration)
            val winner = clusters.maxByOrNull { score(it) } ?: continue
            toSegment(kind, winner)?.let { fused.add(it) }
        }

        val repaired = repair(fused, duration)
        return EpisodeTruth(
            season = query.season,
            episode = query.episode,
            segments = repaired,
            postCreditsStartMs = postCreditsStartMs,
            coverage = Coverage(
                known = repaired.count { !it.guessed },
                guessed = repaired.count { it.guessed },
                absent = absentKinds,
                total = SkipKind.values().size
            )
        )
    }

    /** Отбрасываем записи, которые не могут быть правдой для этой серии. */
    private fun plausible(e: Evidence, durationMs: Long): Boolean {
        if (e.absent) return true
        if (durationMs <= 0) return true // длительность неизвестна — не гадаем
        val length = e.episodeLengthMs
        // запись сделана для другой версии серии (другая озвучка, другой монтаж)
        if (length != null && abs(length - durationMs) > (durationMs * TruthRules.LENGTH_TOLERANCE).toLong()) return false
        val start = e.startMs ?: 0L
        val end = e.endMs
        return when (e.kind) {
            SkipKind.INTRO, SkipKind.RECAP -> {
                val len = if (end != null) end - start else Long.MAX_VALUE
                start <= durationMs / 2 && len in TruthRules.MIN_INTRO_MS..TruthRules.MAX_INTRO_MS
            }
            SkipKind.CREDITS -> start >= durationMs / 2 && (end == null || end - start >= TruthRules.MIN_CREDITS_MS)
        }
    }

    /** Согласование: записи одного вида с близкими границами собираем в кластеры. */
    fun cluster(evidence: List<Evidence>, durationMs: Long): List<SegmentCluster> {
        val sorted = evidence.sortedBy { it.startMs ?: 0L }
        val groups = ArrayList<MutableList<Evidence>>()
        for (e in sorted) {
            val current = groups.lastOrNull()
            val reference = current?.firstOrNull()
            if (reference != null && close(reference, e, durationMs)) current.add(e) else groups.add(mutableListOf(e))
        }
        return groups.map { SegmentCluster(it) }
    }

    private fun close(a: Evidence, b: Evidence, durationMs: Long): Boolean {
        val tolStart = max(TruthRules.TOL_START_MS, (durationMs * TruthRules.TOL_START_RATIO).toLong())
        val tolEnd = max(TruthRules.TOL_END_MS, (durationMs * TruthRules.TOL_END_RATIO).toLong())
        val startOk = abs((a.startMs ?: 0L) - (b.startMs ?: 0L)) <= tolStart
        // «до конца серии» подходит к любому концу: конец дотянем от донора
        val endOk = a.endMs == null || b.endMs == null || abs(a.endMs - b.endMs) <= tolEnd
        return startOk && endOk
    }

    /** Голосование: вес источника и着他的 голоса, число сошедшихся источников. */
    fun score(cluster: SegmentCluster): Double {
        val best = cluster.members.maxOf { m ->
            m.source.weight * m.confidence * (1.0 + log10(1.0 + m.votes) / 4.0)
        }
        val agreement = when (cluster.members.map { it.source }.distinct().size) {
            1 -> 1.0
            2 -> 1.25
            else -> 1.4
        }
        return best * agreement
    }

    /** Границы победителя — медиана подтвердивших: один выброс не сдвинет заставку на минуту. */
    private fun toSegment(kind: SkipKind, cluster: SegmentCluster): FusedSegment? {
        val members = cluster.members
        val starts = members.mapNotNull { it.startMs }
        val start = median(starts) ?: starts.minOrNull() ?: 0L
        val ends = members.mapNotNull { it.endMs }
        // титры без конца — это «до конца серии», для заставки/рекапа такого не бывает
        val end = median(ends) ?: ends.maxOrNull() ?: if (kind == SkipKind.CREDITS) null else return null
        if (end != null && end <= start) return null
        return FusedSegment(
            kind = kind,
            startMs = start,
            endMs = end,
            confidence = score(cluster).coerceAtMost(1.0),
            sources = members.map { it.source.label }.distinct(),
            confirmedBy = members.map { it.source }.distinct().size,
            guessed = false
        )
    }

    /** Ремонт: истина должна быть непротиворечивой, иначе плеер начнёт прыгать в случайные места. */
    private fun repair(segments: List<FusedSegment>, durationMs: Long): List<FusedSegment> {
        val out = ArrayList<FusedSegment>()
        val recap = segments.firstOrNull { it.kind == SkipKind.RECAP }
        val intro = segments.firstOrNull { it.kind == SkipKind.INTRO }
        val credits = segments.firstOrNull { it.kind == SkipKind.CREDITS }

        // пересказ идёт первым: если перекрылись с заставкой, обрезаем пересказ
        if (recap != null && intro != null && recap.endMs != null && recap.endMs > intro.startMs) {
            out.add(recap.copy(endMs = intro.startMs))
        } else if (recap != null) {
            out.add(recap)
        }
        intro?.let { out.add(it) }
        // титры начинаются в последней трети серии, иначе это не титры
        if (credits != null) {
            val lateEnough = durationMs <= 0 || credits.startMs >= durationMs * 2 / 3
            if (lateEnough) out.add(credits)
        }
        return out.sortedBy { it.startMs }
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
     * Сезонный профиль: считаем по сериям сезона, где данные есть.
     * Профиль берём только при малом разбросе границ (см. PROFILE_MAX_MAD_MS) —
     * так сезон с двумя разными заставками в профиль не попадёт и чужой OP не подставится.
     */
    fun seasonProfile(known: List<EpisodeTruth>): SeasonProfile? {
        val intros = known.mapNotNull { t -> t.segments.firstOrNull { it.kind == SkipKind.INTRO && !it.guessed } }
        val credits = known.mapNotNull { t -> t.segments.firstOrNull { it.kind == SkipKind.CREDITS && !it.guessed } }
        val intro = profiled(intros.map { it.startMs }, intros.map { it.endMs })
        val credit = profiled(credits.map { it.startMs }, credits.map { it.endMs })
        val episodes = max(intros.size, credits.size)
        if (episodes < TruthRules.PROFILE_MIN_EPISODES) return null
        // профиль без границ бесполезен: значит ни заставка, ни титры в сезоне не постоянны
        if (intro == null && credit == null) return null
        return SeasonProfile(intro, credit, episodes)
    }

    /** Медиана границ и разброс (MAD). Разброс большой — значит заставка в сезоне не одна. */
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
