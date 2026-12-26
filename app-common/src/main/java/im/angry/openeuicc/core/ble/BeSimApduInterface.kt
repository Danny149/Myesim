package im.angry.openeuicc.core.ble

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
import im.angry.openeuicc.util.AppLog
import im.angry.openeuicc.core.ApduInterfaceAtrProvider
import im.angry.openeuicc.util.decodeHex
import im.angry.openeuicc.util.encodeHex
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * APDU transport for beSIM Bluetooth card readers (ESIMX.NET / besim.club).
 *
 * Protocol:
 * - Service UUID: 0000FF01-0000-1000-8000-00805F9B34FB
 * - Write Char:   0000FF02-0000-1000-8000-00805F9B34FB (WRITE_TYPE_NO_RESPONSE)
 * - Notify Char:  0000FF03-0000-1000-8000-00805F9B34FB (CCCD 00002902)
 * - Framing: [prefix, pkgTotal, pkgSn, msgId, dataLen, data..., crc8]
 *   TX prefix = 0xAA, RX prefix = 0xEE, CRC-8/SMBUS (poly 0x07, init 0x00).
 * - ATR request: msgId = 0x01, payload = [0x01] (unencrypted).
 * - APDU commands: msgId = 0x02..0xFF, TX payload byte-obfuscated with keys
 *   0xA5 and 0x3C; RX response payload is raw bytes.
 */
@SuppressLint("MissingPermission")
class BeSimApduInterface(
    private val context: Context,
    private val device: BluetoothDevice,
) : BleApduInterface, ApduInterfaceAtrProvider {

    companion object {
        private const val TAG = "BeSimApdu"

        val SERVICE_UUID: UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID: UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID: UUID = UUID.fromString("0000ff03-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val PREFIX_TX: Byte = 0xAA.toByte()
        private const val PREFIX_RX: Byte = 0xEE.toByte()
        private const val MSG_ID_ATR = 1
        private const val MSG_ID_APDU = 2
        private const val REQUEST_MTU = 128
        private const val MTU_OVERHEAD = 3
        private const val FRAME_OVERHEAD = 6

        private const val APDU_KEY_1 = 0xA5
        private const val APDU_KEY_2 = 0x3C

        fun isBeSimName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val lower = name.lowercase()
            return lower.contains("esimx.net") ||
                lower.contains("besim.club") ||
                lower.contains("besim")
        }

        internal fun crc8(data: ByteArray, offset: Int, length: Int): Byte {
            var crc = 0
            for (i in offset until offset + length) {
                crc = crc xor (data[i].toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 0x80) != 0) {
                        ((crc shl 1) xor 0x07) and 0xFF
                    } else {
                        (crc shl 1) and 0xFF
                    }
                }
            }
            return crc.toByte()
        }

        internal fun encryptTxApdu(input: ByteArray): ByteArray {
            val out = ByteArray(input.size)
            for (i in input.indices) {
                var v = input[i].toInt() and 0xFF
                v = v xor APDU_KEY_1
                v = ((v shl 3) or (v ushr 5)) and 0xFF
                v = (v + APDU_KEY_2) and 0xFF
                v = ((v ushr 2) or (v shl 6)) and 0xFF
                v = v xor APDU_KEY_1
                out[i] = v.toByte()
            }
            return out
        }
    }

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var connected = false

    @Volatile
    private var effectiveMtu = 20

    @Volatile
    override var atr: ByteArray? = null
        private set

    private val connectLatch = CountDownLatch(1)
    private val mtuLatch = CountDownLatch(1)
    private val servicesLatch = CountDownLatch(1)
    private val descriptorLatch = CountDownLatch(1)

    private val writeLock = Any()
    private val txRxLock = Any()
    private val msgIdCounter = AtomicInteger(1)
    private val openChannels = mutableSetOf<Int>()

    private val writeAckQueue = LinkedBlockingQueue<Int>()
    private val rxPackets = LinkedBlockingQueue<ByteArray>()
    private val rxBuf = java.io.ByteArrayOutputStream()
    @Volatile
    private var lastRxEndMs = 0L

    override val valid: Boolean
        get() = connected && gatt != null && writeChar != null && notifyChar != null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.d(TAG, "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected = true
                connectLatch.countDown()
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                connectLatch.countDown()
                mtuLatch.countDown()
                servicesLatch.countDown()
                descriptorLatch.countDown()
                writeAckQueue.offer(-1)
                rxPackets.offer(ByteArray(0))
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            AppLog.d(TAG, "onMtuChanged mtu=$mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > MTU_OVERHEAD) {
                // Official beSIM SDK caps packet MTU at REQUEST_MTU (128 -> 125B payload).
                // Exceeding 128B overflows the beSIM BLE firmware buffer on multi-byte APDUs.
                val capped = minOf(mtu, REQUEST_MTU)
                effectiveMtu = (capped - MTU_OVERHEAD).coerceAtLeast(20)
            }
            mtuLatch.countDown()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            AppLog.d(TAG, "onServicesDiscovered status=$status")
            servicesLatch.countDown()
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            AppLog.d(TAG, "onDescriptorWrite status=$status")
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
            offerNotify(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            offerNotify(value.copyOf())
        }
    }

    override fun connect() {
        AppLog.i(TAG, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        AppLog.i(TAG, "Connecting to beSIM reader: ${device.name ?: device.address}")
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, callback)
        }

        val t0 = System.currentTimeMillis()
        if (!connectLatch.await(15, TimeUnit.SECONDS) || !connected) {
            shutdown()
            throw IllegalStateException("连接蓝牙读卡器超时，请确认设备已开机且在附近")
        }
        AppLog.i(TAG, "beSIM GATT 已连接 +${System.currentTimeMillis() - t0}ms")
        if (!servicesLatch.await(10, TimeUnit.SECONDS)) {
            shutdown()
            throw IllegalStateException("发现蓝牙服务超时")
        }

        val service = gatt?.getService(SERVICE_UUID)
            ?: run {
                shutdown()
                throw IllegalStateException("未找到蓝牙读卡器服务")
            }
        writeChar = service.getCharacteristic(WRITE_UUID)
        notifyChar = service.getCharacteristic(NOTIFY_UUID)
        if (writeChar == null || notifyChar == null) {
            shutdown()
            throw IllegalStateException("未找到蓝牙读写特征")
        }

        enableNotifications()
        AppLog.i(TAG, "beSIM 通知已开启 +${System.currentTimeMillis() - t0}ms")

        // Match official SDK order: requestMtu(128) after CCCD enable.
        val mtuRequested = runCatching { gatt?.requestMtu(REQUEST_MTU) == true }.getOrDefault(false)
        if (mtuRequested) {
            mtuLatch.await(2, TimeUnit.SECONDS)
        }
        AppLog.i(TAG, "beSIM MTU 完成 +${System.currentTimeMillis() - t0}ms mtuPayload=$effectiveMtu")

        // Power on card & read ATR (msgId = 1, payload = [0x01], unencrypted)
        val atrResp = sendAndReceive(MSG_ID_ATR, byteArrayOf(0x01), encrypt = false, timeoutMs = 10_000)
        if (atrResp.size < 2 || (atrResp.size == 3 && atrResp[0] == 0x6F.toByte() && atrResp[1] == 0xFF.toByte())) {
            shutdown()
            throw IllegalStateException("未检测到 SIM/eSIM 卡或卡片上电失败 (${atrResp.encodeHex()})")
        }
        atr = atrResp
        AppLog.i(TAG, "beSIM ATR (${atrResp.size}B): ${atrResp.encodeHex()}")

        // Match official SDK prepare sequence (non-fatal if card ignores; 3s timeout so late replies never desync).
        for (cmdHex in listOf("00A40004023F00", "80AA000005A903830107", "80AA000007A9058100830107")) {
            val r = runCatching { transmitEncrypted(cmdHex.decodeHex(), 3_000) }
            AppLog.d(TAG, "beSIM prepare $cmdHex -> ${r.getOrNull()?.encodeHex() ?: r.exceptionOrNull()?.message}")
        }
        AppLog.i(TAG, "beSIM 连接流程完成")
    }

    private fun enableNotifications() {
        val g = gatt ?: return
        val c = notifyChar ?: return
        g.setCharacteristicNotification(c, true)
        val descriptor = c.getDescriptor(CCCD_UUID) ?: return
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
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


    /** Reassemble protocol frames that may be split across BLE notifications. */
    private fun offerNotify(data: ByteArray) {
        synchronized(rxBuf) {
            rxBuf.write(data)
            val buf = rxBuf.toByteArray()
            var off = 0
            while (off < buf.size) {
                // Skip bytes that cannot start a frame.
                val prefix = buf[off]
                if (prefix != PREFIX_RX && prefix != PREFIX_TX) {
                    off++
                    continue
                }
                if (buf.size - off < 5) break
                val dataLen = buf[off + 4].toInt() and 0xFF
                val frameLen = 5 + dataLen + 1
                if (buf.size - off < frameLen) break
                rxPackets.offer(buf.copyOfRange(off, off + frameLen))
                off += frameLen
            }
            rxBuf.reset()
            if (off < buf.size) rxBuf.write(buf, off, buf.size - off)
        }
    }

    override fun disconnect() {
        // Intentional no-op: lpac calls disconnect() during AID probing / euicc_fini.
        // Keeping GATT alive avoids dropping the beSIM reader mid-probe.
        AppLog.d(TAG, "beSIM disconnect ignored, GATT kept")
    }

    override fun shutdown() {
        AppLog.i(TAG, "蓝牙连接已关闭")
        // Do not wait for txRxLock or send channel-close APDUs: an in-flight
        // card read can hold that lock for many seconds, which made the
        // disconnect button look dead. Drop the GATT link immediately.
        connected = false
        rxPackets.offer(ByteArray(0))
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        openChannels.clear()
    }

    private fun applyChannelCla(baseCla: Int, channel: Int): Byte = when {
        channel == 0 -> (baseCla and 0xFC).toByte()
        channel in 1..3 -> ((baseCla and 0xFC) or channel).toByte()
        channel in 4..19 -> ((baseCla and 0xB0) or 0x40 or (channel - 4)).toByte()
        else -> throw IllegalArgumentException("Unsupported logical channel $channel")
    }

    override fun logicalChannelOpen(aid: ByteArray): Int = synchronized(txRxLock) {
        AppLog.i(TAG, "beSIM 打开逻辑通道 valid=$valid open=$openChannels aid=${aid.encodeHex()}")
        if (!valid) {
            AppLog.w(TAG, "beSIM 打开逻辑通道失败：连接已失效")
            return -1
        }

        // Allocate the next free logical channel via MANAGE CHANNEL OPEN.
        // Never blindly close channel 1, because an already-open valid ISD-R channel
        // may be using it while probing additional AIDs or vendor applets (e.g. ESTKme).
        var openResp = runCatching {
            transmitEncrypted(byteArrayOf(0x00, 0x70, 0x00, 0x00, 0x01), 5_000)
        }.getOrNull()

        // If MANAGE CHANNEL OPEN failed and we have no tracked open channels,
        // clean up stale channels left over from an earlier session and retry once.
        if ((openResp == null || openResp.size < 3 || !isSuccess(openResp)) && openChannels.isEmpty()) {
            for (staleCh in 1..3) {
                runCatching {
                    transmitEncrypted(byteArrayOf(0x00, 0x70, 0x80.toByte(), staleCh.toByte(), 0x00), 2_000)
                }
            }
            openResp = runCatching {
                transmitEncrypted(byteArrayOf(0x00, 0x70, 0x00, 0x00, 0x01), 5_000)
            }.getOrNull()
        }

        AppLog.i(TAG, "beSIM 打开通道 ${openResp?.encodeHex()}")
        if (openResp == null || openResp.size < 3 || !isSuccess(openResp)) {
            AppLog.w(TAG, "beSIM MANAGE CHANNEL OPEN 失败: ${openResp?.encodeHex()}")
            return -1
        }

        val ch = openResp[0].toInt() and 0xFF
        if (ch !in 1..19) {
            AppLog.w(TAG, "beSIM 非法逻辑通道号 ch=$ch")
            return -1
        }

        fun selectOn(channelId: Int, p2: Int): ByteArray? {
            val select = byteArrayOf(
                applyChannelCla(0x00, channelId), 0xA4.toByte(), 0x04, p2.toByte(), aid.size.toByte()
            ) + aid
            return try {
                transmitWithSwHandling(select, channelId)
            } catch (e: Exception) {
                AppLog.w(TAG, "beSIM SELECT AID failed ch=$channelId p2=$p2: ${e.message}", e)
                null
            }
        }

        val selectResp = selectOn(ch, 0x04)
        if (selectResp != null && isSuccess(selectResp)) {
            openChannels.add(ch)
            AppLog.i(TAG, "beSIM logical channel $ch selected resp=${selectResp.encodeHex()}")
            return ch
        }
        AppLog.d(TAG, "beSIM SELECT ch=$ch p2=04 non-9000: ${selectResp?.encodeHex()}")

        val select00 = selectOn(ch, 0x00)
        if (select00 != null && isSuccess(select00)) {
            openChannels.add(ch)
            AppLog.i(TAG, "beSIM logical channel $ch selected p2=00 resp=${select00.encodeHex()}")
            return ch
        }
        AppLog.d(TAG, "beSIM SELECT ch=$ch p2=00 non-9000: ${select00?.encodeHex()}")

        // Close ONLY the channel we just opened; never touch other active channels.
        runCatching {
            transmitEncrypted(byteArrayOf(0x00, 0x70, 0x80.toByte(), ch.toByte(), 0x00), 3_000)
        }
        AppLog.w(TAG, "beSIM 打开逻辑通道失败 ch=$ch aid=${aid.encodeHex()}")
        return -1
    }

    override fun logicalChannelClose(handle: Int) {
        synchronized(txRxLock) {
            if (!openChannels.contains(handle)) return
            if (handle > 0) {
                runCatching {
                    transmitEncrypted(
                        byteArrayOf(0x00, 0x70, 0x80.toByte(), handle.toByte(), 0x00),
                        3_000,
                    )
                }
            }
            openChannels.remove(handle)
            AppLog.i(TAG, "beSIM 关闭逻辑通道 $handle")
        }
    }

    override fun transmit(handle: Int, tx: ByteArray): ByteArray = synchronized(txRxLock) {
        check(openChannels.contains(handle)) { "Invalid logical channel handle $handle" }
        val realTx = tx.copyOf()
        realTx[0] = applyChannelCla(realTx[0].toInt() and 0xFF, handle)
        return try {
            val resp = transmitWithSwHandling(realTx, handle)
            val sw = if (resp.size >= 2) "%02X%02X".format(resp[resp.size - 2], resp[resp.size - 1]) else "?"
            AppLog.d(TAG, "beSIM APDU ch=$handle tx=${realTx.size}B rx=${resp.size}B sw=$sw")
            resp
        } catch (e: Exception) {
            AppLog.e(TAG, "beSIM APDU 失败 ch=$handle: ${e.message}", e)
            throw e
        }
    }

    private fun transmitWithSwHandling(tx: ByteArray, channel: Int): ByteArray {
        var resp = transmitEncrypted(tx, 15_000)

        // 6C xx: resend with Le = xx (append Le for Case 1 / Case 3, replace Le for Case 2 / Case 4)
        if (resp.size >= 2 && resp[resp.size - 2] == 0x6C.toByte()) {
            val le = resp[resp.size - 1]
            val isCase3NoLe = tx.size > 5 && tx.size == 5 + (tx[4].toInt() and 0xFF)
            val retry = if (tx.size == 4 || isCase3NoLe) {
                tx + byteArrayOf(le)
            } else {
                tx.copyOf().also { it[it.size - 1] = le }
            }
            resp = transmitEncrypted(retry, 15_000)
        }

        // 61 xx: GET RESPONSE loop
        if (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte()) {
            val acc = ByteArrayOutputStream()
            acc.write(resp, 0, resp.size - 2)
            var sw1 = resp[resp.size - 2]
            var sw2 = resp[resp.size - 1]
            val cla = applyChannelCla(0x00, channel)
            var guard = 0
            while (sw1 == 0x61.toByte() && guard++ < 64) {
                val more = transmitEncrypted(
                    byteArrayOf(cla, 0xC0.toByte(), 0x00, 0x00, sw2),
                    15_000,
                )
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

    private fun nextMsgId(): Int {
        while (true) {
            val cur = msgIdCounter.get()
            var next = (cur + 1) and 0xFF
            if (next < 2) next = 2
            if (msgIdCounter.compareAndSet(cur, next)) return next
        }
    }

    private fun transmitEncrypted(apdu: ByteArray, timeoutMs: Long): ByteArray {
        // Byte 3 of the beSIM frame is the command type (0x01 = ATR, 0x02 = APDU),
        // not an incrementing sequence number; the reader always replies with 0x02 for APDUs.
        val firstTimeout = minOf(timeoutMs, 6_000L)
        return try {
            sendAndReceive(MSG_ID_APDU, apdu, encrypt = true, timeoutMs = firstTimeout)
        } catch (e: IllegalStateException) {
            if (!connected || e.message?.contains("超时") != true || timeoutMs <= 4_000L) throw e
            val prefix = apdu.take(12).toByteArray().encodeHex()
            AppLog.w(TAG, "beSIM APDU 超时重试 len=${apdu.size} tx=$prefix")
            Thread.sleep(60)
            sendAndReceive(MSG_ID_APDU, apdu, encrypt = true, timeoutMs = minOf(timeoutMs, 8_000L))
        }
    }

    private fun sendAndReceive(
        msgId: Int,
        payload: ByteArray,
        encrypt: Boolean,
        timeoutMs: Long,
    ): ByteArray {
        // Give the low-power beSIM MCU a brief breather after the previous RX notify
        // so it finishes its TX state machine before receiving the next command.
        val sinceLastRx = System.currentTimeMillis() - lastRxEndMs
        if (sinceLastRx in 0..24) {
            Thread.sleep(25 - sinceLastRx)
        }
        val wirePayload = if (encrypt) encryptTxApdu(payload) else payload
        val maxChunkData = (effectiveMtu - FRAME_OVERHEAD).coerceAtLeast(14)
        val totalChunks = ((wirePayload.size + maxChunkData - 1) / maxChunkData).coerceAtLeast(1)

        rxPackets.clear()
        writeAckQueue.clear()
        synchronized(rxBuf) { rxBuf.reset() }

        for (sn in 0 until totalChunks) {
            val start = sn * maxChunkData
            val len = minOf(maxChunkData, wirePayload.size - start)
            val frame = ByteArray(FRAME_OVERHEAD + len)
            frame[0] = PREFIX_TX
            frame[1] = totalChunks.toByte()
            frame[2] = sn.toByte()
            frame[3] = msgId.toByte()
            frame[4] = len.toByte()
            System.arraycopy(wirePayload, start, frame, 5, len)
            frame[5 + len] = crc8(frame, 0, 5 + len)
            writeChunk(frame)
        }

        // Reassemble RX frames matching PREFIX_RX and msgId
        val deadline = System.currentTimeMillis() + timeoutMs
        var expectedTotal = -1
        val received = mutableMapOf<Int, ByteArray>()

        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw IllegalStateException("蓝牙读卡器响应超时 (msgId=$msgId)")
            }
            val pkt = rxPackets.poll(remaining, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙读卡器响应超时 (msgId=$msgId)")
            if (pkt.isEmpty()) {
                throw IllegalStateException("蓝牙连接已断开")
            }
            if (pkt.size < FRAME_OVERHEAD) continue
            if (pkt[0] != PREFIX_RX) continue
            val pktTotal = pkt[1].toInt() and 0xFF
            val pktSn = pkt[2].toInt() and 0xFF
            val pktMsgId = pkt[3].toInt() and 0xFF
            val dataLen = pkt[4].toInt() and 0xFF
            if (pktMsgId != msgId) {
                AppLog.w(TAG, "beSIM RX ignored msgId=$pktMsgId expected=$msgId len=${pkt.size}")
                continue
            }
            if (pkt.size < 5 + dataLen + 1) continue
            val expectedCrc = crc8(pkt, 0, 5 + dataLen)
            if (pkt[5 + dataLen] != expectedCrc) {
                AppLog.w(TAG, "beSIM RX CRC mismatch sn=$pktSn")
                continue
            }
            expectedTotal = pktTotal
            received[pktSn] = pkt.copyOfRange(5, 5 + dataLen)
            if (expectedTotal > 0 && received.size >= expectedTotal) {
                val out = ByteArrayOutputStream()
                for (i in 0 until expectedTotal) {
                    val part = received[i] ?: continue
                    out.write(part)
                }
                lastRxEndMs = System.currentTimeMillis()
                return out.toByteArray()
            }
        }
    }

    private fun writeChunk(frame: ByteArray) = synchronized(writeLock) {
        val g = gatt ?: throw IllegalStateException("蓝牙未连接")
        val c = writeChar ?: throw IllegalStateException("蓝牙写特征不可用")
        writeAckQueue.clear()
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(
                c,
                frame,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            c.value = frame
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
        if (!ok) {
            throw IllegalStateException("蓝牙写入失败")
        }
        val status = writeAckQueue.poll(3, TimeUnit.SECONDS)
        if (status != null && status != BluetoothGatt.GATT_SUCCESS) {
            throw IllegalStateException("蓝牙写入失败 (status=$status)")
        }
    }

    private fun isSuccess(resp: ByteArray): Boolean =
        resp.size >= 2 && resp[resp.size - 2] == 0x90.toByte() && resp[resp.size - 1] == 0x00.toByte()
}
