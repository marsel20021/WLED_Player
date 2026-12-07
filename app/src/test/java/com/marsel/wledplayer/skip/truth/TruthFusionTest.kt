package com.marsel.wledplayer.skip.truth

import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.EpisodeQuery
import com.marsel.wledplayer.skip.sources.Evidence
import com.marsel.wledplayer.skip.sources.SourceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сборка набора из ответов источников: без сравнений и усреднений. */
class TruthFusionTest {

    private val duration = 1_500_000L // 25 минут

    private fun query(episode: Int = 1) = EpisodeQuery(
        imdbId = "tt0944947",
        kinopoiskId = 464_963,
        title = "Игра престолов",
        year = 2011,
        season = 1,
        episode = episode,
        durationMs = duration
    )

    private fun ev(
        kind: SkipKind,
        start: Long?,
        end: Long?,
        source: SourceId,
        absent: Boolean = false
    ) = Evidence(kind, start, end, source, votes = 0, absent = absent)

    @Test
    fun `границы берутся у первого источника с данными, второй ничего не сдвигает`() {
        val evidence = listOf(
            ev(SkipKind.INTRO, 435_000, 536_000, SourceId.THE_INTRO_DB),
            ev(SkipKind.INTRO, 437_000, 538_000, SourceId.INTRO_DB)
        )
        val intro = TruthFusion.fuse(query(), evidence).segments.single()
        assertEquals(435_000L, intro.startMs)
        assertEquals(536_000L, intro.endMs)
        assertEquals("TheIntroDB", intro.sources.first())
        assertEquals(1, intro.confirmedBy)
    }

    @Test
    fun `дырка закрывается другим источником - конец титров берём у того, у кого он есть`() {
        val evidence = listOf(
            ev(SkipKind.CREDITS, 1_400_000, null, SourceId.THE_INTRO_DB),
            ev(SkipKind.CREDITS, 1_402_000, 1_499_000, SourceId.INTRO_DB)
        )
        val credits = TruthFusion.fuse(query(), evidence).segments.single()
        assertEquals(1_400_000L, credits.startMs) // начало от первого
        assertEquals(1_499_000L, credits.endMs)   // конец дотянут от второго
        assertTrue(credits.sources.contains("IntroDB"))
    }

    @Test
    fun `если источник сказал что сегмента нет, вида в таймлайне не будет`() {
        val evidence = listOf(
            ev(SkipKind.RECAP, 0, 0, SourceId.THE_INTRO_DB, absent = true),
            ev(SkipKind.INTRO, 30_000, 130_000, SourceId.THE_INTRO_DB)
        )
        val truth = TruthFusion.fuse(query(), evidence)
        assertTrue(truth.segments.none { it.kind == SkipKind.RECAP })
        assertEquals(SkipKind.INTRO, truth.segments.single().kind)
        assertEquals(1, truth.coverage.absent)
    }

    @Test
    fun `записи больше не фильтруются - что источник дал, то и берём`() {
        // Разные версии серии у AniSkip (op и mixed-op) приходят как есть,
        // выбор между ними делает сам источник, а не сборка
        val evidence = listOf(
            ev(SkipKind.INTRO, 28_783, 118_783, SourceId.ANI_SKIP),
            ev(SkipKind.INTRO, 435_000, 536_000, SourceId.THE_INTRO_DB)
        )
        val intro = TruthFusion.fuse(query(), evidence).segments.single()
        assertEquals(435_000L, intro.startMs) // первый источник в списке — TheIntroDB
    }

    @Test
    fun `сезонный профиль переносит заставку на серию без данных, но как догадку`() {
        val known = (1..4).map { ep ->
            TruthFusion.fuse(query(ep), listOf(ev(SkipKind.INTRO, 30_000, 130_000, SourceId.THE_INTRO_DB)))
        }
        val profile = TruthFusion.seasonProfile(known)!!
        assertEquals(4, profile.episodes)

        val truth = TruthFusion.fuse(query(9), emptyList(), profile = profile)
        val intro = truth.segments.single()
        assertTrue(intro.guessed)
        assertEquals(30_000L, intro.startMs)
        assertTrue("по догадке автоскип включать нельзя", intro.confidence < TruthRules.MIN_AUTO_CONFIDENCE)
    }

    @Test
    fun `профиль не строится, если заставка в сезоне плавает`() {
        val starts = listOf(30_000L, 60_000L, 300_000L)
        val known = starts.map { start ->
            TruthFusion.fuse(query(1), listOf(ev(SkipKind.INTRO, start, start + 100_000, SourceId.THE_INTRO_DB)))
        }
        assertNull(TruthFusion.seasonProfile(known))
    }
}
