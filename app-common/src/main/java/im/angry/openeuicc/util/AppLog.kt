package im.angry.openeuicc.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Plain-text UTF-8 app logger writing directly to filesDir/app.log.
 * Does not rely on system logcat (which Honor MagicOS encrypts as (HKS)...(HKE)).
 */
object AppLog {
    const val PREF_KEY = "pref_record_logs"
    private const val MAX_BYTES = 512 * 1024L

    @Volatile
    private var logFile: File? = null
    @Volatile
    private var appContext: Context? = null
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)

    fun file(context: Context): File = File(context.filesDir, "app.log").also { logFile = it }

    fun init(context: Context) {
        appContext = context.applicationContext
        logFile = File(context.applicationContext.filesDir, "app.log")
    }

    fun isEnabled(context: Context): Boolean =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_KEY, false)

    fun start(context: Context) {
        init(context)
        i("AppLog", "日志记录已启用")
    }

    fun stop() {
        synchronized(lock) {
            runCatching { logFile?.delete() }
        }
    }

    private fun recordingEnabled(): Boolean {
        val ctx = appContext ?: return false
        return isEnabled(ctx)
    }

    fun d(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.d(tag, msg, tr) else Log.d(tag, msg)
        append("D", tag, msg, tr)
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        append("I", tag, msg, null)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
        append("W", tag, msg, tr)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
        append("E", tag, msg, tr)
    }

    private fun append(level: String, tag: String, msg: String, tr: Throwable?) {
        if (!recordingEnabled()) return
        val out = logFile ?: return
        synchronized(lock) {
            runCatching {
                if (out.exists() && out.length() > MAX_BYTES) {
                    val tail = out.readText().takeLast(256 * 1024)
                    out.writeText(tail)
                }
                val ts = timeFmt.format(Date())
                FileWriter(out, true).use { fw ->
                    fw.write("$ts $level/$tag: $msg\n")
                    if (tr != null) {
                        fw.write(Log.getStackTraceString(tr))
                        fw.write("\n")
                    }
                }
            }
        }
    }

    fun read(context: Context): String = runCatching {
        init(context)
        if (!isEnabled(context)) return ""
        val f = file(context)
        if (!f.exists()) "" else f.readText()
    }.getOrDefault("")
}
