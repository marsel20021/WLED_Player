package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.SkipKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разбор ответов источников — на реальных ответах, снятых при разборе расхождений. */
class SourcesParseTest {

    private val theIntro = TheIntroDbSource()
    private val introDb = IntroDbSource()
    private val aniSkip = AniSkipSource()

    @Test
    fun `TheIntroDB читает заставку и титры, конец без поля значит до конца серии`() {
        val json = """
            {"intro":{"start_ms":435985,"end_ms":535607,"submission_count":7},
             "credits":{"start_ms":3629912,"end_ms":null,"submission_count":3},
             "group_duration_ms":3696273}
        """.trimIndent()
        val evidence = theIntro.parse(json)!!
        val intro = evidence.first { it.kind == SkipKind.INTRO }
        assertEquals(435_985L, intro.startMs)
        assertEquals(535_607L, intro.endMs)
        assertEquals(7, intro.votes)
        assertEquals(3_696_273L, intro.episodeLengthMs)
        val credits = evidence.first { it.kind == SkipKind.CREDITS }
        assertEquals(3_629_912L, credits.startMs)
        assertNull(credits.endMs)
    }

    @Test
    fun `TheIntroDB нулевой рекап значит сегмента нет, а не нет данных`() {
        val evidence = theIntro.parse("""{"recap":{"start_ms":0,"end_ms":0,"submission_count":0}}""")!!
        assertTrue(evidence.single { it.kind == SkipKind.RECAP }.absent)
    }

    @Test
    fun `TheIntroDB мусор вместо JSON не ломает разбор`() {
        assertNull(theIntro.parse("<html>oops"))
    }

    @Test
    fun `IntroDB переводит секунды в миллисекунды и читает сцену после титров`() {
        val json = """{"intro":{"start_ms":435000,"end_ms":536000},
                       "outro":{"start_sec":3631.5,"end_sec":3699.5},
                       "post_credits":{"start_sec":3700.0}}"""
        val evidence = introDb.parse(json)!!
        assertEquals(435_000L, evidence.first { it.kind == SkipKind.INTRO }.startMs)
        val credits = evidence.first { it.kind == SkipKind.CREDITS }
        assertEquals(3_631_500L, credits.startMs)
        assertEquals(3_699_500L, credits.endMs)
        assertEquals(3_700_000L, introDb.postCreditsStart(json))
    }

    @Test
    fun `IntroDB флаги no_intro и no_recap значат что сегментов в серии нет`() {
        val json = """{"no_intro":true,"no_recap":true,"outro":{"start_sec":3600,"end_sec":3690}}"""
        val evidence = introDb.parse(json)!!
        assertTrue(evidence.first { it.kind == SkipKind.INTRO }.absent)
        assertTrue(evidence.first { it.kind == SkipKind.RECAP }.absent)
        assertTrue(evidence.none { it.kind == SkipKind.CREDITS && it.absent })
    }

    @Test
    fun `AniSkip понимает op, ed и recap, а preview пропускает`() {
        val json = """{"found":true,"results":[
            {"skipType":"op","interval":{"startTime":28.783,"endTime":118.783},"episodeLength":1500.04},
            {"skipType":"ed","interval":{"startTime":1387.996,"endTime":1500.0},"episodeLength":1500.146},
            {"skipType":"recap","interval":{"startTime":0,"endTime":20.0},"episodeLength":1500.0},
            {"skipType":"preview","interval":{"startTime":1400,"endTime":1420},"episodeLength":1500.0}]}"""
        val evidence = aniSkip.parse(json, 1_500_000L)!!
        assertEquals(setOf(SkipKind.INTRO, SkipKind.RECAP, SkipKind.CREDITS), evidence.map { it.kind }.toSet())
        assertEquals(28_783L, evidence.first { it.kind == SkipKind.INTRO }.startMs)
        assertEquals(1_387_996L, evidence.first { it.kind == SkipKind.CREDITS }.startMs)
    }

    @Test
    fun `AniSkip при op и mixed-op оставляет тот, чья длина серии ближе к настоящей`() {
        val json = """{"found":true,"results":[
            {"skipType":"op","interval":{"startTime":28.783,"endTime":118.783},"episodeLength":1500.04},
            {"skipType":"mixed-op","interval":{"startTime":186.231,"endTime":276.231},"episodeLength":1439.98}]}"""
        // настоящая длина ближе к mixed-варианту — берём его
        assertEquals(186_231L, aniSkip.parse(json, 1_440_000L)!!.single().startMs)
        // а тут ближе чистый op — берём его
        assertEquals(28_783L, aniSkip.parse(json, 1_500_000L)!!.single().startMs)
    }

    @Test
    fun `Shikimori выбирает аниме по точному названию, иначе по году`() {
        val json = """[{"id":999,"name":"One Piece Film","russian":"Ван-Пис: Фильм","year":2000},
                       {"id":21,"name":"One Piece","russian":"Ван-Пис","year":1999}]"""
        val ids = ShikimoriIds()
        assertEquals(21, ids.pick(json, "Ван-Пис", 1999))
        assertEquals(21, ids.pick(json, "One Piece", null))
        assertNull(ids.pick("не json", "One Piece", null))
    }
}
