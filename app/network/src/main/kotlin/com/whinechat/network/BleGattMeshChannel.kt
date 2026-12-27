package com.whinechat.network

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Short-lived BLE GATT burst channel paired with [BleMeshPresenceAdapter].
 * Exposes a single WhineChat service (0000FD99) with HELLO_CHAR (read) and
 * BUNDLE_CHAR (write) so nearby phones exchange contact cards or encrypted
 * carry-forward envelopes without holding persistent GATT links open.
 */
class BleGattMeshChannel(
    private val context: Context,
    private val localHelloProvider: () -> ByteArray,
    private val onIncomingBundle: (bytes: ByteArray, fromAddress: String) -> Unit,
) {
    private val btManager: BluetoothManager?
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private var gattServer: BluetoothGattServer? = null
    private val lastBurstMs = ConcurrentHashMap<String, Long>()

    private fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    @SuppressLint("MissingPermission")
    fun startServer(): Boolean {
        if (!hasConnectPermission()) return false
        val mgr = btManager ?: return false
        stopServer()

        val callback = object : BluetoothGattServerCallback() {
            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (characteristic.uuid == HELLO_CHAR_UUID) {
                    val data = localHelloProvider()
                    val slice = if (offset < data.size) data.copyOfRange(offset, data.size) else ByteArray(0)
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                } else {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (characteristic.uuid == BUNDLE_CHAR_UUID && value != null && value.isNotEmpty()) {
                    onIncomingBundle(value, device.address.orEmpty())
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                } else if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
        }

        val server = runCatching { mgr.openGattServer(context, callback) }.getOrNull() ?: return false
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(
                BluetoothGattCharacteristic(
                    HELLO_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                ),
            )
            addCharacteristic(
                BluetoothGattCharacteristic(
                    BUNDLE_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE,
                ),
            )
        }
        return runCatching {
            gattServer = server
            server.addService(service)
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun exchangeBurst(
        device: BluetoothDevice,
        outgoingBundle: ByteArray,
        onComplete: (helloBytes: ByteArray?) -> Unit,
    ) {
        val list = if (outgoingBundle.isEmpty()) emptyList() else listOf(outgoingBundle)
        exchangeBurst(device, list) { hello, _ -> onComplete(hello) }
    }

    @SuppressLint("MissingPermission")
    fun exchangeBurst(
        device: BluetoothDevice,
        outgoingBundles: List<ByteArray>,
        onComplete: (helloBytes: ByteArray?, sentCount: Int) -> Unit,
    ) {
        if (!hasConnectPermission()) {
            onComplete(null, 0)
            return
        }
        val devKey = device.address.orEmpty()
        val now = System.currentTimeMillis()
        if (devKey.isNotBlank() && now - (lastBurstMs[devKey] ?: 0L) < 5_000L) {
            onComplete(null, 0)
            return
        }
        if (devKey.isNotBlank()) lastBurstMs[devKey] = now

        val queue = ArrayDeque(outgoingBundles.filter { it.isNotEmpty() }.take(8))
        var maxChunkBytes = 20
        var sentCount = 0
        var readHello: ByteArray? = null
        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    val requested = runCatching { gatt.requestMtu(512) }.getOrDefault(false)
                    if (!requested) {
                        runCatching { gatt.discoverServices() }.onFailure {
                            gatt.close()
                            onComplete(null, sentCount)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    gatt.close()
                    onComplete(readHello, sentCount)
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    maxChunkBytes = (mtu - 3).coerceIn(20, 512)
                }
                runCatching { gatt.discoverServices() }.onFailure { gatt.disconnect() }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    gatt.disconnect()
                    return
                }
                val svc = gatt.getService(SERVICE_UUID) ?: run {
                    gatt.disconnect()
                    return
                }
                val helloChar = svc.getCharacteristic(HELLO_CHAR_UUID)
                if (helloChar != null) {
                    runCatching { gatt.readCharacteristic(helloChar) }.onFailure { gatt.disconnect() }
                } else {
                    writeNextChunkOrFinish(gatt, queue, maxChunkBytes)
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == HELLO_CHAR_UUID) {
                    readHello = characteristic.value
                }
                writeNextChunkOrFinish(gatt, queue, maxChunkBytes)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == HELLO_CHAR_UUID) {
                    readHello = value
                }
                writeNextChunkOrFinish(gatt, queue, maxChunkBytes)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) sentCount += 1
                writeNextChunkOrFinish(gatt, queue, maxChunkBytes)
            }
        }
        runCatching {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.onFailure {
            onComplete(null, 0)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun writeNextChunkOrFinish(
        gatt: BluetoothGatt,
        queue: ArrayDeque<ByteArray>,
        maxChunkBytes: Int,
    ) {
        val next = queue.removeFirstOrNull() ?: run {
            gatt.disconnect()
            return
        }
        val bundleChar = gatt.getService(SERVICE_UUID)?.getCharacteristic(BUNDLE_CHAR_UUID)
        if (bundleChar == null) {
            gatt.disconnect()
            return
        }
        val payload = next.take(maxChunkBytes).toByteArray()
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    bundleChar,
                    payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                ) == 0
            } else {
                bundleChar.value = payload
                gatt.writeCharacteristic(bundleChar)
            }
        }.getOrDefault(false)
        if (!ok) gatt.disconnect()
    }

    @SuppressLint("MissingPermission")
    fun stopServer() {
        runCatching { gattServer?.close() }
        gattServer = null
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000FD99-0000-1000-8000-00805F9B34FB")
        val HELLO_CHAR_UUID: UUID = UUID.fromString("0000FD9A-0000-1000-8000-00805F9B34FB")
        val BUNDLE_CHAR_UUID: UUID = UUID.fromString("0000FD9B-0000-1000-8000-00805F9B34FB")
    }
}
