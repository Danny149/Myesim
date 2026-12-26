package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.bluetooth.BluetoothDevice
import android.content.Context
import im.angry.openeuicc.util.encodeHex
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * APDU transport for Tianyu TYBLE devices (<prefix>-BT-<8hex>) and 8-digit
 * 9eSIM B0 Plus cards (9eSIM<8digits>) over Microchip ISSC Transparent UART.
 */
class TyBleApduInterface(
    context: Context,
    device: BluetoothDevice,
    private val advertisedName: String,
) : BleGattBase(context, device, "TyBleApdu", preferredMtu = 512) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455")
        val NOTIFY_UUID: UUID = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616")
        val WRITE_UUID: UUID = UUID.fromString("49535343-8841-43f4-a8d4-ecbe34729bb3")

        private val NAME_REGEX = Regex("^(?:[A-Za-z0-9]+-BT-([0-9A-Fa-f]{8})|9eSIM([0-9]{8}))$", RegexOption.IGNORE_CASE)

        fun isTyBleName(name: String?): Boolean =
            !name.isNullOrBlank() && NAME_REGEX.matches(name.trim())

        private fun authApduForName(name: String): ByteArray {
            val m = NAME_REGEX.matchEntire(name.trim())
                ?: throw IllegalArgumentException("无法从蓝牙名称提取设备编号")
            val uid = (m.groupValues[1].ifEmpty { m.groupValues[2] }).uppercase()
            val bytes = IntArray(4) { i -> uid.substring(i * 2, i * 2 + 2).toInt(16) }
            val sum = bytes.sum() and 0xFF
            val xor = bytes.fold(0) { acc, b -> acc xor b }
            val mixed = (sum + xor) and 0xFF
            fun ascii(nibble: Int): Byte = (0x30 + if (nibble <= 9) nibble else nibble - 6).toByte()
            val pin = byteArrayOf(
                ascii(sum ushr 4), ascii(sum and 0x0F),
                ascii(xor ushr 4), ascii(xor and 0x0F),
                ascii(mixed ushr 4), ascii(mixed and 0x0F),
            )
            return byteArrayOf(0xFF.toByte(), 0x60, 0x5A, 0x01, 0x06) + pin
        }
    }

    override fun connect() {
        AppLog.i(logTag, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        val authApdu = authApduForName(advertisedName)
        connectGattAndDiscover(SERVICE_UUID, WRITE_UUID, NOTIFY_UUID)
        val authResp = sendFramed(authApdu, 10_000)
        if (!isSuccessSw(authResp)) {
            shutdown()
            throw IllegalStateException("蓝牙设备身份校验失败 (${authResp.encodeHex()})")
        }
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray = sendFramed(apdu, 30_000)

    private fun sendFramed(payload: ByteArray, timeoutMs: Long): ByteArray {
        val frame = ByteArray(2 + payload.size)
        frame[0] = ((payload.size ushr 8) and 0xFF).toByte()
        frame[1] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 2, payload.size)

        rxQueue.clear()
        writeChunks(frame)

        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = mutableListOf<Byte>()
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙设备响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙设备响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            for (b in pkt) buf.add(b)
            if (buf.size >= 2) {
                val len = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                if (buf.size >= 2 + len) {
                    return ByteArray(len) { buf[2 + it] }
                }
            }
        }
    }
}
