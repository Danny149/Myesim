package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.bluetooth.BluetoothDevice
import android.content.Context
import im.angry.openeuicc.util.encodeHex
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * APDU transport for Linklan / Linksfield Bluetooth eSIM cards (BLE-eSIM-*).
 * Uses Nordic UART, 2-byte length-prefixed protobuf frames, HMAC-SHA256 PSK
 * authentication, RFC 3610 AES-CCM (32-bit tag), and the SCARD bridge.
 */
class LinklanApduInterface(
    context: Context,
    device: BluetoothDevice,
    private val password: String,
) : BleGattBase(context, device, "LinklanApdu", preferredMtu = 247) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NOTIFY_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

        private const val CMD_DEVICE = 0
        private const val CMD_SCARD = 2
        private const val CMD_SECURITY = 3
        private const val SCARD_OPEN = 1
        private const val SCARD_CLOSE = 2
        private const val SCARD_TRANSMIT = 3

        fun isLinklanName(name: String?): Boolean =
            !name.isNullOrBlank() && name.trim().lowercase().startsWith("ble-esim")

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun varint(value: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var v = value
            do {
                var b = v and 0x7F
                v = v ushr 7
                if (v != 0) b = b or 0x80
                out.write(b)
            } while (v != 0)
            return out.toByteArray()
        }

        private fun pbInt(field: Int, value: Int, always: Boolean = false): ByteArray {
            if (value == 0 && !always) return ByteArray(0)
            return varint(field shl 3) + varint(value)
        }

        private fun pbBytes(field: Int, value: ByteArray): ByteArray {
            if (value.isEmpty()) return ByteArray(0)
            return varint((field shl 3) or 2) + varint(value.size) + value
        }

        private fun pbFrame(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray =
            pbInt(1, cmd, always = true) + pbBytes(2, payload)

        private fun zigzag(v: Int): Int = if (v >= 0) v shl 1 else ((-v) shl 1) - 1
        private fun unzigzag(v: Int): Int = (v ushr 1) xor -(v and 1)

        private fun pbDecode(data: ByteArray): Map<Int, Any> {
            val out = mutableMapOf<Int, Any>()
            var i = 0
            fun readVarint(): Int {
                var shift = 0
                var res = 0
                while (i < data.size) {
                    val b = data[i++].toInt() and 0xFF
                    res = res or ((b and 0x7F) shl shift)
                    if ((b and 0x80) == 0) return res
                    shift += 7
                }
                throw IllegalArgumentException("truncated varint")
            }
            while (i < data.size) {
                val key = readVarint()
                val field = key ushr 3
                when (key and 7) {
                    0 -> out[field] = readVarint()
                    1 -> { out[field] = data.copyOfRange(i, i + 8); i += 8 }
                    2 -> { val len = readVarint(); out[field] = data.copyOfRange(i, i + len); i += len }
                    5 -> { out[field] = data.copyOfRange(i, i + 4); i += 4 }
                    else -> throw IllegalArgumentException("unsupported wire type")
                }
            }
            return out
        }

        private fun nonceFor(base: ByteArray, counter: Int): ByteArray {
            val n = base.copyOf()
            var carry = counter
            for (i in n.lastIndex downTo 0) {
                if (carry <= 0) break
                val sum = (n[i].toInt() and 0xFF) + (carry and 0xFF)
                n[i] = (sum and 0xFF).toByte()
                carry = (carry ushr 8) + (sum ushr 8)
            }
            return n
        }

        // Pure RFC 3610 AES-CCM with 4-byte (32-bit) tag and 12-byte nonce (L = 3)
        private fun aesEcbBlock(cipher: Cipher, block: ByteArray): ByteArray = cipher.doFinal(block)

        private fun ccmCbcMac(cipher: Cipher, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
            val l = 15 - nonce.size // 3
            val m = 4
            val flags = (if (aad.isNotEmpty()) 0x40 else 0) or (((m - 2) / 2) shl 3) or (l - 1)
            val b0 = ByteArray(16)
            b0[0] = flags.toByte()
            System.arraycopy(nonce, 0, b0, 1, nonce.size)
            var rem = plain.size
            for (i in 0 until l) {
                b0[15 - i] = (rem and 0xFF).toByte()
                rem = rem ushr 8
            }
            var x = aesEcbBlock(cipher, b0)
            fun feedPadded(src: ByteArray) {
                var off = 0
                val blk = ByteArray(16)
                while (off < src.size) {
                    blk.fill(0)
                    val n = minOf(16, src.size - off)
                    System.arraycopy(src, off, blk, 0, n)
                    for (j in 0 until 16) blk[j] = (blk[j].toInt() xor x[j].toInt()).toByte()
                    x = aesEcbBlock(cipher, blk)
                    off += 16
                }
            }
            if (aad.isNotEmpty()) {
                val aadBlock = ByteArray(2 + aad.size)
                aadBlock[0] = ((aad.size ushr 8) and 0xFF).toByte()
                aadBlock[1] = (aad.size and 0xFF).toByte()
                System.arraycopy(aad, 0, aadBlock, 2, aad.size)
                feedPadded(aadBlock)
            }
            if (plain.isNotEmpty()) feedPadded(plain)
            return x.copyOf(m)
        }

        private fun ccmCtrBlock(cipher: Cipher, nonce: ByteArray, counter: Int): ByteArray {
            val l = 15 - nonce.size
            val a = ByteArray(16)
            a[0] = (l - 1).toByte()
            System.arraycopy(nonce, 0, a, 1, nonce.size)
            var c = counter
            for (i in 0 until l) {
                a[15 - i] = (c and 0xFF).toByte()
                c = c ushr 8
            }
            return aesEcbBlock(cipher, a)
        }

        internal fun aesCcmEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            val mac = ccmCbcMac(cipher, nonce, aad, plain)
            val s0 = ccmCtrBlock(cipher, nonce, 0)
            val out = ByteArray(plain.size + 4)
            var off = 0
            var ctr = 1
            while (off < plain.size) {
                val s = ccmCtrBlock(cipher, nonce, ctr++)
                val n = minOf(16, plain.size - off)
                for (j in 0 until n) out[off + j] = (plain[off + j].toInt() xor s[j].toInt()).toByte()
                off += n
            }
            for (j in 0 until 4) out[plain.size + j] = (mac[j].toInt() xor s0[j].toInt()).toByte()
            return out
        }

        internal fun aesCcmDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ct: ByteArray): ByteArray {
            if (ct.size < 4) throw IllegalStateException("ciphertext too short")
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            val plainLen = ct.size - 4
            val plain = ByteArray(plainLen)
            var off = 0
            var ctr = 1
            while (off < plainLen) {
                val s = ccmCtrBlock(cipher, nonce, ctr++)
                val n = minOf(16, plainLen - off)
                for (j in 0 until n) plain[off + j] = (ct[off + j].toInt() xor s[j].toInt()).toByte()
                off += n
            }
            val expectedMac = ccmCbcMac(cipher, nonce, aad, plain)
            val s0 = ccmCtrBlock(cipher, nonce, 0)
            var diff = 0
            for (j in 0 until 4) {
                diff = diff or ((expectedMac[j].toInt() xor s0[j].toInt() xor ct[plainLen + j].toInt()) and 0xFF)
            }
            if (diff != 0) throw IllegalStateException("AES-CCM tag mismatch")
            return plain
        }
    }

    private var sessionKey: ByteArray? = null
    private var baseNonce: ByteArray? = null
    private var aad: ByteArray? = null
    private var counter = 0

    override fun connect() {
        AppLog.i(logTag, "开始连接 ${device.name ?: device.address}")
        if (valid && sessionKey != null) return
        connectGattAndDiscover(SERVICE_UUID, WRITE_UUID, NOTIFY_UUID)
        authenticate()
    }

    private fun authenticate() {
        val psk = hmacSha256(password.toByteArray(Charsets.UTF_8), "SecurePbChannel".toByteArray(Charsets.UTF_8))
        val challengeRaw = sendRawFrame(pbFrame(CMD_DEVICE, pbInt(1, 1, always = true)))
        val (kind, value) = classify(challengeRaw)
        if (kind != "protocol") {
            shutdown()
            throw IllegalStateException("蓝牙设备未返回认证挑战")
        }
        val proto = pbDecode(value)
        val authBytes = proto[2] as? ByteArray
        val devRandom = authBytes?.let { pbDecode(it)[1] as? ByteArray }
        if (devRandom == null || devRandom.size != 16) {
            shutdown()
            throw IllegalStateException("蓝牙设备认证数据无效")
        }
        val cliRandom = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val mac = hmacSha256(psk, "SecurePbChannel".toByteArray(Charsets.UTF_8) + devRandom + cliRandom)
        val proof = hmacSha256(mac.copyOfRange(0, 16), cliRandom + ByteArray(32))
        val authReq = pbFrame(CMD_SECURITY, pbBytes(3, pbBytes(2, pbBytes(1, cliRandom) + pbBytes(2, proof))))
        val replyRaw = sendRawFrame(authReq)
        val (rKind, rVal) = classify(replyRaw)
        if (rKind != "protocol") {
            shutdown()
            throw BleAuthPasswordException("蓝牙连接密码验证失败")
        }
        val cfgBytes = pbDecode(rVal)[3] as? ByteArray
            ?: run { shutdown(); throw BleAuthPasswordException("蓝牙连接密码验证失败") }
        val cfg = pbDecode(cfgBytes)
        val nonce = cfg[1] as? ByteArray
        val cfgAad = cfg[2] as? ByteArray
        if (nonce == null || nonce.size != 12 || cfgAad == null) {
            shutdown()
            throw IllegalStateException("蓝牙会话配置无效")
        }
        val updateProof = cfg[3] as? ByteArray
        if (updateProof != null) {
            val expected = hmacSha256(mac.copyOfRange(0, 16), nonce + cfgAad + ByteArray(32))
            if (!expected.contentEquals(updateProof)) {
                shutdown()
                throw BleAuthPasswordException("蓝牙连接密码不正确")
            }
        }
        sessionKey = mac.copyOfRange(16, 32)
        baseNonce = nonce
        aad = cfgAad
        counter = 0
    }

    private fun classify(raw: ByteArray): Pair<String, ByteArray> {
        val msg = runCatching { pbDecode(raw) }.getOrNull() ?: return "plain" to raw
        (msg[2] as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { return "enc" to it }
        (msg[4] as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { return "enc" to it }
        (msg[3] as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { return "protocol" to it }
        (msg[5] as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { return "protocol" to it }
        return "other" to raw
    }

    private fun sendRawFrame(msg: ByteArray, timeoutMs: Long = 15_000): ByteArray {
        val framed = ByteArray(2 + msg.size)
        framed[0] = ((msg.size ushr 8) and 0xFF).toByte()
        framed[1] = (msg.size and 0xFF).toByte()
        System.arraycopy(msg, 0, framed, 2, msg.size)

        rxQueue.clear()
        writeChunks(framed, maxChunk = maxWritePayload(180))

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
                if (buf.size >= 2 + len) return ByteArray(len) { buf[2 + it] }
            }
        }
    }

    private fun sendEncrypted(cmd: Int, payload: ByteArray): ByteArray {
        val key = sessionKey ?: throw IllegalStateException("蓝牙安全会话未建立")
        val bn = baseNonce ?: throw IllegalStateException("蓝牙安全会话未建立")
        val a = aad ?: throw IllegalStateException("蓝牙安全会话未建立")
        counter += 1
        val n = nonceFor(bn, counter)
        val ct = aesCcmEncrypt(key, n, a, pbFrame(cmd, payload))
        val wrapper = pbFrame(CMD_SECURITY, pbInt(1, counter, always = true) + pbBytes(2, ct))
        val resp = sendRawFrame(wrapper, 25_000)
        val (kind, value) = classify(resp)
        if (kind != "enc") throw IllegalStateException("蓝牙安全会话响应异常")
        return try {
            aesCcmDecrypt(key, n, a, value)
        } catch (e: Exception) {
            shutdown()
            throw BleAuthPasswordException("蓝牙连接密码不正确或会话解密失败")
        }
    }

    private fun parseFirstChannel(packed: ByteArray?): Int {
        if (packed == null || packed.isEmpty()) return 0
        var raw = 0
        var shift = 0
        for (b in packed) {
            val v = b.toInt() and 0xFF
            raw = raw or ((v and 0x7F) shl shift)
            if ((v and 0x80) == 0) break
            shift += 7
        }
        val zz = unzigzag(raw)
        return if (zz > 0) zz else raw
    }

    override fun logicalChannelOpen(aid: ByteArray): Int = synchronized(txRxLock) {
        if (!valid || sessionKey == null) return -1
        val aidHex = aid.encodeHex().uppercase()
        fun tryOpen(): Pair<Int, Int> {
            val req = pbInt(1, SCARD_OPEN, always = true) + pbBytes(2, pbBytes(1, aidHex.toByteArray(Charsets.US_ASCII)))
            val rsp = pbDecode(sendEncrypted(CMD_SCARD, req))
            val res = (rsp[2] as? Int) ?: 0
            val openRsp = (rsp[3] as? ByteArray)?.let { pbDecode(it) }
            val ch = parseFirstChannel(openRsp?.get(1) as? ByteArray)
            return res to ch
        }
        var (res, ch) = runCatching { tryOpen() }.getOrElse { return -1 }
        if (res == 1) {
            // Reclaim leaked channels and retry once
            for (c in 1..5) {
                runCatching { sendEncrypted(CMD_SCARD, pbInt(1, SCARD_CLOSE, always = true) + pbInt(3, c)) }
            }
            val retry = runCatching { tryOpen() }.getOrElse { return -1 }
            res = retry.first
            ch = retry.second
        }
        if (res != 0 || ch <= 0) return -1
        openChannels.add(ch)
        return ch
    }

    override fun logicalChannelClose(handle: Int) {
        synchronized(txRxLock) {
            if (!openChannels.contains(handle)) return
            runCatching {
                sendEncrypted(CMD_SCARD, pbInt(1, SCARD_CLOSE, always = true) + pbInt(3, handle))
            }
            openChannels.remove(handle)
        }
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray =
        throw UnsupportedOperationException("Linklan uses SCARD transmit")

    private fun transmitScardOnce(channel: Int, cla: Int, ins: Int, p1: Int, p2: Int, data: ByteArray, p3: Int?): ByteArray {
        val inner = pbInt(1, zigzag(channel)) +
            pbInt(2, zigzag(cla)) +
            pbInt(3, zigzag(ins)) +
            pbInt(4, zigzag(p1)) +
            pbInt(5, zigzag(p2)) +
            pbInt(6, zigzag(p3 ?: data.size)) +
            pbBytes(7, data.encodeHex().uppercase().toByteArray(Charsets.US_ASCII))
        val rsp = pbDecode(sendEncrypted(CMD_SCARD, pbInt(1, SCARD_TRANSMIT, always = true) + pbBytes(4, inner)))
        val txRspBytes = rsp[4] as? ByteArray ?: return byteArrayOf(0x68, 0x81.toByte())
        val txRsp = pbDecode(txRspBytes)
        val sw1 = unzigzag((txRsp[1] as? Int) ?: 0) and 0xFF
        val sw2 = unzigzag((txRsp[2] as? Int) ?: 0) and 0xFF
        val body = (txRsp[3] as? ByteArray) ?: ByteArray(0)
        return body + byteArrayOf(sw1.toByte(), sw2.toByte())
    }

    override fun transmit(handle: Int, tx: ByteArray): ByteArray = synchronized(txRxLock) {
        check(openChannels.contains(handle)) { "Invalid logical channel handle $handle" }
        if (tx.size < 4) throw IllegalArgumentException("APDU too short")
        val cla = ((tx[0].toInt() and 0xFC) or (handle and 0x03)) and 0xFF
        val ins = tx[1].toInt() and 0xFF
        val p1 = tx[2].toInt() and 0xFF
        val p2 = tx[3].toInt() and 0xFF
        val (p3, data) = when {
            tx.size == 4 -> 0 to ByteArray(0)
            tx.size == 5 -> (tx[4].toInt() and 0xFF) to ByteArray(0)
            else -> {
                val lc = tx[4].toInt() and 0xFF
                val end = minOf(5 + lc, tx.size)
                lc to tx.copyOfRange(5, end)
            }
        }
        var resp = transmitScardOnce(handle, cla, ins, p1, p2, data, p3)
        if (resp.size >= 2 && resp[resp.size - 2] == 0x6C.toByte()) {
            resp = transmitScardOnce(handle, cla, ins, p1, p2, data, resp[resp.size - 1].toInt() and 0xFF)
        }
        if (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte()) {
            val acc = ByteArrayOutputStream()
            acc.write(resp, 0, resp.size - 2)
            var sw1 = resp[resp.size - 2]
            var sw2 = resp[resp.size - 1]
            var guard = 0
            while (sw1 == 0x61.toByte() && guard++ < 64) {
                val more = transmitScardOnce(handle, handle and 0x03, 0xC0, 0x00, 0x00, ByteArray(0), sw2.toInt() and 0xFF)
                if (more.size < 2) { acc.write(more); return acc.toByteArray() }
                acc.write(more, 0, more.size - 2)
                sw1 = more[more.size - 2]
                sw2 = more[more.size - 1]
            }
            acc.write(sw1.toInt() and 0xFF)
            acc.write(sw2.toInt() and 0xFF)
            return acc.toByteArray()
        }
        resp
    }
}
