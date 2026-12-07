package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.SkipHttp
import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.SourcesJson.items
import com.marsel.wledplayer.skip.sources.SourcesJson.root
import com.marsel.wledplayer.skip.sources.SourcesJson.timeMs
import java.io.IOException

/**
 * IntroDB — время в миллисекундах и секундах, адресация по IMDb. Отдельно отвечает флагами
 * no_intro/no_recap/no_outro: «сегмента в серии нет» — это тоже знание, и оно мешает переносу.
 * GET https://api.introdb.app/segments?imdb_id=..&season=..&episode=..
 */
class IntroDbSource : TimecodeSource {

    override val id = SourceId.INTRO_DB

    override fun appliesTo(query: EpisodeQuery) = !query.imdbId.isNullOrBlank()

    override fun fetch(query: EpisodeQuery): SourceReply {
        val imdb = query.imdbId
        if (imdb.isNullOrBlank()) return SourceReply.Empty
        val url = "$BASE?imdb_id=$imdb&season=${query.season}&episode=${query.episode}"
        return try {
            val r = SkipHttp.get(url)
            when {
                r.code in 200..299 -> parse(r.body)?.let { SourceReply.Ok(it, postCreditsStart(r.body)) } ?: SourceReply.Empty
                r.code == 404 -> SourceReply.Empty
                else -> SourceReply.Fail("IntroDB HTTP ${r.code}")
            }
        } catch (e: IOException) {
            SourceReply.Fail("нет сети: ${e.message}")
        }
    }

    /** Разбор ответа без сети. null значит «это не наш JSON». */
    fun parse(json: String): List<Evidence>? {
        val o = root(json, "intro", "outro", "recap", "no_intro") ?: return null
        val out = ArrayList<Evidence>()

        fun add(key: String, kind: SkipKind) {
            for (item in items(o, key)) {
                val start = item.timeMs("start_ms", "start_sec")
                val end = item.timeMs("end_ms", "end_sec")
                val votes = item.optInt("submission_count", 0)
                if (start != null && end != null && end <= start) {
                    out.add(Evidence(kind, start, end, id, votes, absent = true))
                    continue
                }
                when (kind) {
                    SkipKind.INTRO, SkipKind.RECAP -> if (end != null) {
                        out.add(Evidence(kind, start ?: 0L, end, id, votes))
                    }
                    SkipKind.CREDITS -> if (start != null) {
                        out.add(Evidence(kind, start, end, id, votes))
                    }
                }
            }
        }

        add("intro", SkipKind.INTRO)
        add("recap", SkipKind.RECAP)
        add("outro", SkipKind.CREDITS)

        // Флаги «нет сегмента» ставим только если своих записей по этому виду не нашлось
        if (out.none { it.kind == SkipKind.INTRO } && o.optBoolean("no_intro", false)) {
            out.add(Evidence(SkipKind.INTRO, null, null, id, absent = true))
        }
        if (out.none { it.kind == SkipKind.RECAP } && o.optBoolean("no_recap", false)) {
            out.add(Evidence(SkipKind.RECAP, null, null, id, absent = true))
        }
        if (out.none { it.kind == SkipKind.CREDITS } && o.optBoolean("no_outro", false)) {
            out.add(Evidence(SkipKind.CREDITS, null, null, id, absent = true))
        }
        return out
    }

    /** Начало сцены после титров: у IntroDB это отдельный блок. */
    fun postCreditsStart(json: String): Long? {
        val o = root(json, "post_credits") ?: return null
        return items(o, "post_credits").mapNotNull { it.timeMs("start_ms", "start_sec") }.minOrNull()
    }

    private companion object {
        const val BASE = "https://api.introdb.app/segments"
    }
}
