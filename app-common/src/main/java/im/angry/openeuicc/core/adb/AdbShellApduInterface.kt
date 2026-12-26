package im.angry.openeuicc.core.adb

import im.angry.openeuicc.util.AppLog
import im.angry.openeuicc.util.encodeHex
import io.github.muntashirakon.adb.AdbStream
import net.typeblog.lpac_jni.ApduInterface
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter

/**
 * APDU transport that talks to [ShellHelperMain] over an open ADB shell stream.
 * Probes all 4 backends (ITelephony / OMAPI Binder / AIDL SE HAL / HIDL SE HAL)
 * and verifies each candidate reader with an ES10c GetEID APDU (matching 8bercue)
 * so dual-SIM phones automatically pick the working eUICC slot & backend.
 */
class AdbShellApduInterface(
    private val stream: AdbStream,
    private val preferredReaderIndex: Int = 1,
) : ApduInterface {
    companion object {
        private const val TAG = "AdbShellApdu"
        private const val ISDR_AID_UPPER = "A0000005591010FFFFFFFF8900000100"
        // ES10c GetEID: CLA=80 INS=E2 P1=91 P2=00 Lc=06 Data=BF3E035C015A
        private const val GET_EID_APDU_HEX = "80E2910006BF3E035C015A"
    }

    private val reader = BufferedReader(InputStreamReader(stream.openInputStream()))
    private val writer = PrintWriter(stream.openOutputStream(), true)
    private val channels = mutableSetOf<Int>()
    private var discoveredReaders: List<String> = emptyList()
    private var activeReaderKey: String? = null
    private val slotViews = mutableMapOf<Int, ApduInterface>()
    private var ready = false
    private var txLogCount = 0

    @Volatile
    var lastError: String? = null
        private set

    override val valid: Boolean
        get() = ready && !stream.isClosed

    @Synchronized
    override fun connect() {
        if (ready) return
        var line: String? = null
        for (i in 0 until 20) {
            val l = reader.readLine() ?: break
            AppLog.i(TAG, "helper: $l")
            if (l.startsWith("READY") || l.startsWith("ERR")) {
                line = l
                break
            }
        }
        if (line == null) {
            lastError = "shell 辅助进程未响应"
            AppLog.e(TAG, lastError!!)
            throw IllegalStateException(lastError)
        }
        if (!line.startsWith("READY")) {
            val err = line.removePrefix("ERR").trim()
            lastError = "shell 辅助进程启动失败：$err"
            AppLog.e(TAG, lastError!!)
            throw IllegalStateException(lastError)
        }
        discoveredReaders = line.removePrefix("READY").trim()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        AppLog.i(TAG, "ShellHelperMain READY readers=$discoveredReaders")
        runCatching {
            val diag = command("DIAG")
            AppLog.i(TAG, "ShellHelperMain DIAG: $diag")
        }
        ready = true
    }

    @Synchronized
    fun isAlive(): Boolean {
        if (!ready || stream.isClosed) return false
        return runCatching { command("PING") == "PONG" }.getOrElse {
            ready = false
            false
        }
    }

    @Synchronized
    override fun disconnect() {
        // lpac calls disconnect() when a later logical-channel open fails
        // (euicc_init) and again from euicc_fini after it has already closed
        // its own channel. This transport is shared by every probe on the
        // helper, so closing every channel here kills an ISD-R channel that
        // already succeeded. Leave channel lifetime to logicalChannelClose()
        // and shutdown().
    }

    @Synchronized
    fun shutdown() {
        for (h in channels.toList()) {
            runCatching { command("CLOSE $h") }
        }
        channels.clear()
        runCatching { command("EXIT") }
        runCatching { stream.close() }
        ready = false
    }

    /** View that only opens readers belonging to one physical SIM slot (0 = SIM 1, 1 = SIM 2). */
    fun forSlot(slot: Int): ApduInterface = synchronized(this) {
        slotViews.getOrPut(slot) { SlotScopedApduInterface(this, slot) }
    }

    @Synchronized
    override fun logicalChannelOpen(aid: ByteArray): Int = logicalChannelOpen(aid, null)

    @Synchronized
    internal fun logicalChannelOpen(aid: ByteArray, slot: Int?): Int {
        val aidHex = aid.encodeHex().uppercase()
        val isIsdr = (aidHex == ISDR_AID_UPPER)
        val candidates = buildList {
            activeReaderKey?.let { add(it) }
            val pref = discoveredReaders.getOrNull(preferredReaderIndex - 1)
            if (pref != null && pref !in this) add(pref)
            for (r in discoveredReaders) {
                if (r !in this) add(r)
            }
            if (isEmpty() && slot == null) add(preferredReaderIndex.toString())
        }.filter { slot == null || readerPhysicalSlot(it) == slot }
        val errors = mutableListOf<String>()
        for (target in candidates) {
            var openedHandle = -1
            try {
                val resp = command("OPEN $target $aidHex")
                val handle = resp.toIntOrNull()
                if (handle == null || handle <= 0) {
                    errors += "$target: invalid handle '$resp'"
                    continue
                }
                openedHandle = handle
                if (isIsdr) {
                    // Verify this reader actually talks to an eUICC via GetEID (per 8bercue)
                    val probeHex = command("TX $handle $GET_EID_APDU_HEX")
                    val ok = probeHex.endsWith("9000") && probeHex.contains("BF3E")
                    AppLog.i(TAG, "OPEN+GetEID probe on $target -> handle=$handle len=${probeHex.length / 2} sw=${probeHex.takeLast(4)} ok=$ok")
                    if (!ok) {
                        runCatching { command("CLOSE $handle") }
                        errors += "$target: GetEID probe failed (sw=${probeHex.takeLast(4)}, len=${probeHex.length / 2})"
                        continue
                    }
                } else {
                    AppLog.i(TAG, "OPEN on $target -> handle=$handle")
                }
                activeReaderKey = target
                channels.add(handle)
                lastError = null
                return handle
            } catch (e: Exception) {
                if (openedHandle > 0) runCatching { command("CLOSE $openedHandle") }
                val msg = e.message ?: e.javaClass.simpleName
                AppLog.w(TAG, "OPEN failed on $target: $msg")
                errors += "$target: $msg"
            }
        }
        activeReaderKey = null
        lastError = "所有读卡通道均无法打开 eSIM：${errors.joinToString(" | ")}"
        AppLog.e(TAG, lastError!!)
        return -1
    }

    @Synchronized
    override fun logicalChannelClose(handle: Int) {
        if (!channels.contains(handle)) return
        runCatching { command("CLOSE $handle") }
        channels.remove(handle)
    }

    @Synchronized
    override fun transmit(handle: Int, tx: ByteArray): ByteArray {
        check(channels.contains(handle)) { "Invalid logical channel handle $handle" }
        val txHex = tx.encodeHex()
        val respHex = command("TX $handle $txHex")
        if (txLogCount < 16) {
            txLogCount++
            val hdr = txHex.take(8)
            val sw = respHex.takeLast(4)
            AppLog.i(TAG, "TX#$txLogCount h=$handle hdr=$hdr txLen=${tx.size} -> respLen=${respHex.length / 2} sw=$sw")
        }
        return respHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun command(cmd: String): String {
        writer.println(cmd)
        writer.flush()
        val line = reader.readLine() ?: throw IllegalStateException("shell 辅助进程已退出")
        if (line.startsWith("OK")) {
            return line.removePrefix("OK").trim()
        }
        throw IllegalStateException(line.removePrefix("ERR").trim())
    }

    private fun readerPhysicalSlot(key: String): Int? {
        val k = key.uppercase()
        if (k.startsWith("TEL:")) {
            return k.removePrefix("TEL:").substringBefore('.').toIntOrNull()
        }
        val match = Regex("SIM(\\d+)").find(k) ?: return null
        return match.groupValues[1].toInt() - 1
    }
}

private class SlotScopedApduInterface(
    private val shared: AdbShellApduInterface,
    private val slot: Int,
) : ApduInterface {
    override val valid: Boolean
        get() = shared.valid

    override fun connect() = shared.connect()
    override fun disconnect() = shared.disconnect()
    override fun logicalChannelOpen(aid: ByteArray): Int = shared.logicalChannelOpen(aid, slot)
    override fun logicalChannelClose(handle: Int) = shared.logicalChannelClose(handle)
    override fun transmit(handle: Int, tx: ByteArray): ByteArray = shared.transmit(handle, tx)
}
