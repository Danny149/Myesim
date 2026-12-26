package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import im.angry.openeuicc.util.decodeHex
import im.angry.openeuicc.util.encodeHex
import net.typeblog.lpac_jni.ApduInterface
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * APDU transport for BeeSIM / BLEUICC Bluetooth eUICC cards.
 *
 * Protocol adapted from NekokoLPA 2 (MIT, Kosmoneko OÜ): vendor service ae30,
 * write ae01, notify ae02; payloads split into 18-byte chunks, each frame
 * prefixed with [totalChunks, chunkIndex] (1-based) in both directions.
 * Commands are paced (21 per burst, then 1.2s cooldown) because the reader
 * stops answering after a burst.
 */
@SuppressLint("MissingPermission")
class BeeSimApduInterface(
    private val context: Context,
    private val device: BluetoothDevice,
) : BleApduInterface {
    companion object {
        private const val TAG = "BeeSimApdu"
        private val SERVICE_UUID: UUID = UUID.fromString("0000ae30-0000-1000-8000-00805f9b34fb")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CHUNK = 18
        private const val REPLY_TIMEOUT_MS = 60_000L
    }

    @Volatile
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeNeedsResponse = false

    @Volatile
    private var connected = false
    private val connectLatch = CountDownLatch(1)
    private val discoverLatch = CountDownLatch(1)
    private val descriptorLatch = CountDownLatch(1)

    private val assembler = mutableListOf<Byte>()
    private val replies = ArrayDeque<ByteArray>()
    private val replyLock = Object()

    private var commandsSinceCooldown = 0
    private val channels = mutableSetOf<Int>()

    override val valid: Boolean
        get() = connected

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.d(TAG, "connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                connectLatch.countDown()
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                connectLatch.countDown()
                synchronized(replyLock) { replyLock.notifyAll() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            discoverLatch.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorLatch.countDown()
        }

        @Deprecated("deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            onNotification(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onNotification(value)
        }
    }

    private fun onNotification(frame: ByteArray) {
        if (frame.size < 2) return
        val total = frame[0].toInt() and 0xFF
        val index = frame[1].toInt() and 0xFF
        synchronized(replyLock) {
            if (index == 1) assembler.clear()
            for (i in 2 until frame.size) assembler.add(frame[i])
            if (index == total) {
                replies.addLast(assembler.toByteArray())
                assembler.clear()
                replyLock.notifyAll()
            }
        }
    }

    private fun List<Byte>.toByteArray(): ByteArray {
        val out = ByteArray(size)
        for (i in indices) out[i] = this[i]
        return out
    }

    override fun connect() {
        AppLog.i(TAG, "开始连接 ${device.name ?: device.address}")
        if (connected) return
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (!connectLatch.await(20, TimeUnit.SECONDS) || !connected) {
            throw IllegalStateException("蓝牙连接失败")
        }
        discoverLatch.await(20, TimeUnit.SECONDS)
        resolveCharacteristics()
        enableNotifications()
        Thread.sleep(40)
        // Raise TX power (best effort), then terminal capabilities.
        runCatching { transmitRaw(byteArrayOf(0xa0.toByte(), 0x3e, 0x04, 0x00, 0x00), 5_000) }
        transmitByChannel("80AA00000AA9088100820101830107".decodeHex(), 0)
    }

    private fun resolveCharacteristics() {
        val g = gatt ?: throw IllegalStateException("GATT 未连接")
        for (service in g.services) {
            var write: BluetoothGattCharacteristic? = null
            var notify: BluetoothGattCharacteristic? = null
            var needsResponse = false
            for (c in service.characteristics) {
                val uuid = c.uuid.toString().lowercase()
                val canWrite = c.properties and
                    (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                val canNotify = c.properties and
                    (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                        BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (uuid.contains("ae01") && canWrite) {
                    write = c
                    needsResponse = c.properties and
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
                } else if (uuid.contains("ae02") && canNotify) {
                    notify = c
                }
            }
            if (write == null) {
                write = service.characteristics.firstOrNull {
                    it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }
                if (write != null) {
                    needsResponse = write.properties and
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
                }
            }
            if (notify == null) {
                notify = service.characteristics.firstOrNull {
                    it != write && it.properties and
                        (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                            BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                }
            }
            if (write != null && notify != null) {
                writeChar = write
                notifyChar = notify
                writeNeedsResponse = needsResponse
                AppLog.d(TAG, "service=${service.uuid} write=${write.uuid} notify=${notify.uuid}")
                return
            }
        }
        throw IllegalStateException("未找到蓝牙 eSIM 的读写特征")
    }

    private fun enableNotifications() {
        val g = gatt!!
        val c = notifyChar!!
        g.setCharacteristicNotification(c, true)
        val descriptor = c.getDescriptor(CCCD) ?: return
        val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
        descriptorLatch.await(5, TimeUnit.SECONDS)
    }

    override fun disconnect() {
        // Intentional no-op so AID probing / euicc_fini does not drop the BLE GATT link.
    }

    override fun shutdown() {
        AppLog.i(TAG, "蓝牙连接已关闭")
        connected = false
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        connected = false
        channels.clear()
    }

    override fun logicalChannelOpen(aid: ByteArray): Int {
        val resp = try {
            transmitByChannel(byteArrayOf(0x00, 0x70, 0x00, 0x00, 0x01), 0)
        } catch (e: Exception) {
            AppLog.w(TAG, "open channel failed", e)
            return -1
        }
        if (!isSuccess(resp) || resp.isEmpty()) return -1
        val channelId = resp[0].toInt() and 0xFF
        channels.add(channelId)
        val select = byteArrayOf(
            channelId.toByte(), 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()
        ) + aid
        val selectResp = transmitByChannel(select, channelId.toByte())
        if (!isSuccess(selectResp)) {
            logicalChannelClose(channelId)
            return -1
        }
        return channelId
    }

    override fun logicalChannelClose(handle: Int) {
        if (!channels.contains(handle)) return
        runCatching {
            transmitByChannel(
                byteArrayOf(handle.toByte(), 0x70, 0x80.toByte(), handle.toByte()),
                handle.toByte()
            )
        }
        channels.remove(handle)
    }

    override fun transmit(handle: Int, tx: ByteArray): ByteArray {
        check(channels.contains(handle)) { "Invalid logical channel handle $handle" }
        return transmitByChannel(tx, handle.toByte())
    }

    private fun isSuccess(resp: ByteArray): Boolean =
        resp.size >= 2 && resp[resp.size - 2] == 0x90.toByte() && resp[resp.size - 1] == 0x00.toByte()

    private fun transmitByChannel(tx: ByteArray, channel: Byte): ByteArray {
        val realTx = tx.copyOf()
        realTx[0] = ((realTx[0].toInt() and 0xFC) or channel.toInt()).toByte()
        var resp = pacedTransmit(realTx)
        if (resp.size < 2) throw RuntimeException("APDU response smaller than 2")
        var sw1 = resp[resp.size - 2].toInt() and 0xFF
        var sw2 = resp[resp.size - 1].toInt() and 0xFF
        if (sw1 == 0x6C) {
            realTx[realTx.size - 1] = resp[resp.size - 1]
            resp = pacedTransmit(realTx)
        } else if (sw1 == 0x61) {
            do {
                val getResponse = byteArrayOf(realTx[0], 0xC0.toByte(), 0x00, 0x00, sw2.toByte())
                val tmp = pacedTransmit(getResponse)
                resp = resp.sliceArray(0 until resp.size - 2) + tmp
                sw1 = resp[resp.size - 2].toInt() and 0xFF
                sw2 = resp[resp.size - 1].toInt() and 0xFF
            } while (sw1 == 0x61)
        }
        return resp
    }

    private fun pacedTransmit(tx: ByteArray): ByteArray {
        if (commandsSinceCooldown >= 21) {
            Thread.sleep(1200)
            commandsSinceCooldown = 1
        } else {
            commandsSinceCooldown++
        }
        AppLog.d(TAG, "TX ${tx.encodeHex()}")
        val resp = transmitRaw(tx, REPLY_TIMEOUT_MS)
        AppLog.d(TAG, "RX ${resp.encodeHex()}")
        return resp
    }

    @Synchronized
    private fun transmitRaw(payload: ByteArray, timeoutMs: Long): ByteArray {
        val g = gatt ?: throw IllegalStateException("蓝牙未连接")
        val c = writeChar ?: throw IllegalStateException("蓝牙写特征未就绪")
        synchronized(replyLock) {
            replies.clear()
            assembler.clear()
        }
        val chunks = payload.toList().chunked(CHUNK).ifEmpty { listOf(emptyList()) }
        chunks.forEachIndexed { index, chunk ->
            val frame = ByteArray(chunk.size + 2)
            frame[0] = chunks.size.toByte()
            frame[1] = (index + 1).toByte()
            chunk.forEachIndexed { i, b -> frame[i + 2] = b }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val type = if (writeNeedsResponse) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                g.writeCharacteristic(c, frame, type)
            } else {
                @Suppress("DEPRECATION")
                c.value = frame
                c.writeType = if (writeNeedsResponse) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (chunks.size > 1 && index < chunks.size - 1) Thread.sleep(10)
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(replyLock) {
            while (replies.isEmpty()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0 || !connected) {
                    throw IllegalStateException("蓝牙 eSIM 未响应")
                }
                replyLock.wait(remaining)
            }
            return replies.removeFirst()
        }
    }
}
