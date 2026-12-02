package app.omnitv.player

import android.content.SharedPreferences
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.omnitv.ErrorClassifier
import app.omnitv.PlaybackDiagnostics
import app.omnitv.RetryScheduler
import app.omnitv.data.model.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@UnstableApi
class PlaybackController(
    private val exoPlayer: ExoPlayer,
    private val diagnostics: PlaybackDiagnostics,
    private val retryScheduler: RetryScheduler,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val onStateUpdate: (
        currentStreamUrl: String?,
        fallbackIndex: Int,
        statusPill: String?,
        error: String?
    ) -> Unit,
    private val onActiveChannelChanged: (Int, Channel) -> Unit
) {
    private var zapJob: Job? = null
    private var stallJob: Job? = null
    private var activeChannel: Channel? = null
    private var activeIndex: Int = 0
    private var currentFallbackIndex: Int = 0
    private val triedFallbacks = mutableSetOf<Int>()

    fun tuneChannel(
        channel: Channel,
        channelIndex: Int,
        fallbackIndex: Int = 0,
        fromRetry: Boolean = false
    ) {
        if (!fromRetry) {
            retryScheduler.cancel()
            retryScheduler.resetAttempt()
            triedFallbacks.clear()
        }
        stallJob?.cancel()

        activeChannel = channel
        activeIndex = channelIndex
        val allStreams = listOf(channel.streamUrl) + channel.alternativeStreamUrls
        val safeFallbackIndex = fallbackIndex.coerceIn(0, allStreams.lastIndex)
        val selectedUrl = allStreams[safeFallbackIndex]
        currentFallbackIndex = safeFallbackIndex
        triedFallbacks.add(safeFallbackIndex)

        onStateUpdate(selectedUrl, safeFallbackIndex, if (fromRetry) "Reconnecting…" else null, null)

        prefs.edit()
            .putInt("last_channel_index", channelIndex)
            .putString("last_channel_url", channel.streamUrl)
            .apply()

        diagnostics.startSession()
        val mediaItem = MediaItem.Builder()
            .setUri(selectedUrl)
            .build()
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        exoPlayer.play()
    }

    fun zapToChannel(newIndex: Int, channels: List<Channel>, debounceMs: Long = 180L) {
        if (channels.isEmpty()) return
        val safeIndex = (newIndex % channels.size + channels.size) % channels.size
        val ch = channels[safeIndex]
        onActiveChannelChanged(safeIndex, ch)

        zapJob?.cancel()
        zapJob = scope.launch(Dispatchers.Main) {
            delay(debounceMs)
            tuneChannel(ch, safeIndex, fallbackIndex = 0, fromRetry = false)
        }
    }

    fun onBufferingStateChanged(isBuffering: Boolean) {
        stallJob?.cancel()
        if (!isBuffering) return

        stallJob = scope.launch(Dispatchers.Main) {
            var lastBufferedPos = exoPlayer.bufferedPosition
            var lastBytesLoaded = diagnostics.totalBytesLoaded
            var stalledSeconds = 0

            while (exoPlayer.playbackState == Player.STATE_BUFFERING && exoPlayer.playWhenReady) {
                delay(1000)
                val curBufferedPos = exoPlayer.bufferedPosition
                val curBytesLoaded = diagnostics.totalBytesLoaded

                if (curBufferedPos > lastBufferedPos || curBytesLoaded > lastBytesLoaded) {
                    lastBufferedPos = curBufferedPos
                    lastBytesLoaded = curBytesLoaded
                    stalledSeconds = 0
                } else {
                    stalledSeconds++
                    if (stalledSeconds >= 8) {
                        handleStallTimeout()
                        break
                    }
                }
            }
        }
    }

    private fun handleStallTimeout() {
        val ch = activeChannel ?: return
        val allStreams = listOf(ch.streamUrl) + ch.alternativeStreamUrls
        val nextUntried = (0 until allStreams.size).firstOrNull { it !in triedFallbacks }
        if (nextUntried != null) {
            onStateUpdate(
                allStreams[nextUntried],
                nextUntried,
                "Stream stalled: switching to backup #${nextUntried + 1}",
                null
            )
            tuneChannel(ch, activeIndex, fallbackIndex = nextUntried, fromRetry = true)
        } else {
            onStateUpdate(
                allStreams[currentFallbackIndex],
                currentFallbackIndex,
                "Stream stalled: reconnecting…",
                null
            )
            retryScheduler.schedule(
                onExhausted = {
                    onStateUpdate(
                        allStreams.getOrNull(currentFallbackIndex),
                        currentFallbackIndex,
                        null,
                        "Stream stalled and recovery failed. Tap Retry or switch channel."
                    )
                }
            ) {
                scope.launch(Dispatchers.Main) {
                    tuneChannel(ch, activeIndex, currentFallbackIndex, fromRetry = true)
                }
            }
        }
    }

    fun onPlayerError(error: PlaybackException) {
        stallJob?.cancel()
        val ch = activeChannel
        if (ch == null) {
            onStateUpdate(null, 0, null, ErrorClassifier.describeError(error))
            return
        }
        val allStreams = listOf(ch.streamUrl) + ch.alternativeStreamUrls
        val nextUntried = (0 until allStreams.size).firstOrNull { it !in triedFallbacks }
        if (nextUntried != null) {
            onStateUpdate(
                allStreams[nextUntried],
                nextUntried,
                "Stream offline: switching to backup #${nextUntried + 1}",
                null
            )
            tuneChannel(ch, activeIndex, fallbackIndex = nextUntried, fromRetry = true)
            return
        }

        if (ErrorClassifier.isRecoverableNetwork(error)) {
            val retryAfterMs = ErrorClassifier.extractRetryAfterMs(error)
            onStateUpdate(
                allStreams.getOrNull(currentFallbackIndex),
                currentFallbackIndex,
                "Network glitch: retrying…",
                null
            )
            retryScheduler.schedule(
                retryAfterMs = retryAfterMs,
                onExhausted = {
                    onStateUpdate(
                        allStreams.getOrNull(currentFallbackIndex),
                        currentFallbackIndex,
                        null,
                        "${ErrorClassifier.describeError(error)}. Tap Retry or switch channel."
                    )
                }
            ) {
                scope.launch(Dispatchers.Main) {
                    tuneChannel(ch, activeIndex, currentFallbackIndex, fromRetry = true)
                }
            }
        } else {
            onStateUpdate(
                allStreams.getOrNull(currentFallbackIndex),
                currentFallbackIndex,
                null,
                ErrorClassifier.describeError(error)
            )
        }
    }

    fun onNetworkRestored() {
        val isHealthy = exoPlayer.playbackState == Player.STATE_READY && exoPlayer.isPlaying
        if (isHealthy) return

        val ch = activeChannel ?: return
        retryScheduler.cancel()
        retryScheduler.resetAttempt()
        onStateUpdate(
            null,
            currentFallbackIndex,
            "Network restored: resuming playback…",
            null
        )
        tuneChannel(ch, activeIndex, currentFallbackIndex, fromRetry = false)
    }

    fun retryCurrent() {
        val ch = activeChannel ?: return
        tuneChannel(ch, activeIndex, fallbackIndex = 0, fromRetry = false)
    }

    fun release() {
        zapJob?.cancel()
        stallJob?.cancel()
        retryScheduler.cancel()
    }
}
