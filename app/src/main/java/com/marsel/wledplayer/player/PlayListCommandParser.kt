package com.marsel.wledplayer.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import org.json.JSONObject

/**
 * Опознавательные знаки тайтла, которые присылает пульт или Полка вместе с плейлистом.
 *
 * Зачем они нужны: сейчас плеер ищет сериал по названию в Кинопоиске — и это самый частый
 * источник промахов (одноимённые сериалы, ремейки, разные годы). Если id пришли вместе
 * с плейлистом, искать не нужно вообще.
 */
data class SeriesIds(
    val kinopoiskId: Int? = null,
    val imdbId: String? = null,
    val shikimoriId: Int? = null,
    val anilistId: Int? = null,
    /** Сезон целиком, если он один на весь плейлист. */
    val season: Int? = null,
    /** Озвучка/перевод: таймкоды привязаны к конкретной сборке, поэтому ключ нужен и здесь. */
    val translation: String? = null,
    /** Откуда пришёл плейлист: polka, remote, vokino. */
    val origin: String? = null
) {
    val isEmpty: Boolean
        get() = kinopoiskId == null && imdbId == null && shikimoriId == null && anilistId == null
}

/** Что прислали в команде "playList" — вместе с готовым плейлистом для плеера. */
data class PlayListCommand(
    val playlist: IncomingPlaylist,
    val ids: SeriesIds,
    /**
     * ОРИГИНАЛЬНОЕ название (романдзи/англ.), если Полка его прислала.
     *
     * Зачем: кадры серий берутся из двух мест — Кинопоиск ПО kpid и, когда там пусто
     * (у аниме это частый случай), Kitsu ПО НАЗВАНИЮ. А в поле title приходит русское
     * название, и Kitsu по нему ничего не находит: проверено 2026-12-11 — «Голубая шкатулка»
     * даёт пусто, «Ao no Hako» — аниме с кадрами серий.
     */
    val titleOriginal: String? = null
)

/**
 * Разбирает команду "playList" с пульта или из Полки.
 *
 * Формат:
 * {
 *   "action": "playList",
 *   "title": "Название сериала",
 *   "ids": {"kinopoiskId": 123, "imdbId": "tt123", "shikimoriId": 45, "anilistId": 678,
 *           "season": 2, "translation": "Дубляж", "origin": "polka"},
 *   "headers": {"Referer": "...", "User-Agent": "..."},
 *   "startIndex": 0,
 *   "position": 0,
 *   "items": [ {"uri": "https://.../s02e01.m3u8", "name": "S02E01"}, ... ]
 * }
 *
 * Имена серий специально в формате, который уже понимает EpisodeParser (S02E01 или «2 серия»),
 * поэтому сезон и номер подхватятся сами, без отдельного поля.
 */
object PlayListCommandParser {

    fun parse(json: JSONObject): PlayListCommand? {
        val itemsArray = json.optJSONArray("items") ?: return null
        if (itemsArray.length() == 0) return null

        val items = ArrayList<MediaItem>(itemsArray.length())
        val mirrors = HashMap<Int, List<String>>()
        for (i in 0 until itemsArray.length()) {
            val item = itemsArray.optJSONObject(i) ?: continue
            val uri = item.optString("uri").takeIf { it.isNotBlank() } ?: continue
            val name = item.optString("name").takeIf { it.isNotBlank() }
            // Номера могут прийти цифрами — тогда собираем имя сами, чтобы плеер понял серию.
            // Ничего лишнего в MediaMetadata не кладём: только название и картинка.
            val season = item.optInt("season").takeIf { it > 0 }
            val episode = item.optInt("episode").takeIf { it > 0 }
            val image = item.optString("image").takeIf { it.isNotBlank() && it != "null" }
            val label = name ?: if (episode != null) {
                "S%02dE%02d".format(season ?: 1, episode)
            } else {
                null
            }

            val meta = MediaMetadata.Builder().setTitle(label)
            if (image != null) {
                runCatching { meta.setArtworkUri(Uri.parse(image)) }
            }
            val builder = MediaItem.Builder()
                .setUri(Uri.parse(uri))
                .setMediaMetadata(meta.build())
            // Источник может отдавать не манифест, а готовый файл (CDNVideoHub даёт MP4).
            // Адреса у всех серий оканчиваются одинаково, поэтому тип берём из поля, а не угадываем
            // по расширению: ExoPlayer без этого решил бы, что это HLS, и разбор бы упал.
            mimeTypeOf(item.optString("mimeType"))?.let { builder.setMimeType(it) }
            items.add(builder.build())

            // Зеркала — запасные адреса той же серии (другая сборка того же источника).
            // Пригодятся, когда основная ссылка перестала отвечать.
            val mirrorArray = item.optJSONArray("mirrors")
            if (mirrorArray != null) {
                val list = ArrayList<String>(mirrorArray.length())
                for (j in 0 until mirrorArray.length()) {
                    mirrorArray.optString(j).takeIf { it.isNotBlank() }?.let { list.add(it) }
                }
                if (list.isNotEmpty()) mirrors[items.size - 1] = list
            }
        }
        if (items.isEmpty()) return null

        val headers = json.optJSONObject("headers")?.let { h ->
            val map = LinkedHashMap<String, String>()
            h.keys().forEach { key -> map[key] = h.optString(key) }
            map.ifEmpty { null }
        }

        val idsJson = json.optJSONObject("ids")
        val ids = SeriesIds(
            kinopoiskId = idsJson?.optInt("kinopoiskId")?.takeIf { it > 0 },
            imdbId = idsJson?.optString("imdbId")?.takeIf { it.isNotBlank() },
            shikimoriId = idsJson?.optInt("shikimoriId")?.takeIf { it > 0 },
            anilistId = idsJson?.optInt("anilistId")?.takeIf { it > 0 },
            season = idsJson?.optInt("season")?.takeIf { it > 0 },
            translation = idsJson?.optString("translation")?.takeIf { it.isNotBlank() },
            origin = idsJson?.optString("origin")?.takeIf { it.isNotBlank() }
        )

        val title = json.optString("title").takeIf { it.isNotBlank() }
        val startIndex = json.optInt("startIndex", 0).coerceIn(0, items.size - 1)
        val position = json.optLong("position", 0L).coerceAtLeast(0L)

        return PlayListCommand(
            playlist = IncomingPlaylist(
                mediaItems = items,
                startIndex = startIndex,
                startPositionMs = position,
                headers = headers,
                returnResult = false,
                movieTitle = title,
                intentInfo = "playList origin=${ids.origin ?: "?"} items=${items.size}",
                mirrors = mirrors
            ),
            ids = ids,
            titleOriginal = json.optString("titleOriginal").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    /**
     * Поле "mimeType" → MIME-тип для MediaItem.
     *
     * Если поля нет — возвращаем null и ничего не задаём: именно так было раньше, поэтому
     * Вокино, старые пульты и любые прежние плейлисты работают без изменений.
     * Принимаем и короткие слова ("hls", "mp4"), и готовые MIME-типы.
     */
    private fun mimeTypeOf(raw: String?): String? {
        val original = raw?.trim().orEmpty()
        if (original.isEmpty() || original == "null") return null

        // Сравниваем в нижнем регистре (MIME-типы регистронезависимы), но возвращаем
        // КОНСТАНТУ ExoPlayer: он сверяет строки напрямую, и "application/x-mpegurl"
        // в нижнем регистре с его "application/x-mpegURL" не совпал бы.
        return when (original.lowercase()) {
            "hls", "m3u8", "x-mpegurl", "application/x-mpegurl",
            "vnd.apple.mpegurl", "application/vnd.apple.mpegurl" -> MimeTypes.APPLICATION_M3U8

            "mpd", "dash", "dash+xml", "application/dash+xml" -> MimeTypes.APPLICATION_MPD

            "mp4", "video/mp4" -> MimeTypes.VIDEO_MP4

            "ts", "mpegts", "mp2t", "video/mp2t" -> MimeTypes.VIDEO_MP2T

            // другой MIME-тип (в нём есть слэш, но мы его не знаем) — отдаём как прислали
            else -> original.takeIf { it.contains("/") }
        }
    }
}
