package local.health.storage

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build

data class Inventory(val device: String, val ble: Boolean, val advertiser: Boolean?, val sensors: List<String>) {
    override fun toString() = "Inventory(redacted)"
}

fun inventory(context: Context): Inventory {
    val sensors = context.getSystemService(SensorManager::class.java).getSensorList(Sensor.TYPE_ALL)
    val ble = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val adv = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isMultipleAdvertisementSupported
    }.getOrNull()
    return Inventory(
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}",
        ble, adv, sensors.map {
            val hz = if (it.minDelay > 0) "≤ ${1_000_000 / it.minDelay} Hz" else "—"
            "${it.name}\n$hz · ${it.power} mA · FIFO ${it.fifoMaxEventCount}" +
                if (it.isWakeUpSensor) " · wake-up" else ""
        }
    )
}
