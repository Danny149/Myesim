package im.angry.openeuicc.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import im.angry.openeuicc.common.R
import im.angry.openeuicc.core.ExternalChannels
import im.angry.openeuicc.util.AppLog
import im.angry.openeuicc.core.ble.BeSimApduInterface
import im.angry.openeuicc.core.ble.BeeSimApduInterface
import im.angry.openeuicc.core.ble.BleApduInterface
import im.angry.openeuicc.core.ble.BleAuthPasswordException
import im.angry.openeuicc.core.ble.EstkRedApduInterface
import im.angry.openeuicc.core.ble.FoesimApduInterface
import im.angry.openeuicc.core.ble.LinklanApduInterface
import im.angry.openeuicc.core.ble.NbleSimApduInterface
import im.angry.openeuicc.core.ble.SimLinkApduInterface
import im.angry.openeuicc.core.ble.TyBleApduInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Unified Bluetooth eSIM & Bluetooth card reader scanner/connector.
 * Automatically detects protocol under the hood while keeping UI copy
 * completely brand-free.
 */
@SuppressLint("MissingPermission")
class BluetoothActivity : AppCompatActivity() {

    private enum class Protocol {
        BESIM_READER,
        BEESIM_CARD,
        ESTK_RED_1,
        ESTK_RED_2,
        FOESIM,
        TYBLE,
        SIMLINK,
        NBLE_SIM,
        LINKLAN,
    }

    private data class DiscoveredDevice(
        val device: BluetoothDevice,
        val displayName: String,
        val protocol: Protocol,
        val categoryLabel: String,
        val rssi: Int,
    )

    companion object {
        private val BEESIM_SERVICE_UUID = ParcelUuid(UUID.fromString("0000ae30-0000-1000-8000-00805f9b34fb"))
        private val BESIM_SERVICE_UUID = ParcelUuid(BeSimApduInterface.SERVICE_UUID)
        private val TYBLE_SERVICE_UUID = ParcelUuid(TyBleApduInterface.SERVICE_UUID)
        private const val PREF_BLE_PASSWORDS = "ble_device_passwords"
    }

    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var progress: ProgressBar
    private lateinit var disconnectButton: Button
    private val devices = mutableListOf<DiscoveredDevice>()
    private lateinit var adapter: ArrayAdapter<String>
    private var scanning = false

    private fun classifyDevice(result: ScanResult): Pair<Protocol, String>? {
        val advName = result.scanRecord?.deviceName.orEmpty().trim()
        val devName = result.device.name.orEmpty().trim()
        val name = advName.ifEmpty { devName }
        val lower = name.lowercase()
        val uuids = result.scanRecord?.serviceUuids.orEmpty()

        // Narrowest name patterns first
        if (LinklanApduInterface.isLinklanName(advName) || LinklanApduInterface.isLinklanName(devName)) {
            return Protocol.LINKLAN to getString(R.string.ble_category_esim)
        }
        if (FoesimApduInterface.isFoesimName(advName) || FoesimApduInterface.isFoesimName(devName)) {
            val cat = if (lower.contains("-bler-")) getString(R.string.ble_category_reader) else getString(R.string.ble_category_esim)
            return Protocol.FOESIM to cat
        }
        if (TyBleApduInterface.isTyBleName(advName) || TyBleApduInterface.isTyBleName(devName) || uuids.contains(TYBLE_SERVICE_UUID)) {
            val cat = if (lower.startsWith("9esim")) getString(R.string.ble_category_esim) else getString(R.string.ble_category_reader)
            return Protocol.TYBLE to cat
        }
        if (NbleSimApduInterface.isNbleSimName(advName) || NbleSimApduInterface.isNbleSimName(devName)) {
            return Protocol.NBLE_SIM to getString(R.string.ble_category_esim)
        }
        if (lower.contains("esim_writer")) {
            return Protocol.SIMLINK to getString(R.string.ble_category_reader)
        }
        if (lower.contains("estkme red")) {
            return Protocol.ESTK_RED_2 to getString(R.string.ble_category_reader)
        }
        if (lower.contains("estkme")) {
            return Protocol.ESTK_RED_1 to getString(R.string.ble_category_reader)
        }
        if (BeSimApduInterface.isBeSimName(advName) || BeSimApduInterface.isBeSimName(devName)) {
            return Protocol.BESIM_READER to getString(R.string.ble_category_reader)
        }
        if (uuids.contains(BEESIM_SERVICE_UUID) || lower.contains("beesim") || lower.contains("bleuicc")) {
            val cat = if (lower.contains("reader")) getString(R.string.ble_category_reader) else getString(R.string.ble_category_esim)
            return Protocol.BEESIM_CARD to cat
        }
        return null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val (protocol, category) = classifyDevice(result) ?: return
            val device = result.device
            if (devices.none { it.device.address == device.address }) {
                AppLog.i("BluetoothActivity", "发现设备 category=$category protocol=$protocol name=${result.scanRecord?.deviceName ?: result.device.name} addr=${device.address} rssi=${result.rssi}")
                val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                    ?: device.name?.takeIf { it.isNotBlank() }
                    ?: category
                val entry = DiscoveredDevice(device, name, protocol, category, result.rssi)
                devices.add(entry)
                adapter.add("[$category] $name  (${device.address})  RSSI ${result.rssi}")
                adapter.notifyDataSetChanged()
                status.text = getString(R.string.ble_found_devices, devices.size)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            AppLog.e("BluetoothActivity", getString(R.string.ble_scan_failed, errorCode))
            status.text = getString(R.string.ble_scan_failed, errorCode)
            progress.visibility = View.GONE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        AppLog.i("BluetoothActivity", "打开蓝牙扫描页，当前蓝牙连接=${ExternalChannels.bleApdu != null}")
        title = getString(R.string.ble_title)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: 80
            setPadding(48, statusBar + 48, 48, 48)
        }
        status = TextView(this).apply {
            text = if (ExternalChannels.isBleConnected()) {
                getString(R.string.ble_connected_scanning, ExternalChannels.bleName.ifBlank { getString(R.string.ble_device_fallback) })
            } else {
                getString(R.string.ble_scanning)
            }
            textSize = 15f
        }
        progress = ProgressBar(this)
        list = ListView(this)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        list.adapter = adapter

        val rescan = Button(this).apply {
            text = getString(R.string.ble_rescan)
            setOnClickListener {
                stopScan()
                devices.clear()
                adapter.clear()
                adapter.notifyDataSetChanged()
                progress.visibility = View.VISIBLE
                status.text = getString(R.string.ble_scanning)
                if (ensurePermissions()) startScan()
            }
        }
        disconnectButton = Button(this).apply {
            text = getString(R.string.ble_disconnect)
            isEnabled = ExternalChannels.bleApdu != null
            setOnClickListener {
                AppLog.i("BluetoothActivity", "点击断开蓝牙连接，bleApdu=${ExternalChannels.bleApdu != null}")
                lifecycleScope.launch(Dispatchers.IO) {
                    val prev = ExternalChannels.bleApdu
                    ExternalChannels.setBle(null)
                    runCatching { (prev as? BleApduInterface)?.shutdown() ?: prev?.disconnect() }
                    AppLog.i("BluetoothActivity", getString(R.string.ble_disconnected))
                    withContext(Dispatchers.Main) {
                        disconnectButton.isEnabled = false
                        Toast.makeText(this@BluetoothActivity, getString(R.string.ble_disconnected), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rescan, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(disconnectButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        root.addView(status)
        root.addView(progress)
        root.addView(
            list,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        root.addView(buttons)
        setContentView(root)

        list.setOnItemClickListener { _, _, position, _ ->
            onDeviceClicked(devices[position])
        }

        if (!ensurePermissions()) return
        startScan()
    }

    private fun ensurePermissions(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) return true
        requestPermissions(needed.toTypedArray(), 2001)
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startScan()
        } else {
            status.text = getString(R.string.ble_permission_required)
            progress.visibility = View.GONE
        }
    }

    private fun startScan() {
        val manager = getSystemService(BluetoothManager::class.java)
        val bluetoothAdapter: BluetoothAdapter? = manager?.adapter
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            status.text = getString(R.string.ble_enable_phone)
            progress.visibility = View.GONE
            return
        }
        val scanner = bluetoothAdapter.bluetoothLeScanner ?: run {
            status.text = getString(R.string.ble_scan_unavailable)
            progress.visibility = View.GONE
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        AppLog.i("BluetoothActivity", "开始扫描蓝牙 eSIM / 读卡器")
        scanner.startScan(null, settings, scanCallback)
        lifecycleScope.launch {
            kotlinx.coroutines.delay(15_000)
            if (scanning && devices.isEmpty()) {
                status.text = getString(R.string.ble_none_found)
                progress.visibility = View.GONE
            }
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        AppLog.i("BluetoothActivity", "停止蓝牙扫描")
        runCatching {
            getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                ?.stopScan(scanCallback)
        }
    }

    private fun loadSavedPassword(key: String): String? =
        getSharedPreferences(PREF_BLE_PASSWORDS, Context.MODE_PRIVATE).getString(key, null)

    private fun savePassword(key: String, password: String) {
        getSharedPreferences(PREF_BLE_PASSWORDS, Context.MODE_PRIVATE)
            .edit().putString(key, password).apply()
    }

    private fun clearSavedPassword(key: String) {
        getSharedPreferences(PREF_BLE_PASSWORDS, Context.MODE_PRIVATE)
            .edit().remove(key).apply()
    }

    private fun onDeviceClicked(entry: DiscoveredDevice) {
        stopScan()
        AppLog.i("BluetoothActivity", "点击连接 ${entry.displayName} protocol=${entry.protocol} addr=${entry.device.address}")
        val saved = loadSavedPassword(entry.displayName)
        if (entry.protocol == Protocol.LINKLAN && saved.isNullOrBlank()) {
            promptPasswordAndConnect(entry, isRetry = false)
            return
        }
        connect(entry, saved)
    }

    private fun promptPasswordAndConnect(entry: DiscoveredDevice, isRetry: Boolean) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            hint = getString(R.string.ble_password_hint)
        }
        val msg = if (isRetry) {
            getString(R.string.ble_password_wrong)
        } else {
            getString(R.string.ble_password_required)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ble_password_title))
            .setMessage(msg)
            .setView(input)
            .setPositiveButton(getString(R.string.ble_connect)) { _, _ ->
                val pass = input.text?.toString()?.trim().orEmpty()
                if (pass.isEmpty()) {
                    Toast.makeText(this, getString(R.string.ble_password_empty), Toast.LENGTH_SHORT).show()
                    startScan()
                } else {
                    connect(entry, pass)
                }
            }
            .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                progress.visibility = View.GONE
                startScan()
            }
            .setCancelable(false)
            .show()
    }

    private fun connect(entry: DiscoveredDevice, password: String?) {
        stopScan()
        AppLog.i("BluetoothActivity", "开始连接 ${entry.displayName} protocol=${entry.protocol}")
        status.text = getString(R.string.ble_connecting, entry.displayName)
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val apdu = withContext(Dispatchers.IO) {
                    val prev = ExternalChannels.bleApdu
                    if (prev != null) {
                        runCatching { (prev as? BleApduInterface)?.shutdown() ?: prev.disconnect() }
                        ExternalChannels.setBle(null)
                    }
                    when (entry.protocol) {
                        Protocol.BESIM_READER -> {
                            BeSimApduInterface(applicationContext, entry.device).also { it.connect() }
                        }
                        Protocol.BEESIM_CARD -> {
                            // Do not block on bonding. BeeSIM GATT works without waiting for a bond.
                            BeeSimApduInterface(applicationContext, entry.device).also { it.connect() }
                        }
                        Protocol.ESTK_RED_1 -> {
                            EstkRedApduInterface(applicationContext, entry.device, isGen2Ccid = false).also { it.connect() }
                        }
                        Protocol.ESTK_RED_2 -> {
                            EstkRedApduInterface(applicationContext, entry.device, isGen2Ccid = true).also { it.connect() }
                        }
                        Protocol.FOESIM -> {
                            FoesimApduInterface(applicationContext, entry.device).also { it.connect() }
                        }
                        Protocol.TYBLE -> {
                            TyBleApduInterface(applicationContext, entry.device, entry.displayName).also { it.connect() }
                        }
                        Protocol.SIMLINK -> {
                            SimLinkApduInterface(applicationContext, entry.device).also { it.connect() }
                        }
                        Protocol.NBLE_SIM -> {
                            NbleSimApduInterface(applicationContext, entry.device, entry.displayName, password).also { it.connect() }
                        }
                        Protocol.LINKLAN -> {
                            LinklanApduInterface(applicationContext, entry.device, password.orEmpty()).also { it.connect() }
                        }
                    }
                }
                if (!password.isNullOrBlank() &&
                    (entry.protocol == Protocol.NBLE_SIM || entry.protocol == Protocol.LINKLAN)
                ) {
                    savePassword(entry.displayName, password)
                }
                ExternalChannels.setBle(apdu, entry.displayName)
                AppLog.i("BluetoothActivity", "蓝牙连接成功 ${entry.displayName} protocol=${entry.protocol} valid=${apdu.valid}")
                Toast.makeText(this@BluetoothActivity, getString(R.string.ble_connected, entry.displayName), Toast.LENGTH_SHORT).show()
                finish()
            } catch (e: BleAuthPasswordException) {
                AppLog.w("BluetoothActivity", "蓝牙连接需要密码 ${entry.displayName}: ${e.message}", e)
                clearSavedPassword(entry.displayName)
                progress.visibility = View.GONE
                promptPasswordAndConnect(entry, isRetry = true)
            } catch (e: Exception) {
                AppLog.e("BluetoothActivity", "蓝牙连接失败 ${entry.displayName}: ${e.message}", e)
                status.text = getString(R.string.ble_connect_failed, im.angry.openeuicc.util.LocalizedError.text(this@BluetoothActivity, e.message))
                progress.visibility = View.GONE
                disconnectButton.isEnabled = ExternalChannels.isBleConnected()
                startScan()
            }
        }
    }

    override fun onDestroy() {
        stopScan()
        super.onDestroy()
    }
}
