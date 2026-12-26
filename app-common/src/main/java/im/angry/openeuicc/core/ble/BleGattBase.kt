package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog
import im.angry.openeuicc.util.encodeHex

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
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Exception thrown when a Bluetooth device rejects the provided password. */
class BleAuthPasswordException(message: String) : IllegalStateException(message)

/**
 * Shared Android BLE GATT transport base for Bluetooth eSIM / card-reader
 * APDU interfaces. Handles connection, MTU negotiation, service discovery,
 * notification subscription, chunked writes, and ISO 7816 logical channel /
 * 6Cxx / 61xx GET RESPONSE handling.
 */
@SuppressLint("MissingPermission")
abstract class BleGattBase(
    protected val context: Context,
    protected val device: BluetoothDevice,
    protected val logTag: String,
    private val preferredMtu: Int = 247,
) : BleApduInterface {

    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun uuid16(shortHex: String): UUID =
            UUID.fromString("0000${shortHex.lowercase().padStart(4, '0')}-0000-1000-8000-00805f9b34fb")

        fun isSuccessSw(resp: ByteArray): Boolean =
            resp.size >= 2 && resp[resp.size - 2] == 0x90.toByte() && resp[resp.size - 1] == 0x00.toByte()
    }

    protected var gatt: BluetoothGatt? = null
    protected var writeChar: BluetoothGattCharacteristic? = null
    protected var notifyChar: BluetoothGattCharacteristic? = null

    @Volatile
    protected var connected = false

    @Volatile
    protected var negotiatedMtu = 23

    private val connectLatch = CountDownLatch(1)
    private val mtuLatch = CountDownLatch(1)
    private val servicesLatch = CountDownLatch(1)
    private val descriptorLatch = CountDownLatch(1)

    protected val txRxLock = Any()
    private val writeLock = Any()
    protected val openChannels = mutableSetOf<Int>()
    private val writeAckQueue = LinkedBlockingQueue<Int>()
    protected val rxQueue = LinkedBlockingQueue<ByteArray>()

    override val valid: Boolean
        get() = connected && gatt != null && writeChar != null && notifyChar != null

    protected open fun onNotifyBytes(data: ByteArray) {
        rxQueue.offer(data)
    }

    protected open fun onDisconnected() {}

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.d(logTag, "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected = true
                connectLatch.countDown()
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                if (!g.requestMtu(preferredMtu)) {
                    mtuLatch.countDown()
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                connectLatch.countDown()
                mtuLatch.countDown()
                servicesLatch.countDown()
                descriptorLatch.countDown()
                writeAckQueue.offer(-1)
                rxQueue.offer(ByteArray(0))
                onDisconnected()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            AppLog.d(logTag, "onMtuChanged mtu=$mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                negotiatedMtu = mtu
            }
            mtuLatch.countDown()
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            AppLog.d(logTag, "onServicesDiscovered status=$status")
            servicesLatch.countDown()
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            descriptorLatch.countDown()
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            writeAckQueue.offer(status)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value?.copyOf() ?: return
            onNotifyBytes(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onNotifyBytes(value.copyOf())
        }
    }

    protected fun connectGattAndDiscover(
        serviceUuid: UUID,
        writeUuid: UUID,
        notifyUuid: UUID,
    ) {
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, gattCallback)
        }

        if (!connectLatch.await(15, TimeUnit.SECONDS) || !connected) {
            shutdown()
            throw IllegalStateException("蓝牙连接超时，请确认设备已开机且在附近")
        }
        mtuLatch.await(1, TimeUnit.SECONDS)
        if (!servicesLatch.await(10, TimeUnit.SECONDS)) {
            shutdown()
            throw IllegalStateException("发现蓝牙服务超时")
        }

        val service = gatt?.getService(serviceUuid) ?: run {
            shutdown()
            throw IllegalStateException("未找到所需的蓝牙通信服务")
        }
        writeChar = service.getCharacteristic(writeUuid)
        notifyChar = service.getCharacteristic(notifyUuid)
        if (writeChar == null || notifyChar == null) {
            shutdown()
            throw IllegalStateException("未找到所需的蓝牙读写特征")
        }
        enableNotifications()
    }

    private fun enableNotifications() {
        val g = gatt ?: return
        val c = notifyChar ?: return
        g.setCharacteristicNotification(c, true)
        val descriptor = c.getDescriptor(CCCD_UUID) ?: return
        val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 &&
            c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
        ) {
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
        descriptorLatch.await(1500, TimeUnit.MILLISECONDS)
    }

    protected fun maxWritePayload(cap: Int = 244): Int =
        (negotiatedMtu - 3).coerceIn(20, cap)

    protected fun writeChunks(
        data: ByteArray,
        maxChunk: Int = maxWritePayload(),
        preferNoResponse: Boolean = false,
    ) = synchronized(writeLock) {
        val g = gatt ?: throw IllegalStateException("蓝牙未连接")
        val c = writeChar ?: throw IllegalStateException("蓝牙写特征不可用")
        val props = c.properties
        val useNoResp = if (preferNoResponse) {
            (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        } else {
            (props and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
                (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        }
        val writeType = if (useNoResp) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val step = maxChunk.coerceAtLeast(20)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + step, data.size)
            val chunk = data.copyOfRange(offset, end)
            writeAckQueue.clear()
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, chunk, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = writeType
                @Suppress("DEPRECATION")
                c.value = chunk
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (!ok) throw IllegalStateException("蓝牙写入失败")
            val status = writeAckQueue.poll(3, TimeUnit.SECONDS)
            if (status != null && status != BluetoothGatt.GATT_SUCCESS) {
                throw IllegalStateException("蓝牙写入返回错误 ($status)")
            }
            offset = end
        }
    }

    protected fun writeSinglePacket(packet: ByteArray, preferNoResponse: Boolean = false) {
        writeChunks(packet, maxChunk = packet.size.coerceAtLeast(20), preferNoResponse = preferNoResponse)
    }

    /** Subclasses implement raw ISO 7816 APDU send/receive over their BLE protocol. */
    protected abstract fun sendRawApdu(apdu: ByteArray): ByteArray

    protected fun transmitWithSwHandling(tx: ByteArray, channel: Int): ByteArray {
        var resp = sendRawApdu(tx)
        if (resp.size >= 2 && resp[resp.size - 2] == 0x6C.toByte()) {
            val retry = if (tx.size == 4) {
                tx + byteArrayOf(resp[resp.size - 1])
            } else {
                tx.copyOf().also { it[it.size - 1] = resp[resp.size - 1] }
            }
            resp = sendRawApdu(retry)
        }
        if (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte()) {
            val acc = ByteArrayOutputStream()
            acc.write(resp, 0, resp.size - 2)
            var sw1 = resp[resp.size - 2]
            var sw2 = resp[resp.size - 1]
            val cla = if ((tx[0].toInt() and 0x03) == 0) 0x00.toByte() else (channel and 0x03).toByte()
            var guard = 0
            while (sw1 == 0x61.toByte() && guard++ < 64) {
                val more = sendRawApdu(byteArrayOf(cla, 0xC0.toByte(), 0x00, 0x00, sw2))
                if (more.size < 2) {
                    acc.write(more)
                    return acc.toByteArray()
                }
                acc.write(more, 0, more.size - 2)
                sw1 = more[more.size - 2]
                sw2 = more[more.size - 1]
            }
            acc.write(sw1.toInt() and 0xFF)
            acc.write(sw2.toInt() and 0xFF)
            return acc.toByteArray()
        }
        return resp
    }

    override fun logicalChannelOpen(aid: ByteArray): Int = synchronized(txRxLock) {
        if (!valid) return -1
        val openResp = try {
            sendRawApdu(byteArrayOf(0x00, 0x70, 0x00, 0x00, 0x01))
        } catch (e: Exception) {
            AppLog.w(logTag, "open channel failed: ${e.message}")
            return -1
        }
        if (!isSuccessSw(openResp) || openResp.size < 3) {
            AppLog.w(logTag, "打开逻辑通道失败 resp=${openResp.encodeHex()}")
            return -1
        }
        val channelId = openResp[0].toInt() and 0xFF
        AppLog.i(logTag, "打开逻辑通道 $channelId")
        openChannels.add(channelId)
        val select = byteArrayOf(
            channelId.toByte(), 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()
        ) + aid
        val selectResp = try {
            transmitWithSwHandling(select, channelId)
        } catch (e: Exception) {
            logicalChannelClose(channelId)
            return -1
        }
        if (!isSuccessSw(selectResp)) {
            AppLog.w(logTag, "选择 AID 失败 ch=$channelId sw=${selectResp.encodeHex()}")
            logicalChannelClose(channelId)
            return -1
        }
        AppLog.i(logTag, "选择 AID 成功 ch=$channelId")
        return channelId
    }

    override fun logicalChannelClose(handle: Int) {
        synchronized(txRxLock) {
            if (!openChannels.contains(handle)) return
            runCatching {
                sendRawApdu(byteArrayOf(0x00, 0x70, 0x80.toByte(), handle.toByte(), 0x00))
            }
            openChannels.remove(handle)
            AppLog.i(logTag, "关闭逻辑通道 $handle")
        }
    }

    override fun transmit(handle: Int, tx: ByteArray): ByteArray = synchronized(txRxLock) {
        check(openChannels.contains(handle)) { "Invalid logical channel handle $handle" }
        val realTx = tx.copyOf()
        realTx[0] = ((realTx[0].toInt() and 0xFC) or (handle and 0x03)).toByte()
        return try {
            val resp = transmitWithSwHandling(realTx, handle)
            val sw = if (resp.size >= 2) "%02X%02X".format(resp[resp.size - 2], resp[resp.size - 1]) else "?"
            AppLog.d(logTag, "APDU ch=$handle tx=${realTx.size}B rx=${resp.size}B sw=$sw")
            resp
        } catch (e: Exception) {
            AppLog.e(logTag, "APDU 失败 ch=$handle: ${e.message}", e)
            throw e
        }
    }

    override fun disconnect() {
        // Intentional no-op so lpac AID probing does not tear down the BLE GATT link.
    }

    override fun shutdown() {
        // Drop the link immediately. Waiting on txRxLock or channel-close APDUs
        // can stall behind an in-flight card read and make disconnect look dead.
        AppLog.i(logTag, "蓝牙连接已关闭")
        connected = false
        openChannels.clear()
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
    }
}
