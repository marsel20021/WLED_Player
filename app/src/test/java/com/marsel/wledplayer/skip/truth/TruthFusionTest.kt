package com.marsel.wledplayer.skip.truth

import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.EpisodeQuery
import com.marsel.wledplayer.skip.sources.Evidence
import com.marsel.wledplayer.skip.sources.SourceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сборка истины: противоречия источников, дырки, догадки. */
class TruthFusionTest {

    private val duration = 1_500_000L // 25 минут — как у серии аниме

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
        length: Long? = null,
        absent: Boolean = false
    ) = Evidence(kind, start, end, source, votes = 0, episodeLengthMs = length, absent = absent)

    @Test
    fun `два близких источника дают медиану границ, одиночный выброс остаётся в стороне`() {
        val evidence = listOf(
            ev(SkipKind.INTRO, 435_000, 536_000, SourceId.THE_INTRO_DB),
            ev(SkipKind.INTRO, 437_000, 538_000, SourceId.INTRO_DB),
            ev(SkipKind.INTRO, 600_000, 700_000, SourceId.ANI_SKIP)
        )
        val intro = TruthFusion.fuse(query(), evidence).segments.single { it.kind == SkipKind.INTRO }
        assertEquals(437_000L, intro.startMs)
        assertEquals(538_000L, intro.endMs)
        assertEquals(2, intro.confirmedBy)
    }

    @Test
    fun `конец титров дотягивается от донора, провенанс при этом честный`() {
        val evidence = listOf(
            ev(SkipKind.CREDITS, 1_400_000, null, SourceId.THE_INTRO_DB),
            ev(SkipKind.CREDITS, 1_402_000, 1_499_000, SourceId.INTRO_DB)
        )
        val credits = TruthFusion.fuse(query(), evidence).segments.single { it.kind == SkipKind.CREDITS }
        assertEquals(1_499_000L, credits.endMs)
        assertEquals(2, credits.confirmedBy)
        assertEquals(2, credits.sources.size)
    }

    @Test
    fun `если все источники говорят что рекапа нет, вида в таймлайне не будет`() {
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
    fun `запись от другой версии серии отбрасывается по длине`() {
        val evidence = listOf(
            ev(SkipKind.INTRO, 30_000, 130_000, SourceId.ANI_SKIP, length = 1_440_000),
            ev(SkipKind.INTRO, 435_000, 536_000, SourceId.THE_INTRO_DB, length = duration)
        )
        val intro = TruthFusion.fuse(query(), evidence).segments.single { it.kind == SkipKind.INTRO }
        assertEquals(435_000L, intro.startMs)
        assertEquals(1, intro.confirmedBy)
    }

    @Test
    fun `пересказ обрезается по началу заставки`() {
        val evidence = listOf(
            ev(SkipKind.RECAP, 0, 60_000, SourceId.THE_INTRO_DB),
            ev(SkipKind.INTRO, 45_000, 145_000, SourceId.THE_INTRO_DB)
        )
        val segments = TruthFusion.fuse(query(), evidence).segments
        assertEquals(45_000L, segments.first { it.kind == SkipKind.RECAP }.endMs)
    }

    @Test
    fun `титры в первой половине серии — не титры`() {
        val evidence = listOf(ev(SkipKind.CREDITS, 200_000, 300_000, SourceId.INTRO_DB))
        assertTrue(TruthFusion.fuse(query(), evidence).segments.isEmpty())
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
