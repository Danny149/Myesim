package im.angry.openeuicc.core.ble

import android.bluetooth.BluetoothDevice
import android.content.Context
import im.angry.openeuicc.core.ApduInterfaceAtrProvider
import im.angry.openeuicc.util.AppLog
import im.angry.openeuicc.util.encodeHex
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * APDU transport for ESTKme RED Bluetooth card readers (1st gen framed &
 * 2nd gen CCID-over-GATT). Service 0x4553, Write 0x6d65, Notify 0x544b.
 */
class EstkRedApduInterface(
    context: Context,
    device: BluetoothDevice,
    private val isGen2Ccid: Boolean,
) : BleGattBase(context, device, "EstkRedApdu"), ApduInterfaceAtrProvider {

    companion object {
        private const val TAG = "EstkRedApdu"
        val SERVICE_UUID: UUID = uuid16("4553")
        val RX_UUID: UUID = uuid16("544b")
        val TX_UUID: UUID = uuid16("6d65")

        private const val CCID_HEADER_LEN = 10
        private const val PC_TO_RDR_ICC_POWER_ON = 0x62
        private const val PC_TO_RDR_XFR_BLOCK = 0x6F
    }

    @Volatile
    override var atr: ByteArray? = null
        private set

    override fun connect() {
        AppLog.i(TAG, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        connectGattAndDiscover(SERVICE_UUID, TX_UUID, RX_UUID)
        if (isGen2Ccid) {
            // Gen 2 CCID negotiation (non-fatal)
            runCatching {
                val resp = exchangeCcid(PC_TO_RDR_XFR_BLOCK, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x02, 0x00, 0x00))
                if (resp.size >= 2 && resp[0] == 0x61.toByte()) {
                    exchangeCcid(PC_TO_RDR_XFR_BLOCK, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x01, resp[1]))
                }
            }
            atr = exchangeCcid(PC_TO_RDR_ICC_POWER_ON, byteArrayOf(0x01))
        } else {
            // Gen 1 claim & power on
            exchangeGen1(0x02, byteArrayOf(0x45, 0x53, 0x54, 0x4B, 0x6D, 0x65))
            val pwr = exchangeGen1(0x03, byteArrayOf(0x01, 0x01))
            atr = if (pwr.size > 3) pwr.copyOfRange(3, pwr.size) else pwr
        }
        AppLog.i(TAG, "Connected (gen2=$isGen2Ccid), ATR=${atr?.encodeHex().orEmpty()}")
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray {
        return if (isGen2Ccid) {
            exchangeCcid(PC_TO_RDR_XFR_BLOCK, apdu)
        } else {
            val resp = exchangeGen1(0x04, apdu)
            if (resp.size < 3) throw IllegalStateException("蓝牙读卡器响应格式错误")
            resp.copyOfRange(3, resp.size)
        }
    }

    private fun exchangeGen1(cmd: Int, payload: ByteArray): ByteArray {
        val frame = ByteArray(3 + payload.size)
        frame[0] = cmd.toByte()
        frame[1] = (payload.size and 0xFF).toByte()
        frame[2] = ((payload.size ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 3, payload.size)

        rxQueue.clear()
        writeChunks(frame)

        val deadline = System.currentTimeMillis() + 15_000
        val buf = ByteArrayOutputStream()
        var expected = -1
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙读卡器响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙读卡器响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            buf.write(pkt)
            val arr = buf.toByteArray()
            if (expected == -1 && arr.size >= 3) {
                expected = (arr[1].toInt() and 0xFF) + ((arr[2].toInt() and 0xFF) shl 8) + 3
            }
            if (expected != -1 && arr.size >= expected) {
                return arr.copyOfRange(0, expected)
            }
        }
    }

    private fun exchangeCcid(msgType: Int, payload: ByteArray): ByteArray {
        val req = ByteArray(CCID_HEADER_LEN + payload.size)
        req[0] = msgType.toByte()
        req[1] = (payload.size and 0xFF).toByte()
        req[2] = ((payload.size ushr 8) and 0xFF).toByte()
        req[3] = ((payload.size ushr 16) and 0xFF).toByte()
        req[4] = ((payload.size ushr 24) and 0xFF).toByte()
        System.arraycopy(payload, 0, req, CCID_HEADER_LEN, payload.size)

        rxQueue.clear()
        writeChunks(req)

        val deadline = System.currentTimeMillis() + 15_000
        val buf = ByteArrayOutputStream()
        var expected = -1
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙读卡器响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙读卡器响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            // Ignore CCID time extension packets
            if (pkt.size >= CCID_HEADER_LEN &&
                (pkt[7].toInt() and 0x80) == 0x80 &&
                pkt[1] == 0.toByte() && pkt[2] == 0.toByte() && pkt[3] == 0.toByte() && pkt[4] == 0.toByte()
            ) {
                continue
            }
            buf.write(pkt)
            val arr = buf.toByteArray()
            if (expected == -1 && arr.size >= CCID_HEADER_LEN) {
                val payloadLen = (arr[1].toInt() and 0xFF) or
                    ((arr[2].toInt() and 0xFF) shl 8) or
                    ((arr[3].toInt() and 0xFF) shl 16) or
                    ((arr[4].toInt() and 0xFF) shl 24)
                expected = CCID_HEADER_LEN + payloadLen
            }
            if (expected != -1 && arr.size >= expected) {
                return arr.copyOfRange(CCID_HEADER_LEN, expected)
            }
        }
    }
}
