package com.marsel.wledplayer.skip

import com.marsel.wledplayer.skip.sources.AniSkipSource
import com.marsel.wledplayer.skip.sources.EpisodeQuery
import com.marsel.wledplayer.skip.sources.Evidence
import com.marsel.wledplayer.skip.sources.IntroDbSource
import com.marsel.wledplayer.skip.sources.SourceReply
import com.marsel.wledplayer.skip.sources.TheIntroDbSource
import com.marsel.wledplayer.skip.sources.TimecodeSource
import com.marsel.wledplayer.skip.truth.TruthFusion

/** Итог похода за тайм-кодами. */
sealed interface IntroResult {
    data class Found(val timeline: SkipTimeline) : IntroResult
    /** Источники ответили, что данных нет. Можно запомнить ненадолго. */
    data object NoData : IntroResult
    /** Сбой сети или сервера: запоминать нельзя. */
    data class Failed(val reason: String) : IntroResult
}

/**
 * Точка входа за тайм-кодами: обходит источники, собирает их записи и отдаёт готовую истину.
 * Разбор ответов живёт в источниках, сборка истины — в TruthFusion, здесь только обход и склейка.
 */
class TimecodeHub(private val sources: List<TimecodeSource> = defaultSources()) {

    fun load(query: EpisodeQuery): IntroResult {
        val evidence = ArrayList<Evidence>()
        var postCredits: Long? = null
        var failure: String? = null

        for (source in sources) {
            if (!source.appliesTo(query)) continue
            when (val reply = source.fetch(query)) {
                is SourceReply.Ok -> {
                    evidence.addAll(reply.evidence)
                    reply.postCreditsStartMs?.let { postCredits = it }
                }
                SourceReply.Empty -> Unit
                is SourceReply.Fail -> failure = reply.reason
            }
        }

        // Данных нет ни у кого: если при этом кто-то падал — это сбой, а не «нет тайм-кодов»
        if (evidence.isEmpty()) return if (failure != null) IntroResult.Failed(failure) else IntroResult.NoData

        val truth = TruthFusion.fuse(query, evidence, postCredits, profile = null)
        val timeline = toTimeline(truth)
        return if (timeline.segments.isEmpty()) IntroResult.NoData else IntroResult.Found(timeline)
    }

    /** Переводим истину в то, что понимает решатель: пустые и «сегмента нет» сюда не попадают. */
    private fun toTimeline(truth: com.marsel.wledplayer.skip.truth.EpisodeTruth): SkipTimeline {
        val segments = truth.segments
            .filter { !it.absent }
            .map { s ->
                SkipSegment(
                    kind = s.kind,
                    startMs = s.startMs,
                    endMs = s.endMs,
                    votes = s.confirmedBy,
                    source = s.sources.joinToString("+"),
                    guessed = s.guessed
                )
            }
        return SkipTimeline(segments, truth.postCreditsStartMs)
    }

}

/** Источники по умолчанию: два работают по IMDb, третий ищет аниме по названию. */
private fun defaultSources(): List<TimecodeSource> = listOf(
    TheIntroDbSource(),
    IntroDbSource(),
    AniSkipSource()
)
