package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.SkipHttp
import com.marsel.wledplayer.skip.SkipKind
import java.io.IOException
import kotlin.math.abs

/**
 * AniSkip — разметка заставок и титров для аниме, нужен MAL id (его выдаёт Shikimori).
 * GET https://api.aniskip.com/v2/skip-times/{malId}/{episode}?types[]=op&...&episodeLength=сек
 *
 * episodeLength передаём настоящий: в ответе лежат записи от разных версий серии
 * (op и mixed-op с разной длиной), и без длины их не различить.
 */
class AniSkipSource(private val ids: ShikimoriIds = ShikimoriIds()) : TimecodeSource {

    override val id = SourceId.ANI_SKIP

    override fun appliesTo(query: EpisodeQuery) = query.title.isNotBlank() || query.malId != null

    override fun fetch(query: EpisodeQuery): SourceReply {
        // MAL БЕРЁМ ИЗ ПОЛКИ, А НЕ ПОИСКОМ ПО НАЗВАНИЮ.
        // Поиск по названию всегда отдаёт ПЕРВЫЙ сезон (Shikimori возвращает первый
        // результат, а названия у сезонов одинаковые) — из-за этого у вторых сезонов
        // скипы брались от первого. Если id пришёл вместе с плейлистом — доверяем ему.
        // Поиск по названию остаётся только как запасной путь: он нужен для интента
        // Вокино, где id тайтла нет по определению.
        val malId = query.malId ?: ids.malId(query.title, query.year) ?: return SourceReply.Empty
        val seconds = if (query.durationMs > 0) query.durationMs / 1000 else 0
        val types = TYPES.joinToString("&") { "types[]=$it" }
        val url = "$BASE/$malId/${query.episode}?$types&episodeLength=$seconds"
        return try {
            val r = SkipHttp.get(url)
            when {
                r.code in 200..299 -> {
                    val parsed = parse(r.body, query.durationMs)
                    if (parsed.isNullOrEmpty()) SourceReply.Empty else SourceReply.Ok(parsed)
                }
                r.code == 404 -> SourceReply.Empty
                else -> SourceReply.Fail("AniSkip HTTP ${r.code}")
            }
        } catch (e: IOException) {
            SourceReply.Fail("нет сети: ${e.message}")
        }
    }

    /** skipType от AniSkip и наш вид сегмента. Неизвестное (preview и прочее) не берём. */
    fun kindOf(raw: String): SkipKind? = when (raw.lowercase()) {
        "op", "mixed-op" -> SkipKind.INTRO
        "recap" -> SkipKind.RECAP
        "ed", "mixed-ed" -> SkipKind.CREDITS
        else -> null
    }

    /**
     * Разбор ответа. Один вид — одна запись: если пришли и чистый, и mixed-вариант,
     * оставляем тот, чья длина серии ближе к настоящей.
     */
    fun parse(json: String, durationMs: Long): List<Evidence>? {
        val o = SourcesJson.objectOrNull(json) ?: return null
        val results = o.optJSONArray("results") ?: return null
        val out = ArrayList<Evidence>()

        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val raw = item.optString("skipType")
            val kind = kindOf(raw) ?: continue
            val interval = item.optJSONObject("interval") ?: continue
            val start = interval.optDouble("startTime", Double.NaN).takeIf { !it.isNaN() }?.let { (it * 1000).toLong() }
            val end = interval.optDouble("endTime", Double.NaN).takeIf { !it.isNaN() && it > 0 }?.let { (it * 1000).toLong() }
            val length = item.optDouble("episodeLength", Double.NaN).takeIf { !it.isNaN() && it > 0 }?.let { (it * 1000).toLong() }
            val mixed = raw.startsWith("mixed")
            out.add(Evidence(kind, start, end, id, votes = 0, confidence = if (mixed) 0.7 else 1.0, episodeLengthMs = length))
        }

        return out.groupBy { it.kind }.values.map { same ->
            same.minByOrNull { distance(it.episodeLengthMs, durationMs) } ?: same.first()
        }
    }

    /** Насколько длина серии у источника расходится с настоящей. Длины нет — считаем «подходит». */
    private fun distance(length: Long?, durationMs: Long): Long =
        if (length == null || durationMs <= 0) 0 else abs(length - durationMs)

    private companion object {
        const val BASE = "https://api.aniskip.com/v2/skip-times"
        val TYPES = listOf("op", "ed", "recap", "mixed-op", "mixed-ed")
    }
}
