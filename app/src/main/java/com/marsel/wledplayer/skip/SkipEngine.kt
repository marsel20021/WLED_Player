package com.marsel.wledplayer.skip

import com.marsel.wledplayer.media.PosterQuery
import com.marsel.wledplayer.media.PosterTitle
import java.security.MessageDigest

import com.marsel.wledplayer.player.SeriesIds
import com.marsel.wledplayer.skip.sources.EpisodeQuery

/** Что сейчас играет на ТВ. */
data class PlaybackInfo(
    val title: String,
    val movieTitle: String?,
    val positionMs: Long,
    val durationMs: Long,
    val isPlaying: Boolean,
    val currentIndex: Int
)

/** Выбор сезона для плашки: все сезоны сериала. selected = null: сезон ещё не выбран. */
data class SeasonChoice(val seasons: List<Int>, val selected: Int?)

/** После прыжка: можно вернуться назад. */
data class SkipUndo(val kind: SkipKind)

/** Всё, что нужно нарисовать на экране. */
data class SkipUiState(
    val offer: SkipOffer? = null,
    val seasonChoice: SeasonChoice? = null,
    val undo: SkipUndo? = null,
    /** Сериал не нашёлся или не загрузился: сезонов нет, экран пишет об этом. */
    val seasonsUnavailable: Boolean = false
)

/** Команды ТВ. */
interface SkipActions {
    fun seekTo(positionMs: Long)
    fun skipNext()
}

/** Что сейчас происходит. nowMs - монотонное время телефона. */
data class SkipInput(
    val enabled: Boolean,
    val connected: Boolean,
    val playback: PlaybackInfo,
    val playlist: List<String>,
    val nowMs: Long,
    /** Пропускать ли пересказ (настройка). */
    val allowRecap: Boolean = true,
    /** Держать кнопку пропуска внутри отрезка после перемотки (настройка). */
    val allowHold: Boolean = true,
    /**
     * id тайтла, если плейлист пришёл с Полки. Пусто (Вокино, пульт) — работаем как раньше:
     * ищем сериал по названию.
     */
    val seriesIds: SeriesIds? = null
)

/**
 * Склеивает всё вместе: разбор названия, поиск сериала, сезон, тайм-коды, решатель.
 * Работает в одном потоке (его обеспечивает SkipController). Сеть вызывается через runAsync,
 * а результат возвращается обратно через post, поэтому внутри нет блокировок.
 */
class SkipEngine(
    private val cache: SkipCache,
    private val lookup: (title: String, year: Int?) -> SeriesLookupResult,
    // Что известно про серию; null в imdbId не мешает: аниме ищутся по названию через Shikimori
    private val intro: (EpisodeQuery) -> IntroResult,
    private val runAsync: (() -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val actions: SkipActions,
    private val log: (String) -> Unit = {},
    /** Подпись поправки из таблицы для этого названия. Пусто, если поправки нет. */
    private val overrideSig: (title: String) -> String = { "" },
    /**
     * Добрать сериал ПО IMDb — без имени. Срабатывает на пути Полки, когда она прислала
     * только imdb: кадры серий грузятся из Кинопоиска по kpid, а его надо найти.
     */
    private val byImdb: (String) -> SeriesLookupResult = { SeriesLookupResult.NotFound }
) {
    private enum class Load { NONE, LOADING, READY, MISSING, FAILED }

    private class Ctx(val ref: EpisodeRef, val movieTitle: String, val query: PosterQuery)
    private class Undo(val kind: SkipKind, val returnToMs: Long, val expiresAt: Long)

    private val decider = SkipDecider()
    private var now = 0L

    // сериал
    private var seriesId: String? = null
    private var series: SeriesInfo? = null

    /** Найденный сериал и сезон, нужны экрану, чтобы показать кадры серий. */
    val currentSeries: SeriesInfo? get() = series
    var currentSeason: Int? = null
        private set

    /** Тайм-коды текущей серии, если уже загружены. */
    val currentTimeline: SkipTimeline? get() = if (tlState == Load.READY) tlValue else null
    private var seriesState = Load.NONE
    private var seriesRetryAt = 0L
    private var seriesFails = 0
    // подпись поправки и ключ кэша, под которыми сейчас ищем сериал
    private var seriesSig: String? = null
    private var seriesKeyNow: String? = null
    private var fingerprint: String? = null
    // выбранный человеком сезон живёт только в памяти: вышел из плеера - спросим заново
    private var manualPick: Int? = null

    // серия
    private var epKey: String? = null
    private var tlState = Load.NONE
    private var tlRetryAt = 0L
    private var tlFails = 0
    private var tlValue: SkipTimeline? = null
    private var tlApplied = false

    private var undo: Undo? = null
    private var lastInput: SkipInput? = null
    private var lastSnap: SkipSnapshot? = null

    fun evaluate(input: SkipInput): SkipUiState {
        now = input.nowMs
        lastInput = input
        val ctx = context(input)
        if (ctx == null) {
            lastSnap = null
            undo = null
            return SkipUiState()
        }
        val pb = input.playback

        // Новый сериал или новый плейлист: выбор сезона и данные начинаем заново
        val sid = KinopoiskParser.norm(ctx.query.title) + "|" + (ctx.query.year ?: 0)
        if (sid != seriesId) {
            seriesId = sid
            series = null
            seriesState = Load.NONE
            seriesRetryAt = 0L
            seriesFails = 0
            fingerprint = null
            manualPick = null
            epKey = null
            undo = null
        }
        val fp = fingerprintOf(sid, input.playlist)
        if (fp != fingerprint) {
            fingerprint = fp
            manualPick = null
        }

        // Таблицу поправок скачали или поправили: ищем сериал заново
        val sig = overrideSig(ctx.query.title)
        if (sig != seriesSig) {
            seriesSig = sig
            series = null
            seriesState = Load.NONE
            seriesRetryAt = 0L
            seriesFails = 0
            epKey = null
        }

        ensureSeries(sid, ctx.query, input.seriesIds, input.playlist.size)
        val info = series
        if (seriesState != Load.READY || info == null) {
            lastSnap = null
            currentSeason = null
            return SkipUiState(undo = currentUndo(), seasonsUnavailable = seriesState == Load.FAILED || seriesState == Load.MISSING)
        }

        // Какой сезон: выбранный человеком главнее, потом из названия, потом единственный
        val seasons = info.seasonCounts.keys.sorted()
        val fixedSeason = ctx.ref.season ?: EpisodeParser.findSeason(ctx.movieTitle) ?: seasons.singleOrNull()
        val season = manualPick?.takeIf { it in seasons } ?: fixedSeason
        // переключатель есть всегда, если сезонов несколько, даже когда сезон взят из названия
        val choice = if (seasons.size >= 2) SeasonChoice(seasons, season) else null
        currentSeason = season
        if (season == null) {
            lastSnap = null
            return SkipUiState(seasonChoice = choice)
        }
        // Номер серии берём из названия как есть: базы тайм-кодов сами скажут, есть ли такая серия
        val episode = ctx.ref.episode

        val key = "$fp|${pb.currentIndex}|${pb.title}|S${season}E$episode"
        if (key != epKey) {
            epKey = key
            tlState = Load.NONE
            tlRetryAt = 0L
            tlFails = 0
            tlValue = null
            tlApplied = false
            undo = null
        }
        ensureTimeline(key, info, season, episode, pb.durationMs)

        val snap = SkipSnapshot(
            episodeKey = key,
            positionMs = pb.positionMs,
            durationMs = pb.durationMs,
            isPlaying = pb.isPlaying,
            connected = input.connected,
            hasNextEpisode = pb.currentIndex < input.playlist.size - 1,
            nowMs = now,
            allowRecap = input.allowRecap,
            allowHold = input.allowHold
        )
        lastSnap = snap
        val step = decider.update(snap)
        if (tlState == Load.READY && !tlApplied) {
            decider.setTimeline(key, tlValue)
            tlApplied = true
        }
        step.fire?.let { execute(it, pb.durationMs) }
        return SkipUiState(offer = step.offer, seasonChoice = choice, undo = currentUndo())
    }

    /** Человек нажал кнопку "Пропустить". */
    fun skipNow(nowMs: Long) {
        now = nowMs
        val snap = lastSnap ?: return
        val fire = decider.skipNow(snap.copy(nowMs = nowMs)) ?: return
        execute(fire, snap.durationMs)
    }

    /** Человек нажал ✕. */
    fun cancel() = decider.cancel()

    /** Человек нажал "Вернуть". */
    fun undo(nowMs: Long) {
        now = nowMs
        val u = undo ?: return
        undo = null
        if (nowMs <= u.expiresAt) actions.seekTo(u.returnToMs)
    }

    /** Человек выбрал сезон на плашке. */
    fun pickSeason(season: Int) {
        val info = series ?: return
        if (season !in info.seasonCounts.keys) return
        manualPick = season
        currentSeason = season
    }

    // ---------- внутреннее ----------

    private fun context(input: SkipInput): Ctx? {
        if (!input.enabled || !input.connected) return null
        // Один файл - это фильм, для фильмов ничего не делаем
        if (input.playlist.size <= 1) return null
        val pb = input.playback
        val ref = EpisodeParser.parse(pb.title) ?: return null
        val movie = pb.movieTitle ?: return null
        val query = PosterTitle.parse(EpisodeParser.stripSeason(movie)) ?: return null
        return Ctx(ref, movie, query)
    }

    private fun fingerprintOf(sid: String, playlist: List<String>): String {
        val raw = sid + "|" + playlist.size + "|" + playlist.first() + "|" + playlist.last()
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun currentUndo(): SkipUndo? {
        val u = undo ?: return null
        if (now > u.expiresAt) {
            undo = null
            return null
        }
        return SkipUndo(u.kind)
    }

    private fun execute(fire: SkipFire, durationMs: Long) {
        log("пропуск ${fire.kind}: ${fire.action}")
        when (val a = fire.action) {
            is SkipAction.SeekTo -> {
                val target = if (durationMs > 0) minOf(a.ms, durationMs - SkipRules.END_MARGIN_MS) else a.ms
                actions.seekTo(maxOf(0L, target))
            }
            is SkipAction.NextEpisode -> actions.skipNext()
        }
        undo = fire.returnToMs?.let { Undo(fire.kind, it, now + UNDO_MS) }
    }

    private fun ensureSeries(sid: String, q: PosterQuery, ids: SeriesIds?, episodeCount: Int) {
        // ПУТЬ ПОЛКИ: она присылает id, и по названию тут искать НЕЛЬЗЯ — именно этот поиск
        // и был главным источником промахов (одноимённые сериалы, ремейки, годы).
        // Порядок, как просил пользователь (2026-12-11):
        //   1) kpid есть → берём сразу, ничего не спрашиваем;
        //   2) только imdb → достаём kpid ПО IMDb: кадры серий грузятся именно по kpid;
        //   3) и то, и другое мимо → оставляем imdb как есть (по нему работают автоскипы),
        //      а имя ищем только в самом конце, как запасной путь;
        // Путь Вокино (id нет) — всё как раньше: поиск по названию.
        // Своими id считаем не только kpid/imdb: у аниме часто есть ТОЛЬКО MAL
        // (у Anixart id релиза и есть MAL). Раньше такой плейлист уходил на поиск
        // по названию — и скипы вторых сезонов брались от первого.
        val hasIds = ids != null &&
            (ids.imdbId != null || (ids.kinopoiskId ?: 0) > 0 || (ids.shikimoriId ?: 0) > 0)
        if (hasIds) {
            val season = ids!!.season?.takeIf { it > 0 } ?: 1
            val kpid = ids.kinopoiskId ?: 0
            if (kpid > 0) {
                series = SeriesInfo(
                    kinopoiskId = kpid,
                    imdbId = ids.imdbId,
                    title = q.title,
                    year = q.year,
                    seasonCounts = mapOf(season to episodeCount),
                    // MAL из Полки: у каждого сезона аниме свой MAL, и AniSkip должен
                    // спрашивать именно его, а не искать по названию
                    malId = ids.shikimoriId
                )
                seriesState = Load.READY
                seriesFails = 0
                log("сериал взят из id Полки: kp=$kpid imdb=${ids.imdbId ?: "-"} сезон=$season")
                return
            }
            // kpid нет, но есть imdb — добываем kpid по нему: кадры серий грузятся именно по kpid
            if (ids.imdbId != null) {
                if (seriesState == Load.NONE) {
                    seriesState = Load.LOADING
                    val imdb = ids.imdbId
                    runAsync {
                        val result = byImdb(imdb)
                        post { onSeriesByImdb(sid, season, episodeCount, ids, result) }
                    }
                }
                return
            }
            // Остался только MAL — сериал берём как есть. Кадров не будет (они грузятся
            // по kpid), но скипы работают, а именно они тут и нужны. По названию НЕ ищем:
            // именно этот поиск и давал чужие сезоны.
            series = SeriesInfo(
                kinopoiskId = 0,
                imdbId = null,
                title = q.title,
                year = q.year,
                seasonCounts = mapOf(season to episodeCount),
                malId = ids.shikimoriId
            )
            seriesState = Load.READY
            seriesFails = 0
            log("сериал взят из id Полки: только mal=${ids.shikimoriId} сезон=$season (кадров не будет)")
            return
        }
        if (seriesState == Load.FAILED && now >= seriesRetryAt) seriesState = Load.NONE
        if (seriesState != Load.NONE) return
        val cacheKey = cache.seriesKey(q.title, q.year) + (seriesSig?.takeIf { it.isNotEmpty() }?.let { "|o$it" } ?: "")
        seriesKeyNow = cacheKey
        when (val c = cache.getSeries(cacheKey)) {
            is Cached.Hit -> {
                val info = c.value
                if (info != null) {
                    series = info
                    seriesState = Load.READY
                } else {
                    seriesState = Load.MISSING
                }
                return
            }
            Cached.Miss -> Unit
        }
        seriesState = Load.LOADING
        runAsync {
            val result = lookup(q.title, q.year)
            post { onSeries(sid, cacheKey, result) }
        }
    }

    /**
     * Результат добора kpid ПО IMDb (путь Полки, когда она дала только imdb).
     *
     * Вышло — берём найденный kpid (тогда работают и кадры серий, и автоскипы).
     * Не вышло — оставляем imdb, который уже есть: автоскипы по нему всё равно работают,
     * а имя искать не начинаем (именно от этого поиска мы уходим).
     */
    private fun onSeriesByImdb(sid: String, season: Int, episodeCount: Int,
                              ids: SeriesIds, result: SeriesLookupResult) {
        if (sid != seriesId) return
        when (result) {
            is SeriesLookupResult.Found -> {
                series = result.info.copy(
                    seasonCounts = mapOf(season to episodeCount),
                    // id Полки важнее всего, что нашлось поиском: MAL нужен AniSkip,
                    // и он у каждого сезона свой
                    malId = ids.shikimoriId ?: result.info.malId
                )
                seriesState = Load.READY
                seriesFails = 0
                log("kpid добыт по imdb: kp=${result.info.kinopoiskId} imdb=${result.info.imdbId ?: "-"}")
            }
            else -> {
                series = SeriesInfo(
                    kinopoiskId = 0,
                    imdbId = ids.imdbId,
                    title = ids.translation ?: "",
                    year = null,
                    seasonCounts = mapOf(season to episodeCount)
                )
                seriesState = Load.READY
                log("kpid по imdb не нашёлся — играем по imdb (кадры возьмёт Kitsu)")
            }
        }
    }

    private fun onSeries(sid: String, cacheKey: String, result: SeriesLookupResult) {
        if (sid != seriesId || cacheKey != seriesKeyNow) return
        when (result) {
            is SeriesLookupResult.Found -> {
                cache.putSeries(cacheKey, result.info)
                series = result.info
                seriesState = Load.READY
                seriesFails = 0
                log("сериал найден: ${result.info.title}, сезонов ${result.info.seasonCounts.size}")
            }
            SeriesLookupResult.NotFound -> {
                cache.putSeries(cacheKey, null)
                seriesState = Load.MISSING
                log("сериал не найден")
            }
            is SeriesLookupResult.Failed -> {
                seriesState = Load.FAILED
                seriesFails++
                seriesRetryAt = now + if (result.quota) QUOTA_RETRY_MS else backoff(seriesFails)
                log("сбой поиска: ${result.reason}")
            }
        }
    }

    private fun ensureTimeline(key: String, info: SeriesInfo, season: Int, episode: Int, durationMs: Long) {
        if (tlState == Load.FAILED && now >= tlRetryAt) tlState = Load.NONE
        if (tlState != Load.NONE) return
        val cacheKey = cache.timelineKey(cache.seriesKey(info.title, info.year), season, episode)
        when (val c = cache.getTimeline(cacheKey)) {
            is Cached.Hit -> {
                tlValue = c.value
                tlState = Load.READY
                return
            }
            Cached.Miss -> Unit
        }
        tlState = Load.LOADING
        val query = EpisodeQuery(
            imdbId = info.imdbId,
            kinopoiskId = info.kinopoiskId,
            title = info.title,
            year = info.year,
            season = season,
            episode = episode,
            // MAL берём из карточки сериала (он пришёл из Полки вместе с плейлистом).
            // Это и есть фикс вторых сезонов: AniSkip спрашивает нужный сезон,
            // а не ищет по названию, где всегда отвечает первый.
            malId = info.malId,
            durationMs = durationMs
        )
        runAsync {
            val result = intro(query)
            post { onTimeline(key, cacheKey, result) }
        }
    }

    private fun onTimeline(key: String, cacheKey: String, result: IntroResult) {
        if (key != epKey) return
        when (result) {
            is IntroResult.Found -> {
                cache.putTimeline(cacheKey, result.timeline)
                tlValue = result.timeline
                tlState = Load.READY
                log("тайм-коды найдены: ${result.timeline.segments.size} шт.")
            }
            IntroResult.NoData -> {
                cache.putTimeline(cacheKey, null)
                tlValue = null
                tlState = Load.READY
                log("тайм-кодов нет")
            }
            is IntroResult.Failed -> {
                tlState = Load.FAILED
                tlFails++
                tlRetryAt = now + backoff(tlFails)
                log("сбой тайм-кодов: ${result.reason}")
            }
        }
    }

    /** Паузы между повторами при сбоях: минута, 5 минут, дальше 15 минут. */
    private fun backoff(fails: Int): Long = when {
        fails <= 1 -> 60_000L
        fails == 2 -> 300_000L
        else -> 900_000L
    }

    companion object {
        const val UNDO_MS = 8_000L
        const val QUOTA_RETRY_MS = 60L * 60 * 1000
    }
}
