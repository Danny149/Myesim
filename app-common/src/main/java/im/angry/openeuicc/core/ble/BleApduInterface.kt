package im.angry.openeuicc.core.ble

import net.typeblog.lpac_jni.ApduInterface

/**
 * Common interface for BLE eSIM / card-reader APDU transports.
 *
 * [disconnect] is intentionally a no-op so lpac's AID probing / euicc_fini
 * never tears down the shared BLE GATT connection. Call [shutdown] when the
 * user explicitly disconnects or replaces the Bluetooth device.
 */
interface BleApduInterface : ApduInterface {
    fun shutdown()
}
