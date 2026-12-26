package im.angry.openeuicc.di

import android.content.Context
import android.net.Uri
import im.angry.openeuicc.common.R
import im.angry.openeuicc.core.EuiccChannel
import im.angry.openeuicc.core.EuiccChannelManager
import im.angry.openeuicc.core.ExternalChannels

open class DefaultCustomizableTextProvider(private val context: Context) : CustomizableTextProvider {
    override val noEuiccExplanation: String
        get() = context.getString(R.string.no_euicc)

    override val profileSwitchingTimeoutMessage: String
        get() = context.getString(R.string.profile_switch_timeout)

    override val websiteUri: Uri?
        get() = null

    override fun formatNonUsbChannelName(logicalSlotId: Int): String =
        when {
            ExternalChannels.isAdbChannel(logicalSlotId) ->
                context.getString(
                    R.string.channel_name_format,
                    ExternalChannels.physicalSlotForAdbChannel(logicalSlotId),
                )
            logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID ->
                context.getString(R.string.channel_name_format_bluetooth)
            logicalSlotId == EuiccChannelManager.USB_CHANNEL_ID ->
                context.getString(R.string.channel_name_format_usb)
            else ->
                context.getString(R.string.channel_name_format, logicalSlotId)
        }

    override fun formatNonUsbChannelNameWithSeId(logicalSlotId: Int, seId: EuiccChannel.SecureElementId): String =
        when {
            ExternalChannels.isAdbChannel(logicalSlotId) ->
                context.getString(
                    R.string.channel_name_format_se,
                    ExternalChannels.physicalSlotForAdbChannel(logicalSlotId),
                    seId.id,
                )
            logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID ->
                context.getString(R.string.channel_name_format_bluetooth)
            logicalSlotId == EuiccChannelManager.USB_CHANNEL_ID ->
                context.getString(R.string.channel_name_format_usb_se, seId.id)
            else ->
                context.getString(R.string.channel_name_format_se, logicalSlotId, seId.id)
        }
}
