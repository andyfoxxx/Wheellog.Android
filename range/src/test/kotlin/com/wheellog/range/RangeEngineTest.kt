package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RangeEngineTest {

    private class MemoryStore : RangeEngine.ProfileStore {
        val data = HashMap<String, String>()
        override fun load(key: String): String? = data[key]
        override fun save(key: String, modelState: String) {
            data[key] = modelState
        }
    }

    private fun config() = BatteryModel.Config(
        cellCount = 20,
        capacityWh = 1000.0,
        ocvCorrectionGain = 0.0,
    )

    private fun tick(i: Long, powerW: Double, speedKmh: Double = 20.0) = Telemetry(
        timestampMs = i * 1_000L,
        powerW = powerW,
        voltageV = 75.0,
        currentA = powerW / 75.0,
        speedKmh = speedKmh,
    )

    @Test
    fun `sessions are isolated per wheel`() {
        val engine = RangeEngine()
        repeat(10) { i -> engine.onTick("wheelA", config(), tick(i.toLong(), powerW = 400.0)) }
        repeat(10) { i -> engine.onTick("wheelB", config(), tick(i.toLong(), powerW = 800.0)) }

        val a = engine.estimate("wheelA")
        val b = engine.estimate("wheelB")
        checkNotNull(a)
        checkNotNull(b)
        assertThat(a.whPerKm).isWithin(0.5).of(20.0) // 400 W at 20 km/h
        assertThat(b.whPerKm).isWithin(0.5).of(40.0) // 800 W at 20 km/h
    }

    @Test
    fun `learned profile survives detach and reattach`() {
        val store = MemoryStore()
        val engine = RangeEngine(store)
        repeat(10) { i -> engine.onTick("S1", config(), tick(i.toLong(), powerW = 600.0)) }
        engine.detach("S1")
        assertThat(store.data).containsKey("S1")

        // A fresh engine (new app start) restores the learned profile.
        val restarted = RangeEngine(store)
        val estimator = restarted.session("S1", config())
        // One tick establishes the riding speed (20 km/h) for the prediction.
        estimator.onTick(tick(0L, powerW = 600.0))
        val estimate = estimator.estimate()
        assertThat(estimate.consumptionSource).isEqualTo(ConsumptionModel.Source.LEARNED)
        assertThat(estimate.whPerKm).isWithin(0.5).of(30.0) // 600 W at 20 km/h
    }

    @Test
    fun `unknown wheel starts from the prior`() {
        val engine = RangeEngine(MemoryStore())
        val estimate = engine.session("fresh", config()).estimate()
        assertThat(estimate.consumptionSource).isEqualTo(ConsumptionModel.Source.PRIOR)
        assertThat(engine.estimate("never-ticked")).isNull()
    }
}
