package im.angry.openeuicc.core.ble

import im.angry.openeuicc.util.AppLog

import android.bluetooth.BluetoothDevice
import android.content.Context
import im.angry.openeuicc.util.decodeHex
import im.angry.openeuicc.util.encodeHex
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * APDU transport for legacy eSIM_Writer Bluetooth readers using JSON over
 * Nordic UART Service (6E400001).
 */
class SimLinkApduInterface(
    context: Context,
    device: BluetoothDevice,
) : BleGattBase(context, device, "SimLinkApdu") {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NOTIFY_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    }

    override fun connect() {
        AppLog.i(logTag, "开始连接 ${device.name ?: device.address}")
        if (valid) return
        connectGattAndDiscover(SERVICE_UUID, WRITE_UUID, NOTIFY_UUID)
        transmitJson(JSONObject().put("cmd", "APDU").put("action", 0), allowRetry = false)
    }

    override fun sendRawApdu(apdu: ByteArray): ByteArray {
        var hex = apdu.encodeHex().lowercase()
        // Clamp GET RESPONSE Le to 0x4F per hardware limit
        if (hex.length == 10 && hex.substring(2, 8) == "c00000") {
            val le = hex.substring(8, 10).toInt(16)
            if (le == 0 || le > 0x4F) {
                hex = hex.substring(0, 8) + "4f"
            }
        }
        val respHex = transmitJson(
            JSONObject().put("cmd", "APDU").put("data", hex).put("action", 1),
            allowRetry = true,
        )
        return if (respHex.isBlank()) ByteArray(0) else respHex.decodeHex()
    }

    private fun transmitJson(obj: JSONObject, allowRetry: Boolean): String {
        rxQueue.clear()
        writeChunks(obj.toString().toByteArray(Charsets.UTF_8))
        val deadline = System.currentTimeMillis() + 15_000
        val sb = StringBuilder()
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) throw IllegalStateException("蓝牙读卡器响应超时")
            val pkt = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
                ?: throw IllegalStateException("蓝牙读卡器响应超时")
            if (pkt.isEmpty()) throw IllegalStateException("蓝牙连接已断开")
            sb.append(String(pkt, Charsets.UTF_8))
            val parsed = runCatching { JSONObject(sb.toString()) }.getOrNull() ?: continue
            if (parsed.has("error")) {
                val err = parsed.optString("error")
                if (err == "APDU channel not open!" && allowRetry) {
                    transmitJson(JSONObject().put("cmd", "APDU").put("action", 0), allowRetry = false)
                    return transmitJson(obj, allowRetry = false)
                }
                return ""
            }
            return parsed.optString("data", "")
        }
    }

    override fun shutdown() {
        AppLog.i(logTag, "蓝牙连接已关闭")
        super.shutdown()
    }
}
