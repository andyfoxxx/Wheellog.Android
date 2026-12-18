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
}
