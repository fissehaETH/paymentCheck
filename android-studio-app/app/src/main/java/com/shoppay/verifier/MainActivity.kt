package com.shoppay.verifier

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private enum class Tab { LIVE, STAFF, RULES, ALERTS, SETTINGS }

    private var isRegisterMode = false
    private var activeTab = Tab.LIVE
    private var lastContentTab = Tab.LIVE
    private var suppressSwitchCallbacks = false
    private var keyboardOpen = false

    private var currentSettings: OwnerSettings? = null
    private var currentStaff: List<SalespersonItem> = emptyList()

    // Header & Containers
    private lateinit var rootContainer: LinearLayout
    private lateinit var topAppBar: LinearLayout
    private lateinit var btnHeaderBack: MaterialButton
    private lateinit var txtHeaderSubtitle: TextView
    private lateinit var btnHeaderRefresh: MaterialButton
    private lateinit var btnHeaderSettings: MaterialButton
    private lateinit var authContainer: ScrollView
    private lateinit var mainContainer: FrameLayout
    private lateinit var bottomTabBar: LinearLayout

    // Auth Views
    private lateinit var txtAuthHeading: TextView
    private lateinit var btnModeSignIn: MaterialButton
    private lateinit var btnModeRegister: MaterialButton
    private lateinit var txtAuthError: TextView
    private lateinit var inputAuthEmail: EditText
    private lateinit var registerExtraFields: LinearLayout
    private lateinit var inputAuthPhone: EditText
    private lateinit var inputAuthShop: EditText
    private lateinit var inputAuthPassword: EditText
    private lateinit var btnAuthSubmit: MaterialButton

    // Tabs & Screens
    private lateinit var tabLive: ScrollView
    private lateinit var tabStaff: ScrollView
    private lateinit var tabRules: ScrollView
    private lateinit var tabSms: ScrollView
    private lateinit var tabSettings: ScrollView
    private lateinit var navTabLive: MaterialButton
    private lateinit var navTabStaff: MaterialButton
    private lateinit var navTabRules: MaterialButton
    private lateinit var navTabSms: MaterialButton
    private lateinit var navIndicatorLive: View
    private lateinit var navIndicatorStaff: View
    private lateinit var navIndicatorRules: View
    private lateinit var navIndicatorSms: View

    // Tab 1: Live
    private lateinit var cardUpdateBanner: LinearLayout
    private lateinit var txtUpdateBannerMessage: TextView
    private lateinit var progressUpdateDownload: ProgressBar
    private lateinit var txtUpdateProgress: TextView
    private lateinit var btnUpdateNow: MaterialButton
    private lateinit var btnUpdateLater: MaterialButton
    private lateinit var txtSummaryAmount: TextView
    private lateinit var txtSummaryStatusLine: TextView
    private lateinit var txtSummaryStaff: TextView
    private lateinit var txtLiveForwardingHint: TextView
    private lateinit var switchLiveForwarding: MaterialSwitch
    private lateinit var listTransactions: LinearLayout
    private var updatingForwardingToggle = false
    private var currentUpdateInfo: AppUpdateInfo? = null
    private var pendingInstallApk: File? = null
    private var pendingInstallReleaseId: String = ""

    // Tab 2: Staff
    private lateinit var inputStaffName: EditText
    private lateinit var inputStaffNote: EditText
    private lateinit var inputStaffChatId: EditText
    private lateinit var switchStaffOnDuty: MaterialSwitch
    private lateinit var btnAddStaff: MaterialButton
    private lateinit var listStaff: LinearLayout

    // Tab 3: Rules
    private lateinit var inputNewBankId: EditText
    private lateinit var btnAddBankId: MaterialButton
    private lateinit var listWhitelist: LinearLayout
    private lateinit var switchHideBalance: MaterialSwitch
    private lateinit var switchIgnoreDebits: MaterialSwitch
    private lateinit var inputSimSender: EditText
    private lateinit var inputSimMessage: EditText
    private lateinit var btnRunSimulation: MaterialButton
    private lateinit var txtSimResult: TextView

    // Tab 4: Alerts
    private lateinit var txtPermissionDetails: TextView
    private lateinit var txtLastForwardLog: TextView
    private lateinit var switchForwardingEnabled: MaterialSwitch
    private lateinit var txtForwardedQueueSummary: TextView
    private lateinit var btnFlushWaitingNow: MaterialButton
    private lateinit var listForwardedMessages: LinearLayout

    // Settings Screen
    private lateinit var txtAccountConnectionInfo: TextView
    private lateinit var btnLangEnglish: MaterialButton
    private lateinit var btnLangAmharic: MaterialButton
    private lateinit var switchHideNotifPreview: MaterialSwitch
    private lateinit var btnCheckForUpdates: MaterialButton
    private lateinit var txtAppVersion: TextView

    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                val ownerId = currentOwnerKey()
                if (BridgeConfig.isForwardingEnabled(this@MainActivity) &&
                    LocalDeviceStore.loadPendingForwardedMessages(this@MainActivity, ownerId).isNotEmpty()
                ) {
                    SmsForwardWorker.enqueueFlush(this@MainActivity, forceNow = true)
                }
                if (BridgeConfig.getAuthToken(this@MainActivity).isNotEmpty() &&
                    (LocalDeviceStore.getStaffSyncMeta(this@MainActivity, ownerId).pendingSync ||
                        LocalDeviceStore.getRulesSyncMeta(this@MainActivity, ownerId).pendingSync)
                ) {
                    SheetSyncWorker.enqueue(this@MainActivity)
                }
            }
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshAlertsViews()
        }

    private val installPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val pending = pendingInstallApk
            if (AppUpdateChecker.canRequestPackageInstalls(this) && pending != null && pending.exists()) {
                launchApkInstaller(pending)
            } else {
                setUpdateDownloadingUi(false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        bindViews()
        applyWindowInsets()
        setupKeyboardAutoScroll()
        setupBackNavigation()
        setupAuthListeners()
        setupTabListeners()
        setupStaffListeners()
        setupRulesListeners()
        setupAlertsListeners()
        setupSettingsListeners()

        updateAuthModeButtons()
        updateLanguageButtons()
        SmsForwardWorker.ensurePeriodicFlush(this)

        if (BridgeConfig.getAuthToken(this).isNotEmpty()) {
            showMainWorkspace()
            loadAllWorkspaceData()
        } else {
            showAuthScreen()
        }
        handleUpdateNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateNotificationIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        registerNetworkCallback()
    }

    override fun onStop() {
        unregisterNetworkCallback()
        super.onStop()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTab == Tab.SETTINGS && BridgeConfig.getAuthToken(this@MainActivity).isNotEmpty()) {
                    switchToTab(lastContentTab)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            // Safe fallback: WorkManager still triggers automatically when connected
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
            // Ignore
        } finally {
            networkCallbackRegistered = false
        }
    }

    override fun onResume() {
        super.onResume()
        val ownerId = currentOwnerKey()
        if (BridgeConfig.isForwardingEnabled(this) &&
            LocalDeviceStore.loadPendingForwardedMessages(this, ownerId).isNotEmpty()
        ) {
            SmsForwardWorker.enqueueFlush(this, forceNow = true)
        }
        refreshAlertsViews()
        if (!AppUpdateChecker.isDownloading) {
            renderUpdateBanner(AppUpdateChecker.getCachedUpdate(this))
            checkForAppUpdate(force = false)
        }
        if (BridgeConfig.getAuthToken(this).isNotEmpty()) {
            MonitorService.startIfEligible(this)
            val staffPending = LocalDeviceStore.getStaffSyncMeta(this, ownerId).pendingSync
            val rulesPending = LocalDeviceStore.getRulesSyncMeta(this, ownerId).pendingSync
            if (staffPending || rulesPending) {
                SheetSyncWorker.enqueue(this)
            } else {
                loadAllWorkspaceData(silent = true)
            }
        }
    }

    private fun currentOwnerKey(): String =
        BridgeConfig.getUserId(this).ifEmpty { BridgeConfig.getUserEmail(this) }

    private fun nowIsoString(): String = DeviceTime.nowLocalIso()

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        topAppBar = findViewById(R.id.topAppBar)
        btnHeaderBack = findViewById(R.id.btnHeaderBack)
        txtHeaderSubtitle = findViewById(R.id.txtHeaderSubtitle)
        btnHeaderRefresh = findViewById(R.id.btnHeaderRefresh)
        btnHeaderSettings = findViewById(R.id.btnHeaderSettings)
        authContainer = findViewById(R.id.authContainer)
        mainContainer = findViewById(R.id.mainContainer)
        bottomTabBar = findViewById(R.id.bottomTabBar)

        txtAuthHeading = findViewById(R.id.txtAuthHeading)
        btnModeSignIn = findViewById(R.id.btnModeSignIn)
        btnModeRegister = findViewById(R.id.btnModeRegister)
        txtAuthError = findViewById(R.id.txtAuthError)
        inputAuthEmail = findViewById(R.id.inputAuthEmail)
        registerExtraFields = findViewById(R.id.registerExtraFields)
        inputAuthPhone = findViewById(R.id.inputAuthPhone)
        inputAuthShop = findViewById(R.id.inputAuthShop)
        inputAuthPassword = findViewById(R.id.inputAuthPassword)
        btnAuthSubmit = findViewById(R.id.btnAuthSubmit)

        tabLive = findViewById(R.id.tabLive)
        tabStaff = findViewById(R.id.tabStaff)
        tabRules = findViewById(R.id.tabRules)
        tabSms = findViewById(R.id.tabSms)
        tabSettings = findViewById(R.id.tabSettings)
        navTabLive = findViewById(R.id.navTabLive)
        navTabStaff = findViewById(R.id.navTabStaff)
        navTabRules = findViewById(R.id.navTabRules)
        navTabSms = findViewById(R.id.navTabSms)
        navIndicatorLive = findViewById(R.id.navIndicatorLive)
        navIndicatorStaff = findViewById(R.id.navIndicatorStaff)
        navIndicatorRules = findViewById(R.id.navIndicatorRules)
        navIndicatorSms = findViewById(R.id.navIndicatorSms)

        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        txtUpdateBannerMessage = findViewById(R.id.txtUpdateBannerMessage)
        progressUpdateDownload = findViewById(R.id.progressUpdateDownload)
        txtUpdateProgress = findViewById(R.id.txtUpdateProgress)
        btnUpdateNow = findViewById(R.id.btnUpdateNow)
        btnUpdateLater = findViewById(R.id.btnUpdateLater)
        txtSummaryAmount = findViewById(R.id.txtSummaryAmount)
        txtSummaryStatusLine = findViewById(R.id.txtSummaryStatusLine)
        txtSummaryStaff = findViewById(R.id.txtSummaryStaff)
        txtLiveForwardingHint = findViewById(R.id.txtLiveForwardingHint)
        switchLiveForwarding = findViewById(R.id.switchLiveForwarding)
        listTransactions = findViewById(R.id.listTransactions)

        inputStaffName = findViewById(R.id.inputStaffName)
        inputStaffNote = findViewById(R.id.inputStaffNote)
        inputStaffChatId = findViewById(R.id.inputStaffChatId)
        switchStaffOnDuty = findViewById(R.id.switchStaffOnDuty)
        btnAddStaff = findViewById(R.id.btnAddStaff)
        listStaff = findViewById(R.id.listStaff)

        inputNewBankId = findViewById(R.id.inputNewBankId)
        btnAddBankId = findViewById(R.id.btnAddBankId)
        listWhitelist = findViewById(R.id.listWhitelist)
        switchHideBalance = findViewById(R.id.switchHideBalance)
        switchIgnoreDebits = findViewById(R.id.switchIgnoreDebits)
        inputSimSender = findViewById(R.id.inputSimSender)
        inputSimMessage = findViewById(R.id.inputSimMessage)
        btnRunSimulation = findViewById(R.id.btnRunSimulation)
        txtSimResult = findViewById(R.id.txtSimResult)

        txtPermissionDetails = findViewById(R.id.txtPermissionDetails)
        txtLastForwardLog = findViewById(R.id.txtLastForwardLog)
        switchForwardingEnabled = findViewById(R.id.switchForwardingEnabled)
        txtForwardedQueueSummary = findViewById(R.id.txtForwardedQueueSummary)
        btnFlushWaitingNow = findViewById(R.id.btnFlushWaitingNow)
        listForwardedMessages = findViewById(R.id.listForwardedMessages)

        txtAccountConnectionInfo = findViewById(R.id.txtAccountConnectionInfo)
        btnLangEnglish = findViewById(R.id.btnLangEnglish)
        btnLangAmharic = findViewById(R.id.btnLangAmharic)
        switchHideNotifPreview = findViewById(R.id.switchHideNotifPreview)
        btnCheckForUpdates = findViewById(R.id.btnCheckForUpdates)
        txtAppVersion = findViewById(R.id.txtAppVersion)
    }

    private fun applyWindowInsets() {
        val density = resources.displayMetrics.density
        val headerHorizontalPad = (18 * density).toInt()
        val headerBottomPad = (14 * density).toInt()
        val headerExtraTopPad = (14 * density).toInt()
        val authPad = (18 * density).toInt()
        val tabPad = (16 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, windowInsets ->
            val systemBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val isImeVisible = ime.bottom > systemBars.bottom
            keyboardOpen = isImeVisible

            topAppBar.setPadding(
                headerHorizontalPad + systemBars.left,
                systemBars.top + headerExtraTopPad,
                headerHorizontalPad + systemBars.right,
                headerBottomPad
            )

            val isSignedIn = BridgeConfig.getAuthToken(this).isNotEmpty()
            bottomTabBar.visibility =
                if (isSignedIn && !isImeVisible && activeTab != Tab.SETTINGS) View.VISIBLE else View.GONE
            bottomTabBar.setPadding(
                systemBars.left,
                0,
                systemBars.right,
                systemBars.bottom
            )

            val bottomInset = maxOf(systemBars.bottom, ime.bottom)
            authContainer.setPadding(
                authPad + systemBars.left,
                authPad,
                authPad + systemBars.right,
                authPad + bottomInset
            )

            val tabBottomPad = if (isImeVisible) ime.bottom + tabPad else tabPad + systemBars.bottom
            for (sv in listOf(tabLive, tabStaff, tabRules, tabSms, tabSettings)) {
                sv.setPadding(
                    tabPad + systemBars.left,
                    tabPad,
                    tabPad + systemBars.right,
                    if (activeTab == Tab.SETTINGS || isImeVisible) tabBottomPad else tabPad
                )
            }

            if (isImeVisible) {
                scrollFocusedFieldIntoView()
            }

            windowInsets
        }
    }

    private fun setupKeyboardAutoScroll() {
        val scrollTarget: (ScrollView, View) -> Unit = { sv, target ->
            sv.postDelayed({
                val rect = Rect()
                target.getDrawingRect(rect)
                sv.offsetDescendantRectToMyCoords(target, rect)
                val extraBottom = (96 * resources.displayMetrics.density).toInt()
                sv.smoothScrollTo(0, maxOf(0, rect.bottom - sv.height + extraBottom))
            }, 180)
        }

        for (field in listOf(inputSimSender, inputSimMessage, inputNewBankId)) {
            field.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) scrollTarget(tabRules, v)
            }
        }

        for (field in listOf(inputStaffName, inputStaffNote, inputStaffChatId)) {
            field.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) scrollTarget(tabStaff, v)
            }
        }
    }

    private fun scrollFocusedFieldIntoView() {
        val focused = currentFocus ?: return
        val targetScroll = when (activeTab) {
            Tab.RULES -> tabRules
            Tab.STAFF -> tabStaff
            Tab.ALERTS -> tabSms
            Tab.SETTINGS -> tabSettings
            Tab.LIVE -> tabLive
        }
        val activeContainer = if (authContainer.visibility == View.VISIBLE) authContainer else targetScroll
        activeContainer.post {
            val rect = Rect()
            focused.getDrawingRect(rect)
            try {
                activeContainer.offsetDescendantRectToMyCoords(focused, rect)
                val extra = (64 * resources.displayMetrics.density).toInt()
                activeContainer.smoothScrollTo(0, maxOf(0, rect.bottom - activeContainer.height + extra))
            } catch (_: IllegalArgumentException) {
                // Focused view is not inside activeContainer
            }
        }
    }

    private fun updateAuthModeButtons() {
        val teal = ContextCompat.getColor(this, R.color.brand_teal)
        val white = Color.WHITE
        val slateText = ContextCompat.getColor(this, R.color.text_slate_600)
        val borderColor = ContextCompat.getColor(this, R.color.border_slate_300)

        if (isRegisterMode) {
            btnModeRegister.backgroundTintList = ColorStateList.valueOf(teal)
            btnModeRegister.setTextColor(white)
            btnModeRegister.strokeWidth = 0

            btnModeSignIn.backgroundTintList = ColorStateList.valueOf(white)
            btnModeSignIn.setTextColor(slateText)
            btnModeSignIn.strokeColor = ColorStateList.valueOf(borderColor)
            btnModeSignIn.strokeWidth = (resources.displayMetrics.density * 1).toInt()

            registerExtraFields.visibility = View.VISIBLE
            txtAuthHeading.text = getString(R.string.auth_create_title)
            btnAuthSubmit.text = getString(R.string.auth_mode_register)
        } else {
            btnModeSignIn.backgroundTintList = ColorStateList.valueOf(teal)
            btnModeSignIn.setTextColor(white)
            btnModeSignIn.strokeWidth = 0

            btnModeRegister.backgroundTintList = ColorStateList.valueOf(white)
            btnModeRegister.setTextColor(slateText)
            btnModeRegister.strokeColor = ColorStateList.valueOf(borderColor)
            btnModeRegister.strokeWidth = (resources.displayMetrics.density * 1).toInt()

            registerExtraFields.visibility = View.GONE
            txtAuthHeading.text = getString(R.string.auth_welcome_title)
            btnAuthSubmit.text = getString(R.string.auth_mode_sign_in)
        }
    }

    private fun updateLanguageButtons() {
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        val langTag = if (!currentLocales.isEmpty) {
            currentLocales[0]?.language ?: Locale.getDefault().language
        } else {
            Locale.getDefault().language
        }
        val isAmharic = langTag.equals("am", ignoreCase = true)

        val teal = ContextCompat.getColor(this, R.color.brand_teal)
        val white = Color.WHITE
        val slateText = ContextCompat.getColor(this, R.color.text_slate_600)
        val borderColor = ContextCompat.getColor(this, R.color.border_slate_300)
        val strokePx = (resources.displayMetrics.density * 1).toInt()

        if (isAmharic) {
            btnLangAmharic.backgroundTintList = ColorStateList.valueOf(teal)
            btnLangAmharic.setTextColor(white)
            btnLangAmharic.strokeWidth = 0

            btnLangEnglish.backgroundTintList = ColorStateList.valueOf(white)
            btnLangEnglish.setTextColor(slateText)
            btnLangEnglish.strokeColor = ColorStateList.valueOf(borderColor)
            btnLangEnglish.strokeWidth = strokePx
        } else {
            btnLangEnglish.backgroundTintList = ColorStateList.valueOf(teal)
            btnLangEnglish.setTextColor(white)
            btnLangEnglish.strokeWidth = 0

            btnLangAmharic.backgroundTintList = ColorStateList.valueOf(white)
            btnLangAmharic.setTextColor(slateText)
            btnLangAmharic.strokeColor = ColorStateList.valueOf(borderColor)
            btnLangAmharic.strokeWidth = strokePx
        }
    }

    private fun setupAuthListeners() {
        btnModeSignIn.setOnClickListener {
            isRegisterMode = false
            txtAuthError.visibility = View.GONE
            updateAuthModeButtons()
        }

        btnModeRegister.setOnClickListener {
            isRegisterMode = true
            txtAuthError.visibility = View.GONE
            updateAuthModeButtons()
        }

        btnAuthSubmit.setOnClickListener {
            val email = inputAuthEmail.text.toString().trim()
            val password = inputAuthPassword.text.toString()
            val serverUrl = BridgeConfig.DEFAULT_APP_URL

            if (email.isEmpty() || password.isEmpty()) {
                showAuthError(getString(R.string.auth_error_email_password))
                return@setOnClickListener
            }

            btnAuthSubmit.isEnabled = false
            txtAuthError.visibility = View.GONE

            lifecycleScope.launch {
                try {
                    val result = if (isRegisterMode) {
                        val phone = inputAuthPhone.text.toString().trim()
                        val shop = inputAuthShop.text.toString().trim()
                        if (phone.isEmpty() || shop.isEmpty()) {
                            showAuthError(getString(R.string.auth_error_phone_shop))
                            btnAuthSubmit.isEnabled = true
                            return@launch
                        }
                        ApiClient.register(serverUrl, email, phone, shop, password)
                    } else {
                        ApiClient.login(serverUrl, email, password)
                    }

                    BridgeConfig.saveSession(
                        this@MainActivity,
                        result.token,
                        result.user.id,
                        result.user.email,
                        result.user.shopName
                    )
                    inputAuthPassword.setText("")
                    showMainWorkspace()
                    loadAllWorkspaceData()
                    if (!hasReceiveSmsPermission() || !hasReadSmsPermission()) {
                        switchToTab(Tab.ALERTS)
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.auth_permission_prompt),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (ex: Exception) {
                    showAuthError(ex.message ?: getString(R.string.auth_error_sign_in))
                } finally {
                    btnAuthSubmit.isEnabled = true
                }
            }
        }
    }

    private fun setupTabListeners() {
        btnHeaderRefresh.setOnClickListener { loadAllWorkspaceData() }
        btnHeaderSettings.setOnClickListener { switchToTab(Tab.SETTINGS) }
        btnHeaderBack.setOnClickListener { switchToTab(lastContentTab) }
        navTabLive.setOnClickListener { switchToTab(Tab.LIVE) }
        navTabStaff.setOnClickListener { switchToTab(Tab.STAFF) }
        navTabRules.setOnClickListener { switchToTab(Tab.RULES) }
        navTabSms.setOnClickListener { switchToTab(Tab.ALERTS) }
        txtSummaryStatusLine.setOnClickListener { switchToTab(Tab.ALERTS) }
    }

    private fun setupStaffListeners() {
        btnAddStaff.setOnClickListener {
            val name = inputStaffName.text.toString().trim()
            val note = inputStaffNote.text.toString().trim()
            val chatId = inputStaffChatId.text.toString().trim()
            val onDuty = switchStaffOnDuty.isChecked

            if (name.isEmpty() || !Regex("^-?\\d{5,20}$").matches(chatId)) {
                Toast.makeText(
                    this,
                    getString(R.string.staff_validation_error),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            inputStaffName.setText("")
            inputStaffNote.setText("")
            inputStaffChatId.setText("")
            addStaffOnlineOrQueue(name, note, chatId, onDuty)
        }
    }

    private fun addStaffOnlineOrQueue(
        name: String,
        phoneNote: String,
        telegramChatId: String,
        isOnDuty: Boolean
    ) {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val staffMeta = LocalDeviceStore.getStaffSyncMeta(this, ownerId)

        val optimisticPerson = SalespersonItem(
            id = "sp_${System.currentTimeMillis()}_${Random.nextInt(1000, 9999)}",
            name = name,
            phoneNote = phoneNote,
            telegramChatId = telegramChatId,
            isOnDuty = isOnDuty,
            createdAt = nowIsoString()
        )
        val nextLocal = currentStaff + optimisticPerson
        currentStaff = nextLocal
        renderStaffList()

        if (staffMeta.pendingSync) {
            persistStaffAndSync(nextLocal)
            return
        }

        lifecycleScope.launch {
            try {
                val (created, synced, _) = ApiClient.createSalesperson(
                    baseUrl,
                    token,
                    name,
                    phoneNote,
                    telegramChatId,
                    isOnDuty
                )
                val latestList = try {
                    ApiClient.fetchSalespeople(baseUrl, token)
                } catch (_: Exception) {
                    currentStaff.map { if (it.id == optimisticPerson.id) created else it }
                }
                currentStaff = latestList
                LocalDeviceStore.saveSalespeople(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    list = latestList,
                    pendingSync = !synced,
                    statusMessage = getString(R.string.sync_synced),
                    syncedAt = if (synced) nowIsoString() else null
                )
                if (!synced) SheetSyncWorker.enqueue(this@MainActivity)
                renderStaffList()
            } catch (ex: Exception) {
                if (ex is ApiException && ex.statusCode in 400..499) {
                    if (ex.statusCode == 401) {
                        handleApiError(ex)
                    } else {
                        currentStaff = currentStaff.filterNot { it.id == optimisticPerson.id }
                        renderStaffList()
                        Toast.makeText(
                            this@MainActivity,
                            ex.message ?: getString(R.string.staff_add_error),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    LocalDeviceStore.saveSalespeople(
                        context = this@MainActivity,
                        ownerId = ownerId,
                        list = nextLocal,
                        pendingSync = true,
                        statusMessage = getString(R.string.sync_queued)
                    )
                    SheetSyncWorker.enqueue(this@MainActivity)
                    renderStaffList()
                }
            }
        }
    }

    private fun toggleStaffDutyOnlineOrQueue(personId: String, checked: Boolean) {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val staffMeta = LocalDeviceStore.getStaffSyncMeta(this, ownerId)

        val nextLocal = currentStaff.map {
            if (it.id == personId) it.copy(isOnDuty = checked) else it
        }
        currentStaff = nextLocal
        renderStaffList()

        if (staffMeta.pendingSync) {
            persistStaffAndSync(nextLocal)
            return
        }

        lifecycleScope.launch {
            try {
                val (synced, _) = ApiClient.updateSalespersonDuty(baseUrl, token, personId, checked)
                val latestList = try {
                    ApiClient.fetchSalespeople(baseUrl, token)
                } catch (_: Exception) {
                    nextLocal
                }
                currentStaff = latestList
                LocalDeviceStore.saveSalespeople(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    list = latestList,
                    pendingSync = !synced,
                    statusMessage = getString(R.string.sync_synced),
                    syncedAt = if (synced) nowIsoString() else null
                )
                if (!synced) SheetSyncWorker.enqueue(this@MainActivity)
                renderStaffList()
            } catch (ex: Exception) {
                if (ex is ApiException && ex.statusCode == 401) {
                    handleApiError(ex)
                } else {
                    LocalDeviceStore.saveSalespeople(
                        context = this@MainActivity,
                        ownerId = ownerId,
                        list = nextLocal,
                        pendingSync = true,
                        statusMessage = getString(R.string.sync_queued)
                    )
                    SheetSyncWorker.enqueue(this@MainActivity)
                    renderStaffList()
                }
            }
        }
    }

    private fun deleteStaffOnlineOrQueue(personId: String) {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val staffMeta = LocalDeviceStore.getStaffSyncMeta(this, ownerId)

        val remaining = currentStaff.filterNot { it.id == personId }
        currentStaff = remaining
        renderStaffList()

        if (staffMeta.pendingSync) {
            persistStaffAndSync(remaining)
            return
        }

        lifecycleScope.launch {
            try {
                val (synced, _) = ApiClient.deleteSalesperson(baseUrl, token, personId)
                val latestList = try {
                    ApiClient.fetchSalespeople(baseUrl, token)
                } catch (_: Exception) {
                    remaining
                }
                currentStaff = latestList
                LocalDeviceStore.saveSalespeople(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    list = latestList,
                    pendingSync = !synced,
                    statusMessage = getString(R.string.sync_synced),
                    syncedAt = if (synced) nowIsoString() else null
                )
                if (!synced) SheetSyncWorker.enqueue(this@MainActivity)
                renderStaffList()
            } catch (ex: Exception) {
                if (ex is ApiException && ex.statusCode == 401) {
                    handleApiError(ex)
                } else {
                    LocalDeviceStore.saveSalespeople(
                        context = this@MainActivity,
                        ownerId = ownerId,
                        list = remaining,
                        pendingSync = true,
                        statusMessage = getString(R.string.sync_queued)
                    )
                    SheetSyncWorker.enqueue(this@MainActivity)
                    renderStaffList()
                }
            }
        }
    }

    private fun persistStaffAndSync(nextList: List<SalespersonItem>) {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL

        currentStaff = nextList
        LocalDeviceStore.saveSalespeople(
            context = this,
            ownerId = ownerId,
            list = nextList,
            pendingSync = true,
            statusMessage = getString(R.string.sync_in_progress)
        )
        renderStaffList()

        lifecycleScope.launch {
            try {
                val (syncedList, synced, sheetMsg) = ApiClient.syncSalespeople(baseUrl, token, nextList)
                currentStaff = syncedList
                LocalDeviceStore.saveSalespeople(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    list = syncedList,
                    pendingSync = !synced,
                    statusMessage = sheetMsg ?: getString(R.string.sync_synced),
                    syncedAt = if (synced) nowIsoString() else null
                )
                if (!synced) {
                    SheetSyncWorker.enqueue(this@MainActivity)
                }
                renderStaffList()
            } catch (ex: Exception) {
                if (ex is ApiException && ex.statusCode == 401) {
                    handleApiError(ex)
                } else {
                    LocalDeviceStore.saveSalespeople(
                        context = this@MainActivity,
                        ownerId = ownerId,
                        list = nextList,
                        pendingSync = true,
                        statusMessage = getString(R.string.sync_queued)
                    )
                    SheetSyncWorker.enqueue(this@MainActivity)
                    renderStaffList()
                }
            }
        }
    }

    private fun setupRulesListeners() {
        btnAddBankId.setOnClickListener {
            val cleanId = inputNewBankId.text.toString().trim()
            val settings = currentSettings ?: OwnerSettings(
                bankWhitelist = emptyList(),
                hideAccountBalance = true,
                ignoreDebitsAndOtps = true,
                webhookApiKey = BridgeConfig.getApiKey(this),
                hasBotToken = false,
                botTokenMasked = "",
                botUsername = null,
                botTokenLockedByEnv = false
            )
            if (cleanId.isEmpty()) return@setOnClickListener
            if (settings.bankWhitelist.any { it.equals(cleanId, ignoreCase = true) }) {
                Toast.makeText(
                    this,
                    getString(R.string.rules_bank_exists, cleanId),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            val nextList = settings.bankWhitelist + cleanId
            val arr = JSONArray()
            nextList.forEach { arr.put(it) }
            inputNewBankId.setText("")
            updateSettingsPatch(
                patch = JSONObject().put("bankWhitelist", arr),
                optimistic = settings.copy(bankWhitelist = nextList)
            )
        }

        switchHideBalance.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                val updated = currentSettings?.copy(hideAccountBalance = isChecked)
                updateSettingsPatch(JSONObject().put("hideAccountBalance", isChecked), updated)
            }
        }

        switchIgnoreDebits.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                val updated = currentSettings?.copy(ignoreDebitsAndOtps = isChecked)
                updateSettingsPatch(JSONObject().put("ignoreDebitsAndOtps", isChecked), updated)
            }
        }

        btnRunSimulation.setOnClickListener {
            val sender = inputSimSender.text.toString().trim()
            val msg = inputSimMessage.text.toString().trim()
            if (sender.isEmpty() || msg.isEmpty()) {
                Toast.makeText(
                    this,
                    getString(R.string.rules_test_missing),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val token = BridgeConfig.getAuthToken(this)
            val baseUrl = BridgeConfig.DEFAULT_APP_URL
            btnRunSimulation.isEnabled = false
            lifecycleScope.launch {
                try {
                    val outcome = ApiClient.simulateSms(
                        baseUrl,
                        token,
                        sender,
                        msg,
                        nowIsoString()
                    )
                    txtSimResult.text = outcome
                    txtSimResult.visibility = View.VISIBLE
                    loadTransactionsOnly()
                } catch (ex: Exception) {
                    handleApiError(ex)
                } finally {
                    btnRunSimulation.isEnabled = true
                }
            }
        }
    }

    private fun updateSettingsPatch(
        patch: JSONObject,
        optimistic: OwnerSettings? = null
    ) {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL

        if (optimistic != null) {
            currentSettings = optimistic
            LocalDeviceStore.saveSettings(
                context = this,
                ownerId = ownerId,
                settings = optimistic,
                pendingSync = true,
                statusMessage = getString(R.string.sync_in_progress)
            )
            renderSettingsViews()
        }

        lifecycleScope.launch {
            try {
                val (updated, synced, syncMsg) = ApiClient.updateSettings(baseUrl, token, patch)
                currentSettings = updated
                LocalDeviceStore.saveSettings(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    settings = updated,
                    pendingSync = !synced,
                    statusMessage = syncMsg ?: getString(R.string.sync_synced),
                    syncedAt = if (synced) nowIsoString() else null
                )
                if (!synced) {
                    SheetSyncWorker.enqueue(this@MainActivity)
                }
                renderSettingsViews()
            } catch (ex: Exception) {
                if (ex is ApiException && ex.statusCode == 401) {
                    handleApiError(ex)
                } else if (optimistic != null) {
                    LocalDeviceStore.saveSettings(
                        context = this@MainActivity,
                        ownerId = ownerId,
                        settings = optimistic,
                        pendingSync = true,
                        statusMessage = getString(R.string.sync_queued)
                    )
                    SheetSyncWorker.enqueue(this@MainActivity)
                    renderSettingsViews()
                } else {
                    handleApiError(ex)
                }
            }
        }
    }

    private fun setupAlertsListeners() {
        findViewById<MaterialButton>(R.id.btnGrantPermissions).setOnClickListener {
            requestRequiredPermissions()
        }

        findViewById<MaterialButton>(R.id.btnBatteryUnrestricted).setOnClickListener {
            requestBatteryExemption()
        }

        findViewById<MaterialButton>(R.id.btnAutostartSettings).setOnClickListener {
            openAutostartSettings()
        }

        switchLiveForwarding.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingForwardingToggle) {
                setForwardingEnabledFromUi(isChecked)
            }
        }

        switchForwardingEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingForwardingToggle) {
                setForwardingEnabledFromUi(isChecked)
            }
        }

        findViewById<MaterialButton>(R.id.btnTestForward).setOnClickListener {
            enqueueTestForward()
        }
    }

    private fun setForwardingEnabledFromUi(enabled: Boolean) {
        BridgeConfig.setForwardingEnabled(this, enabled)
        if (enabled) {
            // Skip texts that arrived while manually paused so enabling never floods old alerts
            BridgeConfig.setLastInboxScanAt(this, System.currentTimeMillis())
            MonitorService.startIfEligible(this)
            val ownerId = currentOwnerKey()
            if (LocalDeviceStore.loadPendingForwardedMessages(this, ownerId).isNotEmpty()) {
                SmsForwardWorker.enqueueFlush(this, forceNow = true)
            }
            Toast.makeText(this, getString(R.string.forwarding_enabled_toast), Toast.LENGTH_SHORT).show()
        } else {
            MonitorService.stop(this)
            SmsForwardWorker.cancelPendingFlush(this)
            BridgeConfig.recordForwardResult(
                this,
                getString(R.string.sms_paused_log),
                DeviceTime.nowLocalIso()
            )
            Toast.makeText(this, getString(R.string.forwarding_disabled_toast), Toast.LENGTH_SHORT).show()
        }
        syncForwardingToggleUi()
        refreshAlertsViews()
        LocalDeviceStore.loadTransactions(this, currentOwnerKey())?.let { localTx ->
            renderTransactions(localTx)
        } ?: updateLivePausedStatusFallback()
    }

    private fun syncForwardingToggleUi() {
        val enabled = BridgeConfig.isForwardingEnabled(this)
        updatingForwardingToggle = true
        try {
            switchLiveForwarding.isChecked = enabled
            switchForwardingEnabled.isChecked = enabled
        } finally {
            updatingForwardingToggle = false
        }
        txtLiveForwardingHint.text = if (enabled) {
            getString(R.string.live_forwarding_on)
        } else {
            getString(R.string.live_forwarding_off)
        }
        txtLiveForwardingHint.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) R.color.text_slate_600 else R.color.status_amber
            )
        )
    }

    private fun updateLivePausedStatusFallback() {
        if (!BridgeConfig.isForwardingEnabled(this)) {
            txtSummaryStatusLine.text = getString(R.string.live_status_paused)
            txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
        }
    }

    private fun setupSettingsListeners() {
        findViewById<MaterialButton>(R.id.btnTestTelegram).setOnClickListener {
            val token = BridgeConfig.getAuthToken(this)
            val baseUrl = BridgeConfig.DEFAULT_APP_URL
            lifecycleScope.launch {
                try {
                    val msg = ApiClient.testTelegram(baseUrl, token, sendTestPing = true)
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                } catch (ex: Exception) {
                    handleApiError(ex)
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnRotateApiKey).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_reset_connection_title)
                .setMessage(R.string.dialog_reset_connection_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_reset_connection_confirm) { _, _ ->
                    resetConnectionKey()
                }
                .show()
        }

        btnLangEnglish.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }

        btnLangAmharic.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("am"))
        }

        switchHideNotifPreview.isChecked = BridgeConfig.isHideNotificationPreview(this)
        switchHideNotifPreview.setOnCheckedChangeListener { _, isChecked ->
            BridgeConfig.setHideNotificationPreview(this, isChecked)
        }

        findViewById<MaterialButton>(R.id.btnClearHistory).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_clear_history_title)
                .setMessage(R.string.dialog_clear_history_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_clear_history_confirm) { _, _ ->
                    val removed = LocalDeviceStore.clearCompletedForwardedHistory(
                        this,
                        currentOwnerKey()
                    )
                    renderForwardedMessages()
                    val msg = if (removed > 0) {
                        getString(R.string.settings_clear_history_done, removed)
                    } else {
                        getString(R.string.settings_clear_history_empty)
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        btnUpdateNow.setOnClickListener {
            val info = currentUpdateInfo
                ?: AppUpdateChecker.getCachedUpdate(this)
                ?: AppUpdateInfo(
                    updateAvailable = true,
                    releaseId = "manual",
                    versionLabel = "",
                    downloadUrl = AppUpdateChecker.FALLBACK_DOWNLOAD_URL
                )
            startInAppUpdateDownload(info)
        }

        btnUpdateLater.setOnClickListener {
            currentUpdateInfo?.let { info ->
                AppUpdateChecker.dismissBanner(this, info.releaseId)
            }
            cardUpdateBanner.visibility = View.GONE
        }

        btnCheckForUpdates.setOnClickListener {
            checkForAppUpdate(force = true)
        }

        txtAppVersion.text = getString(
            R.string.settings_app_version,
            AppUpdateChecker.getInstalledVersionName(this)
        )

        findViewById<MaterialButton>(R.id.btnSignOut).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_sign_out_title)
                .setMessage(R.string.dialog_sign_out_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_sign_out_confirm) { _, _ ->
                    performSignOut()
                }
                .show()
        }
    }

    private fun resetConnectionKey() {
        val ownerId = currentOwnerKey()
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        lifecycleScope.launch {
            try {
                val updated = ApiClient.regenerateWebhookKey(baseUrl, token)
                currentSettings = updated
                BridgeConfig.saveWebhookConfig(
                    this@MainActivity,
                    "$baseUrl/api/webhook/sms",
                    updated.webhookApiKey
                )
                LocalDeviceStore.saveSettings(
                    context = this@MainActivity,
                    ownerId = ownerId,
                    settings = updated,
                    pendingSync = false,
                    statusMessage = LocalDeviceStore.getRulesSyncMeta(this@MainActivity, ownerId).statusMessage
                )
                renderSettingsViews()
                refreshAlertsViews()
                if (BridgeConfig.isForwardingEnabled(this@MainActivity) &&
                    LocalDeviceStore.loadPendingForwardedMessages(this@MainActivity, ownerId).isNotEmpty()
                ) {
                    SmsForwardWorker.enqueueFlush(this@MainActivity, forceNow = true)
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.settings_reset_success),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (ex: Exception) {
                handleApiError(ex)
            }
        }
    }

    private fun performSignOut() {
        MonitorService.stop(this)
        val ownerId = currentOwnerKey()
        LocalDeviceStore.clearOwnerCache(this, ownerId)
        BridgeConfig.clearSession(this)
        currentSettings = null
        currentStaff = emptyList()
        activeTab = Tab.LIVE
        lastContentTab = Tab.LIVE
        showAuthScreen()
    }

    private fun showAuthError(msg: String) {
        txtAuthError.text = msg
        txtAuthError.visibility = View.VISIBLE
    }

    private fun showAuthScreen() {
        authContainer.visibility = View.VISIBLE
        mainContainer.visibility = View.GONE
        bottomTabBar.visibility = View.GONE
        btnHeaderBack.visibility = View.GONE
        btnHeaderRefresh.visibility = View.GONE
        btnHeaderSettings.visibility = View.GONE
        txtHeaderSubtitle.text = getString(R.string.header_subtitle_default)
    }

    private fun showMainWorkspace() {
        authContainer.visibility = View.GONE
        mainContainer.visibility = View.VISIBLE
        MonitorService.startIfEligible(this)
        switchToTab(activeTab)
        refreshAlertsViews()
    }

    private fun switchToTab(tab: Tab) {
        activeTab = tab
        val inSettings = tab == Tab.SETTINGS
        if (!inSettings) {
            lastContentTab = tab
        }

        tabLive.visibility = if (tab == Tab.LIVE) View.VISIBLE else View.GONE
        tabStaff.visibility = if (tab == Tab.STAFF) View.VISIBLE else View.GONE
        tabRules.visibility = if (tab == Tab.RULES) View.VISIBLE else View.GONE
        tabSms.visibility = if (tab == Tab.ALERTS) View.VISIBLE else View.GONE
        tabSettings.visibility = if (inSettings) View.VISIBLE else View.GONE

        btnHeaderBack.visibility = if (inSettings) View.VISIBLE else View.GONE
        btnHeaderRefresh.visibility = if (inSettings) View.GONE else View.VISIBLE
        btnHeaderSettings.visibility = if (inSettings) View.GONE else View.VISIBLE
        bottomTabBar.visibility = if (!inSettings && !keyboardOpen) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.brand_teal)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_slate_500)

        val tabMap = listOf(
            Triple(navTabLive, navIndicatorLive, Tab.LIVE),
            Triple(navTabStaff, navIndicatorStaff, Tab.STAFF),
            Triple(navTabRules, navIndicatorRules, Tab.RULES),
            Triple(navTabSms, navIndicatorSms, Tab.ALERTS)
        )
        for ((btn, indicator, t) in tabMap) {
            val isActive = t == tab
            btn.setTextColor(if (isActive) activeColor else inactiveColor)
            btn.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
            indicator.visibility = if (isActive) View.VISIBLE else View.INVISIBLE
        }

        updateHeaderSubtitle()
        if (tab == Tab.ALERTS) {
            refreshAlertsViews()
        } else if (inSettings) {
            updateLanguageButtons()
            renderSettingsViews()
        }
    }

    private fun updateHeaderSubtitle() {
        if (BridgeConfig.getAuthToken(this).isEmpty()) {
            txtHeaderSubtitle.text = getString(R.string.header_subtitle_default)
            return
        }
        if (activeTab == Tab.SETTINGS) {
            txtHeaderSubtitle.text = getString(R.string.header_settings_subtitle)
            return
        }
        val shop = BridgeConfig.getShopName(this).ifEmpty { BridgeConfig.getUserEmail(this) }
        val smsReady = hasReceiveSmsPermission() && hasReadSmsPermission()
        val configured = BridgeConfig.isConfigured(this)
        val enabled = BridgeConfig.isForwardingEnabled(this)
        txtHeaderSubtitle.text = when {
            !enabled -> getString(R.string.header_status_paused, shop)
            smsReady && configured -> getString(R.string.header_status_active, shop)
            else -> getString(R.string.header_status_setup, shop)
        }
    }

    private fun loadAllWorkspaceData(silent: Boolean = false) {
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val ownerId = currentOwnerKey()
        if (token.isEmpty()) return

        // 1. Hydrate immediately from encrypted local storage (works offline)
        LocalDeviceStore.loadSettings(this, ownerId)?.let { localSettings ->
            currentSettings = localSettings
            renderSettingsViews()
        }
        if (LocalDeviceStore.hasSavedSalespeople(this, ownerId)) {
            currentStaff = LocalDeviceStore.loadSalespeople(this, ownerId)
            renderStaffList()
        }
        LocalDeviceStore.loadTransactions(this, ownerId)?.let { localTx ->
            renderTransactions(localTx)
        }

        // 2. Pull latest from server / Google Sheets unless this phone has unsynced edits
        lifecycleScope.launch {
            try {
                val rulesMeta = LocalDeviceStore.getRulesSyncMeta(this@MainActivity, ownerId)
                val localSettings = LocalDeviceStore.loadSettings(this@MainActivity, ownerId)

                val syncedSettings: OwnerSettings = if (rulesMeta.pendingSync && localSettings != null) {
                    val wlArr = JSONArray()
                    localSettings.bankWhitelist.forEach { wlArr.put(it) }
                    val patch = JSONObject()
                        .put("bankWhitelist", wlArr)
                        .put("hideAccountBalance", localSettings.hideAccountBalance)
                        .put("ignoreDebitsAndOtps", localSettings.ignoreDebitsAndOtps)
                    val (updated, synced, msg) = ApiClient.updateSettings(baseUrl, token, patch)
                    LocalDeviceStore.saveSettings(
                        this@MainActivity,
                        ownerId,
                        updated,
                        pendingSync = !synced,
                        statusMessage = msg ?: getString(R.string.sync_synced),
                        syncedAt = if (synced) nowIsoString() else null
                    )
                    updated
                } else {
                    val remote = ApiClient.fetchSettings(baseUrl, token)
                    LocalDeviceStore.saveSettings(
                        this@MainActivity,
                        ownerId,
                        remote,
                        pendingSync = false,
                        statusMessage = getString(R.string.sync_synced),
                        syncedAt = nowIsoString()
                    )
                    remote
                }

                currentSettings = syncedSettings
                BridgeConfig.saveWebhookConfig(
                    this@MainActivity,
                    "$baseUrl/api/webhook/sms",
                    syncedSettings.webhookApiKey
                )
                renderSettingsViews()
                refreshAlertsViews()
                if (BridgeConfig.isForwardingEnabled(this@MainActivity) &&
                    LocalDeviceStore.loadPendingForwardedMessages(this@MainActivity, ownerId).isNotEmpty()
                ) {
                    SmsForwardWorker.enqueueFlush(this@MainActivity, forceNow = true)
                }

                val staffMeta = LocalDeviceStore.getStaffSyncMeta(this@MainActivity, ownerId)
                if (staffMeta.pendingSync && LocalDeviceStore.hasSavedSalespeople(this@MainActivity, ownerId)) {
                    val localStaff = LocalDeviceStore.loadSalespeople(this@MainActivity, ownerId)
                    val (syncedList, synced, sheetMsg) = ApiClient.syncSalespeople(baseUrl, token, localStaff)
                    currentStaff = syncedList
                    LocalDeviceStore.saveSalespeople(
                        this@MainActivity,
                        ownerId,
                        syncedList,
                        pendingSync = !synced,
                        statusMessage = sheetMsg ?: getString(R.string.sync_synced),
                        syncedAt = if (synced) nowIsoString() else null
                    )
                } else {
                    val remoteStaff = ApiClient.fetchSalespeople(baseUrl, token)
                    currentStaff = remoteStaff
                    LocalDeviceStore.saveSalespeople(
                        this@MainActivity,
                        ownerId,
                        remoteStaff,
                        pendingSync = false,
                        statusMessage = getString(R.string.sync_synced),
                        syncedAt = nowIsoString()
                    )
                }
                renderStaffList()

                val txPayload = ApiClient.fetchTransactions(baseUrl, token)
                LocalDeviceStore.saveTransactions(this@MainActivity, ownerId, txPayload)
                renderTransactions(txPayload)
            } catch (ex: Exception) {
                if (!silent) {
                    handleApiError(ex)
                }
            }
        }
    }

    private fun loadTransactionsOnly() {
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val ownerId = currentOwnerKey()
        if (token.isEmpty()) return

        lifecycleScope.launch {
            try {
                val txPayload = ApiClient.fetchTransactions(baseUrl, token)
                LocalDeviceStore.saveTransactions(this@MainActivity, ownerId, txPayload)
                renderTransactions(txPayload)
            } catch (ex: Exception) {
                handleApiError(ex)
            }
        }
    }

    private fun localizedTxStatus(status: String): String = when {
        status.equals("Sent", ignoreCase = true) -> getString(R.string.status_sent)
        status.equals("Pending", ignoreCase = true) -> getString(R.string.status_pending)
        status.equals("Failed", ignoreCase = true) -> getString(R.string.status_failed)
        status.equals("Blocked", ignoreCase = true) -> getString(R.string.status_blocked)
        else -> getString(R.string.status_ignored)
    }

    private fun renderTransactions(payload: TransactionsPayload) {
        val fmt = NumberFormat.getNumberInstance(Locale.US).apply {
            maximumFractionDigits = 2
        }
        txtSummaryAmount.text = getString(R.string.live_amount_value, fmt.format(payload.stats.totalVerifiedToday))

        val ownerId = currentOwnerKey()
        val localRecords = LocalDeviceStore.loadForwardedMessages(this, ownerId)
        val localPending = localRecords.count { it.status.equals("Pending", ignoreCase = true) }
        val localFailed = localRecords.count { it.status.equals("Failed", ignoreCase = true) }
        val totalFailed = maxOf(payload.stats.todayFailedCount, localFailed)

        val forwardingEnabled = BridgeConfig.isForwardingEnabled(this)
        syncForwardingToggleUi()

        when {
            !forwardingEnabled -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_paused)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
            }
            totalFailed == 1 -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_failed_one)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            }
            totalFailed > 1 -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_failed_many, totalFailed)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            }
            localPending == 1 -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_pending_one)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
            }
            localPending > 1 -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_pending_many, localPending)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
            }
            payload.stats.todaySentCount > 0 || payload.stats.sentCount > 0 -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_all_delivered)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            }
            else -> {
                txtSummaryStatusLine.text = getString(R.string.live_status_waiting)
                txtSummaryStatusLine.setTextColor(ContextCompat.getColor(this, R.color.text_slate_600))
            }
        }

        txtSummaryStaff.text = if (payload.stats.activeStaffNames.isEmpty()) {
            getString(R.string.live_staff_none)
        } else {
            getString(R.string.live_staff_list, payload.stats.activeStaffNames.joinToString(", "))
        }

        listTransactions.removeAllViews()
        if (payload.transactions.isEmpty()) {
            listTransactions.background = null
            listTransactions.addView(makeEmptyCard(getString(R.string.live_empty)))
            return
        }

        listTransactions.background = ContextCompat.getDrawable(this, R.drawable.bg_card_surface)
        val token = BridgeConfig.getAuthToken(this)
        val baseUrl = BridgeConfig.DEFAULT_APP_URL
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (14 * density).toInt()
        val items = payload.transactions.take(40)

        for ((index, tx) in items.withIndex()) {
            if (index > 0) {
                val divider = View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(context, R.color.border_slate_200))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1 * density).toInt().coerceAtLeast(1)
                    )
                }
                listTransactions.addView(divider)
            }

            val rowContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val title = TextView(this).apply {
                text = "${tx.bankName.ifEmpty { tx.bankSenderId }} · ${tx.amountFormatted}"
                textSize = 14f
                fontFeatureSettings = "tnum"
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val statusLabel = TextView(this).apply {
                text = localizedTxStatus(tx.status)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                val statusColor = when (tx.status) {
                    "Sent" -> ContextCompat.getColor(context, R.color.status_green)
                    "Failed" -> ContextCompat.getColor(context, R.color.status_red)
                    else -> ContextCompat.getColor(context, R.color.text_slate_500)
                }
                setTextColor(statusColor)
            }

            topRow.addView(title)
            topRow.addView(statusLabel)

            val localTimeText = DeviceTime.formatDisplayDateTime(tx.timestamp)
            val meta = TextView(this).apply {
                text = getString(
                    R.string.live_tx_meta,
                    tx.customerSender,
                    tx.referenceId,
                    localTimeText,
                    tx.assignedSalespersonName,
                    tx.statusReason
                )
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_600))
                setLineSpacing(0f, 1.25f)
                setPadding(0, (5 * density).toInt(), 0, 0)
            }

            rowContainer.addView(topRow)
            rowContainer.addView(meta)

            if (tx.status == "Failed" || tx.status == "Sent") {
                val resendBtn = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = getString(R.string.live_resend_button)
                    textSize = 12f
                    isAllCaps = false
                    cornerRadius = (8 * density).toInt()
                    strokeColor = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.border_slate_200)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (38 * density).toInt()
                    ).apply { topMargin = (8 * density).toInt() }
                    setOnClickListener {
                        isEnabled = false
                        lifecycleScope.launch {
                            try {
                                ApiClient.resendTransaction(baseUrl, token, tx.id)
                                Toast.makeText(
                                    this@MainActivity,
                                    getString(R.string.live_resent_toast),
                                    Toast.LENGTH_SHORT
                                ).show()
                                loadTransactionsOnly()
                            } catch (ex: Exception) {
                                handleApiError(ex)
                            } finally {
                                isEnabled = true
                            }
                        }
                    }
                }
                rowContainer.addView(resendBtn)
            }

            listTransactions.addView(rowContainer)
        }
    }

    private fun renderStaffList() {
        listStaff.removeAllViews()
        if (currentStaff.isEmpty()) {
            listStaff.addView(makeEmptyCard(getString(R.string.staff_empty)))
            return
        }

        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (14 * density).toInt()

        for (person in currentStaff) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(context, R.drawable.bg_card_surface)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (12 * density).toInt() }
            }

            val nameView = TextView(this).apply {
                text = person.name
                textSize = 15f
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                setTypeface(null, Typeface.BOLD)
            }
            val detailView = TextView(this).apply {
                text = if (person.phoneNote.isNotEmpty()) {
                    getString(R.string.staff_chat_id_note_line, person.telegramChatId, person.phoneNote)
                } else {
                    getString(R.string.staff_chat_id_line, person.telegramChatId)
                }
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_600))
                setPadding(0, (4 * density).toInt(), 0, (10 * density).toInt())
            }

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val dutySwitch = MaterialSwitch(this).apply {
                text = if (person.isOnDuty) {
                    getString(R.string.staff_on_duty)
                } else {
                    getString(R.string.staff_off_duty)
                }
                isChecked = person.isOnDuty
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnCheckedChangeListener { _, checked ->
                    toggleStaffDutyOnlineOrQueue(person.id, checked)
                }
            }

            val deleteBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.borderlessButtonStyle
            ).apply {
                text = getString(R.string.staff_delete)
                textSize = 12f
                isAllCaps = false
                setTextColor(ContextCompat.getColor(context, R.color.status_red))
                setOnClickListener {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.dialog_delete_staff_title)
                        .setMessage(getString(R.string.dialog_delete_staff_message, person.name))
                        .setNegativeButton(R.string.dialog_cancel, null)
                        .setPositiveButton(R.string.dialog_delete_staff_confirm) { _, _ ->
                            deleteStaffOnlineOrQueue(person.id)
                        }
                        .show()
                }
            }

            actionsRow.addView(dutySwitch)
            actionsRow.addView(deleteBtn)
            card.addView(nameView)
            card.addView(detailView)
            card.addView(actionsRow)
            listStaff.addView(card)
        }
    }

    private fun renderSettingsViews() {
        val settings = currentSettings
        if (settings != null) {
            suppressSwitchCallbacks = true
            switchHideBalance.isChecked = settings.hideAccountBalance
            switchIgnoreDebits.isChecked = settings.ignoreDebitsAndOtps
            suppressSwitchCallbacks = false

            val density = resources.displayMetrics.density
            listWhitelist.removeAllViews()
            if (settings.bankWhitelist.isEmpty()) {
                listWhitelist.addView(makeEmptyNote(getString(R.string.rules_banks_empty)))
            } else {
                for (senderId in settings.bankWhitelist) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        background = ContextCompat.getDrawable(context, R.drawable.bg_soft_tint)
                        setPadding((12 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (8 * density).toInt() }
                    }
                    val label = TextView(this).apply {
                        text = senderId
                        textSize = 13f
                        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val removeBtn = MaterialButton(
                        this,
                        null,
                        com.google.android.material.R.attr.borderlessButtonStyle
                    ).apply {
                        text = getString(R.string.rules_remove)
                        textSize = 12f
                        isAllCaps = false
                        setTextColor(ContextCompat.getColor(context, R.color.status_red))
                        setOnClickListener {
                            MaterialAlertDialogBuilder(this@MainActivity)
                                .setTitle(R.string.dialog_remove_bank_title)
                                .setMessage(getString(R.string.dialog_remove_bank_message, senderId))
                                .setNegativeButton(R.string.dialog_cancel, null)
                                .setPositiveButton(R.string.dialog_remove_bank_confirm) { _, _ ->
                                    val remaining = settings.bankWhitelist.filterNot { it == senderId }
                                    val arr = JSONArray()
                                    remaining.forEach { arr.put(it) }
                                    updateSettingsPatch(
                                        patch = JSONObject().put("bankWhitelist", arr),
                                        optimistic = settings.copy(bankWhitelist = remaining)
                                    )
                                }
                                .show()
                        }
                    }
                    row.addView(label)
                    row.addView(removeBtn)
                    listWhitelist.addView(row)
                }
            }
        }

        val connectionLabel = if (settings != null && settings.webhookApiKey.length > 8) {
            getString(R.string.settings_connected_masked, "••••${settings.webhookApiKey.takeLast(6)}")
        } else if (BridgeConfig.isConfigured(this)) {
            getString(R.string.settings_connected_yes)
        } else {
            getString(R.string.perm_connection_pending)
        }

        val botInfo = if (settings != null && settings.hasBotToken) {
            "@${settings.botUsername ?: "bot"}"
        } else {
            getString(R.string.settings_bot_missing)
        }

        txtAccountConnectionInfo.text = getString(
            R.string.settings_account_info,
            BridgeConfig.getShopName(this),
            BridgeConfig.getUserEmail(this),
            connectionLabel,
            botInfo
        )
    }

    private fun refreshAlertsViews() {
        val configured = BridgeConfig.isConfigured(this)
        val batteryFree = isBatteryUnrestricted()

        syncForwardingToggleUi()

        txtPermissionDetails.text = getString(
            R.string.perm_details_format,
            if (hasReceiveSmsPermission()) getString(R.string.perm_granted) else getString(R.string.perm_missing),
            if (hasReadSmsPermission()) getString(R.string.perm_granted) else getString(R.string.perm_missing),
            if (hasNotificationPermission()) getString(R.string.perm_granted) else getString(R.string.perm_optional_missing),
            if (batteryFree) getString(R.string.perm_battery_ok) else getString(R.string.perm_battery_limited),
            getString(R.string.perm_storage_protected),
            if (configured) getString(R.string.perm_connection_active) else getString(R.string.perm_connection_pending),
            if (MonitorService.isRunning) getString(R.string.perm_monitor_running) else getString(R.string.perm_monitor_paused)
        )

        val lastAt = BridgeConfig.getLastAt(this)
        val lastSuccessAt = BridgeConfig.getLastSuccessAt(this)
        val consecutiveFailures = BridgeConfig.getConsecutiveFailures(this)
        val healthBadge = when {
            consecutiveFailures >= 3 -> getString(R.string.alerts_health_attention, consecutiveFailures)
            consecutiveFailures > 0 -> getString(R.string.alerts_health_retrying, consecutiveFailures)
            lastSuccessAt.isNotEmpty() -> getString(R.string.alerts_health_healthy)
            else -> getString(R.string.alerts_health_standby)
        }
        txtLastForwardLog.text = buildString {
            append(getString(R.string.alerts_log_format, healthBadge, BridgeConfig.getLastStatus(this@MainActivity)))
            if (lastAt.isNotEmpty()) {
                append("\n")
                append(getString(R.string.alerts_log_last_event, DeviceTime.formatDisplayDateTime(lastAt)))
            }
            if (lastSuccessAt.isNotEmpty()) {
                append("\n")
                append(getString(R.string.alerts_log_last_delivered, DeviceTime.formatDisplayDateTime(lastSuccessAt)))
            }
        }

        updateHeaderSubtitle()
        renderForwardedMessages()
    }

    private fun renderForwardedMessages() {
        val ownerId = currentOwnerKey()
        val records = LocalDeviceStore.loadForwardedMessages(this, ownerId)
        val pendingRecords = records.filter { it.status.equals("Pending", ignoreCase = true) }
        val pendingCount = pendingRecords.size
        val sentCount = records.count { it.status.equals("Sent", ignoreCase = true) }
        val failedCount = records.count { it.status.equals("Failed", ignoreCase = true) }
        val blockedCount = records.count { it.status.equals("Blocked", ignoreCase = true) }
        val retries = records.sumOf { if (it.attempts > 1) it.attempts - 1 else 0 }
        val oldestPendingLabel = pendingRecords.minByOrNull { it.timestampMillis }?.let { oldest ->
            val mins = ((System.currentTimeMillis() - oldest.timestampMillis) / 60_000L).coerceAtLeast(0L)
            if (mins >= 60L) {
                getString(R.string.alerts_hours_mins_ago, mins / 60L, mins % 60L)
            } else {
                getString(R.string.alerts_mins_ago, mins)
            }
        }

        txtForwardedQueueSummary.text = buildString {
            append(getString(R.string.alerts_history_summary, pendingCount, sentCount, failedCount, blockedCount))
            if (retries > 0 || oldestPendingLabel != null) {
                append("\n")
                if (oldestPendingLabel != null) {
                    append(getString(R.string.alerts_history_oldest, oldestPendingLabel))
                }
                if (oldestPendingLabel != null && retries > 0) append(" · ")
                if (retries > 0) {
                    append(getString(R.string.alerts_history_retries, retries))
                }
            }
        }

        btnFlushWaitingNow.visibility = if (pendingCount > 0) View.VISIBLE else View.GONE
        if (pendingCount > 0) {
            btnFlushWaitingNow.isEnabled = !SmsForwardWorker.isFlushing
            btnFlushWaitingNow.text = if (SmsForwardWorker.isFlushing) {
                getString(R.string.alerts_sending_now)
            } else {
                getString(R.string.alerts_send_waiting_now, pendingCount)
            }
            btnFlushWaitingNow.setOnClickListener { flushWaitingNowFromUi() }
        }

        listForwardedMessages.removeAllViews()
        if (records.isEmpty()) {
            listForwardedMessages.addView(makeEmptyNote(getString(R.string.alerts_history_empty)))
            return
        }

        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (10 * density).toInt()

        for (rec in records.take(60)) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(context, R.drawable.bg_soft_tint)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val senderText = TextView(this).apply {
                text = rec.sender
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val statusText = TextView(this).apply {
                text = localizedTxStatus(rec.status)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                val colorRes = when {
                    rec.status.equals("Sent", ignoreCase = true) -> R.color.status_green
                    rec.status.equals("Pending", ignoreCase = true) -> R.color.status_amber
                    rec.status.equals("Blocked", ignoreCase = true) -> R.color.text_slate_600
                    else -> R.color.status_red
                }
                setTextColor(ContextCompat.getColor(context, colorRes))
            }

            topRow.addView(senderText)
            topRow.addView(statusText)

            val preview = if (rec.message.length > 160) {
                "${rec.message.take(160)}…"
            } else {
                rec.message
            }
            val bodyView = TextView(this).apply {
                text = preview
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_900))
                setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
            }

            val timeDisplay = DeviceTime.formatDisplayDateTime(rec.timestampMillis)
            val detailLine = buildString {
                append(timeDisplay)
                if (rec.statusDetail.isNotBlank()) {
                    append("\n")
                    append(rec.statusDetail)
                }
            }
            val metaView = TextView(this).apply {
                text = detailLine
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_slate_600))
                setLineSpacing(0f, 1.2f)
            }

            card.addView(topRow)
            card.addView(bodyView)
            card.addView(metaView)

            if (rec.status.equals("Failed", ignoreCase = true) ||
                rec.status.equals("Pending", ignoreCase = true)
            ) {
                val btnRetry = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = getString(R.string.alerts_retry_now)
                    textSize = 11f
                    isAllCaps = false
                    setTextColor(ContextCompat.getColor(context, R.color.brand_teal))
                    strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.brand_teal))
                    strokeWidth = (1 * density).toInt()
                    cornerRadius = (8 * density).toInt()
                    minHeight = 0
                    minimumHeight = 0
                    setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * density).toInt() }
                    setOnClickListener {
                        LocalDeviceStore.updateForwardedMessageStatus(
                            context = this@MainActivity,
                            ownerId = ownerId,
                            id = rec.id,
                            status = "Pending",
                            statusDetail = getString(R.string.alerts_retry_queued),
                            lastAttemptAtIso = DeviceTime.nowLocalIso(),
                            incrementAttempts = false
                        )
                        renderForwardedMessages()
                        flushWaitingNowFromUi()
                    }
                }
                card.addView(btnRetry)
            }

            listForwardedMessages.addView(card)
        }
    }

    private fun flushWaitingNowFromUi() {
        if (!BridgeConfig.isForwardingEnabled(this)) {
            Toast.makeText(
                this,
                getString(R.string.alerts_forwarding_paused_toast),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (SmsForwardWorker.isFlushing) {
            Toast.makeText(
                this,
                getString(R.string.alerts_flush_busy),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        btnFlushWaitingNow.isEnabled = false
        btnFlushWaitingNow.text = getString(R.string.alerts_sending_now)

        lifecycleScope.launch {
            val result = SmsForwardWorker.flushPendingQueue(applicationContext)
            refreshAlertsViews()
            if (result.sentCount > 0) {
                loadTransactionsOnly()
            }
            val message = when {
                result.paused -> getString(R.string.alerts_forwarding_paused_toast)
                result.alreadyRunning -> getString(R.string.alerts_flush_busy)
                result.stillPendingCount == 0 && result.sentCount > 0 ->
                    getString(R.string.alerts_flush_done, result.sentCount)
                result.stillPendingCount > 0 ->
                    getString(R.string.alerts_flush_partial, result.sentCount, result.stillPendingCount)
                else -> null
            }
            if (message != null) {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleApiError(ex: Exception) {
        if (ex is ApiException && ex.statusCode == 401) {
            // Expired/invalid server sessions must return to sign-in instead of
            // leaving the app in a state where every protected action keeps failing.
            performSignOut()
            showAuthError(getString(R.string.error_session_expired))
        } else {
            Toast.makeText(
                this,
                ex.message ?: getString(R.string.error_network),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun makeEmptyNote(textValue: String): TextView = TextView(this).apply {
        text = textValue
        textSize = 13f
        setTextColor(ContextCompat.getColor(context, R.color.text_slate_500))
        setPadding(8, 16, 8, 16)
    }

    private fun makeEmptyCard(textValue: String): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = textValue
            textSize = 13f
            background = ContextCompat.getDrawable(context, R.drawable.bg_card_surface)
            setTextColor(ContextCompat.getColor(context, R.color.text_slate_500))
            setPadding((16 * density).toInt(), (18 * density).toInt(), (16 * density).toInt(), (18 * density).toInt())
        }
    }

    private fun hasReceiveSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasReadSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(needed.toTypedArray())
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        if (isBatteryUnrestricted()) {
            Toast.makeText(
                this,
                getString(R.string.battery_already_active),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openAutostartSettings() {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.transsion.phonemanager", "com.itel.autobootmanager.activity.AutoBootMgrActivity"),
            ComponentName("com.transsion.phonemaster", "com.transsion.phonemaster.autostart.AutoStartActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")
        )
        for (component in candidates) {
            try {
                val intent = Intent().apply {
                    this.component = component
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Try next OEM screen
            }
        }
        Toast.makeText(
            this,
            getString(R.string.autostart_fallback_toast),
            Toast.LENGTH_LONG
        ).show()
        try {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(detailsIntent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun enqueueTestForward() {
        if (!BridgeConfig.isConfigured(this)) {
            Toast.makeText(
                this,
                getString(R.string.test_sign_in_first),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val tsMillis = System.currentTimeMillis()
        val nowIso = DeviceTime.formatLocalIso(tsMillis)
        val displayTime = DeviceTime.formatDisplayDateTime(tsMillis)
        val ownerId = currentOwnerKey()

        val record = ForwardedSmsRecord(
            id = "fwd_${tsMillis}_${UUID.randomUUID().toString().take(8)}",
            sender = getString(R.string.test_message_sender),
            message = getString(R.string.test_message_body, displayTime),
            timestampMillis = tsMillis,
            timestampIso = nowIso,
            status = "Pending",
            statusDetail = getString(R.string.sms_saved_waiting_detail)
        )
        LocalDeviceStore.upsertForwardedMessage(applicationContext, ownerId, record)
        if (!BridgeConfig.isForwardingEnabled(applicationContext)) {
            renderForwardedMessages()
            Toast.makeText(
                this,
                getString(R.string.alerts_forwarding_paused_toast),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        SmsForwardWorker.enqueueFlush(applicationContext, forceNow = true)
        renderForwardedMessages()
        Toast.makeText(
            this,
            getString(R.string.test_saved_queued),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun handleUpdateNotificationIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(AppUpdateChecker.EXTRA_OPEN_UPDATE, false) != true) return
        val cached = AppUpdateChecker.getCachedUpdate(this) ?: return
        currentUpdateInfo = cached
        if (BridgeConfig.getAuthToken(this).isNotEmpty()) {
            switchToTab(Tab.LIVE)
            showUpdateBannerVisible(cached)
            tabLive.post { tabLive.smoothScrollTo(0, 0) }
        }
    }

    private fun showUpdateBannerVisible(info: AppUpdateInfo) {
        txtUpdateBannerMessage.text = if (info.versionLabel.isNotEmpty()) {
            getString(R.string.update_banner_message_version, info.versionLabel)
        } else {
            getString(R.string.update_banner_message_generic)
        }
        cardUpdateBanner.visibility = View.VISIBLE
    }

    private fun renderUpdateBanner(info: AppUpdateInfo?) {
        currentUpdateInfo = info
        if (AppUpdateChecker.shouldShowBanner(this, info) && info != null) {
            showUpdateBannerVisible(info)
        } else if (!AppUpdateChecker.isDownloading) {
            cardUpdateBanner.visibility = View.GONE
        }
    }

    private fun checkForAppUpdate(force: Boolean) {
        if (force) {
            btnCheckForUpdates.isEnabled = false
            Toast.makeText(this, getString(R.string.update_checking), Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            try {
                val info = AppUpdateChecker.checkForUpdate(applicationContext, force = force)
                if (force) {
                    if (info.updateAvailable) {
                        currentUpdateInfo = info
                        showUpdateBannerVisible(info)
                        val msg = if (info.versionLabel.isNotEmpty()) {
                            getString(R.string.update_banner_message_version, info.versionLabel)
                        } else {
                            getString(R.string.update_banner_message_generic)
                        }
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(R.string.update_banner_title)
                            .setMessage(msg)
                            .setNegativeButton(R.string.update_action_later, null)
                            .setPositiveButton(R.string.update_action_now) { _, _ ->
                                startInAppUpdateDownload(info)
                            }
                            .show()
                    } else if (info.checkSucceeded) {
                        if (!AppUpdateChecker.isDownloading) {
                            cardUpdateBanner.visibility = View.GONE
                        }
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_up_to_date),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.update_check_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    renderUpdateBanner(info)
                }
            } finally {
                if (force && !AppUpdateChecker.isDownloading) {
                    btnCheckForUpdates.isEnabled = true
                }
            }
        }
    }

    private fun setUpdateDownloadingUi(downloading: Boolean) {
        btnUpdateNow.isEnabled = !downloading
        btnUpdateLater.isEnabled = !downloading
        btnCheckForUpdates.isEnabled = !downloading
        progressUpdateDownload.visibility = if (downloading) View.VISIBLE else View.GONE
        txtUpdateProgress.visibility = if (downloading) View.VISIBLE else View.GONE
        if (!downloading) {
            progressUpdateDownload.isIndeterminate = false
            progressUpdateDownload.progress = 0
        }
    }

    private fun startInAppUpdateDownload(info: AppUpdateInfo) {
        if (AppUpdateChecker.isDownloading) {
            Toast.makeText(
                this,
                getString(R.string.update_already_downloading),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Reuse the already-verified APK if returning after granting install permission
        val existingApk = pendingInstallApk
        if (existingApk != null && existingApk.exists() && pendingInstallReleaseId == info.releaseId) {
            proceedWithApkInstall(existingApk)
            return
        }

        currentUpdateInfo = info
        if (BridgeConfig.getAuthToken(this).isNotEmpty() && activeTab != Tab.LIVE) {
            switchToTab(Tab.LIVE)
        }
        showUpdateBannerVisible(info)
        tabLive.post { tabLive.smoothScrollTo(0, 0) }

        setUpdateDownloadingUi(true)
        progressUpdateDownload.isIndeterminate = true
        txtUpdateProgress.text = getString(R.string.update_downloading_indeterminate)

        lifecycleScope.launch {
            val result = AppUpdateChecker.downloadApk(
                context = applicationContext,
                info = info,
                onProgress = { percent ->
                    runOnUiThread {
                        if (percent < 0) {
                            progressUpdateDownload.isIndeterminate = true
                            txtUpdateProgress.text = getString(R.string.update_downloading_indeterminate)
                        } else {
                            progressUpdateDownload.isIndeterminate = false
                            progressUpdateDownload.progress = percent
                            txtUpdateProgress.text = getString(R.string.update_downloading_percent, percent)
                        }
                    }
                },
                onVerifying = {
                    runOnUiThread {
                        progressUpdateDownload.isIndeterminate = true
                        txtUpdateProgress.text = getString(R.string.update_verifying)
                    }
                }
            )

            when (result) {
                is ApkDownloadResult.Success -> {
                    pendingInstallApk = result.file
                    pendingInstallReleaseId = info.releaseId
                    proceedWithApkInstall(result.file)
                }
                is ApkDownloadResult.Error -> {
                    setUpdateDownloadingUi(false)
                    val errMsg = when (result.reason) {
                        ApkDownloadError.HASH_MISMATCH,
                        ApkDownloadError.INVALID_APK -> getString(R.string.update_verify_failed)
                        ApkDownloadError.NETWORK -> getString(R.string.update_download_failed)
                    }
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.update_banner_title)
                        .setMessage(errMsg)
                        .setNegativeButton(R.string.update_action_later, null)
                        .setNeutralButton(R.string.update_open_browser_fallback) { _, _ ->
                            openGitHubUpdateUrl(info.downloadUrl)
                        }
                        .setPositiveButton(R.string.update_action_now) { _, _ ->
                            startInAppUpdateDownload(info)
                        }
                        .show()
                }
            }
        }
    }

    private fun proceedWithApkInstall(apkFile: File) {
        if (!AppUpdateChecker.canRequestPackageInstalls(this)) {
            setUpdateDownloadingUi(false)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_install_permission_title)
                .setMessage(R.string.update_install_permission_message)
                .setNegativeButton(R.string.update_action_later, null)
                .setPositiveButton(R.string.update_install_permission_action) { _, _ ->
                    try {
                        val settingsIntent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                        installPermissionLauncher.launch(settingsIntent)
                    } catch (_: Exception) {
                        Toast.makeText(
                            this,
                            getString(R.string.update_install_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        txtUpdateProgress.text = getString(R.string.update_ready_installing)
        setUpdateDownloadingUi(false)
        try {
            val installIntent = AppUpdateChecker.buildInstallIntent(this, apkFile)
            startActivity(installIntent)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                getString(R.string.update_install_failed),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openGitHubUpdateUrl(rawUrl: String) {
        val safeUrl = if (AppUpdateChecker.isSafeGitHubUrl(rawUrl)) {
            rawUrl
        } else {
            AppUpdateChecker.FALLBACK_DOWNLOAD_URL
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)))
        } catch (_: Exception) {
            Toast.makeText(
                this,
                getString(R.string.update_open_failed),
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
