package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ConsumptionModelTest {

    @Test
    fun `prior is used until enough observations arrive`() {
        val model = ConsumptionModel(minObservationsPerBin = 3)
        val estimate = model.predict(20.0)
        assertThat(estimate.source).isEqualTo(ConsumptionModel.Source.PRIOR)
        assertThat(estimate.whPerKm).isWithin(0.01).of(17.2) // 7 + 0.35*20 + 0.008*400

        model.observe(20.0, 25.0)
        model.observe(20.0, 25.0)
        assertThat(model.predict(20.0).source).isEqualTo(ConsumptionModel.Source.PRIOR)

        model.observe(20.0, 25.0)
        val learned = model.predict(20.0)
        assertThat(learned.source).isEqualTo(ConsumptionModel.Source.LEARNED)
        assertThat(learned.whPerKm).isWithin(0.1).of(25.0)
    }

    @Test
    fun `learning is speed-binned and ignores bad samples`() {
        val model = ConsumptionModel()
        model.observe(20.0, 25.0)
        model.observe(20.0, 25.0)
        model.observe(20.0, 25.0)
        model.observe(40.0, Double.NaN) // ignored
        model.observe(20.0, -5.0)       // ignored
        model.observe(2.0, 50.0)        // below learning speed: ignored
        assertThat(model.predict(20.0).source).isEqualTo(ConsumptionModel.Source.LEARNED)
        assertThat(model.predict(40.0).source).isEqualTo(ConsumptionModel.Source.PRIOR)
        assertThat(model.predict(2.0).source).isEqualTo(ConsumptionModel.Source.PRIOR)
    }

    @Test
    fun `cold air increases consumption`() {
        val warm = ConsumptionModel.temperatureConsumptionFactor(20.0)
        val freezing = ConsumptionModel.temperatureConsumptionFactor(0.0)
        val unknown = ConsumptionModel.temperatureConsumptionFactor(null)
        assertThat(warm).isEqualTo(1.0)
        assertThat(unknown).isEqualTo(1.0)
        assertThat(freezing).isWithin(0.001).of(1.225)
        assertThat(ConsumptionModel.temperatureConsumptionFactor(-30.0)).isEqualTo(1.5)
    }

    @Test
    fun `cold penalty applies to the prior but not to learned samples`() {
        val model = ConsumptionModel(minObservationsPerBin = 3)
        // Fresh model: cold conditions inflate the prior estimate.
        assertThat(model.predict(20.0, tempC = 0.0).whPerKm).isWithin(0.01).of(17.2 * 1.225)

        // Measured 20 Wh/km in the cold: that IS the cold consumption,
        // it must not be penalized twice.
        repeat(3) { model.observe(20.0, 20.0, tempC = 0.0) }
        assertThat(model.predict(20.0, tempC = 0.0).whPerKm).isWithin(0.05).of(20.0)

        // The same learned profile projects the warm equivalent.
        assertThat(model.predict(20.0, tempC = 20.0).whPerKm).isWithin(0.05).of(20.0 / 1.225)
    }

    @Test
    fun `prediction error tracking narrows the confidence band`() {
        val model = ConsumptionModel()
        val random = java.util.Random(3)
        repeat(200) {
            val noise = 1.0 + random.nextGaussian() * 0.2 // +-20% ride-to-ride scatter
            model.observe(30.0, 25.0 * noise, tempC = 20.0)
        }
        val sigma = model.relativeErrorSigma
        assertThat(sigma).isLessThan(0.3)
        assertThat(sigma).isGreaterThan(0.1)
    }

    @Test
    fun `state survives serialization roundtrip`() {
        val model = ConsumptionModel()
        val random = java.util.Random(7)
        for (i in 0 until 40) {
            val v = 10.0 + random.nextDouble() * 30.0
            model.observe(v, ConsumptionModel.priorWhPerKm(v) * 1.2, tempC = 10.0)
        }

        val text = RangeModelCodec.encode(model.toState())
        val restored = ConsumptionModel()
        val state = RangeModelCodec.decode(text)
        checkNotNull(state)
        restored.restore(state)

        assertThat(restored.toState().rlsSamples).isEqualTo(model.toState().rlsSamples)
        assertThat(restored.toState().errorSq).isWithin(1e-9).of(model.toState().errorSq)
        // Unseen speed bin -> the RLS layer answers; values must match exactly.
        for (v in listOf(35.0, 45.0, 55.0)) {
            assertThat(restored.predict(v, tempC = 10.0).whPerKm)
                .isWithin(1e-6).of(model.predict(v, tempC = 10.0).whPerKm)
            assertThat(restored.predict(v, tempC = 10.0).source)
                .isEqualTo(model.predict(v, tempC = 10.0).source)
        }
    }
}
