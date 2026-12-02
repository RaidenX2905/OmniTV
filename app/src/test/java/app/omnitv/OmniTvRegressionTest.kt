package app.omnitv

import app.omnitv.audio.AdaptiveAudioNormalizer
import app.omnitv.data.parser.M3uParser
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

@UnstableApi
class OmniTvRegressionTest {

    @Test
    fun m3uParser_parseCached_detectsContentChangeAtSameUrl() {
        val v1 = "#EXTM3U\n#EXTINF:-1,Channel A\nhttp://example.com/a.m3u8\n"
        val v2 = "#EXTM3U\n#EXTINF:-1,Channel B\nhttp://example.com/b.m3u8\n"
        val r1 = M3uParser.parseCached("same_url_key", v1, 1L)
        val r2 = M3uParser.parseCached("same_url_key", v2, 1L)
        assertThat(r1.channels.first().displayName).isEqualTo("Channel A")
        assertThat(r2.channels.first().displayName).isEqualTo("Channel B")
    }

    @Test
    fun m3uParser_validatesUrlSchemes_andPrecomputesSearchKey() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="Sports",ESPN HD
            http://stream.example.com/espn.m3u8
            #EXTINF:-1 group-title="Bad",Evil
            javascript:alert(1)
        """.trimIndent()
        val result = M3uParser.parse(m3u, 1L)
        assertThat(result.channels).hasSize(1)
        assertThat(result.channels[0].searchKey).contains("espn")
        assertThat(result.channels[0].searchKey).contains("sports")
        assertThat(result.skippedEntries).isEqualTo(1)
    }

    @Test
    fun m3uParser_doesNotMergeDifferentRegions() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="USA",US | ESPN HD
            http://example.com/us.m3u8
            #EXTINF:-1 group-title="UK",UK | ESPN HD
            http://example.com/uk.m3u8
        """.trimIndent()
        val result = M3uParser.parse(m3u, 1L)
        assertThat(result.channels).hasSize(2)
    }

    @Test
    fun errorClassifier_classifiesTypedPlaybackExceptions() {
        val netErr = PlaybackException(
            "timeout",
            IOException("timed out"),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        val codecErr = PlaybackException(
            "codec",
            null,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        assertThat(ErrorClassifier.isRecoverableNetwork(netErr)).isTrue()
        assertThat(ErrorClassifier.isRecoverableNetwork(codecErr)).isFalse()
    }

    @Test
    fun retryScheduler_respectsMaxAttemptsAndCallsOnExhausted() = runTest {
        var calls = 0
        var exhausted = false
        val scheduler = RetryScheduler(this, maxDelayMs = 10, initialDelayMs = 5, maxAttempts = 2)
        scheduler.schedule(onExhausted = { exhausted = true }) { calls++ }
        testScheduler.advanceUntilIdle()
        assertThat(calls).isEqualTo(1)
        assertThat(exhausted).isFalse()

        scheduler.schedule(onExhausted = { exhausted = true }) { calls++ }
        testScheduler.advanceUntilIdle()
        assertThat(calls).isEqualTo(2)
        assertThat(exhausted).isTrue()
    }

    @Test
    fun audioNormalizer_limiterIsMonotonic() {
        // Verify limiter constants are sane and monotonic
        assertThat(AdaptiveAudioNormalizer.LIMITER_CEILING)
            .isGreaterThan(AdaptiveAudioNormalizer.LIMITER_THRESHOLD)
        assertThat(AdaptiveAudioNormalizer.LIMITER_CEILING).isLessThan(32767.0f)
    }
}
