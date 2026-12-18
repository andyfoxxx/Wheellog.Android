package com.cooper.wheellog.companion

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.cooper.wheellog.BuildConfig
import com.cooper.wheellog.WheelData
import com.cooper.wheellog.range.RangeEngineBridge
import com.cooper.wheellog.utils.Alarms
import com.cooper.wheellog.utils.SomeUtil
import com.huawei.wearengine.HiWear
import com.huawei.wearengine.device.Device
import com.huawei.wearengine.p2p.Message
import com.huawei.wearengine.p2p.P2pClient
import com.huawei.wearengine.p2p.Receiver
import com.huawei.wearengine.p2p.SendCallback
import com.wheellog.shared.TelemetryFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.roundToInt

/**
 * Huawei Watch (Lite Wearable, e.g. Watch D2) bridge over HUAWEI Wear Engine.
 * Mirror of [WearOs] for the Huawei transport: our app -> Huawei Health (AIDL)
 * -> Bluetooth -> watch. Both apps must be running; the phone side pings the
 * watch app and can raise it remotely.
 *
 * Transport notes:
 * - one telemetry frame per second on wheel ticks ([TelemetryFrame] v1, hex
 *   envelope) plus a 0.2 Hz keep-alive when ticks are idle, see
 *   docs/03-huawei-d2-watch-session.md, section 4;
 * - reverse channel (watch -> phone): [CMD_HORN], [CMD_LIGHT], [CMD_PAGE_NEXT],
 *   [CMD_PING] (answered with [CMD_PONG]).
 */
class HuaweiWear(private val context: Context) {

    /** App-level hooks for commands that need the UI. */
    interface Listener {
        fun onPageNext()
    }

    var listener: Listener? = null

    private val backgroundScope = CoroutineScope(Dispatchers.Default + Job())
    private val p2pClient: P2pClient = HiWear.getP2pClient(context)
    private val deviceClient = HiWear.getDeviceClient(context)

    @Volatile
    private var isConnected = false

    @Volatile
    private var device: Device? = null

    private var receiver: Receiver? = null
    private var lastFrameSentAt = 0L
    private var lastPingAt = 0L

    init {
        runCatching {
            requestDevicePermission()
            configurePeer()
            discoverDevice()
        }.onFailure { Timber.e(it, "[huawei] init failed") }
        backgroundScope.launch {
            delay(WAKE_TIMEOUT_MS)
            ensureActive()
            // The watch app did not answer the ping: try to raise it remotely.
            if (!isConnected) {
                wakeRemoteApp()
            }
        }
        // Keep-alive: 0.2 Hz frames when no telemetry ticks are flowing
        // (e.g. no wheel connected), so the watch link state stays fresh.
        backgroundScope.launch {
            while (true) {
                delay(KEEP_ALIVE_INTERVAL_MS)
                val now = System.currentTimeMillis()
                if (isConnected && now - lastFrameSentAt >= KEEP_ALIVE_INTERVAL_MS) {
                    lastFrameSentAt = now
                    sendText(buildFrame().encodeHex())
                }
            }
        }
    }

    /** Called on every wheel data tick; sends at most one frame per second. */
    fun sendUpdateData() {
        runCatching {
            if (!isConnected) {
                sendPingThrottled()
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastFrameSentAt < FRAME_INTERVAL_MS) return
            lastFrameSentAt = now
            sendText(buildFrame().encodeHex())
        }.onFailure { Timber.e(it, "[huawei] sendUpdateData failed") }
    }

    fun stop() {
        runCatching {
            receiver?.let { p2pClient.unregisterReceiver(it) }
            receiver = null
            backgroundScope.coroutineContext[Job]?.cancel()
        }.onFailure { Timber.e(it, "[huawei] stop failed") }
    }

    // region handshake ----------------------------------------------------

    private fun configurePeer() {
        // Peer package name + fingerprint of the WATCH app (from AGC).
        if (BuildConfig.HUAWEI_WATCH_PKG.isBlank() || BuildConfig.HUAWEI_WATCH_FINGERPRINT.isBlank()) {
            Timber.w("[huawei] watch package/fingerprint not configured (local.properties)")
            return
        }
        p2pClient.setPeerPkgName(BuildConfig.HUAWEI_WATCH_PKG)
        p2pClient.setPeerFingerPrint(BuildConfig.HUAWEI_WATCH_FINGERPRINT)
    }

    private fun discoverDevice() {
        deviceClient.bondedDevices
            .addOnSuccessListener { devices ->
                val first = devices?.firstOrNull()
                if (first == null) {
                    Timber.w("[huawei] no bonded Huawei wearables")
                    return@addOnSuccessListener
                }
                device = first
                Timber.i("[huawei] device: %s", first.name)
                registerReceiver(first)
                sendPing()
            }
            .addOnFailureListener { Timber.e(it, "[huawei] bondedDevices failed") }
    }

    private fun registerReceiver(dev: Device) {
        val r = Receiver { message ->
            runCatching { onMessage(message) }
                .onFailure { Timber.e(it, "[huawei] onMessage failed") }
        }
        receiver = r
        p2pClient.registerReceiver(dev, r)
            .addOnFailureListener { Timber.e(it, "[huawei] registerReceiver failed") }
    }

    private fun sendPing() {
        val dev = device ?: return
        lastPingAt = System.currentTimeMillis()
        p2pClient.ping(dev) { code ->
            // WearEngineErrorCode: 200 watch app missing, 201 installed but not
            // running, 202 running (ping also raises the app via Huawei Health).
            Timber.i("[huawei] ping result %d (%s)", code, pingCodeName(code))
        }.addOnFailureListener { Timber.w(it, "[huawei] ping failed") }
    }

    private fun sendPingThrottled() {
        if (System.currentTimeMillis() - lastPingAt > PING_INTERVAL_MS) {
            sendPing()
        }
    }

    /** Raise the watch app remotely (ping doubles as remote start on lite wearables). */
    private fun wakeRemoteApp() {
        runCatching {
            Timber.i("[huawei] waking remote app")
            sendPing()
        }.onFailure { Timber.e(it, "[huawei] wake failed") }
    }

    // endregion

    // region messages -----------------------------------------------------

    private fun onMessage(message: Message) {
        when (message.type) {
            Message.MESSAGE_TYPE_DATA -> {
                val text = String(message.data, Charsets.UTF_8).trim()
                Timber.i("[huawei] recv: %s", text)
                when (text) {
                    CMD_PING -> sendText(CMD_PONG)
                    CMD_PONG -> {
                        if (!isConnected) {
                            isConnected = true
                            Toast.makeText(
                                context,
                                "Huawei watch connected successfully!",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    CMD_HORN -> SomeUtil.playBeep()
                    CMD_LIGHT -> WheelData.getInstance().adapter?.switchFlashlight()
                    CMD_PAGE_NEXT -> listener?.onPageNext()
                    else -> Timber.w("[huawei] unknown command: %s", text)
                }
            }
            Message.MESSAGE_TYPE_FILE -> Timber.i("[huawei] file received: %s", message.file?.name)
            else -> {}
        }
    }

    private fun sendText(text: String) {
        val dev = device ?: return
        val msg = Message.Builder()
            .setPayload(text.toByteArray(Charsets.UTF_8))
            .build()
        val callback = object : SendCallback {
            override fun onSendResult(resultCode: Int) {
                if (resultCode != SEND_OK) {
                    Timber.w("[huawei] send failed, code %d", resultCode)
                    if (resultCode == SEND_FAIL) {
                        isConnected = false
                    }
                }
            }

            override fun onSendProgress(progress: Long) {}
        }
        p2pClient.send(dev, msg, callback)
            .addOnFailureListener { Timber.e(it, "[huawei] send failed") }
    }

    // endregion

    private fun buildFrame(): TelemetryFrame {
        val wd = WheelData.getInstance()
        return TelemetryFrame(
            speedKmh = wd.speedDouble,
            batteryEnginePercent = RangeEngineBridge.getEngineSocPercent(),
            batteryRawPercent = wd.batteryLevel,
            rangeKm = RangeEngineBridge.getRemainingDistanceKm(),
            rangeSafeKm = RangeEngineBridge.getRemainingDistanceSafeKm(),
            voltageV = wd.voltageDouble,
            currentA = wd.currentDouble,
            powerW = wd.powerDouble,
            pwmPercent = wd.calculatedPwm.roundToInt(),
            motorTempC = wd.temperature,
            airTempC = RangeEngineBridge.getAirTempC()?.roundToInt(),
            tripKm = wd.distanceDouble,
            whPerKm = RangeEngineBridge.getWhPerKm(),
            alarmBits = Alarms.alarm,
            timestampSec = System.currentTimeMillis() / 1000,
        )
    }

    private fun pingCodeName(code: Int): String = when (code) {
        200 -> "watch app not installed"
        201 -> "watch app installed, not running"
        202 -> "watch app running"
        203 -> "other error"
        204 -> "phone app not installed"
        205 -> "phone app installed"
        else -> "unknown"
    }

    private fun requestDevicePermission() {
        if (ContextCompat.checkSelfPermission(context, DEVICE_MANAGER_PERMISSION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val activity = context as? Activity ?: return
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(DEVICE_MANAGER_PERMISSION),
                DEVICE_PERMISSION_REQUEST_CODE,
            )
        }
    }

    companion object {
        const val CMD_PING = "ping"
        const val CMD_PONG = "pong"
        const val CMD_HORN = "horn"
        const val CMD_LIGHT = "light"
        const val CMD_PAGE_NEXT = "page next"

        private const val DEVICE_MANAGER_PERMISSION =
            "com.huawei.wearengine.permission.DEVICE_MANAGER"
        private const val DEVICE_PERMISSION_REQUEST_CODE = 4310
        private const val SEND_OK = 207
        private const val SEND_FAIL = 206
        private const val FRAME_INTERVAL_MS = 1000L
        private const val KEEP_ALIVE_INTERVAL_MS = 5000L
        private const val PING_INTERVAL_MS = 5000L
        private const val WAKE_TIMEOUT_MS = 1500L
    }
}
