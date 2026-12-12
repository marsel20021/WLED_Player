package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.KinopoiskParser
import com.marsel.wledplayer.skip.SkipHttp
import org.json.JSONArray
import java.io.IOException
import java.net.URLEncoder

/**
 * Shikimori отдаёт те же id, что MAL, поэтому через него получаем id для AniSkip.
 * Сервис знает только аниме — значит заодно это и проверка «да, это аниме».
 * Названия кэшируем, включая неудачные поиски: за один сезон спрашивают много раз.
 */
open class ShikimoriIds {

    private val cache = HashMap<String, Int?>()

    open fun malId(title: String, year: Int?): Int? {
        if (title.isBlank()) return null
        val key = KinopoiskParser.norm(title) + "|" + (year ?: 0)
        if (cache.containsKey(key)) return cache[key]
        val id = lookup(title, year)
        cache[key] = id
        return id
    }

    private fun lookup(title: String, year: Int?): Int? = try {
        val q = URLEncoder.encode(title, "UTF-8")
        val r = SkipHttp.get("https://shikimori.one/api/animes?search=$q&limit=10")
        if (r.code in 200..299) pick(r.body, title, year) else null
    } catch (e: IOException) {
        null
    }

    /** Выбор из результатов поиска: сначала точное название, потом совпадение по году. */
    fun pick(json: String, title: String, year: Int?): Int? {
        val arr = try {
            JSONArray(json)
        } catch (e: Exception) {
            return null
        }
        val want = KinopoiskParser.norm(title)
        val found = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (found.isEmpty()) return null
        val exact = found.firstOrNull { a ->
            KinopoiskParser.norm(a.optString("name")) == want || KinopoiskParser.norm(a.optString("russian")) == want
        }
        val byYear = if (year != null) found.firstOrNull { it.optInt("year", 0) == year } else null
        return (exact ?: byYear ?: found.first()).optInt("id").takeIf { it > 0 }
    }
}
