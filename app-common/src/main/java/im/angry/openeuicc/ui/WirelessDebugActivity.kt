package im.angry.openeuicc.ui

import im.angry.openeuicc.common.R

import im.angry.openeuicc.util.AppLog

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import im.angry.openeuicc.core.ExternalChannels
import im.angry.openeuicc.core.adb.AdbShellApduInterface
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Wi-Fi wireless debugging. Supports pairing-code pairing, QR-code pairing
 * (WIFI:T:ADB;S:<service>;P:<password>;;), manual IP:port connection, and
 * automatic foreground reconnection via [AdbAutoConnector].
 */
class WirelessDebugActivity : AppCompatActivity() {
    private lateinit var stateLabel: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var disconnectButton: Button

    private val pairingPort = AtomicInteger(-1)
    private var mdns: AdbMdns? = null

    private val codeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val remote = intent?.let { RemoteInput.getResultsFromIntent(it) }
                ?.getCharSequence(KEY_CODE)?.toString()?.trim()
            // Also accept a plain extra sent by WirelessDebugPairCodeActivity, which is
            // opened from the always-visible "输入配对码" control in the notification.
            val code = remote?.takeIf { it.isNotEmpty() }
                ?: intent?.getStringExtra(KEY_CODE)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return
            pairAndConnect(pairingPort.get(), code)
        }
    }

    private val prefs get() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    private val isPaired get() = prefs.getBoolean(KEY_PAIRED, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        im.angry.openeuicc.util.AppLog.init(applicationContext)
        title = getString(R.string.wd_title)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: 80
            setPadding(48, statusBar + 48, 48, 48)
        }
        stateLabel = TextView(this).apply {
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        disconnectButton = Button(this).apply {
            text = getString(R.string.wd_disconnect)
            setOnClickListener { disconnectWireless() }
        }
        val stateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(stateLabel)
            addView(disconnectButton)
        }
        status = TextView(this).apply { textSize = 15f }
        progress = ProgressBar(this).apply { visibility = android.view.View.GONE }
        root.addView(stateRow)
        root.addView(status)
        root.addView(progress)

        if (Build.VERSION.SDK_INT < 30) {
            stateLabel.text = getString(R.string.wd_status_unsupported)
            status.text = getString(R.string.wd_unsupported_detail)
            disconnectButton.visibility = android.view.View.GONE
            setContentView(ScrollView(this).apply { addView(root) })
            return
        }

        root.addView(Button(this).apply {
            text = getString(R.string.wd_pair_code)
            setOnClickListener { if (ensurePermissions()) startPairing() }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.wd_open_developer)
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    .onFailure { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.wd_connect)
            setOnClickListener {
                if (!isPaired) {
                    Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_pair_first), Toast.LENGTH_SHORT).show()
                    setStatus(getString(R.string.wd_not_paired_detail))
                } else if (ensurePermissions()) {
                    connectWireless()
                }
            }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.wd_clear_pairing)
            setOnClickListener {
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching {
                        (ExternalChannels.adbApdu as? AdbShellApduInterface)?.shutdown()
                    }
                    ExternalChannels.setAdb(null)
                    prefs.edit().remove(KEY_PAIRED).putBoolean(KEY_USER_DISCONNECTED, true).apply()
                    withContext(Dispatchers.Main) {
                        refreshState()
                        Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_pairing_cleared), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        setContentView(ScrollView(this).apply { addView(root) })
        refreshState()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(codeReceiver, IntentFilter(ACTION_CODE), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(codeReceiver, IntentFilter(ACTION_CODE))
        }
    }

    override fun onResume() {
        super.onResume()
        if (::stateLabel.isInitialized && Build.VERSION.SDK_INT >= 30) refreshState()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(codeReceiver) }
        mdns?.stop()
        super.onDestroy()
    }

    private fun refreshState() {
        val connected = ExternalChannels.isAdbConnected()
        stateLabel.text = getString(R.string.wd_status_prefix) + when {
            connected -> getString(R.string.wd_connected)
            isPaired -> getString(R.string.wd_paired_not_connected)
            else -> getString(R.string.wd_not_paired)
        }
        status.text = if (isPaired) {
            getString(R.string.wd_paired_help)
        } else {
            getString(R.string.wd_first_help)
        }
        if (::disconnectButton.isInitialized) {
            disconnectButton.isEnabled = connected
        }
    }

    private fun disconnectWireless() {
        prefs.edit().putBoolean(KEY_USER_DISCONNECTED, true).apply()
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                (ExternalChannels.adbApdu as? AdbShellApduInterface)?.shutdown()
                    ?: ExternalChannels.adbApdu?.disconnect()
            }
            ExternalChannels.setAdb(null)
            withContext(Dispatchers.Main) {
                refreshState()
                Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_disconnected), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun connectWireless() {
        progress.visibility = android.view.View.VISIBLE
        setStatus(getString(R.string.wd_connecting))
        lifecycleScope.launch {
            try {
                val apdu = withContext(Dispatchers.IO) {
                    AdbAutoConnector.connectAndStartHelper(applicationContext)
                }
                prefs.edit().putBoolean(KEY_USER_DISCONNECTED, false).apply()
                ExternalChannels.setAdb(apdu)
                refreshState()
                Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_connected_home), Toast.LENGTH_LONG).show()
                finish()
            } catch (e: Exception) {
                handleFailure(getString(R.string.wd_connect_failed), e)
            }
        }
    }

    private fun ensurePermissions(): Boolean {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(this, "android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED
        ) missing += "android.permission.ACCESS_LOCAL_NETWORK"
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) missing += Manifest.permission.POST_NOTIFICATIONS
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), 1001)
        setStatus(getString(R.string.wd_request_permission))
        return false
    }

    private fun startPairing() {
        progress.visibility = android.view.View.VISIBLE
        setStatus(getString(R.string.wd_listening_pair))
        showCodeNotification()
        mdns?.stop()
        pairingPort.set(-1)
        mdns = AdbMdns(applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, port ->
            if (port > 0) {
                pairingPort.set(port)
                runOnUiThread {
                    setStatus(getString(R.string.wd_pair_port_found, port))
                }
            }
        }.also { it.start() }
        lifecycleScope.launch {
            kotlinx.coroutines.delay(90_000)
            if (pairingPort.get() <= 0 && !isPaired) {
                progress.visibility = android.view.View.GONE
                setStatus(getString(R.string.wd_pair_service_missing))
            }
        }
    }

    private fun showCodeNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.wd_pair_channel), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        // Standard notification actions (including RemoteInput reply actions) are only
        // shown after the notification is expanded. Use custom collapsed/expanded views
        // whose content itself contains a visible "输入配对码" control, so the entry is
        // available as soon as the shade is pulled down. Tapping it opens a small input
        // dialog (WirelessDebugPairCodeActivity) that submits the code back into the
        // existing ACTION_CODE pairing flow.
        val openInput = Intent(this, WirelessDebugPairCodeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openInputPending = PendingIntent.getActivity(
            this, 1, openInput, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun pairingViews(layout: Int) = android.widget.RemoteViews(packageName, layout).apply {
            setOnClickPendingIntent(R.id.wd_pair_notification_button, openInputPending)
            setOnClickPendingIntent(layoutRootId(layout), openInputPending)
        }
        val collapsed = pairingViews(R.layout.notification_wireless_pairing_collapsed)
        val expanded = pairingViews(R.layout.notification_wireless_pairing_expanded)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.wd_pair_notification_title))
            .setContentText(getString(R.string.wd_pair_notification_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setCustomHeadsUpContentView(collapsed)
            .setContentIntent(openInputPending)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun layoutRootId(layout: Int): Int =
        if (layout == R.layout.notification_wireless_pairing_collapsed) R.id.wd_pair_notification_collapsed_root
        else R.id.wd_pair_notification_expanded_root

    private fun connectByAddress(host: String, port: Int) {
        progress.visibility = android.view.View.VISIBLE
        setStatus(getString(R.string.wd_connecting_host, host, port))
        lifecycleScope.launch {
            try {
                val apdu = withContext(Dispatchers.IO) {
                    AdbAutoConnector.connectAndStartHelper(applicationContext, host, port)
                }
                prefs.edit().putBoolean(KEY_USER_DISCONNECTED, false).apply()
                ExternalChannels.setAdb(apdu)
                refreshState()
                Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_connected_home), Toast.LENGTH_LONG).show()
                finish()
            } catch (e: Exception) {
                handleFailure(getString(R.string.wd_connect_failed), e)
            }
        }
    }

    private fun pairAndConnect(portIn: Int, code: String, host: String? = null) {
        progress.visibility = android.view.View.VISIBLE
        setStatus(getString(R.string.wd_pairing))
        lifecycleScope.launch {
            try {
                var port = portIn
                if (port <= 0) {
                    setStatus(getString(R.string.wd_finding_pair_port))
                    val deadline = System.currentTimeMillis() + 20_000
                    while (port <= 0 && System.currentTimeMillis() < deadline) {
                        kotlinx.coroutines.delay(500)
                        port = pairingPort.get()
                    }
                    if (port <= 0) throw IllegalStateException(getString(R.string.wd_pair_port_missing))
                }
                setStatus(getString(R.string.wd_pairing_port, port))
                val manager = AdbManager.get(applicationContext)
                val paired = withTimeoutOrNull(30_000) {
                    withContext(Dispatchers.IO) {
                        if (host != null) manager.pair(host, port, code) else manager.pair(port, code)
                    }
                } ?: throw IllegalStateException(getString(R.string.wd_pair_timeout))
                if (!paired) throw IllegalStateException(getString(R.string.wd_pair_failed_check))
                mdns?.stop()
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                prefs.edit()
                    .putBoolean(KEY_PAIRED, true)
                    .putBoolean(KEY_USER_DISCONNECTED, true)
                    .apply()
                progress.visibility = android.view.View.GONE
                refreshState()
                setStatus(getString(R.string.wd_pair_success_detail))
                Toast.makeText(this@WirelessDebugActivity, getString(R.string.wd_pair_success_toast), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                handleFailure(getString(R.string.wd_pair_failed), e)
            }
        }
    }

    private fun setStatus(msg: String) {
        status.text = msg
        im.angry.openeuicc.util.AppLog.i(TAG, msg)
    }

    private fun handleFailure(prefix: String, e: Exception) {
        val msg = e.message ?: getString(R.string.wd_retry)
        im.angry.openeuicc.util.AppLog.e(TAG, "$prefix: $msg", e)
        if (msg.contains("pairing is required", ignoreCase = true)) {
            prefs.edit().remove(KEY_PAIRED).apply()
            refreshState()
            setStatus(getString(R.string.wd_not_paired_app))
        } else {
            setStatus("$prefix：" + im.angry.openeuicc.util.LocalizedError.text(this, msg))
        }
        progress.visibility = android.view.View.GONE
        runCatching {
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Myesim $prefix")
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "WirelessDebug"
        const val PREFS_NAME = "wireless_debug"
        const val KEY_PAIRED = "paired"
        const val KEY_LAST_ADDRESS = "last_address"
        const val KEY_USER_DISCONNECTED = "user_disconnected"
        private const val CHANNEL_ID = "wireless_debug_pairing"
        private const val NOTIFICATION_ID = 4711
        internal const val ACTION_CODE = "im.angry.easyeuicc.WIRELESS_DEBUG_CODE"
        internal const val KEY_CODE = "pairing_code"

    }
}

/**
 * Shared wireless debugging connector & foreground auto-reconnect helper.
 */
object AdbAutoConnector {
    private const val TAG = "AdbAutoConnector"
    private val reconnecting = AtomicBoolean(false)
    private val lastAttemptMs = AtomicLong(0L)

    fun connectAndStartHelper(
        context: Context,
        explicitHost: String? = null,
        explicitPort: Int? = null,
        autoConnectTimeoutMs: Long = 15_000,
    ): AdbShellApduInterface {
        val appCtx = context.applicationContext
        val manager = AdbManager.get(appCtx)
        if (explicitHost != null && explicitPort != null) {
            runCatching { manager.disconnect() }
            val ok = manager.connect(explicitHost, explicitPort)
            if (!ok) throw IllegalStateException(context.getString(R.string.wd_wrong_connect_port))
        } else if (!manager.isConnected) {
            val ok = manager.autoConnect(appCtx, autoConnectTimeoutMs)
            if (!ok) {
                val saved = appCtx.getSharedPreferences(WirelessDebugActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(WirelessDebugActivity.KEY_LAST_ADDRESS, null)
                val h = saved?.substringBeforeLast(':')?.trim()
                val p = saved?.substringAfterLast(':')?.toIntOrNull()
                if (h.isNullOrEmpty() || p == null || !manager.connect(h, p)) {
                    throw IllegalStateException(context.getString(R.string.wd_paired_connect_failed))
                }
            }
        }
        val apkPath = appCtx.applicationInfo.sourceDir
        val cmd = "CLASSPATH=$apkPath app_process /system/bin " +
            "im.angry.openeuicc.core.adb.ShellHelperMain"
        val stream = manager.openStream("exec:$cmd")
        return AdbShellApduInterface(stream, 1).also { it.connect() }
    }

    /** Non-throwing background reconnect called when MainActivity returns to foreground. */
    fun tryAutoReconnect(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(WirelessDebugActivity.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(WirelessDebugActivity.KEY_PAIRED, false)) return false
        if (prefs.getBoolean(WirelessDebugActivity.KEY_USER_DISCONNECTED, false)) return false

        val existing = ExternalChannels.adbApdu as? AdbShellApduInterface
        if (existing != null && existing.isAlive()) return false

        val now = System.currentTimeMillis()
        if (now - lastAttemptMs.get() < 10_000L) return false
        if (!reconnecting.compareAndSet(false, true)) return false
        lastAttemptMs.set(now)
        return try {
            AppLog.i(TAG, "Attempting wireless debugging foreground auto-reconnect...")
            runCatching { existing?.shutdown() }
            val apdu = connectAndStartHelper(appCtx, autoConnectTimeoutMs = 8_000)
            ExternalChannels.setAdb(apdu)
            AppLog.i(TAG, "Wireless debugging auto-reconnected successfully.")
            true
        } catch (e: Exception) {
            AppLog.d(TAG, "Wireless debugging auto-reconnect skipped/failed: ${e.message}")
            false
        } finally {
            reconnecting.set(false)
        }
    }
}

class AdbManager private constructor(private val context: Context) : AbsAdbConnectionManager() {
    private val keyFile = File(context.filesDir, "adb_key.pkcs8")
    private val certFile = File(context.filesDir, "adb_cert.der")

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(15, TimeUnit.SECONDS)
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        if (Security.getProvider("Conscrypt") == null) {
            runCatching {
                Security.insertProviderAt(
                    org.conscrypt.Conscrypt.newProvider(), 1
                )
            }
        }
    }

    override fun getPrivateKey(): PrivateKey {
        ensureKeyPair()
        val spec = PKCS8EncodedKeySpec(keyFile.readBytes())
        return KeyFactory.getInstance("RSA").generatePrivate(spec)
    }

    override fun getCertificate(): Certificate {
        ensureKeyPair()
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(certFile.inputStream())
    }

    override fun getDeviceName(): String = "Myesim"

    @Synchronized
    private fun ensureKeyPair() {
        if (keyFile.exists() && certFile.exists()) return
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        val subject = X500Name("CN=Myesim")
        val now = Date()
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now.time),
            now,
            Date(now.time + 10L * 365 * 24 * 3600 * 1000),
            subject,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(BouncyCastleProvider.PROVIDER_NAME)
            .build(keyPair.private)
        val cert = JcaX509CertificateConverter()
            .setProvider(BouncyCastleProvider.PROVIDER_NAME)
            .getCertificate(builder.build(signer))
        keyFile.writeBytes(keyPair.private.encoded)
        certFile.writeBytes(cert.encoded)
    }

    companion object {
        @Volatile
        private var instance: AdbManager? = null

        fun get(context: Context): AdbManager =
            instance ?: synchronized(this) {
                instance ?: AdbManager(context.applicationContext).also { instance = it }
            }
    }
}
