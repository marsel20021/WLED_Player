package com.marsel.wledplayer.skip

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import kotlin.math.roundToLong

/** Что вернул один источник тайм-кодов. */
data class SourceData(val segments: List<SkipSegment>, val postCreditsStartMs: Long?)

/** Чистый разбор ответов источников, без сети. */
private fun JSONObject.longOrNull(key: String): Long? =
    if (isNull(key) || !has(key)) null else optDouble(key, Double.NaN).takeIf { !it.isNaN() }?.roundToLong()

private fun items(root: JSONObject, key: String): List<JSONObject> {
    val v = root.opt(key)
    return when (v) {
        is JSONObject -> listOf(v)
        is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
        else -> emptyList()
    }
}

private fun JSONObject.timeMs(msKey: String, secKey: String): Long? {
    longOrNull(msKey)?.let { return it }
    if (isNull(secKey) || !has(secKey)) return null
    val d = optDouble(secKey, Double.NaN)
    return if (d.isNaN()) null else (d * 1000).roundToLong()
}

private fun root(json: String): JSONObject? = try {
    val o = JSONObject(json)
    if (!o.has("intro") && !o.has("credits") && !o.has("outro") && o.optJSONObject("data") != null) o.getJSONObject("data") else o
} catch (e: JSONException) {
    null
}

/** TheIntroDB: время в миллисекундах. */
fun parseTheIntroDb(json: String): SourceData? {
    val o = root(json) ?: return null
    val out = ArrayList<SkipSegment>()
    fun add(key: String, kind: SkipKind) {
        for (it in items(o, key)) {
            val votes = it.optInt("submission_count", 0)
            val start = it.longOrNull("start_ms")
            val end = it.longOrNull("end_ms")
            when (kind) {
                SkipKind.INTRO, SkipKind.RECAP -> {
                    if (end == null) continue
                    out.add(SkipSegment(kind, start ?: 0L, end, votes, "TheIntroDB"))
                }
                SkipKind.CREDITS -> {
                    if (start == null) continue
                    out.add(SkipSegment(kind, start, end, votes, "TheIntroDB"))
                }
            }
        }
    }
    add("intro", SkipKind.INTRO)
    add("recap", SkipKind.RECAP)
    add("credits", SkipKind.CREDITS)
    return SourceData(sortByVotes(out), null)
}

/** IntroDB: время в секундах (start_sec / end_sec или start_ms / end_ms). */
fun parseIntroDb(json: String): SourceData? {
    val o = root(json) ?: return null
    val out = ArrayList<SkipSegment>()
    fun add(key: String, kind: SkipKind) {
        for (it in items(o, key)) {
            val votes = it.optInt("submission_count", 0)
            val start = it.timeMs("start_ms", "start_sec")
            val end = it.timeMs("end_ms", "end_sec")
            when (kind) {
                SkipKind.INTRO, SkipKind.RECAP -> {
                    if (end == null) continue
                    out.add(SkipSegment(kind, start ?: 0L, end, votes, "IntroDB"))
                }
                SkipKind.CREDITS -> {
                    if (start == null) continue
                    out.add(SkipSegment(kind, start, end, votes, "IntroDB"))
                }
            }
        }
    }
    add("intro", SkipKind.INTRO)
    add("recap", SkipKind.RECAP)
    add("outro", SkipKind.CREDITS)
    val post = items(o, "post_credits").mapNotNull { it.timeMs("start_ms", "start_sec") }.minOrNull()
    return SourceData(sortByVotes(out), post)
}

/** Aniskip: GET /v2/skip-times/{animeId}/{episodeNumber} */
fun parseAniskipDb(json: String): SourceData? {
    val o = try { JSONObject(json) } catch (e: JSONException) { return null }
    val out = ArrayList<SkipSegment>()
    val results = o.optJSONArray("results") ?: return null
    for (i in 0 until results.length()) {
        val it = results.optJSONObject(i) ?: continue
        val kind = SkipKind.valueOf(it.optString("skipType", "INTRO").uppercase())
        val interval = it.optJSONObject("interval") ?: continue
        val startMs = (interval.optDouble("startTime", 0.0) * 1000).toLong()
        val endMs = interval.optDouble("endTime", -1.0).takeIf { it > 0 }?.let { (it * 1000).toLong() }
        out.add(SkipSegment(kind, startMs, endMs, 0, "Aniskip"))
    }
    return SourceData(out, null)
}

/** Больше отметок - выше. При равенстве остаётся порядок из ответа. */
private fun sortByVotes(list: List<SkipSegment>): List<SkipSegment> = list.sortedByDescending { it.votes }

/**
 * Слияние многих источников в один SkipTimeline.
 * Первый источник в списке — приоритетный.
 * - Если у первого есть сегмент вида, он остаётся базовым.
 * - Если у базового endMs == null, а у доноров есть — берётся лучший конец из доноров.
 * - Если у базового нет сегмента вида вообще — берётся первый из доноров.
 * - postCreditsStartMs берётся первый не-null из любого источника.
 */
object IntroMerger {
    fun merge(sources: List<SourceData?>): SkipTimeline {
        val valid = sources.filterIsInstance<SourceData>()
        if (valid.isEmpty()) return SkipTimeline(emptyList(), null)

        val postCredits = valid.mapNotNull { it.postCreditsStartMs }.firstOrNull { it > 0 }
        val result = ArrayList<SkipSegment>()

        for (kind in SkipKind.values()) {
            val all = valid.flatMapIndexed { index, sd ->
                sd.segments.filter { it.kind == kind }.map { it to index }
            }
            if (all.isEmpty()) continue

            val (base, _) = all.first()
            val bestEnd = all.mapNotNull { (seg, _) -> seg.endMs }.maxOrNull()
            val end = if (base.endMs == null) bestEnd else base.endMs
            val finalEnd = end?.takeIf { it > base.startMs }

            result.add(SkipSegment(kind, base.startMs, finalEnd, base.votes, base.source))
        }

        return SkipTimeline(result, postCredits)
    }
}

/** Один источник: имя, как получить его ID, функция запроса, парсер ответа. */
data class IntroSource(
    val name: String,
    /** Вернёт ID для этого источника или null, если источник неприменим. */
    val resolveId: (imdbId: String?, kinopoiskId: Int?, title: String, year: Int?) -> String?,
    val fetch: (sourceId: String, season: Int, episode: Int) -> SkipHttpResponse,
    val parser: (String) -> SourceData?
)

/** Итог fetching-а. */
sealed interface IntroResult {
    data class Found(val timeline: SkipTimeline) : IntroResult
    /** Оба сервиса ответили, что данных нет. Можно запомнить ненадолго. */
    data object NoData : IntroResult
    /** Сбой сети или сервера: запоминать нельзя. */
    data class Failed(val reason: String) : IntroResult
}

/** Спрашивает все источники, склеивает результаты в одну SkipTimeline. */
class IntroSources(
    private val sources: List<IntroSource> = defaultSources()
) {
    fun fetch(
        imdbId: String?,
        kinopoiskId: Int?,
        title: String,
        year: Int?,
        season: Int,
        episode: Int
    ): IntroResult {
        if (imdbId == null && kinopoiskId == null && title.isBlank()) return IntroResult.NoData

        val results = mutableListOf<SourceData?>()
        var anyFailure = false

        for (source in sources) {
            val sourceId = source.resolveId(imdbId, kinopoiskId, title, year)
            if (sourceId == null) continue // источник не применим для этого тайтла

            when (val r = source.fetch(sourceId, season, episode)) {
                is Reply.Ok -> results.add(source.parser(r.body))
                Reply.Empty -> results.add(null)
                is Reply.Fail -> {
                    anyFailure = true
                    results.add(null)
                }
            }
        }

        val merged = IntroMerger.merge(results)
        if (merged.segments.isNotEmpty()) return IntroResult.Found(merged)
        return if (anyFailure) IntroResult.Failed("все источники недоступны") else IntroResult.NoData
    }

    private sealed interface Reply {
        data class Ok(val body: String) : Reply
        data object Empty : Reply
        data class Fail(val reason: String) : Reply
    }

    private fun query(url: String): Reply = try {
        val r = SkipHttp.get(url)
        when {
            r.code in 200..299 -> Reply.Ok(r.body)
            r.code == 404 || r.code == 400 -> Reply.Empty
            else -> Reply.Fail("HTTP ${r.code}")
        }
    } catch (e: IOException) {
        Reply.Fail("нет сети: ${e.message}")
    }
}

private fun defaultSources(): List<IntroSource> = listOf(
    // TheIntroDB работает по IMDb
    IntroSource(
        name = "TheIntroDB",
        resolveId = { imdbId, _, _, _ -> imdbId },
        fetch = { sourceId, season, episode ->
            SkipHttp.get("https://api.theintrodb.org/v4/media?imdb_id=$sourceId&season=$season&episode=$episode&details=true")
        },
        parser = { json -> parseTheIntroDb(json) }
    ),
    // IntroDB работает по IMDb
    IntroSource(
        name = "IntroDB",
        resolveId = { imdbId, _, _, _ -> imdbId },
        fetch = { sourceId, season, episode ->
            SkipHttp.get("https://api.introdb.app/segments?imdb_id=$sourceId&season=$season&episode=$episode")
        },
        parser = { json -> parseIntroDb(json) }
    ),
    // Aniskip работает по Shikimori ID (resolveId вернёт null здесь, резолвится отдельно через Shikimori API)
    IntroSource(
        name = "Aniskip",
        resolveId = { _, _, _, _ -> null },
        fetch = { sourceId, season, episode ->
            val types = listOf("op", "ed", "recap", "mixed-op", "mixed-ed")
                .joinToString("&") { "types[]=$it" }
            SkipHttp.get("https://api.aniskip.com/v2/skip-times/$sourceId/$episode?$types&episodeLength=0")
        },
        parser = { json -> parseAniskipDb(json) }
    )
)