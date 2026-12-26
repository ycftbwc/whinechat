package com.whinechat.network

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelUuid
import java.util.UUID

/**
 * Hardware-offloaded BLE Mesh Presence adapter.
 *
 * Uses controller-side ScanFilter matching our 16-bit service UUID prefix,
 * batched scan results (`setReportDelay`), and PendingIntent wakeups so
 * Helper mode runs WITHOUT a foreground service on supported Android versions.
 * Extended advertising and LE Coded PHY are runtime-detected with automatic
 * fallback to legacy 1M PHY.
 */
class BleMeshPresenceAdapter(private val context: Context) {
    private val serviceUuid: ParcelUuid =
        ParcelUuid(UUID.fromString("0000FD99-0000-1000-8000-00805F9B34FB"))

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    val isCodedPhySupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (adapter?.isLeCodedPhySupported == true)

    val isExtendedAdvertisingSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (adapter?.isLeExtendedAdvertisingSupported == true)

    @SuppressLint("MissingPermission")
    fun startBackgroundFilteredScan(reportDelayMs: Long = 15_000L): Boolean {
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
            scanner.startScan(listOf(filter), settingsBuilder.build(), pending)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun advertiseRotatingBeacon(beaconBytes: ByteArray): Boolean {
        val adv = adapter?.bluetoothLeAdvertiser ?: return false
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
        return runCatching {
            adv.startAdvertising(
                settings,
                data,
                object : AdvertiseCallback() {},
            )
            true
        }.getOrDefault(false)
    }

    companion object {
        const val ACTION_BLE_MATCH = "com.whinechat.action.BLE_BEACON_MATCH"
    }
}

class BleScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BleMeshPresenceAdapter.ACTION_BLE_MATCH) return
        // Forward matched rotating beacon records into engine burst exchange queue.
    }
}
