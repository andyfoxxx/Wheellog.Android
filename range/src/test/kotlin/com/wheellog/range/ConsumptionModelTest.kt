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
    fun `priors add grade and wind corrections`() {
        val model = ConsumptionModel()
        val flat = model.predict(20.0).whPerKm
        val uphill = model.predict(20.0, conditions = ConsumptionModel.Conditions(slopePct = 5.0)).whPerKm
        val downhill = model.predict(20.0, conditions = ConsumptionModel.Conditions(slopePct = -5.0)).whPerKm
        // +-5% gradient is worth PRIOR_SLOPE * 5 = 12.5 Wh/km.
        assertThat(uphill - flat).isWithin(0.01).of(12.5)
        assertThat(flat - downhill).isWithin(0.01).of(12.5)

        val headwind = model.predict(20.0, conditions = ConsumptionModel.Conditions(windAlongKmh = 20.0)).whPerKm
        val tailwind = model.predict(20.0, conditions = ConsumptionModel.Conditions(windAlongKmh = -20.0)).whPerKm
        // 20 km/h headwind: 0.016*v*w + 0.008*w^2 = 6.4 + 3.2 = 9.6 Wh/km.
        assertThat(headwind - flat).isWithin(0.01).of(9.6)
        assertThat(flat - tailwind).isWithin(0.01).of(3.2)
    }

    @Test
    fun `rls fits grade and wind coefficients from data`() {
        // Bins disabled -> the pure RLS path answers at any speed.
        val model = ConsumptionModel(minRlsSamples = 30, minObservationsPerBin = 1000)
        val random = java.util.Random(11)
        fun truth(v: Double, slope: Double, w: Double) =
            6.0 + 0.4 * v + 0.01 * v * v + 2.2 * slope + 0.018 * v * w + 0.007 * w * w

        for (i in 0 until 800) {
            val v = 10.0 + random.nextDouble() * 30.0
            val slope = -8.0 + random.nextDouble() * 16.0
            val w = -20.0 + random.nextDouble() * 40.0
            model.observe(v, truth(v, slope, w), tempC = 20.0, conditions = ConsumptionModel.Conditions(slope, w))
        }

        for ((v, slope, w) in listOf(
            Triple(25.0, 5.0, 10.0),
            Triple(35.0, -6.0, -15.0),
            Triple(15.0, 0.0, 0.0),
        )) {
            val expected = truth(v, slope, w)
            val actual = model.predict(v, tempC = 20.0, conditions = ConsumptionModel.Conditions(slope, w)).whPerKm
            assertThat(actual).isWithin(maxOf(2.0, expected * 0.1)).of(expected)
        }
    }

    @Test
    fun `regen descents teach the slope term without polluting the speed bins`() {
        val model = ConsumptionModel()
        // Flat riding: 20 km/h at 25 Wh/km.
        repeat(5) { model.observe(20.0, 25.0, tempC = 20.0) }
        // Long descent at the same speed: battery charging (negative Wh/km).
        repeat(50) {
            model.observe(20.0, -8.0, tempC = 20.0, conditions = ConsumptionModel.Conditions(slopePct = -8.0))
        }
        // On the flat the baseline must survive the descent samples...
        val flat = model.predict(20.0, tempC = 20.0).whPerKm
        assertThat(flat).isWithin(3.0).of(25.0)
        // ...and the descent itself must predict a strong drop (regen helps).
        val descent = model.predict(20.0, tempC = 20.0, conditions = ConsumptionModel.Conditions(slopePct = -8.0)).whPerKm
        assertThat(descent).isLessThan(flat - 5.0)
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
