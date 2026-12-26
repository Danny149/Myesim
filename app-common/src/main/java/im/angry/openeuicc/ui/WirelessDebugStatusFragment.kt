package im.angry.openeuicc.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import im.angry.openeuicc.common.R
import im.angry.openeuicc.core.ExternalChannels
import im.angry.openeuicc.core.adb.AdbShellApduInterface

/** Shown on the "SIM 无线" tab when wireless debugging is connected but the card could not be read. */
class WirelessDebugStatusFragment : Fragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val detail = (ExternalChannels.adbApdu as? AdbShellApduInterface)?.lastError?.let { im.angry.openeuicc.util.LocalizedError.text(ctx, it) }
            ?: ctx.getString(R.string.wd_status_no_card_detail)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 220)
        }
        root.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.wd_status_no_card_title)
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFF1A2B22.toInt())
        })
        root.addView(TextView(ctx).apply {
            text = detail
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 28)
            setTextColor(0xFF5C6761.toInt())
        })
        root.addView(Button(ctx).apply {
            text = ctx.getString(R.string.wd_open_settings)
            setOnClickListener {
                startActivity(Intent(ctx, WirelessDebugActivity::class.java))
            }
        })
        return root
    }
}
