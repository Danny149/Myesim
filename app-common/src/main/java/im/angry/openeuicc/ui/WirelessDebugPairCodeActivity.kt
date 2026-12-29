package im.angry.openeuicc.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import im.angry.openeuicc.common.R

/**
 * Small input dialog opened from the wireless-debugging pairing notification.
 * The notification shows its "输入配对码" control in the collapsed view; tapping it
 * opens this dialog, and the entered code is handed to the existing pairing flow
 * through [WirelessDebugActivity.ACTION_CODE]. Pairing only; it never connects.
 */
class WirelessDebugPairCodeActivity : AppCompatActivity() {
    private var submitted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.wd_pair_code_label)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine()
        }
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wd_enter_pair_code)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.wd_pair_code_submit, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isEmpty()) {
                    input.error = getString(R.string.wd_pair_code_label)
                    return@setOnClickListener
                }
                submit(code)
                dialog.dismiss()
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isNotEmpty()) {
                    submit(code)
                    dialog.dismiss()
                }
                true
            } else {
                false
            }
        }
        dialog.setOnDismissListener { finish() }
        dialog.show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun submit(code: String) {
        if (submitted) return
        submitted = true
        sendBroadcast(
            Intent(WirelessDebugActivity.ACTION_CODE)
                .setPackage(packageName)
                .putExtra(WirelessDebugActivity.KEY_CODE, code)
        )
    }
}
