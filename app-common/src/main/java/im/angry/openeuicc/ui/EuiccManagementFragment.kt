@file:Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")

package im.angry.openeuicc.ui

import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Color
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.method.PasswordTransformationMethod
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.floatingactionbutton.FloatingActionButton
import im.angry.openeuicc.common.R
import im.angry.openeuicc.core.EuiccChannel
import im.angry.openeuicc.core.EuiccChannelManager
import im.angry.openeuicc.service.EuiccChannelManagerService
import im.angry.openeuicc.service.EuiccChannelManagerService.Companion.waitDone
import im.angry.openeuicc.ui.wizard.DownloadWizardActivity
import im.angry.openeuicc.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.typeblog.lpac_jni.LocalProfileInfo
import net.typeblog.lpac_jni.ProfileClass

open class EuiccManagementFragment : Fragment(), EuiccProfilesChangedListener,
    EuiccChannelFragmentMarker {
    companion object {
        const val TAG = "EuiccManagementFragment"

        fun newInstance(
            slotId: Int,
            portId: Int,
            seId: EuiccChannel.SecureElementId
        ): EuiccManagementFragment =
            newInstanceEuicc(EuiccManagementFragment::class.java, slotId, portId, seId)
    }

    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var headerEid: TextView
    private lateinit var headerCount: TextView
    private lateinit var headerFree: TextView
    private lateinit var fab: FloatingActionButton
    private lateinit var profileList: RecyclerView
    private var logicalSlotId: Int = -1
    private lateinit var eid: String
    private var enabledProfile: LocalProfileInfo? = null

    private val adapter = EuiccProfileAdapter()

    // Marker for when this fragment might enter an invalid state
    // e.g. after a failed enable / disable operation
    private var invalid = false

    // Subscribe to settings we care about outside of coroutine contexts while initializing
    // This gives us access to the "latest" state without having to launch coroutines
    private lateinit var disableSafeguardFlow: StateFlow<Boolean>

    private lateinit var unfilteredProfileListFlow: StateFlow<Boolean>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Overflow items duplicated other entry points; do not add them to the toolbar.
        setHasOptionsMenu(false)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_euicc, container, false)

        swipeRefresh = view.requireViewById(R.id.swipe_refresh)
        headerEid = view.requireViewById(R.id.header_eid)
        headerCount = view.requireViewById(R.id.header_count)
        headerFree = view.requireViewById(R.id.header_free)
        view.requireViewById<View>(R.id.card_header).setOnClickListener {
            if (logicalSlotId != -1) {
                Intent(requireContext(), EuiccInfoActivity::class.java).apply {
                    putExtra("logicalSlotId", logicalSlotId)
                    putExtra("seId", seId)
                    startActivity(this)
                }
            }
        }
        fab = view.requireViewById(R.id.fab)
        profileList = view.requireViewById(R.id.profile_list)

        val origFabMarginRight = (fab.layoutParams as ViewGroup.MarginLayoutParams).rightMargin
        val origFabMarginBottom = (fab.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

        // Keep the XML bottom padding (clearance above the floating bottom capsule)
        // and add the navigation-bar inset on top of it. The shared handler replaces
        // paddingBottom with only the inset, which let the capsule cover the last card.
        val profileListBaseBottomPadding = profileList.paddingBottom
        setupRootViewSystemBarInsets(
            view, arrayOf(
                { insets ->
                    profileList.clipToPadding = false
                    profileList.updatePadding(
                        insets.left,
                        profileList.paddingTop,
                        insets.right,
                        profileListBaseBottomPadding + insets.bottom,
                    )
                },
                { insets ->
                    fab.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        rightMargin = origFabMarginRight + insets.right
                        bottomMargin = origFabMarginBottom + insets.bottom
                    }
                }
            ))


        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        swipeRefresh.setOnRefreshListener { refresh(force = true) }
        profileList.adapter = adapter
        profileList.layoutManager =
            LinearLayoutManager(view.context, LinearLayoutManager.VERTICAL, false)

        fab.setOnClickListener {
            val intent = DownloadWizardActivity.newIntent(requireContext(), logicalSlotId, seId)
            startActivity(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        // Only load once; returning from other pages must not re-read the card.
        // Explicit pull-to-refresh / toolbar refresh forces a reload.
        if (!loadedOnce) refresh()
    }

    override fun onEuiccProfilesChanged() {
        refresh(force = true)
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        inflater.inflate(R.menu.fragment_euicc, menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)
        menu.findItem(R.id.show_notifications).isVisible =
            logicalSlotId != -1
        menu.findItem(R.id.euicc_info).isVisible =
            logicalSlotId != -1
        menu.findItem(R.id.euicc_memory_reset).isVisible =
            enabledProfile == null
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        R.id.show_notifications -> {
            Intent(requireContext(), NotificationsActivity::class.java).apply {
                putExtra("logicalSlotId", logicalSlotId)
                putExtra("seId", seId)
                startActivity(this)
            }
            true
        }

        R.id.euicc_info -> {
            Intent(requireContext(), EuiccInfoActivity::class.java).apply {
                putExtra("logicalSlotId", logicalSlotId)
                putExtra("seId", seId)
                startActivity(this)
            }
            true
        }

        R.id.euicc_memory_reset -> {
            EuiccMemoryResetFragment.newInstance(slotId, portId, seId, eid)
                .show(childFragmentManager, EuiccMemoryResetFragment.TAG)
            true
        }

        else -> super.onOptionsItemSelected(item)
    }

    protected open suspend fun onCreateFooterViews(
        parent: ViewGroup,
        profiles: List<LocalProfileInfo>
    ): List<View> =
        if (profiles.isEmpty()) {
            val view = layoutInflater.inflate(R.layout.footer_no_profile, parent, false)
            listOf(view)
        } else {
            listOf()
        }

    private var loadedOnce = false

    fun forceRefresh() = refresh(force = true)

    private fun refresh(force: Boolean = false) {
        if (invalid) return
        if (loadedOnce && !force) {
            swipeRefresh.isRefreshing = false
            return
        }
        swipeRefresh.isRefreshing = true
        im.angry.openeuicc.util.AppLog.i(TAG, "读取卡片信息 slot=$slotId port=$portId force=$force")

        lifecycleScope.launch {
            doRefresh()
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    protected open suspend fun doRefresh() {
        ensureEuiccChannelManager()
        euiccChannelManagerService.waitForForegroundTask()

        if (!::disableSafeguardFlow.isInitialized) {
            disableSafeguardFlow =
                preferenceRepository.disableSafeguardFlow.stateIn(lifecycleScope)
        }
        if (!::unfilteredProfileListFlow.isInitialized) {
            unfilteredProfileListFlow =
                preferenceRepository.unfilteredProfileListFlow.stateIn(lifecycleScope)
        }

        var freeBytes: Int? = null
        val profiles = try {
            withEuiccChannel { channel ->
                logicalSlotId = channel.logicalSlotId
                eid = channel.lpa.eID
                freeBytes = channel.lpa.euiccInfo2?.freeNvram
                val allProfiles = channel.lpa.profiles
                enabledProfile = allProfiles.enabled
                euiccChannelManager.notifyEuiccProfilesChanged(channel.logicalSlotId)
                if (unfilteredProfileListFlow.value)
                    allProfiles
                else
                    allProfiles.operational
            }
        } catch (e: Exception) {
            val adbDetail = if (im.angry.openeuicc.core.ExternalChannels.isAdbChannel(slotId)) {
                (im.angry.openeuicc.core.ExternalChannels.adbApdu as? im.angry.openeuicc.core.adb.AdbShellApduInterface)?.lastError
            } else null
            val detail = adbDetail ?: e.message ?: e.javaClass.simpleName
            im.angry.openeuicc.util.AppLog.e(TAG, "doRefresh failed for slot=$slotId port=$portId: $detail", e)
            withContext(Dispatchers.Main) {
                swipeRefresh.isRefreshing = false
                headerEid.text = "-"
                headerCount.text = "0"
                headerFree.text = "-"
                adapter.profiles = emptyList()
                adapter.footerViews = emptyList()
                adapter.notifyDataSetChanged()
                val localSlotGone = slotId >= 0 &&
                    slotId != EuiccChannelManager.BLE_CHANNEL_ID &&
                    slotId != EuiccChannelManager.USB_CHANNEL_ID &&
                    !im.angry.openeuicc.core.ExternalChannels.isAdbChannel(slotId) &&
                    (e is EuiccChannelManager.EuiccChannelNotFoundException || detail.contains("not found", ignoreCase = true))
                if (localSlotGone) {
                    (activity as? MainActivity)?.rescanSlotsAfterCardChange()
                } else {
                    context?.let {
                        Toast.makeText(it, it.getString(R.string.read_esim_failed, im.angry.openeuicc.util.LocalizedError.text(it, detail)), Toast.LENGTH_LONG).show()
                    }
                }
            }
            return
        }

        withContext(Dispatchers.Main) {
            im.angry.openeuicc.util.AppLog.i(TAG, "卡片信息读取完成 slot=$slotId eidLen=${eid.length} profiles=${profiles.size}")
            headerEid.text = eid
            headerCount.text = profiles.size.toString()
            headerFree.text = freeBytes?.let { "%.3f KB".format(it / 1000.0) } ?: "-"
            adapter.profiles = profiles
            adapter.footerViews = onCreateFooterViews(profileList, profiles)
            adapter.notifyDataSetChanged()
            swipeRefresh.isRefreshing = false
            loadedOnce = true
        }
    }

    private suspend fun showSwitchFailureText() = withContext(Dispatchers.Main) {
        val resId = R.string.toast_profile_enable_failed
        Toast.makeText(context, resId, Toast.LENGTH_LONG).show()
    }

    private fun enableOrDisableProfile(iccid: String, enable: Boolean) {
        swipeRefresh.isRefreshing = true
        fab.isEnabled = false

        lifecycleScope.launch {
            ensureEuiccChannelManager()
            euiccChannelManagerService.waitForForegroundTask()

            val err = euiccChannelManagerService
                .launchProfileSwitchTask(
                    slotId, portId, seId, iccid, enable,
                    reconnectTimeoutMillis = 30 * 1000
                )
                .stateFlow.waitDone()

            when (err) {
                null -> {}
                is EuiccChannelManagerService.SwitchingProfilesRefreshException -> {
                    // This is only really fatal for internal eSIMs, not USB or Bluetooth readers.
                    if (!isUsb && slotId != EuiccChannelManager.BLE_CHANNEL_ID) {
                        withContext(Dispatchers.Main) {
                            AlertDialog.Builder(requireContext(), R.style.AlertDialogTheme)
                                .setMessage(R.string.profile_switch_did_not_refresh)
                                .setPositiveButton(android.R.string.ok) { _, _ -> requireActivity().finish() }
                                .setOnDismissListener { _ -> requireActivity().finish() }
                                .show()
                        }
                    }
                }

                is TimeoutCancellationException -> {
                    withContext(Dispatchers.Main) {
                        // Prevent this Fragment from being used again
                        invalid = true
                        // Timed out waiting for SIM to come back online, we can no longer assume that the LPA is still valid
                        AlertDialog.Builder(requireContext(), R.style.AlertDialogTheme)
                            .setMessage(appContainer.customizableTextProvider.profileSwitchingTimeoutMessage)
                            .setPositiveButton(android.R.string.ok) { _, _ -> requireActivity().finish() }
                            .setOnDismissListener { _ -> requireActivity().finish() }
                            .show()
                    }
                }

                else -> showSwitchFailureText()
            }

            // loadedOnce skips a plain refresh(), so force a re-read after a switch
            // so the enabled/disabled state updates without tapping Refresh.
            refresh(force = true)
            fab.isEnabled = true
        }
    }

    protected open fun populatePopupWithProfileActions(
        popup: PopupMenu,
        profile: LocalProfileInfo
    ) {
        popup.inflate(R.menu.profile_options)
        if (!profile.isEnabled) return
        popup.menu.findItem(R.id.enable).isVisible = false
        popup.menu.findItem(R.id.delete).isVisible = false

        // We hide the disable option by default to avoid "bricking" some cards that won't get
        // recognized again by the phone's modem. However, we don't have that worry if we are
        // accessing it through a USB card reader, or when the user explicitly opted in
        if (!isUsb && !disableSafeguardFlow.value) return
        popup.menu.findItem(R.id.disable).isVisible = true
    }

    sealed class ViewHolder(root: View) : RecyclerView.ViewHolder(root) {
        enum class Type(val value: Int) {
            PROFILE(0),
            FOOTER(1);

            companion object {
                fun fromInt(value: Int) =
                    entries.first { it.value == value }
            }
        }
    }

    inner class FooterViewHolder : ViewHolder(FrameLayout(requireContext())) {
        init {
            itemView.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun attach(view: View) {
            view.parent?.let { (it as ViewGroup).removeView(view) }
            (itemView as FrameLayout).addView(view)
        }

        fun detach() {
            (itemView as FrameLayout).removeAllViews()
        }
    }

    inner class ProfileViewHolder(private val root: View) : ViewHolder(root) {
        private val iccid: TextView = root.requireViewById(R.id.iccid)
        private val name: TextView = root.requireViewById(R.id.name)
        private val state: TextView = root.requireViewById(R.id.state)
        private val provider: TextView = root.requireViewById(R.id.provider)
        private val profileClass: TextView = root.requireViewById(R.id.profile_class)
        private val renewal: TextView = root.requireViewById(R.id.renewal)
        private val profileMenu: ImageButton = root.requireViewById(R.id.profile_menu)
        private val profileSeqNumber: TextView = root.requireViewById(R.id.profile_sequence_number)

        private lateinit var profile: LocalProfileInfo
        private var canEnable: Boolean = false
        private var iccidVisible: Boolean = true

        init {
            iccid.setOnClickListener {
                iccidVisible = !iccidVisible
                renderIccid()
            }
            iccid.setOnLongClickListener {
                requireContext().getSystemService(ClipboardManager::class.java)!!
                    .setPrimaryClip(ClipData.newPlainText("iccid", profile.iccid))
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) Toast
                    .makeText(requireContext(), R.string.toast_iccid_copied, Toast.LENGTH_SHORT)
                    .show()
                true
            }
            profileMenu.setOnClickListener { showOptionsMenu() }
            renewal.setOnClickListener { showRenewalPicker() }
            renewal.setOnLongClickListener {
                renewalPrefs().edit().remove(profile.iccid).apply()
                renderRenewal()
                Toast.makeText(requireContext(), R.string.renewal_cleared, Toast.LENGTH_SHORT).show()
                true
            }
        }

        private fun renewalPrefs() =
            requireContext().getSharedPreferences("renewal_dates", Context.MODE_PRIVATE)

        private fun renderIccid() {
            val raw = profile.iccid
            val shown = if (iccidVisible || raw.length < 10) raw
            else raw.take(6) + "****" + raw.takeLast(4)
            iccid.text = root.context.getString(R.string.profile_iccid_line, shown)
        }

        private fun renderRenewal() {
            val ctx = root.context
            val millis = renewalPrefs().getLong(profile.iccid, 0L)
            if (millis == 0L) {
                renewal.text = ctx.getString(R.string.renewal_unset)
                renewal.setTextColor(Color.parseColor("#8A938E"))
                return
            }
            val date = java.util.Calendar.getInstance().apply { timeInMillis = millis }
            val today = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }
            val days = ((date.timeInMillis - today.timeInMillis) / 86400000L).toInt()
            val dateStr = "%04d-%02d-%02d".format(
                date.get(java.util.Calendar.YEAR),
                date.get(java.util.Calendar.MONTH) + 1,
                date.get(java.util.Calendar.DAY_OF_MONTH)
            )
            val suffix = when {
                days > 0 -> ctx.getString(R.string.renewal_days_left, days)
                days == 0 -> ctx.getString(R.string.renewal_today)
                else -> ctx.getString(R.string.renewal_overdue, -days)
            }
            renewal.text = ctx.getString(R.string.renewal_set_format, dateStr, suffix)
            renewal.setTextColor(
                Color.parseColor(
                    when {
                        days < 0 -> "#D64545"
                        days <= 7 -> "#E8890C"
                        else -> "#0E8A4D"
                    }
                )
            )
        }

        fun showRenewalPicker() {
            val cal = java.util.Calendar.getInstance()
            val saved = renewalPrefs().getLong(profile.iccid, 0L)
            if (saved != 0L) cal.timeInMillis = saved
            DatePickerDialog(
                requireContext(),
                { _, year, month, day ->
                    val picked = java.util.Calendar.getInstance().apply {
                        set(year, month, day, 0, 0, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                    }
                    renewalPrefs().edit().putLong(profile.iccid, picked.timeInMillis).apply()
                    renderRenewal()
                },
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH),
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            ).apply { setTitle(R.string.renewal_label) }.show()
        }

        fun setProfile(profile: LocalProfileInfo) {
            this.profile = profile
            name.text = profile.displayName
            state.setText(
                if (profile.isEnabled) R.string.profile_state_enabled
                else R.string.profile_state_disabled
            )
            state.setBackgroundResource(
                if (profile.isEnabled) R.drawable.bg_chip_enabled
                else R.drawable.bg_chip_disabled
            )
            state.setTextColor(
                Color.parseColor(if (profile.isEnabled) "#0E8A4D" else "#8A938E")
            )
            provider.text = root.context.getString(
                R.string.profile_provider_line, profile.providerName
            )
            profileClass.isVisible = unfilteredProfileListFlow.value
            if (unfilteredProfileListFlow.value) {
                profileClass.setText(
                    when (profile.profileClass) {
                        ProfileClass.Testing -> R.string.profile_class_testing
                        ProfileClass.Provisioning -> R.string.profile_class_provisioning
                        ProfileClass.Operational -> R.string.profile_class_operational
                    }
                )
            }
            iccidVisible = true
            renderIccid()
            renderRenewal()
        }

        fun setProfileSequenceNumber(index: Int) {
            profileSeqNumber.text = root.context.getString(
                R.string.profile_sequence_number_format, index
            )
        }

        fun setEnabledProfile(enabledProfile: LocalProfileInfo?) {
            canEnable = enabledProfile == null ||
                enabledProfile.profileClass == profile.profileClass
        }

        private fun showOptionsMenu() {
            if (invalid || swipeRefresh.isRefreshing) return
            PopupMenu(root.context, profileMenu).apply {
                setOnMenuItemClickListener(::onMenuItemClicked)
                populatePopupWithProfileActions(this, profile)
                show()
            }
        }

        private fun onMenuItemClicked(item: MenuItem): Boolean =
            when (item.itemId) {
                R.id.enable -> {
                    if (canEnable) {
                        enableOrDisableProfile(profile.iccid, true)
                    } else {
                        Toast.makeText(
                            requireContext(),
                            R.string.toast_profile_enable_cross_class,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    true
                }
                R.id.disable -> {
                    enableOrDisableProfile(profile.iccid, false)
                    true
                }
                R.id.renewal -> {
                    showRenewalPicker()
                    true
                }
                R.id.rename -> {
                    ProfileRenameFragment.newInstance(
                        slotId, portId, seId, profile.iccid, profile.displayName
                    ).show(childFragmentManager, ProfileRenameFragment.TAG)
                    true
                }
                R.id.delete -> {
                    ProfileDeleteFragment.newInstance(
                        slotId, portId, seId, profile.iccid, profile.displayName
                    ).show(childFragmentManager, ProfileDeleteFragment.TAG)
                    true
                }
                else -> false
            }
    }

    inner class EuiccProfileAdapter : RecyclerView.Adapter<ViewHolder>() {
        var profiles: List<LocalProfileInfo> = listOf()
        var footerViews: List<View> = listOf()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            when (ViewHolder.Type.fromInt(viewType)) {
                ViewHolder.Type.PROFILE -> {
                    val view = LayoutInflater.from(parent.context)
                        .inflate(R.layout.euicc_profile, parent, false)
                    ProfileViewHolder(view)
                }

                ViewHolder.Type.FOOTER -> {
                    FooterViewHolder()
                }
            }

        override fun getItemViewType(position: Int): Int =
            when {
                position < profiles.size -> {
                    ViewHolder.Type.PROFILE.value
                }

                position >= profiles.size && position < profiles.size + footerViews.size -> {
                    ViewHolder.Type.FOOTER.value
                }

                else -> -1
            }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            when (holder) {
                is ProfileViewHolder -> {
                    holder.setProfile(profiles[position])
                    holder.setEnabledProfile(profiles.enabled)
                    holder.setProfileSequenceNumber(position + 1)
                }

                is FooterViewHolder -> {
                    holder.attach(footerViews[position - profiles.size])
                }
            }
        }

        override fun onViewRecycled(holder: ViewHolder) {
            if (holder is FooterViewHolder) {
                holder.detach()
            }
        }

        override fun getItemCount(): Int = profiles.size + footerViews.size
    }
}
