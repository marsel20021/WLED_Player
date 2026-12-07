package com.marsel.wledplayer.skip.sources

import com.marsel.wledplayer.skip.SkipHttp
import com.marsel.wledplayer.skip.SkipKind
import com.marsel.wledplayer.skip.sources.SourcesJson.items
import com.marsel.wledplayer.skip.sources.SourcesJson.longOrNull
import com.marsel.wledplayer.skip.sources.SourcesJson.root
import java.io.IOException

/**
 * TheIntroDB — время в миллисекундах, адресация по IMDb.
 * GET https://api.theintrodb.org/v4/media?imdb_id=..&season=..&episode=..&details=true
 */
class TheIntroDbSource : TimecodeSource {

    override val id = SourceId.THE_INTRO_DB

    override fun appliesTo(query: EpisodeQuery) = !query.imdbId.isNullOrBlank()

    override fun fetch(query: EpisodeQuery): SourceReply {
        val imdb = query.imdbId
        if (imdb.isNullOrBlank()) return SourceReply.Empty
        val url = "$BASE?imdb_id=$imdb&season=${query.season}&episode=${query.episode}&details=true"
        return try {
            val r = SkipHttp.get(url)
            when {
                r.code in 200..299 -> parse(r.body)?.let { SourceReply.Ok(it) } ?: SourceReply.Empty
                r.code == 404 -> SourceReply.Empty
                else -> SourceReply.Fail("TheIntroDB HTTP ${r.code}")
            }
        } catch (e: IOException) {
            SourceReply.Fail("нет сети: ${e.message}")
        }
    }

    /** Разбор ответа без сети — так его можно проверить тестом. null значит «это не наш JSON». */
    fun parse(json: String): List<Evidence>? {
        val o = root(json, "intro", "credits", "recap") ?: return null
        val groupLength = o.longOrNull("group_duration_ms")?.takeIf { it > 0 }
        val out = ArrayList<Evidence>()

        fun add(key: String, kind: SkipKind) {
            for (item in items(o, key)) {
                val start = item.longOrNull("start_ms")
                val end = item.longOrNull("end_ms")
                val votes = item.optInt("submission_count", 0)
                // «0..0» и подобное значит «сегмента в серии нет» — это знание, а не отсутствие данных
                if (start != null && end != null && end <= start) {
                    out.add(Evidence(kind, start, end, id, votes, episodeLengthMs = groupLength, absent = true))
                    continue
                }
                when (kind) {
                    // заставка и пересказ без конца бесполезны
                    SkipKind.INTRO, SkipKind.RECAP -> if (end != null) {
                        out.add(Evidence(kind, start ?: 0L, end, id, votes, episodeLengthMs = groupLength))
                    }
                    // титры без начала: прыгать не от чего
                    SkipKind.CREDITS -> if (start != null) {
                        out.add(Evidence(kind, start, end, id, votes, episodeLengthMs = groupLength))
                    }
                }
            }
        }

        add("intro", SkipKind.INTRO)
        add("recap", SkipKind.RECAP)
        add("credits", SkipKind.CREDITS)
        return out
    }

    private companion object {
        const val BASE = "https://api.theintrodb.org/v4/media"
    }
}
