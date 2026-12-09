package com.marsel.wledplayer.player

import androidx.media3.common.MimeTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Проверка разбора команды playList — той, которой Полка отдаёт плееру готовый плейлист.
 *
 * Зачем отдельные тесты: раньше формат потока определялся по расширению ссылки, и это
 * ломалось, когда источник отдаёт готовый файл вместо манифеста (CDNVideoHub даёт MP4,
 * а адрес у него оканчивался на .m3u8 — ExoPlayer принимался разбирать его как HLS и падал).
 * Теперь формат приходит полем mimeType. Здесь проверяется, что оно читается правильно,
 * и что старые плейлисты без этого поля работают по-прежнему.
 */
@RunWith(RobolectricTestRunner::class)
class PlayListCommandParserTest {

    /** Собираем элемент плейлиста так же, как его присылает сервер. */
    private fun item(
        uri: String,
        mime: String? = null,
        mirrors: List<String> = emptyList()
    ): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", "S01E01")
        put("season", 1)
        put("episode", 1)
        if (mime != null) put("mimeType", mime)
        if (mirrors.isNotEmpty()) put("mirrors", JSONArray(mirrors))
    }

    private fun command(vararg items: JSONObject): PlayListCommand? = PlayListCommandParser.parse(
        JSONObject().apply {
            put("action", "playList")
            put("title", "Магическая битва")
            put(
                "ids",
                JSONObject().apply {
                    put("kinopoiskId", 113415)
                    put("imdbId", "tt1234567")
                    put("season", 1)
                    put("origin", "polka")
                }
            )
            put("items", JSONArray(items.toList()))
        }
    )

    private fun mimeOf(cmd: PlayListCommand?) =
        cmd?.playlist?.mediaItems?.get(0)?.localConfiguration?.mimeType

    @Test
    fun `без mimeType ничего не навязываем — старые плейлисты как были`() {
        // именно null: тип не задан, дальше решает сам ExoPlayer по расширению адреса
        assertNull(mimeOf(command(item("http://server/p/abc/index.m3u8"))))
    }

    @Test
    fun `hls помечается манифестом`() {
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            mimeOf(command(item("http://server/p/abc/index.m3u8", mime = "hls")))
        )
    }

    @Test
    fun `готовый файл помечается как mp4 — иначе ExoPlayer упал бы на разборе HLS`() {
        assertEquals(
            MimeTypes.VIDEO_MP4,
            mimeOf(command(item("http://server/p/abc/index.mp4", mime = "video/mp4")))
        )
    }

    @Test
    fun `принимаем и короткое слово, и полный MIME-тип`() {
        assertEquals(
            MimeTypes.VIDEO_MP4,
            mimeOf(command(item("http://s/p/a.mp4", mime = "mp4")))
        )
        assertEquals(
            MimeTypes.APPLICATION_M3U8,
            mimeOf(command(item("http://s/p/a.m3u8", mime = "application/vnd.apple.mpegurl")))
        )
    }

    @Test
    fun `непонятное значение не ломает разбор`() {
        assertNull(mimeOf(command(item("http://s/p/a.m3u8", mime = "что-то своё"))))
    }

    @Test
    fun `зеркала читаются и привязываются к своей серии`() {
        val cmd = command(
            item(
                "http://s/p/one/index.m3u8",
                mirrors = listOf("http://s/p/two/index.m3u8", "http://s/p/three/index.m3u8")
            )
        )
        val mirrors = cmd?.playlist?.mirrors?.get(0)
        assertEquals(2, mirrors?.size)
        assertEquals("http://s/p/two/index.m3u8", mirrors?.get(0))
    }

    @Test
    fun `без зеркал карта пустая — у Вокино их нет`() {
        assertTrue(command(item("http://s/p/one/index.m3u8"))!!.playlist.mirrors.isEmpty())
    }

    @Test
    fun `id и сезон доезжают до плеера`() {
        val ids = command(item("http://s/p/one/index.m3u8"))!!.ids
        assertEquals(113415, ids.kinopoiskId)
        assertEquals("tt1234567", ids.imdbId)
        assertEquals(1, ids.season)
        assertEquals("polka", ids.origin)
    }

    @Test
    fun `пустой список не превращается в плейлист`() {
        assertNull(
            PlayListCommandParser.parse(
                JSONObject().apply {
                    put("action", "playList")
                    put("items", JSONArray())
                }
            )
        )
    }
}
