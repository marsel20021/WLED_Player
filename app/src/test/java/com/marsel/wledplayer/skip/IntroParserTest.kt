package com.marsel.wledplayer.skip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntroParserTest {

    private val theIntro = """
    {"intro":[{"start_ms":6000,"end_ms":102000,"submission_count":4},{"start_ms":8000,"end_ms":106000,"submission_count":9}],
     "recap":[],
     "credits":[{"start_ms":3000000,"end_ms":null,"submission_count":2}],
     "preview":[]}
    """.trimIndent()

    @Test
    fun `TheIntroDB отрезки сортируются по числу отметок`() {
        val d = parseTheIntroDb(theIntro)!!
        val intros = d.segments.filter { it.kind == SkipKind.INTRO }
        assertEquals(2, intros.size)
        assertEquals(8_000L, intros[0].startMs)
        assertEquals(9, intros[0].votes)
        val credits = d.segments.single { it.kind == SkipKind.CREDITS }
        assertNull(credits.endMs)
    }

    @Test
    fun `TheIntroDB пустое начало заставки - это ноль`() {
        val d = parseTheIntroDb("""{"intro":[{"start_ms":null,"end_ms":90000,"submission_count":1}]}""")!!
        assertEquals(0L, d.segments.single().startMs)
    }

    @Test
    fun `заставка без конца и титры без начала отбрасываются`() {
        val d = parseTheIntroDb(
            """{"intro":[{"start_ms":1000,"end_ms":null}],"credits":[{"start_ms":null,"end_ms":5000}]}"""
        )!!
        assertTrue(d.segments.isEmpty())
    }

    @Test
    fun `мусор вместо JSON даёт null`() {
        assertNull(parseTheIntroDb("oops"))
        assertNull(parseIntroDb("<html>"))
    }

    @Test
    fun `данные внутри data тоже читаются`() {
        val d = parseTheIntroDb("""{"data":{"intro":[{"start_ms":0,"end_ms":80000}]}}""")!!
        assertEquals(1, d.segments.size)
    }

    private val introDb = """
    {"intro":{"start_sec":8,"end_sec":106,"submission_count":5},
     "recap":null,
     "outro":{"start_sec":2950,"end_sec":3100,"submission_count":3},
     "post_credits":{"start_sec":3100,"end_sec":3200,"submission_count":1},
     "no_recap":true}
    """.trimIndent()

    @Test
    fun `IntroDB переводит секунды в миллисекунды и читает сцену после титров`() {
        val d = parseIntroDb(introDb)!!
        val intro = d.segments.single { it.kind == SkipKind.INTRO }
        assertEquals(8_000L, intro.startMs)
        assertEquals(106_000L, intro.endMs)
        val credits = d.segments.single { it.kind == SkipKind.CREDITS }
        assertEquals(2_950_000L, credits.startMs)
        assertEquals(3_100_000L, credits.endMs)
        assertEquals(3_100_000L, d.postCreditsStartMs)
    }

    @Test
    fun `склейка - первый сервис главный, второй дополняет`() {
        val a = parseTheIntroDb(theIntro)
        val b = parseIntroDb(introDb)
        val t = IntroMerger.merge(listOf(a, b))
        // заставка от первого
        assertEquals("TheIntroDB", t.segments.first { it.kind == SkipKind.INTRO }.source)
        // титры: у первого нет конца, у второго есть - берём второго
        val credits = t.segments.single { it.kind == SkipKind.CREDITS }
        assertEquals("IntroDB", credits.source)
        assertEquals(3_100_000L, t.postCreditsStartMs)
    }

    @Test
    fun `склейка без второго сервиса оставляет первый`() {
        val t = IntroMerger.merge(listOf(parseTheIntroDb(theIntro), null))
        assertNotNull(t.segments.firstOrNull { it.kind == SkipKind.CREDITS })
        assertNull(t.postCreditsStartMs)
    }

    @Test
    fun `склейка пустого`() {
        assertTrue(IntroMerger.merge(listOf(null, null)).segments.isEmpty())
    }

    @Test
    fun `Aniskip парсится из JSON`() {
        val json = """
        {
          "statusCode": 200,
          "message": "ok",
          "found": true,
          "results": [
            {"interval": {"startTime": 60, "endTime": 180}, "skipType": "op", "skipId": "abc", "episodeLength": 1440},
            {"interval": {"startTime": 1300, "endTime": 1400}, "skipType": "ed", "skipId": "def", "episodeLength": 1440}
          ]
        }
        """
        val d = parseAniskipDb(json) ?: return
        assertEquals(2, d.segments.size)
        val intro = d.segments.single { it.kind == SkipKind.INTRO }
        assertEquals("Aniskip", intro.source)
        assertEquals(60_000L, intro.startMs)
        assertEquals(180_000L, intro.endMs)
        val ed = d.segments.single { it.kind == SkipKind.CREDITS }
        assertEquals(1_300_000L, ed.startMs)
        assertEquals(1_400_000L, ed.endMs)
    }

    @Test
    fun `Aniskip без результатов`() {
        val d = parseAniskipDb("""{"statusCode":200,"message":"ok","found":false,"results":[]}""")!!
        assertTrue(d.segments.isEmpty())
    }

    @Test
    fun `Aniskip мусор даёт null`() {
        assertNull(parseAniskipDb("oops"))
    }
}
