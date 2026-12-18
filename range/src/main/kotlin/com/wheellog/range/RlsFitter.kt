package com.wheellog.range

/**
 * Recursive least squares with exponential forgetting.
 *
 * Fits model coefficients (theta) to streaming observations, which is how the
 * engine adapts to a particular rider, season and wheel: the older the sample,
 * the less weight it has (forgetting factor lambda).
 */
class RlsFitter(
    initialTheta: DoubleArray,
    private val lambda: Double = 0.995,
    initialCovariance: Double = 100.0,
) {
    private val n = initialTheta.size

    var theta: DoubleArray = initialTheta.copyOf()
        private set

    var samples: Int = 0
        private set

    private val p = Array(n) { i -> DoubleArray(n) { j -> if (i == j) initialCovariance else 0.0 } }

    init {
        require(n > 0) { "initialTheta must not be empty" }
        require(lambda in 0.0..1.0) { "lambda must be 0..1" }
    }

    companion object {
        private const val THETA_LIMIT = 1e6
        private const val P_LIMIT = 1e12
    }

    /** One RLS step: observe [target] explained by [features]. */
    fun update(features: DoubleArray, target: Double) {
        require(features.size == n) { "expected $n features, got ${features.size}" }
        if (!target.isFinite()) return

        // k = P*phi / (lambda + phi^T*P*phi)
        val pPhi = DoubleArray(n) { i ->
            var s = 0.0
            for (j in 0 until n) s += p[i][j] * features[j]
            s
        }
        var denom = lambda
        for (j in 0 until n) denom += features[j] * pPhi[j]
        if (denom < 1e-9) return
        val k = DoubleArray(n) { pPhi[it] / denom }

        var prediction = 0.0
        for (j in 0 until n) prediction += features[j] * theta[j]
        val error = target - prediction
        for (j in 0 until n) theta[j] = (theta[j] + k[j] * error).coerceIn(-THETA_LIMIT, THETA_LIMIT)

        // P = (P - k*phi^T*P) / lambda, kept symmetric against drift.
        for (i in 0 until n) {
            for (j in i until n) {
                val value = ((p[i][j] - k[i] * pPhi[j]) / lambda).coerceIn(-P_LIMIT, P_LIMIT)
                p[i][j] = value
                p[j][i] = value
            }
        }
        samples++
    }

    fun predict(features: DoubleArray): Double {
        require(features.size == n)
        var s = 0.0
        for (j in 0 until n) s += features[j] * theta[j]
        return s
    }

    /** Restore persisted fit; covariance restarts wide (fresh uncertainty). */
    fun restore(theta: DoubleArray, samples: Int) {
        require(theta.size == n) { "theta size mismatch" }
        theta.copyInto(this.theta)
        this.samples = samples.coerceAtLeast(0)
        for (i in 0 until n) {
            for (j in 0 until n) {
                p[i][j] = if (i == j) 100.0 else 0.0
            }
        }
    }
}
