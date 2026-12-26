package im.angry.openeuicc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import im.angry.openeuicc.common.R

class FeedbackActivity : AppCompatActivity() {
    companion object {
        private const val FEEDBACK_EMAIL = "xfeng2677@gmail.com"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.pref_feedback)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val label = TextView(this).apply {
            text = getString(R.string.pref_feedback_email, FEEDBACK_EMAIL)
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copy = Button(this).apply {
            text = getString(R.string.pref_feedback_copy)
            setOnClickListener {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.pref_feedback_email_label), FEEDBACK_EMAIL))
                Toast.makeText(this@FeedbackActivity, R.string.pref_feedback_copied, Toast.LENGTH_SHORT).show()
                im.angry.openeuicc.util.AppLog.i("FeedbackActivity", "已复制反馈邮箱")
            }
        }
        row.addView(label)
        row.addView(copy)
        setContentView(row)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
