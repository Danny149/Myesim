package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.bluetooth.BluetoothDevice
import android.content.Context
import im.angry.openeuicc.util.decodeHex
import im.angry.openeuicc.util.encodeHex
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * APDU transport for Nordic UART 3DES-authenticated Bluetooth eSIM cards
 * (9eSIM<6hex>, Xesim<6hex>, GlocalMe).
 */
class NbleSimApduInterface(
    context: Context,
    device: BluetoothDevice,
    private val deviceName: String,
    private val password: String? = null,
) : BleGattBase(context, device, "NbleSimApdu", preferredMtu = 247) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NOTIFY_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

        private const val MAX_FRAME_WRITE = 101
        private val NINE_ESIM_REGEX = Regex("^9eSIM[0-9a-fA-F]{6}$", RegexOption.IGNORE_CASE)
        private val XESIM_REGEX = Regex("^Xesim[0-9a-fA-F]{6}$", RegexOption.IGNORE_CASE)
        private val SIX_HEX_REGEX = Regex("^[0-9a-fA-F]{6}$")

        fun isNbleSimName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val trimmed = name.trim()
            return NINE_ESIM_REGEX.matches(trimmed) ||
                XESIM_REGEX.matches(trimmed) ||
                trimmed.contains("glocal", ignoreCase = true)
        }

        fun defaultPasswordForDeviceName(name: String): String {
            val clean = name.trim().uppercase()
            val suffix = if (clean.length <= 6) clean else clean.substring(clean.length - 6)
            return suffix.reversed()
        }

        internal fun calculatePasswordHex(value: String): String {
            val trimmed = value.trim()
            if (trimmed.length == 6 && SIX_HEX_REGEX.matches(trimmed)) {
                return trimmed.uppercase()
            }
            var crc = 0xB704CE
            for (b in value.toByteArray(Charsets.UTF_8)) {
                crc = crc xor ((b.toInt() and 0xFF) shl 16)
                repeat(8) {
                    crc = crc shl 1
                    if ((crc and 0x1000000) != 0) crc = crc xor 0x1864CFB
                }
            }
            return (crc and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()
        }

        private fun buildAuthKey(devName: String, pass: String): ByteArray {
            val passHex = calculatePasswordHex(pass)
            val clean = devName.trim()
            val last2 = if (clean.length >= 2) clean.substring(clean.length - 2) else clean.padStart(2, '0')
            val base = last2 + passHex
            val keyHex = "$base$base${base}00000000"
            return keyHex.decodeHex()
        }

        private fun tripleDesEcb(data: ByteArray, key: ByteArray, decrypt: Boolean): ByteArray {
            val cipher = Cipher.getInstance("DESede/ECB/NoPadding")
            cipher.init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DESede"))
            return cipher.doFinal(data)
        }

        private fun sum16(data: ByteArray): Int {
            var total = 0
            for (b in data) total = (total + (b.toInt() and 0xFF)) and 0xFFFF
            return total
        }
    }

    private var nextCounter = 0

    override fun connect() {
        AppLog.i(logTag, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        val effectivePass = password?.takeIf { it.isNotBlank() } ?: defaultPasswordForDeviceName(deviceName)
        val authKey = buildAuthKey(deviceName, effectivePass)
        rxQueue.clear()
        connectGattAndDiscover(SERVICE_UUID, WRITE_UUID, NOTIFY_UUID)
        performHandshake(authKey)
    }

    private fun performHandshake(authKey: ByteArray) {
        val challenge = waitForPacket(5_000) { it.size >= 17 && it[0] == 0xE0.toByte() }
        val block = challenge.copyOfRange(1, 17)
        val plain = tripleDesEcb(block, authKey, decrypt = true)
        val oldCounter = (plain[7].toInt() and 0xFF) or ((plain[8].toInt() and 0xFF) shl 8)
        val newCounter = (oldCounter + 1) and 0xFFFF
        plain[7] = (newCounter and 0xFF).toByte()
        plain[8] = ((newCounter ushr 8) and 0xFF).toByte()
        val respBlock = tripleDesEcb(plain, authKey, decrypt = false)
        val payload = ByteArray(1 + respBlock.size)
        payload[0] = 0xE0.toByte()
        System.arraycopy(respBlock, 0, payload, 1, respBlock.size)
        writeSinglePacket(payload)

        val ack = waitForPacket(5_000) {
            it.size >= 3 && it[0] == 0xE0.toByte() && (it[1] == 0x90.toByte() || it[1] == 0x6A.toByte() || it[1] == 0x68.toByte())
        }
        val sw = ack.copyOfRange(1, 3).encodeHex().uppercase()
        if (sw == "6A86") {
            shutdown()
            throw BleAuthPasswordException("蓝牙连接密码不正确")
        }
        if (sw != "9000") {
            shutdown()
            throw IllegalStateException("蓝牙设备认证失败 (SW=$sw)")
        }
        nextCounter = 0
    }

    private fun waitForPacket(timeoutMs: Long, predicate: (ByteArray) -> Boolean): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙设备握手超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙设备握手超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            if (predicate(pkt)) return pkt
        }
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray {
        val counter = nextCounter and 0xFF
        nextCounter = (nextCounter + 1) and 0xFF

        val body = ByteArray(1 + apdu.size)
        body[0] = counter.toByte()
        System.arraycopy(apdu, 0, body, 1, apdu.size)
        val sum = sum16(body)
        val full = ByteArray(body.size + 2)
        System.arraycopy(body, 0, full, 0, body.size)
        full[body.size] = ((sum ushr 8) and 0xFF).toByte()
        full[body.size + 1] = (sum and 0xFF).toByte()

        val chunkLen = (maxWritePayload(MAX_FRAME_WRITE) - 1).coerceAtLeast(19)
        rxQueue.clear()
        var offset = 0
        var seq = 0
        while (offset < full.size) {
            val len = minOf(chunkLen, full.size - offset)
            val last = (offset + len) >= full.size
            val header = ((if (last) 0x20 else 0x00) or (seq and 0x1F)).toByte()
            val frame = ByteArray(1 + len)
            frame[0] = header
            System.arraycopy(full, offset, frame, 1, len)
            writeSinglePacket(frame)
            offset += len
            seq = (seq + 1) and 0x1F
        }

        // Reassemble response frames until header bit 0x20 is set
        val deadline = System.currentTimeMillis() + 30_000
        val out = ByteArrayOutputStream()
        var expectedSeq = 0
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙设备响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙设备响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            if (pkt.size < 2) continue
            val hdr = pkt[0].toInt() and 0xFF
            if ((hdr and 0x1F) != expectedSeq) continue
            out.write(pkt, 1, pkt.size - 1)
            expectedSeq = (expectedSeq + 1) and 0x1F
            if ((hdr and 0x20) != 0) break
        }

        val buf = out.toByteArray()
        if (buf.size < 5) throw IllegalStateException("蓝牙响应数据不完整")
        val raw = buf.copyOfRange(0, buf.size - 2)
        val gotSum = ((buf[buf.size - 2].toInt() and 0xFF) shl 8) or (buf[buf.size - 1].toInt() and 0xFF)
        if (gotSum != sum16(raw)) throw IllegalStateException("蓝牙响应校验失败")
        return raw.copyOfRange(1, raw.size)
    }
}
