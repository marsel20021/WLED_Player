package com.marsel.wledplayer.skip.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Главный фикс вторых сезонов: если MAL пришёл из Полки, поиск по названию не запускается.
 *
 * Почему это важно: Shikimori по названию всегда отдаёт ПЕРВЫЙ сезон (у «Повседневной жизни
 * бессмертного короля» первый — 41094, а у второго сезона 44069). Раньше плеер всегда шёл
 * этим путём, поэтому у вторых сезонов скипы брались от первого.
 */
class AniSkipMalTest {

    /** Подменный ShikimoriIds: считает, сколько раз его вообще спросили. */
    private class CountingIds : ShikimoriIds() {
        var calls = 0
        override fun malId(title: String, year: Int?): Int? {
            calls++
            return 41094
        }
    }

    private fun query(malId: Int?) = EpisodeQuery(
        imdbId = null,
        kinopoiskId = null,
        title = "Повседневная жизнь бессмертного короля",
        year = 2021,
        season = 2,
        episode = 1,
        malId = malId,
        durationMs = 1_440_000
    )

    @Test
    fun `mal из Полки — поиск по названию не запускается`() {
        val ids = CountingIds()
        val source = AniSkipSource(ids)
        // сеть в тесте недоступна, ответ неважен — важно, что поиск по названию НЕ пошёл
        source.fetch(query(malId = 44069))
        assertEquals("при mal из Полки Shikimori спрашивать нельзя", 0, ids.calls)
    }

    @Test
    fun `без mal — работает запасной путь по названию`() {
        val ids = CountingIds()
        val source = AniSkipSource(ids)
        source.fetch(query(malId = null))
        assertTrue("без id должен остаться поиск по названию (путь Вокино)", ids.calls > 0)
    }

    @Test
    fun `серия без названия, но с mal — источник всё равно применим`() {
        val source = AniSkipSource(CountingIds())
        val q = query(malId = 44069).copy(title = "")
        assertTrue("при наличии mal название не обязательно", source.appliesTo(q))
    }
}
