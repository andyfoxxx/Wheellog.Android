package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Random

class RlsFitterTest {

    @Test
    fun `fits a quadratic consumption curve from noisy samples`() {
        val fitter = RlsFitter(doubleArrayOf(7.0, 0.35, 0.008), lambda = 0.999)
        val random = Random(42)
        for (i in 0 until 500) {
            val v = 10.0 + random.nextDouble() * 30.0
            val y = 6.0 + 0.4 * v + 0.01 * v * v + random.nextGaussian() * 0.3
            fitter.update(doubleArrayOf(1.0, v, v * v), y)
        }
        assertThat(fitter.samples).isEqualTo(500)
        assertThat(fitter.theta[0]).isWithin(0.5).of(6.0)
        assertThat(fitter.theta[1]).isWithin(0.05).of(0.4)
        assertThat(fitter.theta[2]).isWithin(0.002).of(0.01)
    }

    @Test
    fun `forgetting factor adapts to a regime change`() {
        val fitter = RlsFitter(doubleArrayOf(0.0, 0.0, 0.0), lambda = 0.95)
        val features = doubleArrayOf(1.0, 20.0, 400.0)
        repeat(300) { fitter.update(features, 20.0) }
        assertThat(fitter.predict(features)).isWithin(0.5).of(20.0)
        // Rider changes habits: consumption jumps to 30 Wh/km.
        repeat(300) { fitter.update(features, 30.0) }
        assertThat(fitter.predict(features)).isWithin(0.5).of(30.0)
    }

    @Test
    fun `restore keeps the fit`() {
        val fitter = RlsFitter(doubleArrayOf(7.0, 0.35, 0.008))
        val features = doubleArrayOf(1.0, 30.0, 900.0)
        repeat(50) { fitter.update(features, 25.0) }
        val theta = fitter.theta.copyOf()
        val samples = fitter.samples

        val restored = RlsFitter(doubleArrayOf(7.0, 0.35, 0.008))
        restored.restore(theta, samples)
        assertThat(restored.samples).isEqualTo(samples)
        assertThat(restored.predict(features)).isWithin(1e-9).of(fitter.predict(features))
    }
}
