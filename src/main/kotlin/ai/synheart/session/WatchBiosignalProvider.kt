package ai.synheart.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Heart rate from a companion Wear OS watch, as an ordinary [BiosignalProvider].
 *
 * ```kotlin
 * val session = SynheartSession(
 *     provider = WatchBiosignalProvider(WatchSessionRelay(context)),
 * )
 * session.startSession(config) // also starts the watch
 * session.stopSession(config.sessionId) // also stops it
 * ```
 *
 * [SynheartSession] keeps running on the phone and owns the session; the watch
 * is only its sensor. A watch that can't start, or drops out, therefore does
 * not end the session: the reason goes to [onWatchError] and the session goes
 * on without heart rate. To have the watch own the whole session instead, use
 * [WatchSessionRelay] directly.
 */
class WatchBiosignalProvider internal constructor(
    private val transport: WatchTransport,
    dispatcher: CoroutineDispatcher,
    private val onWatchError: (SessionErrorEvent) -> Unit,
) : BiosignalProvider, SessionBoundProvider {

    constructor(
        relay: WatchSessionRelay,
        /** Called on the main thread when the watch reports or causes an error. */
        onWatchError: (SessionErrorEvent) -> Unit = {},
    ) : this(relay, Dispatchers.Main, onWatchError)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var onSample: ((BiosignalSample) -> Unit)? = null
    private var hrJob: Job? = null
    private var sessionJob: Job? = null

    /** Newest sample passed on; a watch may repeat its buffer in every frame. */
    private var lastTimestampMs = Long.MIN_VALUE
    private var hasRawSamples = false

    /** Optimistic: whether a watch answers is only known by asking [status]. */
    override val isAvailable: Boolean get() = true
    override val name: String get() = "watch"

    /** Whether a watch is connected right now. */
    suspend fun status(): WatchStatus = transport.status()

    override fun startStreaming(onSample: (BiosignalSample) -> Unit) {
        this.onSample = onSample
        lastTimestampMs = Long.MIN_VALUE
        hasRawSamples = false
        hrJob?.cancel()
        hrJob = scope.launch {
            transport.hrSamples().collect { raw(it.timestampMs, it.bpm, null) }
        }
    }

    override fun stopStreaming() {
        onSample = null
        hrJob?.cancel()
        hrJob = null
        sessionJob?.cancel()
        sessionJob = null
    }

    override fun onSessionStarted(config: SessionConfig) {
        sessionJob?.cancel()
        sessionJob = scope.launch {
            transport.startSession(config).collect { event ->
                // A late event of an earlier session is not this one's data.
                if (event.sessionId == config.sessionId) handle(event)
            }
        }
    }

    override fun onSessionStopped(sessionId: String) {
        // Not part of sessionJob: stopStreaming cancels that, and the command
        // still has to go out.
        scope.launch { transport.stopSession(sessionId) }
    }

    private fun handle(event: SessionEvent) {
        when (event) {
            is BiosignalFrame -> event.samples.forEach { sample ->
                val ts = (sample["timestamp_ms"] as? Number)?.toLong() ?: return@forEach
                val bpm = (sample["bpm"] as? Number)?.toDouble() ?: return@forEach
                val rr = (sample["rr_intervals_ms"] as? List<*>)
                    ?.mapNotNull { (it as? Number)?.toDouble() }
                raw(ts, bpm, rr)
            }
            is SessionFrame -> if (!hasRawSamples) {
                // A watch that sends only computed frames: its mean is the best there is.
                val bpm = (event.metrics["hr_mean_bpm"] as? Number)?.toDouble() ?: 0.0
                if (bpm > 0) emit(event.emittedAtMs, bpm, null)
            }
            is SessionErrorEvent -> onWatchError(event)
            // The phone's own session reports these.
            is SessionStarted, is SessionSummary -> Unit
        }
    }

    private fun raw(timestampMs: Long, bpm: Double, rr: List<Double>?) {
        hasRawSamples = true
        emit(timestampMs, bpm, rr)
    }

    private fun emit(timestampMs: Long, bpm: Double, rr: List<Double>?) {
        if (timestampMs <= lastTimestampMs) return
        lastTimestampMs = timestampMs
        onSample?.invoke(
            BiosignalSample(
                timestampMs = timestampMs,
                bpm = bpm,
                rrIntervalsMs = rr,
                source = name,
            ),
        )
    }
}

/** The part of [WatchSessionRelay] the provider needs, so tests can stand in for a watch. */
internal interface WatchTransport {
    suspend fun status(): WatchStatus
    fun hrSamples(): Flow<WatchHrSample>
    fun startSession(config: SessionConfig): Flow<SessionEvent>
    suspend fun stopSession(sessionId: String)
}

/** A provider whose device has to be told when a session starts and stops. */
internal interface SessionBoundProvider {
    fun onSessionStarted(config: SessionConfig)
    fun onSessionStopped(sessionId: String)
}
