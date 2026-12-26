package im.angry.openeuicc

import android.content.Intent
import im.angry.openeuicc.di.UnprivilegedAppContainer
import im.angry.openeuicc.ui.LogsActivity
import im.angry.openeuicc.util.*
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

class UnprivilegedOpenEuiccApplication : OpenEuiccApplication() {
    override val appContainer by lazy {
        UnprivilegedAppContainer(this)
    }

    override fun onCreate() {
        super.onCreate()
        if (AppLog.isEnabled(this)) AppLog.start(this)

        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            e.printStackTrace()
            runCatching {
                if (AppLog.isEnabled(this)) {
                    AppLog.file(this).appendText("\n崩溃：\n" + e.stackTraceToString() + "\n")
                }
            }
            Intent(this, LogsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("log", getString(im.angry.openeuicc.common.R.string.crash_info_prefix) + "\n" + e.stackTraceToString())
                startActivity(this)
                exitProcess(-1)
            }
        }
    }
}
