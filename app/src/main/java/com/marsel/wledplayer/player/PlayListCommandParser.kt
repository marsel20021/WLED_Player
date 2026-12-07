package com.marsel.wledplayer.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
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
    val ids: SeriesIds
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
        for (i in 0 until itemsArray.length()) {
            val item = itemsArray.optJSONObject(i) ?: continue
            val uri = item.optString("uri").takeIf { it.isNotBlank() } ?: continue
            val name = item.optString("name").takeIf { it.isNotBlank() }
            // Номера приходят цифрами — тогда плееру не надо разбирать название.
            // Название серии и картинка тоже могут прийти: используем их как есть.
            val season = item.optInt("season").takeIf { it > 0 }
            val episode = item.optInt("episode").takeIf { it > 0 }
            val epTitle = item.optString("title").takeIf { it.isNotBlank() }
            val image = item.optString("image").takeIf { it.isNotBlank() }

            val extras = android.os.Bundle().apply {
                season?.let { putInt("polka.season", it) }
                episode?.let { putInt("polka.episode", it) }
                putString("polka.uri", uri)
            }
            items.add(
                MediaItem.Builder()
                    .setUri(Uri.parse(uri))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(name)
                            .setArtworkUri(image?.let { Uri.parse(it) })
                            .setExtras(extras)
                            .build()
                    )
                    .build()
            )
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
                intentInfo = "playList origin=${ids.origin ?: "?"} items=${items.size}"
            ),
            ids = ids
        )
    }
}
