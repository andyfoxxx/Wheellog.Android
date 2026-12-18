package com.wheellog.range

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OcvCurveTest {

    @Test
    fun `endpoints map exactly`() {
        val curve = OcvCurve.NMC
        assertThat(curve.voltageAt(0.0)).isEqualTo(3.00)
        assertThat(curve.voltageAt(1.0)).isEqualTo(4.20)
        assertThat(curve.socAt(3.00)).isEqualTo(0.0)
        assertThat(curve.socAt(4.20)).isEqualTo(1.0)
    }

    @Test
    fun `soc and voltage roundtrip`() {
        val curve = OcvCurve.NMC
        for (i in 0..20) {
            val soc = i * 0.05
            val voltage = curve.voltageAt(soc)
            assertThat(curve.socAt(voltage)).isWithin(1e-9).of(soc)
        }
    }

    @Test
    fun `mid plateau is flat - the linear percent lie`() {
        val curve = OcvCurve.NMC
        // Between 20% and 80% SOC the voltage moves only 0.38 V per cell,
        // while a linear scale would claim a much bigger span.
        val spanReal = curve.voltageAt(0.8) - curve.voltageAt(0.2)
        val spanLinear = curve.voltageAt(1.0) - curve.voltageAt(0.0)
        assertThat(spanReal).isLessThan(spanLinear / 2.0)
    }

    @Test
    fun `interpolation is monotonic`() {
        val curve = OcvCurve.LFP
        var prev = -1.0
        for (i in 280..360) {
            val soc = curve.socAt(i / 100.0)
            assertThat(soc).isAtLeast(prev)
            prev = soc
        }
    }
}
