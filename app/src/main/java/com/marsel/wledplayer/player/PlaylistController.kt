package com.marsel.wledplayer.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Вся логика плейлистов вынесена сюда, чтобы не раздувать MainActivity.
 */
@OptIn(UnstableApi::class)
class PlaylistController(private val activity: Activity) {

    /** Собирает ExoPlayer, подставляя headers (если пришли) и размер буфера для 4K. */
    fun buildPlayer(headers: Map<String, String>?, bufferSeconds: Int = 50): ExoPlayer {
        val httpFactory = DefaultHttpDataSource.Factory().apply {

            // 1. ПРИТВОРЯЕМСЯ БРАУЗЕРОМ, ЧТОБЫ ИЗБЕЖАТЬ ОШИБКИ 403 (Forbidden)
            setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")

            // 2. РАЗРЕШАЕМ РЕДИРЕКТЫ МЕЖДУ HTTP И HTTPS (ИСПРАВЛЯЕТ ОШИБКУ 302)
            setAllowCrossProtocolRedirects(true)

            // Потоки из торрентов бывают медленными: ждём ответа дольше стандартных 8 секунд
            setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            setReadTimeoutMs(READ_TIMEOUT_MS)

            // 3. ПРИМЕНЯЕМ ЗАГОЛОВКИ ОТ ВОКИНО ИЛИ ПАРСЕРА
            if (!headers.isNullOrEmpty()) {
                setDefaultRequestProperties(headers)
            }
        }

        val dataSourceFactory = DefaultDataSource.Factory(activity, httpFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(StreamLoadErrorPolicy())

        // НАСТРАИВАЕМ КАСТОМНЫЙ РАЗМЕР БУФЕРА
        val minBufferMs = bufferSeconds * 1000
        val maxBufferMs = minBufferMs * 2
        val bufferForPlaybackMs = 2500
        val bufferForPlaybackAfterRebufferMs = 5000

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufferMs,
                maxBufferMs,
                bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs
            )
            // Держим в памяти последние секунды уже просмотренного: перемотка «назад на 5 с»
            // идёт из памяти и не заставляет заново открывать поток на сервере
            .setBackBuffer(BACK_BUFFER_MS, true)
            .build()

        return ExoPlayer.Builder(activity)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
    }

    /** Загружает плейлист в плеер, запускает воспроизведение и следит за ошибками. */
    fun start(player: ExoPlayer, playlist: IncomingPlaylist) {
        player.setMediaItems(playlist.mediaItems, playlist.startIndex, playlist.startPositionMs)
        player.prepare()
        player.play()

        player.addListener(object : Player.Listener {
            private var retries = 0
            private var lastErrorAt = 0L

            /** Адреса, которые уже не сработали: к ним больше не возвращаемся. */
            private val deadUris = HashSet<String>()

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                retries = 0
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && playlist.returnResult) {
                    finishWithResult(player, Activity.RESULT_OK, "playback_completion", includePosition = false)
                }
            }

            /**
             * Звук в HLS бывает ОТДЕЛЬНОЙ дорожкой (`#EXT-X-MEDIA:TYPE=AUDIO`, именно так отдаёт
             * киного). На части устройств ExoPlayer такую дорожку НЕ выбирает: картинка идёт,
             * звука нет, а в меню «Озвучка» пусто — ровно как «нет аудиодорожки».
             * Поэтому: если у потока есть звуковые дорожки и ни одна не выбрана — выбираем сами
             * (русскую, если она есть). Проверено 2026-12-10: у киного звук лежит именно дорожкой,
             * видеосегменты идут без звука.
             */
            override fun onTracksChanged(tracks: Tracks) {
                ensureAudioSelected(player)
            }

            override fun onPlayerError(error: PlaybackException) {
                // Если с прошлой ошибки прошло много времени, считаем попытки заново
                val now = SystemClock.elapsedRealtime()
                if (now - lastErrorAt > RETRY_RESET_MS) retries = 0
                lastErrorAt = now

                // Не сетевая поломка — источник отдал не то, что заявлено (не тот формат,
                // битый манифест). Повторы тут бесполезны: сразу берём запасную ссылку.
                if (!isNetworkError(error) && switchToMirror(player, playlist, deadUris)) return

                if (isNetworkError(error) && retries < MAX_RECOVERY_RETRIES) {
                    retries++
                    Log.w(TAG, "Поток прервался, переподключаюсь ($retries из $MAX_RECOVERY_RETRIES)", error)
                    Toast.makeText(activity, "Поток прервался, переподключаюсь…", Toast.LENGTH_SHORT).show()
                    player.prepare() // продолжит с того же места
                } else if (switchToMirror(player, playlist, deadUris)) {
                    retries = 0
                } else if (playlist.returnResult) {
                    finishWithResult(player, Activity.RESULT_FIRST_USER, "error", includePosition = true)
                }
            }
        })
    }

    /** Ошибки ввода-вывода (обрыв сети, сервер не ответил) исправимы повторной попыткой. */
    private fun isNetworkError(error: PlaybackException): Boolean =
        error.errorCode in IO_ERROR_CODES

    /**
     * Переключиться на запасную ссылку той же серии. Возвращает true, если переключились.
     *
     * Зачем: у одного источника бывает несколько сборок, и одна может отвалиться (сервер
     * выключился, ссылка протухла, канал не тот). Раньше плеер в этом случае показывал ошибку;
     * теперь сначала пробует остальные адреса этой же серии из поля "mirrors".
     * Уже неподошедшие адреса запоминаем — по кругу не ходим.
     */
    private fun switchToMirror(
        player: ExoPlayer,
        playlist: IncomingPlaylist,
        dead: MutableSet<String>
    ): Boolean {
        val index = player.currentMediaItemIndex
        val current = player.currentMediaItem ?: return false
        val currentUri = current.localConfiguration?.uri?.toString() ?: return false
        dead.add(currentUri)

        val next = playlist.mirrors[index]?.firstOrNull { it !in dead } ?: return false
        val position = player.currentPosition.coerceAtLeast(0L)

        Log.w(TAG, "ссылка не заиграла, беру запасную: ${next.take(70)}")
        Toast.makeText(activity, "Ссылка не заиграла, пробую другую…", Toast.LENGTH_SHORT).show()

        runCatching {
            player.replaceMediaItem(
                index,
                current.buildUpon().setUri(Uri.parse(next)).build()
            )
            player.seekTo(index, position)
            player.prepare()
        }.onFailure {
            Log.w(TAG, "запасную подставить не вышло", it)
            return false
        }
        return true
    }

    /** Вызывать при ручном закрытии (кнопка «назад»). */
    fun finishOnUserExit(player: ExoPlayer?, returnResult: Boolean) {
        if (returnResult && player != null) {
            finishWithResult(player, Activity.RESULT_OK, "user", includePosition = true)
        } else {
            activity.finish()
        }
    }

    private fun finishWithResult(player: ExoPlayer, resultCode: Int, endBy: String, includePosition: Boolean) {
        val resultIntent = Intent().apply {
            data = player.currentMediaItem?.localConfiguration?.uri
            putExtra("end_by", endBy)
            if (includePosition) {
                putExtra("position", player.currentPosition.toInt())
                putExtra("duration", player.duration.coerceAtLeast(0).toInt())
            }
        }
        activity.setResult(resultCode, resultIntent)
        activity.finish()
    }

    /**
     * Выбрать звуковую дорожку, если ExoPlayer сам этого не сделал.
     *
     * Зачем: в HLS звук часто лежит отдельной дорожкой (аудиогруппа), и тогда от плеера
     * требуется явный выбор. Когда он не сделан, видео идёт без звука, а список озвучек
     * пуст — снаружи это выглядит как «в источнике нет звука».
     */
    private fun ensureAudioSelected(player: ExoPlayer) {
        val audioGroups = player.currentTracks.groups.filter {
            it.type == C.TRACK_TYPE_AUDIO && it.length > 0
        }
        if (audioGroups.isEmpty()) return
        val anySelected = audioGroups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }
        if (anySelected) return

        // сначала русская дорожка, иначе первая доступная
        val group = audioGroups.firstOrNull { g ->
            (0 until g.length).any { g.getTrackFormat(it).language?.startsWith("ru") == true }
        } ?: audioGroups.first()
        val index = (0 until group.length).firstOrNull { group.isTrackSupported(it) } ?: return

        Log.i(TAG, "звуковая дорожка не была выбрана — выбираю $index (язык=${group.getTrackFormat(index).language})")
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
    }

    private companion object {
        const val TAG = "PlaylistController"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val BACK_BUFFER_MS = 15_000 // 0 вернёт прежнее поведение (ничего не хранить позади)
        const val MAX_RECOVERY_RETRIES = 3
        const val RETRY_RESET_MS = 120_000L
        val IO_ERROR_CODES = 2000..2999 // коды PlaybackException.ERROR_CODE_IO_*
    }
}
