package com.whinechat.network

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/**
 * Hardware-offloaded BLE Mesh Presence adapter with explicit runtime
 * permission checks, Bluetooth state detection, foreground scan callbacks,
 * and clean start/stop lifecycle.
 */
class BleMeshPresenceAdapter(private val context: Context) {
    private val serviceUuid: ParcelUuid =
        ParcelUuid(UUID.fromString("0000FD99-0000-1000-8000-00805F9B34FB"))

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var activeScanCallback: ScanCallback? = null
    private var activeAdvertiseCallback: AdvertiseCallback? = null
    private var pendingScanIntent: PendingIntent? = null

    val isCodedPhySupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (adapter?.isLeCodedPhySupported == true)

    val isExtendedAdvertisingSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (adapter?.isLeExtendedAdvertisingSupported == true)

    fun hasBlePermissions(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return perms.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean = runCatching {
        adapter?.isEnabled == true
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun startForegroundScan(
        onBeacon: (beaconHex: String, rssi: Int, device: BluetoothDevice?) -> Unit,
    ): Boolean {
        if (!hasBlePermissions() || !isBluetoothEnabled()) return false
        val scanner = adapter?.bluetoothLeScanner ?: return false
        stopForegroundScan()

        val filter = ScanFilter.Builder()
            .setServiceUuid(serviceUuid)
            .build()
        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setReportDelay(0L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isCodedPhySupported) {
            settingsBuilder.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val data = result.scanRecord?.getServiceData(serviceUuid) ?: return
                val hex = data.joinToString("") { "%02x".format(it) }
                BleMatchBus.emit(hex, result.rssi, result.device)
                onBeacon(hex, result.rssi, result.device)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }
        }
        return runCatching {
            activeScanCallback = callback
            scanner.startScan(listOf(filter), settingsBuilder.build(), callback)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun startBackgroundFilteredScan(reportDelayMs: Long = 15_000L): Boolean {
        if (!hasBlePermissions() || !isBluetoothEnabled()) return false
        val scanner = adapter?.bluetoothLeScanner ?: return false
        val filter = ScanFilter.Builder()
            .setServiceUuid(serviceUuid)
            .build()
        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setReportDelay(reportDelayMs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isCodedPhySupported) {
            settingsBuilder.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }
        val intent = Intent(context, BleScanReceiver::class.java).apply {
            action = ACTION_BLE_MATCH
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getBroadcast(context, 4102, intent, flags)
        return runCatching {
            pendingScanIntent = pending
            scanner.startScan(listOf(filter), settingsBuilder.build(), pending)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun advertiseRotatingBeacon(beaconBytes: ByteArray): Boolean {
        if (!hasBlePermissions() || !isBluetoothEnabled()) return false
        val adv = adapter?.bluetoothLeAdvertiser ?: return false
        stopAdvertising()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(serviceUuid)
            .addServiceData(serviceUuid, beaconBytes.take(16).toByteArray())
            .build()
        val cb = object : AdvertiseCallback() {}
        return runCatching {
            activeAdvertiseCallback = cb
            adv.startAdvertising(settings, data, cb)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun stopForegroundScan() {
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        val cb = activeAdvertiseCallback ?: return
        activeAdvertiseCallback = null
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(cb) }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        stopForegroundScan()
        stopAdvertising()
        pendingScanIntent?.let { pi ->
            runCatching { adapter?.bluetoothLeScanner?.stopScan(pi) }
        }
        pendingScanIntent = null
    }

    companion object {
        const val ACTION_BLE_MATCH = "com.whinechat.action.BLE_BEACON_MATCH"
    }
}

data class BleMatchEvent(
    val beaconHex: String,
    val rssi: Int,
    val device: BluetoothDevice?,
)

object BleMatchBus {
    private val _events = MutableSharedFlow<BleMatchEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<BleMatchEvent> = _events.asSharedFlow()

    fun emit(beaconHex: String, rssi: Int, device: BluetoothDevice?) {
        _events.tryEmit(BleMatchEvent(beaconHex, rssi, device))
    }
}

class BleScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BleMeshPresenceAdapter.ACTION_BLE_MATCH) return
        val results: List<ScanResult> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(
                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                ScanResult::class.java,
            ).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<ScanResult>(
                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
            ).orEmpty()
        }
        val svcUuid = ParcelUuid(BleGattMeshChannel.SERVICE_UUID)
        results.forEach { res ->
            val data = res.scanRecord?.getServiceData(svcUuid) ?: return@forEach
            val hex = data.joinToString("") { "%02x".format(it) }
            BleMatchBus.emit(hex, res.rssi, res.device)
        }
    }
}
