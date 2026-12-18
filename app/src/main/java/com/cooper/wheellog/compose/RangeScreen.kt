package com.cooper.wheellog.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cooper.wheellog.AppConfig
import com.cooper.wheellog.R
import com.cooper.wheellog.range.RangeEngineBridge
import com.cooper.wheellog.utils.MathsUtil
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import java.util.Locale

/**
 * "Range" page: adaptive remaining-range estimate with the confidence interval,
 * guaranteed range, learned consumption and the model state.
 */
@Composable
fun RangeScreen() {
    val data = WheelDataComposeBridge.data
    val appConfig: AppConfig = koinInject()
    val useMph = appConfig.useMph

    // WheelData is a singleton fed by BLE ticks; poll for live values.
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            tick++
        }
    }

    val rangeKm = remember(tick) { RangeEngineBridge.getRemainingDistanceKm() }
    val rangeMinKm = remember(tick) { RangeEngineBridge.getRemainingDistanceMinKm() }
    val rangeMaxKm = remember(tick) { RangeEngineBridge.getRemainingDistanceMaxKm() }
    val rangeSafeKm = remember(tick) { RangeEngineBridge.getRemainingDistanceSafeKm() }
    val whPerKm = remember(tick) { RangeEngineBridge.getWhPerKm() }
    val usableWh = remember(tick) { RangeEngineBridge.getUsableWh() }
    val socPercent = remember(tick) { RangeEngineBridge.getEngineSocPercent() }
    val source = remember(tick) { RangeEngineBridge.getConsumptionSourceName() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            stringResource(R.string.range_title),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )

        if (rangeKm == null) {
            Text(stringResource(R.string.range_no_data), fontSize = 16.sp)
        } else {
            Text(
                formatDistance(rangeKm, useMph),
                fontSize = 48.sp,
                fontWeight = FontWeight.Bold
            )
            Text(stringResource(R.string.range_estimate), fontSize = 14.sp)

            Spacer(Modifier.height(4.dp))
            ValueRow(
                stringResource(R.string.range_interval),
                String.format(
                    Locale.US, "%s – %s",
                    formatDistance(rangeMinKm ?: 0.0, useMph),
                    formatDistance(rangeMaxKm ?: 0.0, useMph)
                )
            )
            ValueRow(
                stringResource(R.string.range_safe),
                formatDistance(rangeSafeKm ?: 0.0, useMph)
            )
            ValueRow(
                stringResource(R.string.range_consumption),
                String.format(Locale.US, "%.1f Wh/km", whPerKm ?: 0.0)
            )
            ValueRow(
                stringResource(R.string.range_source),
                when (source) {
                    "LEARNED" -> stringResource(R.string.range_source_learned)
                    "PRIOR" -> stringResource(R.string.range_source_prior)
                    else -> stringResource(R.string.range_source_none)
                }
            )

            HorizontalDivider()
            ValueRow(
                stringResource(R.string.range_battery_model),
                String.format(Locale.US, "%d%% (%.0f Wh)", socPercent, usableWh ?: 0.0)
            )
            ValueRow(
                stringResource(R.string.range_energy_left),
                String.format(Locale.US, "%.0f Wh", usableWh ?: 0.0)
            )
        }

        HorizontalDivider()
        ValueRow(stringResource(R.string.battery), "${data.batteryLevel}%")
        ValueRow(
            stringResource(R.string.range_wheel_estimate),
            formatDistance(data.remainingDistance, useMph)
        )
        ValueRow(
            stringResource(R.string.battery_per_km),
            String.format(Locale.US, "%.2f %%", data.batteryPerKm)
        )
    }
}

@Composable
private fun ValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 16.sp)
        Text(value, fontSize = 18.sp)
    }
}

private fun formatDistance(km: Double, useMph: Boolean): String =
    if (useMph) String.format(Locale.US, "%.2f mi", MathsUtil.kmToMiles(km))
    else String.format(Locale.US, "%.1f km", km)
