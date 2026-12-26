package im.angry.openeuicc.core

import net.typeblog.lpac_jni.ApduInterface

/**
 * Registry for APDU transports that are connected from dedicated screens
 * (Bluetooth BeeSIM reader, wireless-debug shell helper) rather than being
 * discovered by scanning internal slots / USB. The channel manager treats
 * these like the USB reader channel: a fixed fake slot id per transport.
 */
object ExternalChannels {
    @Volatile
    var bleApdu: ApduInterface? = null

    @Volatile
    var bleName: String = ""

    @Volatile
    var adbApdu: ApduInterface? = null

    @Volatile
    private var dirty = false

    /** True only while a Bluetooth eSIM / reader connection is actually alive. */
    fun isBleConnected(): Boolean {
        val apdu = bleApdu ?: return false
        return apdu.valid
    }

    fun setBle(apdu: ApduInterface?, name: String = "") {
        bleApdu = apdu
        bleName = name
        dirty = true
    }

    /** True only while the wireless-debug helper stream is actually alive. */
    fun isAdbConnected(): Boolean {
        val apdu = adbApdu ?: return false
        return apdu.valid
    }

    fun setAdb(apdu: ApduInterface?) {
        adbApdu = apdu
        dirty = true
    }

    fun isAdbChannel(channelId: Int): Boolean =
        channelId == EuiccChannelManager.ADB_CHANNEL_ID ||
            channelId == EuiccChannelManager.ADB_CHANNEL_ID_SLOT2

    fun adbChannelIdForSlot(slot: Int): Int =
        if (slot == 1) EuiccChannelManager.ADB_CHANNEL_ID_SLOT2
        else EuiccChannelManager.ADB_CHANNEL_ID

    fun physicalSlotForAdbChannel(channelId: Int): Int =
        if (channelId == EuiccChannelManager.ADB_CHANNEL_ID_SLOT2) 1 else 0

    fun apduFor(channelId: Int): ApduInterface? = when {
        channelId == EuiccChannelManager.BLE_CHANNEL_ID -> bleApdu
        isAdbChannel(channelId) -> {
            val shared = adbApdu
            val slot = physicalSlotForAdbChannel(channelId)
            (shared as? im.angry.openeuicc.core.adb.AdbShellApduInterface)?.forSlot(slot) ?: shared
        }
        else -> null
    }

    fun isExternal(channelId: Int): Boolean =
        channelId == EuiccChannelManager.USB_CHANNEL_ID ||
            channelId == EuiccChannelManager.BLE_CHANNEL_ID ||
            isAdbChannel(channelId)

    fun consumeDirty(): Boolean {
        val d = dirty
        dirty = false
        return d
    }
}
