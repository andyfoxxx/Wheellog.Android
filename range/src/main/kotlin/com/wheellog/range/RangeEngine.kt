package com.wheellog.range

/**
 * Keeps one [RangeEstimator] session per wheel (keyed by serial number),
 * persists the learned consumption profile between rides via [ProfileStore].
 */
class RangeEngine(private val store: ProfileStore? = null) {

    interface ProfileStore {
        fun load(key: String): String?
        fun save(key: String, modelState: String)
    }

    private class Session(val estimator: RangeEstimator) {
        var ticks: Int = 0
    }

    private val sessions = HashMap<String, Session>()

    /** Create or fetch the session for [key], restoring the learned profile. */
    @Synchronized
    fun session(key: String, batteryConfig: BatteryModel.Config, initialSocFraction: Double? = null): RangeEstimator =
        sessionInternal(key, batteryConfig, initialSocFraction).estimator

    private fun sessionInternal(
        key: String,
        batteryConfig: BatteryModel.Config,
        initialSocFraction: Double? = null,
    ): Session =
        sessions.getOrPut(key) {
            val estimator = RangeEstimator(batteryConfig)
            if (initialSocFraction != null) {
                estimator.battery.reset(0L, initialSocFraction)
            }
            store?.load(key)?.let { text ->
                RangeModelCodec.decode(text)?.let { state ->
                    runCatching { estimator.consumption.restore(state) }
                }
            }
            Session(estimator)
        }

    @Synchronized
    fun onTick(
        key: String,
        batteryConfig: BatteryModel.Config,
        t: Telemetry,
        initialSocFraction: Double? = null,
    ): RangeEstimator.RangeEstimate {
        val session = sessionInternal(key, batteryConfig, initialSocFraction)
        session.ticks++
        if (session.ticks % PERSIST_EVERY_TICKS == 0) persistLocked(key, session)
        return session.estimator.onTick(t)
    }

    @Synchronized
    fun estimate(key: String): RangeEstimator.RangeEstimate? = sessions[key]?.estimator?.estimate()

    /** Persist and drop the session (wheel disconnect / app reset). */
    @Synchronized
    fun detach(key: String) {
        sessions.remove(key)?.let { persistLocked(key, it) }
    }

    @Synchronized
    fun persist(key: String) {
        sessions[key]?.let { persistLocked(key, it) }
    }

    private fun persistLocked(key: String, session: Session) {
        runCatching {
            store?.save(key, RangeModelCodec.encode(session.estimator.consumption.toState()))
        }
    }

    companion object {
        private const val PERSIST_EVERY_TICKS = 300
    }
}
