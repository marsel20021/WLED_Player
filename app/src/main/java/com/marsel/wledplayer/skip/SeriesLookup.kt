package com.marsel.wledplayer.skip

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** Сериал, найденный в Кинопоиске. seasonCounts: сезон -> число серий. */
data class SeriesInfo(
    val kinopoiskId: Int,
    val imdbId: String?,   // null — Кинопоиск не знает IMDb (аниме, тайтлы без ссылки)
    val title: String,
    val year: Int?,
    val seasonCounts: Map<Int, Int>,
    val posterUrl: String? = null,
    /**
     * MAL id, если его прислала Полка. У AniSkip разметка привязана к MAL,
     * и у каждого сезона аниме СВОЙ MAL — без этого поля плеер искал MAL по названию
     * и всегда попадал на первый сезон.
     */
    val malId: Int? = null
)

sealed interface SeriesLookupResult {
    data class Found(val info: SeriesInfo) : SeriesLookupResult
    /** Такого сериала нет, или он неоднозначный, или у него нет IMDb. Это можно запомнить на пару дней. */
    data object NotFound : SeriesLookupResult
    /** Сбой (нет сети, лимит, токен). Запоминать нельзя. quota = кончился суточный лимит. */
    data class Failed(val reason: String, val quota: Boolean = false) : SeriesLookupResult
}

sealed interface SeriesPick {
    data class One(val kinopoiskId: Int, val imdbId: String?, val title: String, val year: Int?, val posterUrl: String? = null) : SeriesPick
    data object None : SeriesPick
    /** Несколько сериалов с таким названием, выбрать нельзя. */
    data object Many : SeriesPick
}

/** Чистый разбор ответов Кинопоиска, без сети и без Android. */
object KinopoiskParser {
    private val seriesTypes = setOf("TV_SERIES", "MINI_SERIES", "TV_SHOW")
    private val imdbRegex = Regex("^tt\\d{6,10}$")

    fun norm(s: String?): String {
        val lower = (s ?: "").lowercase().replace('ё', 'е')
        return lower.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

    /** Берёт из результатов поиска единственный сериал с точно таким названием (и годом, если он известен). */
    fun pickSeries(json: String, title: String, year: Int?): SeriesPick {
        val items = try {
            JSONObject(json).optJSONArray("items")
        } catch (e: JSONException) {
            null
        } ?: return SeriesPick.None

        val want = norm(title)
        if (want.isEmpty()) return SeriesPick.None
        val found = ArrayList<SeriesPick.One>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            if (o.str("type") !in seriesTypes) continue
            val names = listOf(o.str("nameRu"), o.str("nameEn"), o.str("nameOriginal"))
            if (names.none { norm(it) == want }) continue
            val itemYear = o.str("year")?.toIntOrNull()
            if (year != null && itemYear != year) continue
            val id = o.optInt("kinopoiskId", 0)
            if (id <= 0) continue
            found.add(SeriesPick.One(id, o.str("imdbId"), names.firstOrNull { it != null } ?: title, itemYear, o.str("posterUrlPreview") ?: o.str("posterUrl")))
        }
        return when (found.size) {
            0 -> SeriesPick.None
            1 -> found[0]
            else -> SeriesPick.Many
        }
    }

    fun isImdbId(s: String?): Boolean = s != null && imdbRegex.matches(s)

    /** Сезон -> число серий. Сезон без серий в списке остаётся с нулём (число серий неизвестно). */
    fun parseSeasons(json: String): Map<Int, Int> {
        val items = try {
            JSONObject(json).optJSONArray("items")
        } catch (e: JSONException) {
            null
        } ?: return emptyMap()
        val out = LinkedHashMap<Int, Int>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val number = o.optInt("number", 0)
            if (number < 1) continue
            out[number] = o.optJSONArray("episodes")?.length() ?: 0
        }
        return out
    }

    fun imdbFromCard(json: String): String? = try {
        JSONObject(json).str("imdbId")
    } catch (e: JSONException) {
        null
    }

    class Card(val imdbId: String?, val title: String?, val year: Int?, val posterUrl: String?)

    fun parseCard(json: String): Card? = try {
        val o = JSONObject(json)
        Card(
            o.str("imdbId"),
            o.str("nameRu") ?: o.str("nameEn") ?: o.str("nameOriginal"),
            o.str("year")?.toIntOrNull(),
            o.str("posterUrlPreview") ?: o.str("posterUrl")
        )
    } catch (e: JSONException) {
        null
    }
}

/** Ищет сериал и его сезоны в Кинопоиске. Токен приходит из сборки (секрет GitHub или local.properties). */
class SeriesLookup(
    private val token: String,
    private val devToken: String = ""
) {

    /** override: строка из таблицы поправок. Тогда id берём из неё, а сезоны тоже, если они там заданы. */
    fun lookup(title: String, year: Int?, override: SeriesOverride? = null): SeriesLookupResult {
        if (token.isBlank()) return SeriesLookupResult.Failed("нет токена Кинопоиска")
        val headers = mapOf("X-API-KEY" to token)
        return try {
            val one = if (override != null) {
                SeriesPick.One(override.kinopoiskId, null, override.names.first(), null)
            } else {
                val search = SkipHttp.get(
                    "$BASE/v2.2/films?keyword=${URLEncoder.encode(title, "UTF-8")}&page=1", headers
                )
                failure(search.code)?.let { return it }
                when (val pick = KinopoiskParser.pickSeries(search.body, title, year)) {
                    SeriesPick.None, SeriesPick.Many -> return SeriesLookupResult.NotFound
                    is SeriesPick.One -> pick
                }
            }

            var imdb = one.imdbId
            var name = one.title
            var itemYear = one.year
            var poster = one.posterUrl
            if (override != null || !KinopoiskParser.isImdbId(imdb)) {
                val card = SkipHttp.get("$BASE/v2.2/films/${one.kinopoiskId}", headers)
                // неверный id в таблице: такого фильма нет
                if (override != null && card.code == 404) return SeriesLookupResult.NotFound
                failure(card.code)?.let { return it }
                val c = KinopoiskParser.parseCard(card.body)
                imdb = c?.imdbId
                if (override != null && c != null) {
                    name = c.title ?: name
                    itemYear = c.year
                    poster = c.posterUrl
                }
            }
            // Страховка: если Кинопоиск не знает imdbId, пробуем api.kinopoisk.dev
            if (imdb == null) {
                imdb = fetchImdbFromDev(one.kinopoiskId)
            }
            // imdbId может быть null (аниме без ссылки на IMDb) — это не ошибка, seasons грузятся по kinopoiskId
            val counts = override?.seasons ?: run {
                val seasonsResp = SkipHttp.get("$BASE/v2.2/films/${one.kinopoiskId}/seasons", headers)
                failure(seasonsResp.code)?.let { return it }
                KinopoiskParser.parseSeasons(seasonsResp.body)
            }
            if (counts.isEmpty()) return SeriesLookupResult.NotFound

            SeriesLookupResult.Found(SeriesInfo(one.kinopoiskId, imdb, name, itemYear, counts, poster))
        } catch (e: IOException) {
            SeriesLookupResult.Failed("нет сети: ${e.message}")
        }
    }

    private fun failure(code: Int): SeriesLookupResult.Failed? = when {
        code in 200..299 -> null
        code == 402 -> SeriesLookupResult.Failed("кончился суточный лимит Кинопоиска", quota = true)
        code == 401 -> SeriesLookupResult.Failed("токен Кинопоиска не подошёл")
        else -> SeriesLookupResult.Failed("Кинопоиск ответил HTTP $code")
    }

    /**
     * Серии и сезоны ПО IMDb — без имени. Так работает путь Полки: она присылает id,
     * а не название, и по названию искать нельзя (одноимённые сериалы, ремейки, годы).
     *
     * Зачем нужен именно kpid: кадры серий в плеере грузятся из Кинопоиска по kpid
     * (`/v1.4/season?movieId=`), а автоскипы — по IMDb. То есть для полного набора
     * нужны оба, и если Полка дала только imdb — kpid добираем здесь.
     *
     * Порядок: unofficial API (`?imdbId=`) → dev API (`?externalId.imdb=`, форма `imdb=`
     * там НЕ фильтрует, проверено 2026-12-11) → сезоны по найденному kpid.
     */
    fun byImdb(imdb: String): SeriesLookupResult {
        if (!KinopoiskParser.isImdbId(imdb)) return SeriesLookupResult.NotFound
        var kpid = 0
        var title: String? = null
        var year: Int? = null
        var poster: String? = null

        if (token.isNotBlank()) {
            try {
                val r = SkipHttp.get("$BASE/v2.2/films?imdbId=$imdb", mapOf("X-API-KEY" to token))
                if (r.code in 200..299) {
                    val items = JSONObject(r.body).optJSONArray("items")
                    for (i in 0 until (items?.length() ?: 0)) {
                        val o = items!!.optJSONObject(i) ?: continue
                        val id = o.optInt("kinopoiskId", 0)
                        if (id <= 0) continue
                        kpid = id
                        title = o.optString("nameRu").takeIf { it.isNotBlank() }
                            ?: o.optString("nameEn").takeIf { it.isNotBlank() }
                        year = o.optString("year").toIntOrNull()
                        poster = o.optString("posterUrlPreview").takeIf { it.isNotBlank() }
                            ?: o.optString("posterUrl").takeIf { it.isNotBlank() }
                        break
                    }
                } else {
                    failure(r.code)?.let { if (it.quota) return it }
                }
            } catch (e: IOException) {
                return SeriesLookupResult.Failed("нет сети: ${e.message}")
            }
        }

        if (kpid == 0 && devToken.isNotBlank()) {
            try {
                val r = SkipHttp.get(
                    "$BASE_DEV/movie?externalId.imdb=$imdb&limit=1",
                    mapOf("X-API-KEY" to devToken)
                )
                if (r.code in 200..299) {
                    val doc = JSONObject(r.body).optJSONArray("docs")?.optJSONObject(0)
                    val id = doc?.optInt("id", 0) ?: 0
                    if (id > 0) {
                        kpid = id
                        title = doc?.optString("name")?.takeIf { it.isNotBlank() }
                            ?: doc?.optString("alternativeName")?.takeIf { it.isNotBlank() }
                        year = doc?.optString("year")?.toIntOrNull()
                        poster = doc?.optJSONObject("poster")?.optString("previewUrl")?.takeIf { it.isNotBlank() }
                    }
                }
            } catch (e: IOException) {
                return SeriesLookupResult.Failed("нет сети: ${e.message}")
            }
        }

        if (kpid == 0) return SeriesLookupResult.NotFound

        // сезоны — по kpid: они нужны и для выбора сезона, и для ленты серий
        return try {
            val counts = if (token.isNotBlank()) {
                val seasonsResp = SkipHttp.get("$BASE/v2.2/films/$kpid/seasons", mapOf("X-API-KEY" to token))
                failure(seasonsResp.code)?.let { return it }
                KinopoiskParser.parseSeasons(seasonsResp.body)
            } else emptyMap()
            SeriesLookupResult.Found(
                SeriesInfo(kpid, imdb, title ?: imdb, year, counts, poster)
            )
        } catch (e: IOException) {
            SeriesLookupResult.Failed("нет сети: ${e.message}")
        }
    }

    private companion object {
        const val BASE = "https://kinopoiskapiunofficial.tech/api"
        const val BASE_DEV = "https://api.kinopoisk.dev/v1.4"
    }

    /** Страховка: если unofficial API не знает imdbId, пробуем api.kinopoisk.dev (один запрос на тайтл). */
    private fun fetchImdbFromDev(kinopoiskId: Int): String? {
        if (devToken.isBlank()) return null
        return try {
            val r = SkipHttp.get("$BASE_DEV/movie/$kinopoiskId", mapOf("X-API-KEY" to devToken))
            if (r.code in 200..299) {
                val o = JSONObject(r.body)
                val ext = o.optJSONObject("externalId")
                ext?.optString("imdb")?.takeIf { it.isNotBlank() }
            } else null
        } catch (e: Exception) {
            null
        }
    }
}
