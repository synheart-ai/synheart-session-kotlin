package ai.synheart.session

import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class WatchBiosignalProviderTests {

    private class FakeWatch : WatchTransport {
        val hr = MutableSharedFlow<WatchHrSample>(extraBufferCapacity = 64)
        val events = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 64)
        val started = mutableListOf<String>()
        val stopped = mutableListOf<String>()

        override suspend fun status() = WatchStatus(supported = true, reachable = true)
        override fun hrSamples(): Flow<WatchHrSample> = hr
        override fun startSession(config: SessionConfig): Flow<SessionEvent> {
            started += config.sessionId
            return events
        }
        override suspend fun stopSession(sessionId: String) {
            stopped += sessionId
        }
    }

    private val watch = FakeWatch()
    private val errors = mutableListOf<SessionErrorEvent>()
    private val provider = WatchBiosignalProvider(watch, Dispatchers.Unconfined) { errors += it }
    private val config = SessionConfig(
        sessionId = "s1",
        mode = SessionMode.FOCUS,
        durationSec = 60,
        profile = ComputeProfile(windowSec = 60, emitIntervalSec = 5),
    )

    private fun samplesOf(block: () -> Unit): List<BiosignalSample> {
        val out = mutableListOf<BiosignalSample>()
        provider.startStreaming { out += it }
        provider.onSessionStarted(config)
        block()
        return out
    }

    private fun raw(ts: Long, bpm: Double) = mapOf<String, Any>("timestamp_ms" to ts, "bpm" to bpm)

    @Test
    fun `a session starts and stops the watch`() {
        val session = SynheartSession(provider)
        session.startSession(config)
        assertEquals(listOf("s1"), watch.started)
        assertTrue(watch.stopped.isEmpty())

        session.stopSession("s1")
        assertEquals(listOf("s1"), watch.stopped)
    }

    @Test
    fun `watch heart rate reaches the session's frames`() {
        val session = SynheartSession(provider)
        val events = session.startSession(config)
        val now = System.currentTimeMillis()
        watch.hr.tryEmit(WatchHrSample(now, 60.0))
        watch.hr.tryEmit(WatchHrSample(now + 1, 80.0))

        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)

        val frame = events.replayCache.filterIsInstance<SessionFrame>().first()
        assertEquals(70.0, frame.metrics["hr_mean_bpm"] as Double, 0.01)
        assertEquals(2, frame.metrics["sample_count"])
        session.dispose()
        assertEquals(listOf("s1"), watch.stopped)
    }

    @Test
    fun `a watch error does not end the phone's session`() {
        val session = SynheartSession(provider)
        val events = session.startSession(config)
        watch.events.tryEmit(
            SessionErrorEvent("s1", SessionErrorCode.SENSOR_UNAVAILABLE, "No connected watch"),
        )

        assertEquals("No connected watch", errors.single().message)
        assertNotNull(session.getStatus())
        assertTrue(events.replayCache.none { it is SessionErrorEvent })
        session.dispose()
    }

    @Test
    fun `samples a watch repeats are passed on once`() {
        val out = samplesOf {
            watch.events.tryEmit(BiosignalFrame("s1", 1, 30, listOf(raw(10, 60.0), raw(20, 61.0))))
            watch.events.tryEmit(BiosignalFrame("s1", 2, 40, listOf(raw(10, 60.0), raw(20, 61.0), raw(30, 62.0))))
            watch.hr.tryEmit(WatchHrSample(30, 62.0))
        }
        assertEquals(listOf(10L, 20L, 30L), out.map { it.timestampMs })
        assertTrue(out.all { it.source == "watch" })
    }

    @Test
    fun `computed frames are used only without raw samples`() {
        val frame = { ts: Long -> SessionFrame("s1", 1, ts, mapOf("hr_mean_bpm" to 65.0)) }
        val out = samplesOf {
            watch.events.tryEmit(frame(10))
            watch.hr.tryEmit(WatchHrSample(20, 70.0))
            watch.events.tryEmit(frame(30))
        }
        assertEquals(listOf(65.0, 70.0), out.map { it.bpm })
    }

    @Test
    fun `an empty frame is not a zero heart rate`() {
        val out = samplesOf {
            watch.events.tryEmit(SessionFrame("s1", 1, 10, mapOf("hr_mean_bpm" to 0.0)))
        }
        assertTrue(out.isEmpty())
    }

    @Test
    fun `events of another session are ignored`() {
        val out = samplesOf {
            watch.events.tryEmit(BiosignalFrame("old", 1, 10, listOf(raw(10, 60.0))))
        }
        assertTrue(out.isEmpty())
    }

    @Test
    fun `watch status is null without a watch provider`() = runBlocking {
        assertNull(SynheartSession(MockBiosignalProvider()).getWatchStatus())
        assertEquals(true, SynheartSession(provider).getWatchStatus()?.reachable)
    }
}
