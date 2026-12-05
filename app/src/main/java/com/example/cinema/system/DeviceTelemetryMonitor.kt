package com.example.cinema.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import com.example.cinema.model.ThermalState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class DeviceTelemetry(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val storageFreeGb: Float,
    val thermalState: ThermalState
)

/**
 * Monitors Android PowerManager thermal throttling status (API 29+), battery level,
 * and remaining storage capacity for the cinema HUD top telemetry bar.
 */
class DeviceTelemetryMonitor(
    private val context: Context,
    private val onTelemetry: (DeviceTelemetry) -> Unit
) {

    private var pollJob: Job? = null
    private var thermalListener: Any? = null

    @Volatile
    private var latestThermalState: ThermalState = ThermalState.NOMINAL

    fun start(scope: CoroutineScope) {
        registerThermalListener()
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                emitSnapshot()
                delay(3000L)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        unregisterThermalListener()
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            latestThermalState = mapThermal(pm.currentThermalStatus)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                latestThermalState = mapThermal(status)
                emitSnapshot()
            }
            pm.addThermalStatusListener(listener)
            thermalListener = listener
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                try {
                    pm.removeThermalStatusListener(listener)
                } catch (_: Exception) {
                }
            }
            thermalListener = null
        }
    }

    private fun emitSnapshot() {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = ((level * 100f) / scale.coerceAtLeast(1)).toInt().coerceIn(0, 100)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val freeGb = try {
            val path = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val stat = StatFs(path.absolutePath)
            stat.availableBytes.toFloat() / (1024f * 1024f * 1024f)
        } catch (_: Exception) {
            0f
        }

        onTelemetry(
            DeviceTelemetry(
                batteryPercent = pct,
                isCharging = charging,
                storageFreeGb = freeGb,
                thermalState = latestThermalState
            )
        )
    }

    private fun mapThermal(status: Int): ThermalState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalState.NOMINAL
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalState.NOMINAL
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.CRITICAL
            else -> ThermalState.NOMINAL
        }
    }
}
