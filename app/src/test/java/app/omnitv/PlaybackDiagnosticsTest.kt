package app.omnitv

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaLoadData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class PlaybackDiagnosticsTest {

    private fun createDummyEventTime(): AnalyticsListener.EventTime {
        return AnalyticsListener.EventTime(
            0L,
            androidx.media3.common.Timeline.EMPTY,
            0,
            null,
            0L,
            androidx.media3.common.Timeline.EMPTY,
            0,
            null,
            0L,
            0L
        )
    }

    @Test
    fun testBufferingAccounting() {
        val diag = PlaybackDiagnostics()
        diag.startSession()

        val eventTime = createDummyEventTime()

        // Initial buffering before first frame should NOT count as rebuffer
        diag.onPlaybackStateChanged(eventTime, Player.STATE_BUFFERING)
        assertEquals(0, diag.rebufferCount)

        Thread.sleep(20)
        diag.onPlaybackStateChanged(eventTime, Player.STATE_READY)
        diag.onRenderedFirstFrame(eventTime, Any(), 0L)
        assertTrue(diag.startupTimeMs >= 15)

        // Post-first-frame buffering counts as rebuffer
        diag.onPlaybackStateChanged(eventTime, Player.STATE_BUFFERING)
        assertEquals(1, diag.rebufferCount)
        Thread.sleep(20)
        diag.onPlaybackStateChanged(eventTime, Player.STATE_READY)
        assertTrue(diag.totalBufferingTimeMs >= 15)
    }

    @Test
    fun testFormatChangeTracking() {
        val diag = PlaybackDiagnostics()
        diag.startSession()

        val eventTime = createDummyEventTime()

        // Downstream format change
        val videoFormat = Format.Builder()
            .setWidth(1280)
            .setHeight(720)
            .setAverageBitrate(2500000)
            .build()
        val formatLoadData = MediaLoadData(
            C.DATA_TYPE_MEDIA,
            C.TRACK_TYPE_VIDEO,
            videoFormat,
            C.SELECTION_REASON_ADAPTIVE,
            null,
            0L,
            0L
        )

        diag.onDownstreamFormatChanged(eventTime, formatLoadData)
        assertEquals(2500000, diag.currentBitrateBps)
    }

    @Test
    fun testSessionReset() {
        val diag = PlaybackDiagnostics()
        diag.startSession()

        val eventTime = createDummyEventTime()
        diag.onRenderedFirstFrame(eventTime, Any(), 0L)
        diag.onPlaybackStateChanged(eventTime, Player.STATE_BUFFERING)
        assertEquals(1, diag.rebufferCount)

        diag.startSession()
        assertEquals(0, diag.rebufferCount)
        assertEquals(0L, diag.totalBufferingTimeMs)
        assertEquals(0L, diag.startupTimeMs)
    }
}
