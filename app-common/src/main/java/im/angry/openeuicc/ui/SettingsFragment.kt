package im.angry.openeuicc.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import im.angry.openeuicc.common.R
import im.angry.openeuicc.util.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

open class SettingsFragment : PreferenceFragmentCompat(), OpenEuiccContextMarker {
    private lateinit var developerPref: PreferenceCategory

    // Hidden developer options switch
    private var numClicks = 0
    private var lastClickTimestamp = -1L
    private var lastToast: Toast? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.pref_settings, rootKey)

        developerPref = requirePreference("pref_developer")

        // Show / hide developer preference based on whether it is enabled
        lifecycleScope.launch {
            preferenceRepository.developerOptionsEnabledFlow
                .onEach(developerPref::setVisible)
                .collect()
        }

        requirePreference<Preference>("pref_info_app_version").apply {
            summary = requireContext().selfAppVersion

            // Enable developer options when this is clicked for 7 times
            setOnPreferenceClickListener(::onAppVersionClicked)
        }

        requirePreference<Preference>("pref_advanced_language").apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@apply
            val uri = Uri.fromParts("package", requireContext().packageName, null)
            intent = Intent(Settings.ACTION_APP_LOCALE_SETTINGS, uri)
            isVisible = intent!!.resolveActivity(requireContext().packageManager) != null
        }

        requirePreference<Preference>("pref_wireless_debug").apply {
            intent = Intent(requireContext(), WirelessDebugActivity::class.java)
        }

        requirePreference<CheckBoxPreference>("pref_record_logs").apply {
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue == true) {
                    im.angry.openeuicc.util.AppLog.start(requireContext())
                } else {
                    im.angry.openeuicc.util.AppLog.stop()
                }
                true
            }
        }
        requirePreference<Preference>("pref_advanced_logs").apply {
            intent = Intent(requireContext(), LogsActivity::class.java)
        }
        setupFeedbackPreference()

        requirePreference<CheckBoxPreference>("pref_notifications_download")
            .bindBooleanFlow(preferenceRepository.notificationDownloadFlow)

        requirePreference<CheckBoxPreference>("pref_notifications_delete")
            .bindBooleanFlow(preferenceRepository.notificationDeleteFlow)

        requirePreference<CheckBoxPreference>("pref_notifications_switch")
            .bindBooleanFlow(preferenceRepository.notificationSwitchFlow)

        requirePreference<CheckBoxPreference>("pref_advanced_disable_safeguard_removable_esim")
            .bindBooleanFlow(preferenceRepository.disableSafeguardFlow)

        requirePreference<CheckBoxPreference>("pref_advanced_force_tpdu_mode")
            .bindBooleanFlow(preferenceRepository.forceTpduModeFlow)

        requirePreference<EditTextPreference>("pref_advanced_http_proxy")
            .bindStringFlow(preferenceRepository.httpProxyFlow)

        requirePreference<CheckBoxPreference>("pref_developer_unfiltered_profile_list")
            .bindBooleanFlow(preferenceRepository.unfilteredProfileListFlow)

        requirePreference<CheckBoxPreference>("pref_developer_ignore_tls_certificate")
            .bindBooleanFlow(preferenceRepository.ignoreTLSCertificateFlow)

        requirePreference<CheckBoxPreference>("pref_developer_refresh_after_switch")
            .bindBooleanFlow(preferenceRepository.refreshAfterSwitchFlow)

        requirePreference<ListPreference>("pref_developer_es10x_mss")
            .bindIntFlow(preferenceRepository.es10xMssFlow, defaultEs10xMss(requireContext()))

        requirePreference<Preference>("pref_developer_isdr_aid_list").apply {
            intent = Intent(requireContext(), IsdrAidListActivity::class.java)
        }

    }


    private var feedbackExpanded = false
    private var feedbackItemView: android.view.View? = null

    private fun setupFeedbackPreference() {
        val pref = requirePreference<Preference>("pref_feedback")
        pref.setOnPreferenceClickListener {
            feedbackExpanded = !feedbackExpanded
            applyFeedbackExpanded()
            true
        }
    }

    private fun applyFeedbackExpanded() {
        val item = feedbackItemView ?: return
        item.findViewById<android.view.View>(R.id.feedback_detail)?.visibility =
            if (feedbackExpanded) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun collapseFeedbackIfOutside(rawX: Float, rawY: Float) {
        if (!feedbackExpanded) return
        val item = feedbackItemView
        if (item == null || !item.isShown) {
            feedbackExpanded = false
            return
        }
        val loc = IntArray(2)
        item.getLocationOnScreen(loc)
        val inside = rawX >= loc[0] && rawX <= loc[0] + item.width &&
            rawY >= loc[1] && rawY <= loc[1] + item.height
        if (!inside) {
            feedbackExpanded = false
            applyFeedbackExpanded()
        }
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = listView
        list.addOnItemTouchListener(object : androidx.recyclerview.widget.RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(
                rv: androidx.recyclerview.widget.RecyclerView,
                e: android.view.MotionEvent,
            ): Boolean {
                if (e.action == android.view.MotionEvent.ACTION_DOWN) {
                    collapseFeedbackIfOutside(e.rawX, e.rawY)
                }
                return false
            }
        })
        list.addOnChildAttachStateChangeListener(object : androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: android.view.View) {
                val summary = view.findViewById<android.widget.TextView>(android.R.id.summary)
                val lp = summary?.layoutParams
                if (summary != null && lp is android.view.ViewGroup.MarginLayoutParams) {
                    val gap = (4 * resources.displayMetrics.density).toInt()
                    if (lp.topMargin != gap) {
                        lp.topMargin = gap
                        summary.layoutParams = lp
                    }
                }
                if (view.findViewById<android.view.View>(R.id.feedback_title) == null) return
                feedbackItemView = view
                view.findViewById<android.widget.TextView>(R.id.feedback_email)?.text =
                    getString(R.string.pref_feedback_email, "xfeng2677@gmail.com")
                val detail = view.findViewById<android.view.View>(R.id.feedback_detail)
                detail?.visibility = if (feedbackExpanded) android.view.View.VISIBLE else android.view.View.GONE
                view.findViewById<android.widget.Button>(R.id.feedback_copy)?.setOnClickListener {
                    val clipboard = requireContext().getSystemService(android.content.ClipboardManager::class.java)
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.pref_feedback_email_label), "xfeng2677@gmail.com"))
                    Toast.makeText(requireContext(), R.string.pref_feedback_copied, Toast.LENGTH_SHORT).show()
                }
            }
            override fun onChildViewDetachedFromWindow(view: android.view.View) {
                if (feedbackItemView === view) feedbackItemView = null
            }
        })
    }

    protected fun <T : Preference> requirePreference(key: CharSequence) =
        findPreference<T>(key)!!


    private var developerCloseBound = false

    private fun bindDeveloperCloseButton() {
        if (developerCloseBound) return
        developerCloseBound = true
        val list = listView ?: return
        list.addOnChildAttachStateChangeListener(object : androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: android.view.View) {
                val close = view.findViewById<android.view.View>(R.id.developer_options_close) ?: return
                close.setOnClickListener {
                    numClicks = 0
                    lifecycleScope.launch {
                        preferenceRepository.developerOptionsEnabledFlow.updatePreference(false)
                    }
                    im.angry.openeuicc.util.AppLog.i("SettingsFragment", "关闭开发者选项")
                }
            }
            override fun onChildViewDetachedFromWindow(view: android.view.View) {}
        })
    }

    override fun onStart() {
        super.onStart()
        setupRootViewSystemBarInsets(requireView(), arrayOf(
            mainViewPaddingInsetHandler(requireView().requireViewById(R.id.recycler_view))
        ))
        bindDeveloperCloseButton()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun onAppVersionClicked(pref: Preference): Boolean {
        if (developerPref.isVisible) return false

        val now = System.currentTimeMillis()
        numClicks = if (now - lastClickTimestamp >= 1000) 1 else numClicks + 1
        lastClickTimestamp = now

        lifecycleScope.launch {
            preferenceRepository.developerOptionsEnabledFlow.updatePreference(numClicks >= 7)
        }

        val toastText = when {
            numClicks == 7 -> getString(R.string.developer_options_enabled)
            numClicks > 1 -> getString(R.string.developer_options_steps, 7 - numClicks)
            else -> return true
        }

        lastToast?.cancel()
        lastToast = Toast.makeText(requireContext(), toastText, Toast.LENGTH_SHORT)
        lastToast!!.show()
        return true
    }

    protected fun CheckBoxPreference.bindBooleanFlow(flow: PreferenceFlowWrapper<Boolean>) {
        lifecycleScope.launch {
            flow.collect(::setChecked)
        }

        setOnPreferenceChangeListener { _, newValue ->
            lifecycleScope.launch {
                flow.updatePreference(newValue as Boolean)
            }
            true
        }
    }

    private fun EditTextPreference.bindStringFlow(flow: PreferenceFlowWrapper<String>) {
        lifecycleScope.launch {
            flow.collect(::setText)
        }

        setOnPreferenceChangeListener { _, newValue ->
            lifecycleScope.launch {
                flow.updatePreference(newValue as String)
            }
            true
        }
    }

    private fun ListPreference.bindIntFlow(flow: PreferenceFlowWrapper<Int>, defaultValue: Int) {
        lifecycleScope.launch {
            flow.collect { value = it.toString() }
        }

        setOnPreferenceChangeListener { _, newValue ->
            lifecycleScope.launch {
                flow.updatePreference((newValue as String).toIntOrNull() ?: defaultValue)
            }
            true
        }
    }

    protected fun mergePreferenceOverlay(overlayKey: String, targetKey: String) {
        val overlayCat = requirePreference<PreferenceCategory>(overlayKey)
        val targetCat = requirePreference<PreferenceCategory>(targetKey)

        val prefs = buildList {
            for (i in 0..<overlayCat.preferenceCount) {
                add(overlayCat.getPreference(i))
            }
        }

        prefs.forEach {
            overlayCat.removePreference(it)
            targetCat.addPreference(it)
        }

        overlayCat.parent?.removePreference(overlayCat)
    }
}
