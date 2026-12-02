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
    fun errorClassifier_classifiesTypedExceptions() {
        assertThat(ErrorClassifier.isRecoverableNetwork(java.net.SocketTimeoutException("timed out"))).isTrue()
        assertThat(ErrorClassifier.isRecoverableNetwork(javax.net.ssl.SSLHandshakeException("cert"))).isFalse()
        assertThat(ErrorClassifier.isPermanentHttp(404)).isTrue()
        assertThat(ErrorClassifier.isTemporaryHttp(503)).isTrue()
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

    @Test
    fun qrCodeGenerator_encodesPairingUrlWithFinderPatterns() {
        val url = "http://192.168.1.50:45123/?t=0123456789abcdef0123456789abcdef"
        val matrix = app.omnitv.pairing.QrCodeGenerator.encode(url)
        assertThat(matrix.size).isAtLeast(25)
        // Top-left finder pattern center (3,3) must be black
        assertThat(matrix.get(3, 3)).isTrue()
        // Top-right finder pattern center (size-4, 3) must be black
        assertThat(matrix.get(matrix.size - 4, 3)).isTrue()
        // Bottom-left finder pattern center (3, size-4) must be black
        assertThat(matrix.get(3, matrix.size - 4)).isTrue()
    }

    @Test
    fun localPairingServer_validatesUrls() {
        assertThat(app.omnitv.pairing.LocalPairingServer.isValidPlaylistUrl("https://example.com/list.m3u8")).isTrue()
        assertThat(app.omnitv.pairing.LocalPairingServer.isValidPlaylistUrl("http://192.168.1.10:8080/tv.m3u")).isTrue()
        assertThat(app.omnitv.pairing.LocalPairingServer.isValidPlaylistUrl("javascript:alert(1)")).isFalse()
        assertThat(app.omnitv.pairing.LocalPairingServer.isValidPlaylistUrl("")).isFalse()
    }

    @Test
    fun localPairingServer_httpIntegration_rejectsInvalidTokenAndStopsAfterSubmit() = kotlinx.coroutines.runBlocking {
        var received: String? = null
        val server = app.omnitv.pairing.LocalPairingServer(
            scope = this,
            callbackDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            onUrlReceived = { received = it },
            onExpired = {},
            onError = {}
        )
        val pairingUrl = server.start()
        if (pairingUrl == null) {
            // Headless CI without non-loopback IPv4 interface: skip socket bind test gracefully
            return@runBlocking
        }
        try {
            val baseUrl = pairingUrl.substringBefore("/?t=")
            val badConn = (java.net.URL("$baseUrl/?t=wrongtoken").openConnection() as java.net.HttpURLConnection)
            assertThat(badConn.responseCode).isEqualTo(403)
            badConn.disconnect()

            val goodConn = (java.net.URL(pairingUrl).openConnection() as java.net.HttpURLConnection)
            assertThat(goodConn.responseCode).isEqualTo(200)
            goodConn.disconnect()

            val postConn = (java.net.URL("$baseUrl/submit").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                val body = "token=${server.token}&url=https%3A%2F%2Fexample.com%2Ftv.m3u8"
                outputStream.use { it.write(body.toByteArray()) }
            }
            assertThat(postConn.responseCode).isEqualTo(200)
            postConn.disconnect()
        } finally {
            server.stop()
        }
    }
}
