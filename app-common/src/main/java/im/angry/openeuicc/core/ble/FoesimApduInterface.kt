package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.bluetooth.BluetoothDevice
import android.content.Context
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * APDU transport for FOESIM / 7eSIM Bluetooth devices (eSIM-BLE-* / eSIM-BLER-*).
 * Service 0x4553, Write 0x494d, Notify 0x4553.
 */
class FoesimApduInterface(
    context: Context,
    device: BluetoothDevice,
) : BleGattBase(context, device, "FoesimApdu") {

    companion object {
        val SERVICE_UUID: UUID = uuid16("4553")
        val TX_UUID: UUID = uuid16("494d")
        val RX_UUID: UUID = uuid16("4553")
        private const val MAX_PAYLOAD = 8 * 1024

        fun isFoesimName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val upper = name.uppercase()
            return upper.contains("-BLE-") || upper.contains("-BLER-")
        }
    }

    override fun connect() {
        AppLog.i(logTag, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        connectGattAndDiscover(SERVICE_UUID, TX_UUID, RX_UUID)
        claimReader()
    }

    private fun claimReader() {
        val prefs = context.getSharedPreferences("ble_device_prefs", Context.MODE_PRIVATE)
        val installId = prefs.getString("foesim_install_id", null) ?: run {
            val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            val generated = (1..6).map { chars[Random.nextInt(chars.length)] }.joinToString("")
            prefs.edit().putString("foesim_install_id", generated).apply()
            generated
        }
        val hello = byteArrayOf(0x02, 0x05) + "eSIM-H".toByteArray(Charsets.US_ASCII)
        val doc1 = "HFHPT7".toByteArray(Charsets.US_ASCII)
        val doc2 = byteArrayOf(0x02, 0x04) + "eSIM".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x00)

        fun isAck(f: ByteArray?): Boolean =
            f != null && f.size == 3 && f[0] == 0x02.toByte() && f[1] == 0.toByte() && f[2] == 0.toByte()

        val hResp = runCatching { exchangeFrame(0x02, hello, 5_000) }.getOrNull()
        if (hResp != null) {
            val idResp = runCatching { exchangeFrame(0x02, installId.toByteArray(Charsets.US_ASCII), 5_000) }.getOrNull()
            if (isAck(idResp)) return
        }
        for (claim in listOf(doc1, doc2)) {
            val r = runCatching { exchangeFrame(0x02, claim, 5_000) }.getOrNull()
            if (isAck(r)) return
        }
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray {
        val frame = exchangeFrame(0x04, apdu, 15_000)
        if (frame.size < 3) throw IllegalStateException("蓝牙设备响应格式错误")
        return frame.copyOfRange(3, frame.size)
    }

    private fun exchangeFrame(cmd: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
        val req = ByteArray(3 + payload.size)
        req[0] = cmd.toByte()
        req[1] = (payload.size and 0xFF).toByte()
        req[2] = ((payload.size ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, req, 3, payload.size)

        rxQueue.clear()
        writeChunks(req)

        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = mutableListOf<Byte>()
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙设备响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙设备响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            for (b in pkt) buf.add(b)
            while (buf.size >= 3) {
                val len = (buf[1].toInt() and 0xFF) + ((buf[2].toInt() and 0xFF) shl 8)
                if (len > MAX_PAYLOAD) {
                    buf.clear()
                    break
                }
                val frameLen = 3 + len
                if (buf.size < frameLen) break
                val frame = ByteArray(frameLen) { buf[it] }
                repeat(frameLen) { buf.removeAt(0) }
                if ((frame[0].toInt() and 0xFF) == cmd) return frame
            }
        }
    }
}
