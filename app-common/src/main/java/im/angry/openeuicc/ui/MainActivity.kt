package im.angry.openeuicc.ui

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ProgressBar
import android.widget.Toast
import com.google.android.material.bottomnavigation.BottomNavigationView
import androidx.activity.enableEdgeToEdge
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import im.angry.openeuicc.common.R
import im.angry.openeuicc.core.EuiccChannel
import im.angry.openeuicc.core.EuiccChannelManager
import im.angry.openeuicc.ui.wizard.DownloadWizardActivity
import im.angry.openeuicc.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("NotifyDataSetChanged")
open class MainActivity : BaseEuiccAccessActivity(), OpenEuiccContextMarker {
    companion object {
        const val TAG = "MainActivity"

        const val PERMISSION_REQUEST_CODE = 1000
    }

    private lateinit var loadingProgress: ProgressBar
    private lateinit var tabs: TabLayout
    private lateinit var viewPager: ViewPager2

    private var refreshing = false
    private var bleUnderline: View? = null
    private val tabPageIndexes = mutableListOf<Int>()
    private var syncingTabs = false
    private var defaultIndicatorHeight = -1
    private var lastBleConnected = false
    private var selectBleOnNextInit = false

    private data class Page(
        val id: Long,
        val logicalSlotId: Int,
        val title: CharSequence,
        val createFragment: () -> Fragment
    )

    private val pages: MutableList<Page> = mutableListOf()
    private var nextPageId = 0L

    private fun newPage(
        logicalSlotId: Int,
        title: CharSequence,
        createFragment: () -> Fragment
    ): Page = Page(nextPageId++, logicalSlotId, title, createFragment)

    private fun wirelessTabTitle(physicalSlot: Int? = 0): CharSequence {
        val label = if (physicalSlot == null) getString(R.string.tab_sim_wireless) else getString(R.string.tab_sim_n_wireless, physicalSlot + 1)
        val text = android.text.SpannableString(label)
        val start = text.indexOf(getString(R.string.tab_wireless_suffix))
        if (start >= 0) text.setSpan(
            android.text.style.RelativeSizeSpan(0.72f),
            start,
            text.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return text
    }

    private val pagerAdapter by lazy {
        object : FragmentStateAdapter(this) {
            override fun getItemCount() = pages.size

            override fun createFragment(position: Int): Fragment = pages[position].createFragment()

            override fun getItemId(position: Int): Long = pages[position].id

            override fun containsItem(itemId: Long): Boolean = pages.any { it.id == itemId }
        }
    }

    protected lateinit var tm: TelephonyManager

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED || intent?.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                refresh(true)
            }
        }
    }

    @SuppressLint("WrongConstant", "UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        im.angry.openeuicc.util.AppLog.init(applicationContext)
        setContentView(R.layout.activity_main)
        setSupportActionBar(requireViewById(R.id.toolbar))
        requireViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar).apply {
            val endPad = (8 * resources.displayMetrics.density).toInt()
            setPadding(paddingLeft, paddingTop, endPad, paddingBottom)
        }
        loadingProgress = requireViewById(R.id.loading)
        tabs = requireViewById(R.id.main_tabs)
        viewPager = requireViewById(R.id.view_pager)

        title = ""
        val bottomNav = requireViewById<BottomNavigationView>(R.id.bottom_nav)
        bottomNav.backgroundTintList = null
        bottomNav.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_glass_nav)
        bottomNav.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        bottomNav.clipToOutline = true
        bottomNav.itemActiveIndicatorColor =
            android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#D9F2E3"))
        bottomNav.selectedItemId = R.id.nav_slot
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_more -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    false
                }
                else -> true
            }
        }
        val baseBottomMargin = (bottomNav.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { v, insets ->
            val navBottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            (v.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.bottomMargin = baseBottomMargin + navBottom
                v.layoutParams = lp
            }
            v.setPadding(v.paddingLeft, 0, v.paddingRight, 0)
            insets
        }

        // SIM tabs live in the toolbar, where the app title used to be
        (tabs.parent as? android.view.ViewGroup)?.removeView(tabs)
        tabs.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        tabs.setTabTextColors(
            android.graphics.Color.parseColor("#BFE8D2"),
            android.graphics.Color.WHITE
        )
        tabs.setSelectedTabIndicatorColor(android.graphics.Color.WHITE)
        val toolbar = requireViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)
        toolbar.addView(
            tabs,
            androidx.appcompat.widget.Toolbar.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        viewPager.adapter = pagerAdapter
        // Tabs are built manually so the Bluetooth card page never becomes a "蓝牙" text tab.
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (syncingTabs) return
                val pageIndex = tabPageIndexes.getOrNull(tab.position) ?: return
                if (viewPager.currentItem != pageIndex) {
                    viewPager.setCurrentItem(pageIndex, true)
                }
                syncTabSelection()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (syncingTabs) return
                val pageIndex = tabPageIndexes.getOrNull(tab.position) ?: return
                if (viewPager.currentItem != pageIndex) {
                    viewPager.setCurrentItem(pageIndex, false)
                }
                syncTabSelection()
            }
        })
        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val page = pages.getOrNull(position)
                im.angry.openeuicc.util.AppLog.i(TAG, "切换页面 position=$position slot=${page?.logicalSlotId}")
                syncTabSelection()
            }
        })

        tm = telephonyManager

        registerReceiver(usbReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        })
        registerReceiver(simStateReceiver, IntentFilter().apply {
            addAction("android.intent.action.SIM_STATE_CHANGED")
            addAction("android.telephony.action.SIM_CARD_STATE_CHANGED")
            addAction("android.telephony.action.SIM_APPLICATION_STATE_CHANGED")
        })

        setupRootViewSystemBarInsets(
            window.decorView.rootView, arrayOf(
                this::activityToolbarInsetHandler
            ), consume = false
        )
    }

    override fun onResume() {
        super.onResume()
        // Pairing alone must not connect. Only an explicit 连接 sets adbApdu.
        invalidateOptionsMenu()
        // onResume can run before the channel-manager service is bound (for example
        // right after the profile-switch dialog finishes and the activity is recreated).
        // onInit() performs the first load once the service connects.
        if (!isEuiccChannelManagerServiceBound) return
        val dirty = im.angry.openeuicc.core.ExternalChannels.consumeDirty()
        val bleConnected = im.angry.openeuicc.core.ExternalChannels.isBleConnected()
        val showingBle = pages.any { it.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID }
        if (dirty || bleConnected != showingBle) {
            if (bleConnected && !lastBleConnected) selectBleOnNextInit = true
            if (!bleConnected || dirty) {
                (euiccChannelManager as? im.angry.openeuicc.core.DefaultEuiccChannelManager)?.clearBleChannels()
            }
            refresh()
        } else {
            syncTabSelection()
        }
        lastBleConnected = bleConnected
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        runCatching { unregisterReceiver(simStateReceiver) }
    }

    private val simStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isEuiccChannelManagerServiceBound) return
            refresh()
        }
    }

    fun rescanSlotsAfterCardChange() {
        refresh()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.activity_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val bleConnected = im.angry.openeuicc.core.ExternalChannels.isBleConnected()
        menu.findItem(R.id.bluetooth_esim)?.setIcon(
            if (bleConnected) R.drawable.ic_bluetooth_connected else R.drawable.ic_bluetooth
        )
        if (::viewPager.isInitialized && ::tabs.isInitialized) {
            tabs.post {
                if (!isDestroyed) syncTabSelection()
            }
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.reload -> {
                im.angry.openeuicc.util.AppLog.i(TAG, "点击刷新")
                refresh()
                true
            }

            R.id.bluetooth_esim -> {
                val bleConnected = im.angry.openeuicc.core.ExternalChannels.isBleConnected()
                val bleIndex = pages.indexOfFirst { it.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID }
                if (bleConnected && bleIndex >= 0 && viewPager.currentItem != bleIndex) {
                    viewPager.setCurrentItem(bleIndex, true)
                    syncTabSelection()
                } else {
                    startActivity(Intent(this, BluetoothActivity::class.java))
                }
                true
            }

            R.id.download_profile -> {
                val slot = pages.getOrNull(viewPager.currentItem)?.logicalSlotId ?: 0
                startActivity(
                    DownloadWizardActivity.newIntent(this, if (slot < 0) 0 else slot)
                )
                true
            }

            else -> super.onOptionsItemSelected(item)
        }

    override fun onInit() {
        lifecycleScope.launch {
            init()
        }
    }

    private fun ensureNotificationPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permissions = arrayOf(android.Manifest.permission.POST_NOTIFICATIONS)
        if (permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return
        requestPermissions(permissions, PERMISSION_REQUEST_CODE)
    }

    private suspend fun init(fromUsbEvent: Boolean = false, explicitRefresh: Boolean = false) {
        refreshing = true // We don't check this here -- the check happens in refresh()
        loadingProgress.visibility = View.VISIBLE
        viewPager.visibility = View.GONE
        tabs.visibility = View.GONE
        // Prevent concurrent access with any running foreground task
        if (!isEuiccChannelManagerServiceBound) {
            refreshing = false
            return
        }
        euiccChannelManagerService.waitForForegroundTask()
        // Re-open local OMAPI after hot-insert/hot-unplug. Do not invalidate Bluetooth.
        (euiccChannelManager as? im.angry.openeuicc.core.DefaultEuiccChannelManager)?.invalidateLocalChannels()

        val (usbDevice, _) = withContext(Dispatchers.IO) {
            euiccChannelManager.tryOpenUsbEuiccChannel()
        }

        val newPages: MutableList<Page> = mutableListOf()

        // Probe each physical SIM slot independently over wireless debugging.
        if (im.angry.openeuicc.core.ExternalChannels.isAdbConnected()) {
            addWirelessSlotPages(newPages)
        }

        if (!im.angry.openeuicc.core.ExternalChannels.isAdbConnected()) {
        euiccChannelManager.flowInternalEuiccPorts().onEach { (slotId, portId) ->
            AppLog.d(TAG, "slot $slotId port $portId")

            euiccChannelManager.flowEuiccSecureElements(slotId, portId).onEach { seId ->
                euiccChannelManager.withEuiccChannel(slotId, portId, seId) { channel ->
                    if (preferenceRepository.verboseLoggingFlow.first()) {
                        AppLog.d(TAG, channel.lpa.eID)
                    }
                    // Request the system to refresh the list of profiles every time we start
                    // Note that this is currently supposed to be no-op when unprivileged,
                    // but it could change in the future
                    euiccChannelManager.notifyEuiccProfilesChanged(channel.logicalSlotId)

                    val channelName = if (channel.hasMultipleSE) {
                        appContainer.customizableTextProvider.formatNonUsbChannelNameWithSeId(
                            channel.slotId,
                            channel.seId
                        )
                    } else {
                        appContainer.customizableTextProvider.formatNonUsbChannelName(channel.slotId)
                    }
                    newPages.add(newPage(channel.slotId, channelName) {
                        appContainer.uiComponentFactory.createEuiccManagementFragment(
                            slotId,
                            portId,
                            seId
                        )
                    })
                }
            }.collect()
        }.collect()
        }

        // External Bluetooth channel (beSIM / BeeSIM reader), whenever connected — never shows "无线"
        if (im.angry.openeuicc.core.ExternalChannels.isBleConnected()) {
            newPages.add(newPage(EuiccChannelManager.BLE_CHANNEL_ID, getString(R.string.channel_name_format_bluetooth)) {
                appContainer.uiComponentFactory.createEuiccManagementFragment(
                    EuiccChannelManager.BLE_CHANNEL_ID, 0, EuiccChannel.SecureElementId.DEFAULT
                )
            })
        }


        // If USB readers exist, add them at the very last
        // We use a wrapper fragment to handle logic specific to USB readers
        if (!im.angry.openeuicc.core.ExternalChannels.isAdbConnected()) usbDevice?.let {
            newPages.add(newPage(EuiccChannelManager.USB_CHANNEL_ID, getString(R.string.channel_name_format_usb)) {
                UsbCcidReaderPermissionFragment()
            })
        }
        viewPager.visibility = View.VISIBLE

        if (newPages.isNotEmpty()) {
            tabs.visibility = View.VISIBLE
        }
        if (newPages.isEmpty()) {
            newPages.add(newPage(-1, "") {
                appContainer.uiComponentFactory.createNoEuiccPlaceholderFragment()
            })
        }

        newPages.sortBy { page ->
            if (im.angry.openeuicc.core.ExternalChannels.isAdbChannel(page.logicalSlotId)) {
                im.angry.openeuicc.core.ExternalChannels.physicalSlotForAdbChannel(page.logicalSlotId)
            } else {
                page.logicalSlotId
            }
        }

        pages.clear()
        pages.addAll(newPages)

        loadingProgress.visibility = View.GONE
        pagerAdapter.notifyDataSetChanged()
        // Reset the adapter so that the current view actually gets cleared
        // notifyDataSetChanged() doesn't cause the current view to be removed.
        viewPager.adapter = pagerAdapter

        rebuildVisibleTabs()
        val bleIndex = pages.indexOfFirst { it.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID }
        val selectBle = selectBleOnNextInit && bleIndex >= 0
        selectBleOnNextInit = false

        if (fromUsbEvent && usbDevice != null) {
            // If this refresh was triggered by a USB insertion while active, scroll to that page
            viewPager.post {
                viewPager.setCurrentItem(pages.size - 1, true)
                syncTabSelection()
            }
        } else if (selectBle) {
            viewPager.setCurrentItem(bleIndex, false)
            viewPager.post {
                viewPager.setCurrentItem(bleIndex, false)
                syncTabSelection()
            }
        } else {
            viewPager.currentItem = 0
            syncTabSelection()
        }

        if (pages.isNotEmpty()) {
            ensureNotificationPermissions()
        }

        ShortcutManagerCompat.setDynamicShortcuts(this, buildShortcuts().take(4))
        invalidateOptionsMenu()

        refreshing = false
    }


    private suspend fun addWirelessSlotPages(newPages: MutableList<Page>) {
        var found = 0
        for (slot in 0..1) {
            val channelId = im.angry.openeuicc.core.ExternalChannels.adbChannelIdForSlot(slot)
            val readable = try {
                euiccChannelManager.withEuiccChannel(
                    channelId,
                    EuiccChannel.SecureElementId.DEFAULT,
                ) { channel ->
                    val eidVal = runCatching { channel.lpa.eID }.getOrNull().orEmpty()
                    im.angry.openeuicc.util.AppLog.i(TAG, "Wireless debug probe slot=${slot + 1}: eidLen=${eidVal.length}")
                    eidVal.isNotEmpty()
                }
            } catch (e: Exception) {
                im.angry.openeuicc.util.AppLog.w(TAG, "Wireless debugging slot ${slot + 1} read failed: ${e.message}", e)
                false
            }
            if (readable) {
                found++
                newPages.add(newPage(channelId, wirelessTabTitle(slot)) {
                    appContainer.uiComponentFactory.createEuiccManagementFragment(
                        channelId, 0, EuiccChannel.SecureElementId.DEFAULT
                    )
                })
            }
        }
        if (found == 0) {
            newPages.add(newPage(EuiccChannelManager.ADB_CHANNEL_ID, wirelessTabTitle(null)) {
                WirelessDebugStatusFragment()
            })
        }
    }


    private fun rebuildVisibleTabs() {
        syncingTabs = true
        tabs.removeAllTabs()
        tabPageIndexes.clear()
        pages.forEachIndexed { index, page ->
            if (page.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID) return@forEachIndexed
            if (page.title.isBlank() && page.logicalSlotId < 0) return@forEachIndexed
            tabs.addTab(tabs.newTab().setText(page.title), false)
            tabPageIndexes.add(index)
        }
        val hasVisible = tabPageIndexes.isNotEmpty()
        tabs.visibility = if (hasVisible) View.VISIBLE else View.GONE
        syncingTabs = false
        syncTabSelection()
    }

    // Follow the page actually displayed, regardless of which other channels are connected.
    private fun syncTabSelection() {
        val current = pages.getOrNull(viewPager.currentItem)
        val bleSelected = current?.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID
        if (bleSelected) {
            val dim = android.graphics.Color.parseColor("#BFE8D2")
            tabs.setTabTextColors(dim, dim)
        } else {
            tabs.setTabTextColors(
                android.graphics.Color.parseColor("#BFE8D2"),
                android.graphics.Color.WHITE,
            )
            val tabPos = tabPageIndexes.indexOf(viewPager.currentItem)
            if (tabPos >= 0) {
                val tab = tabs.getTabAt(tabPos)
                if (tab != null && !tab.isSelected) {
                    syncingTabs = true
                    tab.select()
                    syncingTabs = false
                }
            }
        }
        tabs.setSelectedTabIndicatorColor(android.graphics.Color.WHITE)
        (tabs as im.angry.openeuicc.ui.widget.DynamicModeTabLayout).setIndicatorVisible(!bleSelected)
        updateBleIndicator()
    }

    private fun updateBleIndicator() {
        val selected = pages.getOrNull(viewPager.currentItem)?.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID
        val toolbar = findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar) ?: return
        val parent = toolbar.parent as? android.view.ViewGroup ?: return
        val itemView = toolbar.findViewById<View>(R.id.bluetooth_esim)
        if (itemView == null) {
            bleUnderline?.visibility = View.GONE
            if (selected) toolbar.post {
                if (!isDestroyed && pages.getOrNull(viewPager.currentItem)?.logicalSlotId == EuiccChannelManager.BLE_CHANNEL_ID &&
                    toolbar.findViewById<View>(R.id.bluetooth_esim) != null) {
                    updateBleIndicator()
                }
            }
            return
        }
        val density = resources.displayMetrics.density
        val indicatorHeightPx = (3 * density).toInt().coerceAtLeast(3)
        val indicatorWidthPx = (28 * density).toInt()
        val bar = bleUnderline ?: View(this).apply {
            val topRadius = 3f * density
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                cornerRadii = floatArrayOf(
                    topRadius, topRadius,
                    topRadius, topRadius,
                    0f, 0f,
                    0f, 0f,
                )
            }
            elevation = toolbar.elevation + 2f * density
            parent.addView(
                this,
                android.view.ViewGroup.LayoutParams(indicatorWidthPx, indicatorHeightPx),
            )
            bleUnderline = this
        }
        bar.visibility = if (selected) View.VISIBLE else View.GONE
        if (!selected) return
        bar.bringToFront()
        val positionBar = {
            val locItem = IntArray(2)
            val locParent = IntArray(2)
            val locToolbar = IntArray(2)
            itemView.getLocationInWindow(locItem)
            parent.getLocationInWindow(locParent)
            toolbar.getLocationInWindow(locToolbar)

            var centerX = locItem[0] - locParent[0] + itemView.width / 2f
            // Connected icon is wider because of the status dot; shift toward the Bluetooth glyph.
            if (im.angry.openeuicc.core.ExternalChannels.isBleConnected()) {
                centerX -= 2 * density
            }
            val barW = if (bar.width > 0) bar.width else indicatorWidthPx
            val barH = if (bar.height > 0) bar.height else indicatorHeightPx
            bar.x = centerX - barW / 2f

            // Match TabLayout's exact indicator bottom Y inside the green top bar.
            val bottomInParent = if (tabs.visibility == View.VISIBLE && tabs.height > 0) {
                val locTabs = IntArray(2)
                tabs.getLocationInWindow(locTabs)
                locTabs[1] - locParent[1] + tabs.height
            } else {
                val tabH = (48 * density).toInt().coerceAtMost(toolbar.height)
                locToolbar[1] - locParent[1] + (toolbar.height + tabH) / 2
            }
            bar.y = (bottomInParent - barH).toFloat()
        }
        itemView.post(positionBar)
    }

    private fun refresh(fromUsbEvent: Boolean = false) {
        im.angry.openeuicc.util.AppLog.i(TAG, "刷新页面 ble=${im.angry.openeuicc.core.ExternalChannels.isBleConnected()} adb=${im.angry.openeuicc.core.ExternalChannels.isAdbConnected()}")
        if (!isEuiccChannelManagerServiceBound) return
        if (refreshing) return
        // Always re-enumerate local slots. Keeping existing pages meant a SIM inserted
        // while Bluetooth was already connected never got a tab, because refresh only
        // re-read the fragments that were already on screen. Rebuilding does not drop
        // the live Bluetooth connection.
        lifecycleScope.launch {
            refreshing = true
            loadingProgress.visibility = View.VISIBLE
            viewPager.visibility = View.GONE
            tabs.visibility = View.GONE

            pages.clear()
            pagerAdapter.notifyDataSetChanged()
            viewPager.adapter = pagerAdapter

            init(fromUsbEvent, explicitRefresh = true) // will set refreshing = false
        }
    }

    protected fun availableLocalSlotIds(): Set<Int> =
        pages.map { it.logicalSlotId }.filter { it == 0 || it == 1 }.toSet()

    protected open fun buildShortcuts(): List<ShortcutInfoCompat> {
        val downloadShortcut = ShortcutInfoCompat.Builder(this, "download")
            .setShortLabel(getString(R.string.profile_download))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_task_sim_card_download))
            .setIntent(DownloadWizardActivity.newIntent(this).apply { action = Intent.ACTION_VIEW })
            .build()
        return listOf(downloadShortcut)
    }

    fun instantiateUsbTabs(seIds: List<EuiccChannel.SecureElementId>) {
        val existingUsbPageIndex = pages.indexOfFirst { it.logicalSlotId == EuiccChannelManager.USB_CHANNEL_ID }
        if (existingUsbPageIndex == -1) return

        val usbPages =
            seIds.map { seId ->
                val name = if (seIds.size == 1) {
                    getString(R.string.channel_name_format_usb)
                } else {
                    getString(R.string.channel_name_format_usb_se, seId.id)
                }
                newPage(EuiccChannelManager.USB_CHANNEL_ID, name) {
                    appContainer.uiComponentFactory.createEuiccManagementFragment(
                        EuiccChannelManager.USB_CHANNEL_ID,
                        0,
                        seId
                    )
                }
            }

        // Add before removing to avoid out-of-bounds problems
        pages.addAll(existingUsbPageIndex, usbPages)
        // Remove the old USB reader page
        pages.removeAt(existingUsbPageIndex + usbPages.size)

        if (pages.size > 1) {
            tabs.visibility = View.VISIBLE
        }
        pagerAdapter.notifyDataSetChanged()
        rebuildVisibleTabs()
    }
}
