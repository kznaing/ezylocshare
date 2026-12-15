package app.ezylocshare.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.integration.android.IntentIntegrator
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity(), LocationListener {

    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private val bg get() = if (dark) Color.parseColor("#121417") else Color.parseColor("#F7F8F7")
    private val cardBg get() = if (dark) Color.parseColor("#1E2226") else Color.WHITE
    private val textMain get() = if (dark) Color.parseColor("#ECEFF1") else Color.parseColor("#17201C")
    private val textDim get() = if (dark) Color.parseColor("#9AA5AD") else Color.parseColor("#5F6B66")
    private val accent = Color.parseColor("#0E7C66")
    // AlertDialogs render light regardless of app theme.
    private val dialogText = Color.parseColor("#17201C")
    private val dialogDim = Color.parseColor("#5F6B66")
    private val danger = Color.parseColor("#C0392B")

    private lateinit var statusView: TextView
    private lateinit var circleTitle: TextView
    private lateinit var sharingView: TextView
    private lateinit var mapView: WebView
    private lateinit var membersBox: LinearLayout
    private lateinit var myQrBtn: Button
    private lateinit var onboardingBox: LinearLayout
    private lateinit var mainBox: LinearLayout
    private lateinit var menuInner: LinearLayout
    private lateinit var menuSummary: TextView
    private var menuDialog: AlertDialog? = null
    private var onboardingActive = false
    private var lang = "my"
    private fun t(en: String, my: String): String = if (lang == "my") my else en
    private var onboardingWaitingBattery = false
    private var onboardingWaitingLocationSettings = false
    private var waitingBackgroundSettings = false
    private var backgroundStepNext: (() -> Unit)? = null
    private var backgroundDialogShowing = false
    private lateinit var batteryBtn: Button
    private var pendingExportText: String? = null
    private var pendingRestoreText: String? = null
    private var mapReady = false
    private var lastMapPush = 0L
    private var lastMapMemberCount = -1
    private var uiLocationManager: LocationManager? = null

    private val engineListener: () -> Unit = { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        lang = getSharedPreferences("location_circle", Context.MODE_PRIVATE)
            .getString("lang", "my") ?: "my"
        buildUi()
        Engine.addListener(engineListener)
        val tick = object : Runnable {
            override fun run() {
                refresh()
                window.decorView.postDelayed(this, 5_000)
            }
        }
        window.decorView.postDelayed(tick, 5_000)
        Engine.onPersonRemoved = { name ->
            runOnUiThread {
                refresh()
                toast(t("$name removed you — you no longer share locations",
                    "$name က သင့်ကို ဖယ်ရှားလိုက်သည် — တည်နေရာ မမျှဝေတော့ပါ"))
            }
        }
        Engine.onRequestDeclined = { name ->
            runOnUiThread {
                toast(t("$name declined your request",
                    "$name က သင့်တောင်းခံမှုကို ငြင်းပယ်လိုက်သည်"))
            }
        }
        Engine.onSubscribeRequest = { fromId, fromName, deviceKeyB64, pub, host, port, needsApproval, replyNonce ->
            runOnUiThread {
                val differentServer = host.isNotBlank() &&
                    Engine.brokerHost.isNotBlank() &&
                    (host != Engine.brokerHost || port != Engine.brokerPort)
                fun approve() {
                    if (Engine.brokerHost.isBlank() && host.isNotBlank() ||
                        differentServer) {
                        Engine.setBroker(host, port)
                    }
                    Engine.addContact(fromId, fromName, deviceKeyB64, pub)
                    Engine.clearInvite(fromId)
                    // Send our key back so both see each other.
                    Thread {
                        Engine.sendSubscribeRequest(fromId, pub, host, port, replyNonce = replyNonce)
                    }.start()
                    ensureSharing()
                    refresh()
                    toast(t("You and $fromName now share locations both ways",
                        "သင်နှင့် $fromName ယခု အပြန်အလှန် တည်နေရာ မျှဝေနေပြီ"))
                }
                if (!needsApproval) {
                    // Reply to a person we added ourselves: already
                    // approved by us, complete the two-way add.
                    approve()
                } else {
                    // They added us with our one-time code: ask first.
                    val message = if (differentServer) {
                        t("$fromName added you using your code, but uses a " +
                            "different server ($host:$port). Approving switches " +
                            "your server and stops updates from your people on " +
                            "${Engine.brokerHost}:${Engine.brokerPort}.",
                            "$fromName က သင့်ကုဒ်ဖြင့် သင့်ကို ထည့်လိုက်သော်လည်း ဆာဗာအခြား " +
                            "($host:$port) ကို သုံးနေသည်။ လက်ခံလျှင် ဆာဗာပြောင်းသွားပြီး " +
                            "${Engine.brokerHost}:${Engine.brokerPort} ပေါ်ရှိ သင့်လူများထံမှ " +
                            "အပ်ဒိတ်များ ရပ်သွားမည်။")
                    } else {
t("$fromName added you using your one-time code.\n\n" +
                            "This is two-way sharing: if you approve, $fromName " +
                            "will see your live location on the map at all times, " +
                            "and you will see $fromName's live location too.\n\n" +
                            "Sharing stays on until one of you removes the other. " +
                            "You can remove $fromName anytime from the People list, " +
                            "and your name will also disappear from their list.",
                            "$fromName က သင့်တစ်ကြိမ်သုံးကုဒ်ဖြင့် သင့်ကို ထည့်လိုက်သည်။\n\n" +
                            "ဤသည်မှာ အပြန်အလှန် မျှဝေခြင်း ဖြစ်သည်: လက်ခံလျှင် $fromName က " +
                            "သင့် တိုက်ရိုက် တည်နေရာကို မြေပုံပေါ်တွင် အချိန်တိုင်း မြင်ရမည်၊ " +
                            "သင်လည်း $fromName ၏ တိုက်ရိုက် တည်နေရာကို မြင်ရမည်။\n\n" +
                            "တစ်ဦးဦးက ဖယ်ရှားသည်အထိ မျှဝေခြင်း ဆက်ရှိနေမည်။ လူများစာရင်းမှ " +
                            "$fromName ကို အချိန်မရွေး ဖယ်ရှားနိုင်ပြီး သင့်နာမည်လည်း " +
                            "သူတို့စာရင်းမှ ပျောက်သွားမည်။")
                    }
                    AlertDialog.Builder(this)
                        .setTitle(t("$fromName wants to share locations",
                            "$fromName က တည်နေရာ မျှဝေချင်သည်"))
                        .setMessage(message)
                        .setPositiveButton(
                            if (differentServer)
                                t("Switch server & approve", "ဆာဗာပြောင်း၍ လက်ခံပါ")
                            else t("Approve", "လက်ခံပါ")
                        ) { _, _ -> approve() }
                        .setNegativeButton(t("Decline", "ငြင်းပယ်ပါ")) { _, _ ->
                            Engine.clearInvite(fromId)
                            Thread {
                                Engine.sendDeclined(fromId, pub, host, port, replyNonce = replyNonce)
                            }.start()
                        }
                        .show()
                }
            }
        }
        val prefs = getSharedPreferences("location_circle", Context.MODE_PRIVATE)
        val isExistingUser = Engine.hasContacts || Engine.brokerHost.isNotBlank() ||
            Engine.myName != "Me"
        if (!prefs.getBoolean("onboarded", false) && !isExistingUser) {
            onboardingActive = true
            window.decorView.post { onboardingNameStep() }
        } else {
            prefs.edit().putBoolean("onboarded", true).apply()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        Engine.resubscribeAll()
        Engine.setUiActive(true)
        startUiLocation()
        if (onboardingWaitingLocationSettings) {
            onboardingWaitingLocationSettings = false
            window.decorView.post {
                if (hasLocationPermission()) {
                    startUiLocation()
                    LocationService.start(this)
                    Engine.onSharingChanged()
                    onboardingBackgroundStep()
                } else {
                    onboardingLocationStep()
                }
            }
        } else if (waitingBackgroundSettings) {
            waitingBackgroundSettings = false
            window.decorView.post {
                if (hasBackgroundLocation()) {
                    val next = backgroundStepNext
                    backgroundStepNext = null
                    next?.invoke()
                } else {
                    mandatoryBackgroundLocation(backgroundStepNext ?: {})
                }
            }
        } else if (onboardingWaitingBattery) {
            onboardingWaitingBattery = false
            window.decorView.post { onboardingChoiceStep() }
        } else if (!onboardingActive) {
            ensureSharing()
            // "Allow all the time" is mandatory, including for
            // existing installs that skipped it before.
            if (hasLocationPermission() && !hasBackgroundLocation() &&
                !backgroundDialogShowing
            ) {
                window.decorView.post {
                    mandatoryBackgroundLocation { refresh() }
                }
            }
        }
        refresh()
    }

    override fun onPause() {
        stopUiLocation()
        Engine.setUiActive(false)
        super.onPause()
    }

    override fun onLocationChanged(location: Location) {
        // Updates own marker; Engine only publishes while sharing is on.
        Engine.onLocation(location)
    }

    @Deprecated("Deprecated in API 29")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun startUiLocation() {
        if (!hasLocationPermission()) return
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            uiLocationManager = lm
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 5_000L, 10f, this)
                        lm.getLastKnownLocation(provider)?.let { Engine.onLocation(it) }
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun stopUiLocation() {
        try { uiLocationManager?.removeUpdates(this) } catch (_: Exception) {}
        uiLocationManager = null
    }

    override fun onDestroy() {
        Engine.removeListener(engineListener)
        Engine.onSubscribeRequest = null
        Engine.onPersonRemoved = null
        Engine.onRequestDeclined = null
        super.onDestroy()
    }

    // ---------- UI construction ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun actionButton(text: String, filled: Boolean = false): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            minHeight = dp(48)
            background = rounded(if (filled) accent else cardBg, 12)
            setTextColor(if (filled) Color.WHITE else textMain)
            stateListAnimator = null
            setPadding(dp(4), 0, dp(4), 0)
        }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }

        // Full-screen map
        mapView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    mapReady = true
                    pushMembersToMap(force = true)
                }
            }
            loadDataWithBaseURL("https://unpkg.com/", MAP_HTML, "text/html", "UTF-8", null)
        }
        root.addView(mapView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top overlay: title + status pill
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 16)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            elevation = dp(4).toFloat()
        }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        titleRow.addView(label("📍 EzyLocShare", 16f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        circleTitle = label("", 13f, textDim)
        titleRow.addView(circleTitle)
        topBar.addView(titleRow)
        statusView = label("", 12f, textDim)
        topBar.addView(statusView)
        root.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP
            leftMargin = dp(12); rightMargin = dp(12); topMargin = dp(12)
        })

        // Floating map controls (right side)
        val mapControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val centerBtn = actionButton("🎯").apply {
            textSize = 18f
            contentDescription = "Center on a person"
            setOnClickListener { showCenterPicker() }
        }
        val fitBtn = actionButton("👥").apply {
            textSize = 18f
            contentDescription = "Fit all members"
            setOnClickListener {
                if (mapReady) mapView.evaluateJavascript("fitAll()", null)
            }
        }
        mapControls.addView(centerBtn, LinearLayout.LayoutParams(dp(46), dp(46))
            .apply { bottomMargin = dp(10) })
        mapControls.addView(fitBtn, LinearLayout.LayoutParams(dp(46), dp(46)))
        root.addView(mapControls, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(14); bottomMargin = dp(92)
        })

        // Floating menu icon, bottom-right. Everything else lives in a modal.
        val menuFab = Button(this).apply {
            text = "☰"
            textSize = 22f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
            stateListAnimator = null
            elevation = dp(6).toFloat()
            contentDescription = "Menu"
            setPadding(0, 0, 0, 0)
            setOnClickListener { showMenuModal() }
        }
        root.addView(menuFab, FrameLayout.LayoutParams(dp(58), dp(58)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(14); bottomMargin = dp(18)
        })

        // Modal content (spacious, scrollable)
        menuInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            setBackgroundColor(bg)
        }
        menuSummary = label("", 15f, textDim).apply { setPadding(0, 0, 0, dp(4)) }
        menuInner.addView(menuSummary)
        sharingView = label("", 16f, accent, bold = true).apply {
            setPadding(0, 0, 0, dp(10))
        }
        menuInner.addView(sharingView)

        // Intro (no people yet)
        onboardingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        onboardingBox.addView(label(
            t(
                "Share your live location with people you trust. Scan their " +
                    "QR code to add them — they accept, and you see each other on the map.",
                "သင်ယုံကြည်ရသော လူများနှင့် တိုက်ရိုက် တည်နေရာ မျှဝေပါ။ " +
                    "သူတို့၏ QR ကုဒ်ကို စကင်ဖတ်၍ ထည့်ပါ — သူတို့ လက်ခံလျှင် မြေပုံပေါ်တွင် အချင်းချင်း မြင်ရပါမည်။"
            ),
            15f, textMain
        ).apply { setPadding(0, dp(4), 0, dp(12)) })
        menuInner.addView(onboardingBox)

        // Add people + people list
        mainBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun mainButton(text: String, filled: Boolean = false, onClick: () -> Unit): Button {
            val b = actionButton(text, filled)
            b.setOnClickListener { onClick() }
            mainBox.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
                .apply { topMargin = dp(10) })
            return b
        }
        mainButton(t("📷 Scan QR to add a person", "📷 လူထည့်ရန် QR စကင်ဖတ်ပါ"), filled = true) {
            menuDialog?.dismiss(); addPersonDialog()
        }
        myQrBtn = mainButton(t("🪪 My QR code", "🪪 ကျွန်ုပ်၏ QR ကုဒ်")) {
            showQr(t("My QR code", "ကျွန်ုပ်၏ QR ကုဒ်"), Engine.personalJson(),
t("They scan this to add you. This code works one time only — " +
                    "open My QR code again for a fresh one for the next person.",
                    "သူတို့က သင့်ကို ထည့်ရန် ဤကုဒ်ကို စကင်ဖတ်ရမည်။ ဤကုဒ်သည် တစ်ကြိမ်သာ အလုပ်လုပ်သည် — " +
                    "နောက်လူအတွက် ကျွန်ုပ်၏ QR ကုဒ်ကို ထပ်ဖွင့်ပါ။"), copyable = true)
        }
        mainBox.addView(label(t("People", "လူများ"), 16f, textMain, bold = true)
            .apply { setPadding(0, dp(16), 0, dp(6)) })
        membersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mainBox.addView(membersBox)
        menuInner.addView(mainBox)

        val configureBtn = actionButton(t("⚙ Configure", "⚙ ဆက်တင်များ"))
        configureBtn.setOnClickListener { showConfigureModal() }
        menuInner.addView(configureBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(14) })

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(10)
            (menuFab.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(18)
            (mapControls.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(92)
            topBar.requestLayout()
            menuFab.requestLayout()
            mapControls.requestLayout()
            insets
        }

        setContentView(root)
    }

    private fun showConfigureModal() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            setBackgroundColor(bg)
        }
        lateinit var dialog: AlertDialog
        fun configButton(text: String, onClick: () -> Unit) {
            val b = actionButton(text)
            b.setOnClickListener { onClick() }
            box.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
                .apply { topMargin = dp(10) })
        }
        configButton(t("👤 Name — ${Engine.myName}", "👤 နာမည် — ${Engine.myName}")) { editName() }
        configButton(
            if (Engine.brokerHost.isBlank()) t("⚙ Server — not set", "⚙ ဆာဗာ — မသတ်မှတ်ရသေးပါ")
            else t("⚙ Server — ${Engine.brokerHost}:${Engine.brokerPort}",
                "⚙ ဆာဗာ — ${Engine.brokerHost}:${Engine.brokerPort}")
        ) { serverSettingsDialog() }
        configButton(t("📍 Always allow location", "📍 တည်နေရာကို အမြဲခွင့်ပြုပါ")) { askBackgroundLocation(force = true) }
        batteryBtn = actionButton(
            if (isBatteryUnrestricted()) t("🔋 Battery: unrestricted ✓", "🔋 ဘက်ထရီ: ကန့်သတ်မထားပါ ✓")
            else t("🔋 Battery: restricted — tap to fix", "🔋 ဘက်ထရီ: ကန့်သတ်ထားသည် — ပြင်ရန် နှိပ်ပါ")
        )
        batteryBtn.setOnClickListener { askBatteryOptimization(force = true) }
        box.addView(batteryBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(10) })
        configButton(t("💾 Backup / Restore", "💾 အရန်သိမ်းဆည်းခြင်း / ပြန်လည်ရယူခြင်း")) { backupDialog() }
        configButton(
            if (lang == "my") "🌐 Language — မြန်မာ" else "🌐 Language — English"
        ) {
            val next = if (lang == "my") "en" else "my"
            getSharedPreferences("location_circle", Context.MODE_PRIVATE)
                .edit().putString("lang", next).apply()
            dialog.dismiss()
            menuDialog?.dismiss()
            recreate()
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(t("Configure", "ဆက်တင်များ"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(t("Close", "ပိတ်ပါ"), null)
            .create()
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.window?.setBackgroundDrawable(rounded(bg, 20))
    }

    private fun showMenuModal() {
        refresh()
        (menuInner.parent as? ViewGroup)?.removeView(menuInner)
        val scroll = ScrollView(this).apply { addView(menuInner) }
        val dialog = AlertDialog.Builder(this)
            .setView(scroll)
            .setPositiveButton(t("Close", "ပိတ်ပါ"), null)
            .create()
        menuDialog = dialog
        dialog.setOnDismissListener { if (menuDialog === dialog) menuDialog = null }
        dialog.show()
        // Roomy modal: nearly full width, height fits content (scrolls
        // when the member list is long).
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.window?.setBackgroundDrawable(rounded(bg, 20))
    }

    // ---------- Refresh ----------

    private fun refresh() {
        if (!::statusView.isInitialized) return
        val hasPeople = Engine.hasContacts
        onboardingBox.visibility = if (hasPeople) View.GONE else View.VISIBLE
        sharingView.visibility = View.VISIBLE
        val visible = Engine.members.values.toList()
        val memberCount = visible.size
        val onlineCount = visible.count { it.online }
        if (::batteryBtn.isInitialized) {
            batteryBtn.text = if (isBatteryUnrestricted()) {
                t("🔋 Battery: unrestricted ✓", "🔋 ဘက်ထရီ: ကန့်သတ်မထားပါ ✓")
            } else {
                t("🔋 Battery: restricted — tap to fix", "🔋 ဘက်ထရီ: ကန့်သတ်ထားသည် — ပြင်ရန် နှိပ်ပါ")
            }
        }
        val peopleCount = (memberCount - 1).coerceAtLeast(0)
        menuSummary.text = if (lang == "my") {
            "လူ $peopleCount ယောက် · $onlineCount ယောက် အွန်လိုင်း"
        } else {
            "$peopleCount ${if (peopleCount == 1) "person" else "people"} · $onlineCount online"
        }
        circleTitle.text = t("You are ${Engine.myName}", "သင်သည် ${Engine.myName} ဖြစ်သည်")
        val dot = if (Engine.connected) "🟢" else "🔴"
        statusView.text = if (Engine.brokerHost.isBlank()) "$dot ${Engine.statusText}"
            else "$dot ${Engine.statusText}  ·  broker ${Engine.brokerHost}:${Engine.brokerPort} (MQTT)"
        if (::myQrBtn.isInitialized) {
            myQrBtn.visibility =
                if (Engine.brokerHost.isBlank()) View.GONE else View.VISIBLE
        }
        sharingView.text = t("● Sharing live location", "● တိုက်ရိုက် တည်နေရာ မျှဝေနေသည်")
        renderMembers()
        pushMembersToMap()
    }

    private fun memberColor(id: String): Int {
        val palette = listOf(
            "#0E7C66", "#1565C0", "#AD1457", "#6A1B9A", "#EF6C00",
            "#00838F", "#558B2F", "#4E342E", "#283593", "#C62828",
        )
        return Color.parseColor(palette[Math.abs(id.hashCode()) % palette.size])
    }

    /** 🎯: pick a person (including me) and center the map on them. */
    private fun showCenterPicker() {
        val list = Engine.members.values.sortedWith(
            compareByDescending<Member> { it.id == Engine.memberId }
                .thenByDescending { it.online }
                .thenBy { it.name.lowercase() }
        )
        if (list.isEmpty()) {
            toast(t("No people yet — scan their QR code.", "လူမရှိသေးပါ — သူတို့၏ QR ကုဒ်ကို စကင်ဖတ်ပါ။"))
            return
        }
        val labels = list.map { m ->
            val dot = if (m.online) "🟢" else "⚪"
            val you = if (m.id == Engine.memberId) t(" (you)", " (သင်)") else ""
            "$dot ${m.name.ifBlank { t("Person", "လူ") }}$you"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(t("Center map on…", "မြေပုံကို ဗဟိုထားရန်…"))
            .setItems(labels) { _, which ->
                val m = list[which]
                val isMe = m.id == Engine.memberId
                val loc = Engine.myLocation
                when {
                    isMe && loc != null && mapReady ->
                        mapView.evaluateJavascript(
                            "centerOn(${loc.latitude},${loc.longitude},'${m.id}')", null)
                    m.lat != null && m.lng != null && mapReady ->
                        mapView.evaluateJavascript(
                            "centerOn(${m.lat},${m.lng},'${m.id}')", null)
                    isMe && !hasLocationPermission() -> {
                        toast(t("Allow location to see yourself on the map", "မြေပုံပေါ်တွင် သင့်ကိုယ်သင် မြင်ရရန် တည်နေရာ ခွင့်ပြုပါ"))
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION),
                            REQ_LOCATION_MAP)
                    }
                    isMe -> {
                        startUiLocation()
                        toast(t("Waiting for GPS…", "GPS စောင့်နေသည်…"))
                    }
                    else -> toast(t(
                        "No location from ${m.name.ifBlank { "this person" }} yet",
                        "${m.name.ifBlank { "ဤလူ" }} ထံမှ တည်နေရာ မရသေးပါ"))
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun renderMembers() {
        membersBox.removeAllViews()
        val list = Engine.members.values.sortedWith(
            compareByDescending<Member> { it.id == Engine.memberId }
                .thenByDescending { it.online }
                .thenBy { it.name.lowercase() }
        )
        if (list.isEmpty()) {
            membersBox.addView(label(t("No people yet — scan their QR code.", "လူမရှိသေးပါ — သူတို့၏ QR ကုဒ်ကို စကင်ဖတ်ပါ။"), 14f, textDim))
            return
        }
        for (m in list) {
            val isMe = m.id == Engine.memberId
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(cardBg, 14)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val avatar = TextView(this).apply {
                text = (m.name.ifBlank { "?" }).take(1).uppercase()
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(memberColor(m.id))
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            card.addView(avatar)
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = (m.name.ifBlank { "Member" }) + if (isMe) " (you)" else ""
            texts.addView(label(title, 16f, textMain, bold = true))
            texts.addView(label(memberSubtitle(m), 13f, textDim))
            card.addView(texts)
            val dot = label(if (m.online) "🟢" else "⚪", 14f, textMain)
            card.addView(dot)
            card.setOnClickListener {
                if (m.lat != null && m.lng != null) {
                    if (mapReady) {
                        mapView.evaluateJavascript("focusMember('${m.id}')", null)
                    }
                    val builder = AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(memberSubtitle(m) + "\n\n${m.lat}, ${m.lng}")
                        .setPositiveButton(t("Open in Maps", "Maps တွင် ဖွင့်ပါ")) { _, _ ->
                            val uri = Uri.parse("geo:${m.lat},${m.lng}?q=${m.lat},${m.lng}(${Uri.encode(title)})")
                            try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                            catch (_: Exception) { toast(t("No maps app found", "Maps အက်ပ် မတွေ့ပါ")) }
                        }
                        .setNegativeButton(t("Close", "ပိတ်ပါ"), null)
                    if (!isMe) {
                        builder.setNeutralButton(t("Remove person", "လူကို ဖယ်ရှားပါ")) { _, _ ->
                            AlertDialog.Builder(this)
                                .setTitle(t("Remove ${m.name}?", "${m.name} ကို ဖယ်ရှားမည်လား?"))
                                .setMessage(t("You will stop seeing each other's location. " +
                                    "Your encryption key rotates so they cannot keep tracking you.",
                                    "အချင်းချင်း တည်နေရာ မြင်ရတော့မည် မဟုတ်ပါ။ သင့် ကုဒ်ဝှက်သော့ " +
                                    "ပြောင်းသွားသဖြင့် သူတို့ ဆက်လက် ခြေရာခံနိုင်တော့မည် မဟုတ်ပါ။"))
                                .setPositiveButton(t("Remove", "ဖယ်ရှားပါ")) { _, _ ->
                                    Engine.removeContact(m.id)
                                    lastMapMemberCount = -1
                                    refresh()
                                    toast(t("${m.name} removed", "${m.name} ကို ဖယ်ရှားပြီးပြီ"))
                                }
                                .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
                                .show()
                        }
                    }
                    builder.show()
                } else {
                    toast(t("No location from ${m.name.ifBlank { "this person" }} yet", "${m.name.ifBlank { "ဤလူ" }} ထံမှ တည်နေရာ မရသေးပါ"))
                }
            }
            membersBox.addView(card)
        }
    }

    private fun memberSubtitle(m: Member): String {
        val parts = mutableListOf<String>()
        if (m.encrypted) parts.add("🔒")
        when {
            m.id == Engine.memberId && Engine.sharing -> parts.add(t("Sharing live", "တိုက်ရိုက် မျှဝေနေသည်"))
            m.online && m.sharing -> parts.add(t("Sharing live", "တိုက်ရိုက် မျှဝေနေသည်"))
            m.online -> parts.add(t("Online, not sharing", "အွန်လိုင်းရှိသည်၊ မမျှဝေပါ"))
            else -> parts.add(t("Offline", "အော့ဖ်လိုင်း"))
        }
        if (m.lat != null && m.lng != null) {
            val mine = Engine.myLocation
            if (mine != null && m.id != Engine.memberId) {
                val other = Location("").apply { latitude = m.lat!!; longitude = m.lng!! }
                val d = mine.distanceTo(other)
                parts.add(if (d < 1000) "${d.toInt()} m away" else "%.1f km away".format(d / 1000))
            }
            if (m.updatedAt > 0) parts.add("updated ${ago(m.updatedAt)}")
            m.accuracy?.let { parts.add("±${it.toInt()} m") }
        } else {
            parts.add(t("no location yet", "တည်နေရာ မရှိသေးပါ"))
        }
        return parts.joinToString(" · ")
    }

    private fun ago(ts: Long): String {
        val sec = (System.currentTimeMillis() - ts) / 1000
        return when {
            sec < 10 -> t("just now", "ယခုလေးတင်")
            sec < 60 -> t("${sec}sec", "${sec} စက္ကန့်")
            sec < 3600 -> t("${sec / 60}min", "${sec / 60} မိနစ်")
            sec < 86400 -> t("${sec / 3600}h", "${sec / 3600} နာရီ")
            else -> t("${sec / 86400}d", "${sec / 86400} ရက်")
        }
    }

    private fun pushMembersToMap(force: Boolean = false) {
        if (!mapReady || !::mapView.isInitialized) return
        val now = System.currentTimeMillis()
        if (!force && now - lastMapPush < 1000) return
        lastMapPush = now
        val arr = JSONArray()
        for (m in Engine.members.values) {
            if (m.lat == null || m.lng == null) continue
            arr.put(JSONObject()
                .put("id", m.id)
                .put("name", m.name.ifBlank { "Member" } +
                    (if (m.id == Engine.memberId) t(" (you)", " (သင်)") else "") +
                    (if (m.updatedAt > 0) " (${ago(m.updatedAt)})" else ""))
                .put("lat", m.lat)
                .put("lng", m.lng)
                .put("acc", m.accuracy?.toDouble() ?: 0.0)
                .put("online", m.online)
                .put("color", "#%06X".format(memberColor(m.id) and 0xFFFFFF)))
        }
        val fit = arr.length() != lastMapMemberCount
        lastMapMemberCount = arr.length()
        mapView.evaluateJavascript("updateMembers(${arr},${fit})", null)
    }

    // ---------- Actions ----------

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Sharing is always on; only your people can decrypt it. */
    private fun ensureSharing() {
        Engine.sharing = true
        if (!hasLocationPermission()) {
            val needed = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_LOCATION)
            return
        }
        LocationService.start(this)
        Engine.onSharingChanged()
        if (!onboardingActive && !askBackgroundLocation(force = false)) {
            askBatteryOptimization(force = false)
        }
    }

    private fun hasBackgroundLocation(): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    /**
     * Always-on sharing restarts most reliably with "Allow all the time"
     * location. Android sends the user to a settings screen for it, so
     * explain first. Asked automatically once; the 📍 Always menu button
     * can ask again.
     */
    private fun askBackgroundLocation(force: Boolean): Boolean {
        if (hasBackgroundLocation() || !hasLocationPermission()) {
            if (force && hasBackgroundLocation()) {
                toast(t("Background location is already allowed", "နောက်ခံ တည်နေရာ ခွင့်ပြုထားပြီးဖြစ်သည်"))
            }
            return false
        }
        val prefs = getSharedPreferences("location_circle", Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean("askedBackgroundLocation", false)) return false
        prefs.edit().putBoolean("askedBackgroundLocation", true).apply()
        AlertDialog.Builder(this)
            .setTitle(t("Allow location all the time?", "တည်နေရာကို အချိန်တိုင်း ခွင့်ပြုမည်လား?"))
            .setMessage(
t("EzyLocShare shares your live location always with your " +
                "people. Choosing \"Allow all the time\" lets sharing restart " +
                "by itself after a reboot or if the phone closes the app.\n\n" +
                "On the next screen, tap Permissions → Location → Allow all the time.",
                "EzyLocShare သည် သင့်လူများနှင့် တိုက်ရိုက် တည်နေရာကို အမြဲ မျှဝေသည်။ " +
                "\"အချိန်တိုင်း ခွင့်ပြုပါ\" ကို ရွေးလျှင် ဖုန်း ပြန်စသည့်အခါ သို့မဟုတ် အက်ပ်ကို ပိတ်သည့်အခါ " +
                "မျှဝေခြင်း အလိုအလျောက် ပြန်စနိုင်သည်။\n\n" +
                "နောက်မျက်နှာပြင်တွင် Permissions → Location → Allow all the time ကို နှိပ်ပါ။")
            )
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    REQ_BACKGROUND_LOCATION,
                )
            }
            .setNegativeButton(t("Not now", "အခုမလုပ်သေးပါ"), null)
            .show()
        return true
    }

    private fun isBatteryUnrestricted(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Battery saver / app standby (especially HyperOS) can kill always-on
     * sharing in the background. Check the exemption and offer the system
     * screen to allow it. Asked automatically once; the 🔋 Battery menu
     * button shows the current state and can ask again.
     */
    private fun askBatteryOptimization(force: Boolean) {
        if (isBatteryUnrestricted()) {
            if (force) toast(t("Battery is already unrestricted for EzyLocShare", "EzyLocShare အတွက် ဘက်ထရီ ကန့်သတ်မထားပြီးဖြစ်သည်"))
            return
        }
        val prefs = getSharedPreferences("location_circle", Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean("askedBatteryOptimization", false)) return
        prefs.edit().putBoolean("askedBatteryOptimization", true).apply()
        AlertDialog.Builder(this)
            .setTitle(t("Allow unrestricted battery?", "ဘက်ထရီ ကန့်သတ်မထားရန် ခွင့်ပြုမည်လား?"))
            .setMessage(
t("Battery saving can stop EzyLocShare sharing in the " +
                "background. Allow unrestricted battery so sharing keeps " +
                "working always.\n\n" +
                "On Xiaomi/HyperOS also check: Settings → Apps → " +
                "EzyLocShare → Autostart → On, and Battery saver → " +
                "No restrictions.",
                "ဘက်ထရီ ချွေတာခြင်းက နောက်ခံတွင် EzyLocShare မျှဝေခြင်းကို ရပ်စေနိုင်သည်။ " +
                "မျှဝေခြင်း အမြဲ အလုပ်လုပ်စေရန် ဘက်ထရီ ကန့်သတ်မထားရန် ခွင့်ပြုပါ။\n\n" +
                "Xiaomi/HyperOS တွင်လည်း စစ်ဆေးပါ: Settings → Apps → " +
                "EzyLocShare → Autostart → On, နှင့် Battery saver → " +
                "No restrictions။")
            )
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                try {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ))
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(
                            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        toast(t("Open Settings → Apps → EzyLocShare → Battery", "Settings → Apps → EzyLocShare → Battery ကို ဖွင့်ပါ"))
                    }
                }
            }
            .setNegativeButton(t("Not now", "အခုမလုပ်သေးပါ"), null)
            .show()
    }

    private fun startSharing() {
        ensureSharing()
        refresh()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) {
            if (hasLocationPermission()) startSharing()
            else toast(t("Location permission is needed to share your location", "သင့်တည်နေရာ မျှဝေရန် တည်နေရာ ခွင့်ပြုချက် လိုအပ်သည်"))
        }
        if (requestCode == REQ_ONBOARD_BACKGROUND) {
            if (hasBackgroundLocation()) {
                val next = backgroundStepNext
                backgroundStepNext = null
                next?.invoke()
            } else {
                mandatoryBackgroundLocation(backgroundStepNext ?: {})
            }
        }
        if (requestCode == REQ_LOCATION_MAP && hasLocationPermission()) {
            startUiLocation()
        }
        if (requestCode == REQ_ONBOARD_LOCATION) {
            if (hasLocationPermission()) {
                startUiLocation()
                LocationService.start(this)
                Engine.onSharingChanged()
                onboardingBackgroundStep()
            } else {
                // Location is mandatory: explain and ask again. If Android
                // will no longer show the prompt, send them to app settings.
                val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.ACCESS_FINE_LOCATION)
                AlertDialog.Builder(this)
                    .setTitle(t("Location is required", "တည်နေရာ လိုအပ်သည်"))
                    .setMessage(
t("Without location permission there is nothing to " +
                            "share, so setup cannot continue.",
                            "တည်နေရာ ခွင့်ပြုချက် မရှိလျှင် မျှဝေစရာ မရှိသဖြင့် ဆက်တင် ဆက်လုပ်၍ မရပါ။") +
                            if (canAskAgain) ""
                            else t("\n\nOpen Settings → Permissions → Location " +
                                "→ Allow, then come back.",
                                "\n\nSettings → Permissions → Location " +
                                "→ Allow ကို ဖွင့်ပြီး ပြန်လာပါ။")
                    )
                    .setCancelable(false)
                    .setPositiveButton(
                        if (canAskAgain) t("Try again", "ထပ်ကြိုးစားပါ") else t("Open settings", "ဆက်တင် ဖွင့်ပါ")
                    ) { _, _ ->
                        if (canAskAgain) {
                            onboardingLocationStep()
                        } else {
                            onboardingWaitingLocationSettings = true
                            try {
                                startActivity(Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName"),
                                ))
                            } catch (_: Exception) {
                                onboardingWaitingLocationSettings = false
                                onboardingLocationStep()
                            }
                        }
                    }
                    .show()
            }
        }
    }

    // ---------- First-run onboarding ----------
    // 1) name  2) location permission  3) battery restriction
    // 4) add people or set up server

    private fun onboardingNameStep() {
        val input = EditText(this).apply {
            hint = t("Your name", "သင့်နာမည်")
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle(t("Welcome to EzyLocShare", "EzyLocShare မှ ကြိုဆိုပါသည်"))
            .setMessage(t("What name should your people see on the map?", "မြေပုံပေါ်တွင် သင့်လူများ မြင်ရမည့် နာမည်က ဘာလဲ?"))
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) Engine.myName = name
                refresh()
                onboardingLocationStep()
            }
            .show()
    }

    private fun onboardingLocationStep() {
        if (hasLocationPermission()) {
            onboardingBackgroundStep()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(t("Allow location", "တည်နေရာ ခွင့်ပြုပါ"))
            .setMessage(
t("Location permission is required — EzyLocShare shares " +
                    "your live location with the people you add, so it cannot " +
                    "work without it. Choose Precise location so your pin is accurate.",
                    "တည်နေရာ ခွင့်ပြုချက် လိုအပ်သည် — EzyLocShare သည် သင်ထည့်ထားသော လူများနှင့် " +
                    "တိုက်ရိုက် တည်နေရာ မျှဝေသဖြင့် ၎င်းမရှိဘဲ အလုပ်မလုပ်နိုင်ပါ။ သင့်ပင် တိကျစေရန် " +
                    "Precise location ကို ရွေးပါ။")
            )
            .setCancelable(false)
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                val needed = mutableListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
                if (Build.VERSION.SDK_INT >= 33) {
                    needed.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                ActivityCompat.requestPermissions(
                    this, needed.toTypedArray(), REQ_ONBOARD_LOCATION)
            }
            .show()
    }

    private fun onboardingBackgroundStep() {
        mandatoryBackgroundLocation { onboardingBatteryStep() }
    }

    /**
     * "Allow all the time" location is mandatory: setup (and normal
     * use) cannot continue without it. The dialog cannot be dismissed;
     * denying loops back with an explanation and a Settings path.
     */
    private fun mandatoryBackgroundLocation(next: () -> Unit) {
        if (hasBackgroundLocation()) {
            next()
            return
        }
        if (backgroundDialogShowing) return
        backgroundStepNext = next
        backgroundDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(t("Allow location all the time", "တည်နေရာကို အချိန်တိုင်း ခွင့်ပြုပါ"))
            .setMessage(
t("EzyLocShare shares your live location always with your " +
                    "people, so \"Allow all the time\" location is required. " +
                    "Without it, sharing stops when the phone closes the app " +
                    "or restarts.\n\n" +
                    "On the next screen, tap Permissions → Location → " +
                    "Allow all the time, then come back.",
                    "EzyLocShare သည် သင့်လူများနှင့် တိုက်ရိုက် တည်နေရာကို အမြဲ မျှဝေသဖြင့် " +
                    "\"အချိန်တိုင်း ခွင့်ပြုပါ\" တည်နေရာ လိုအပ်သည်။ ၎င်းမရှိလျှင် ဖုန်းက " +
                    "အက်ပ်ကို ပိတ်သောအခါ သို့မဟုတ် ပြန်စသောအခါ မျှဝေခြင်း ရပ်သွားမည်။\n\n" +
                    "နောက်မျက်နှာပြင်တွင် Permissions → Location → " +
                    "Allow all the time ကို နှိပ်ပြီး ပြန်လာပါ။")
            )
            .setCancelable(false)
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                backgroundDialogShowing = false
                waitingBackgroundSettings = true
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    REQ_ONBOARD_BACKGROUND,
                )
            }
            .setNegativeButton(t("Open settings", "ဆက်တင် ဖွင့်ပါ")) { _, _ ->
                backgroundDialogShowing = false
                waitingBackgroundSettings = true
                try {
                    startActivity(Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ))
                } catch (_: Exception) {
                    waitingBackgroundSettings = false
                    mandatoryBackgroundLocation(next)
                }
            }
            .show()
    }

    private fun onboardingBatteryStep() {
        if (isBatteryUnrestricted()) {
            onboardingChoiceStep()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(t("Allow unrestricted battery?", "ဘက်ထရီ ကန့်သတ်မထားရန် ခွင့်ပြုမည်လား?"))
            .setMessage(
t("Battery saving can stop sharing in the background. " +
                    "Allow unrestricted battery so your people always see " +
                    "your latest location.\n\nOn Xiaomi/HyperOS also check: " +
                    "Settings → Apps → EzyLocShare → Autostart → On, " +
                    "and Battery saver → No restrictions.",
                    "ဘက်ထရီ ချွေတာခြင်းက နောက်ခံတွင် မျှဝေခြင်းကို ရပ်စေနိုင်သည်။ သင့်လူများ " +
                    "နောက်ဆုံး တည်နေရာကို အမြဲ မြင်ရစေရန် ဘက်ထရီ ကန့်သတ်မထားရန် ခွင့်ပြုပါ။\n\n" +
                    "Xiaomi/HyperOS တွင်လည်း စစ်ဆေးပါ: Settings → Apps → EzyLocShare → " +
                    "Autostart → On, နှင့် Battery saver → No restrictions။")
            )
            .setCancelable(false)
            .setPositiveButton(t("Continue", "ဆက်လုပ်ပါ")) { _, _ ->
                onboardingWaitingBattery = true
                try {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ))
                } catch (_: Exception) {
                    onboardingWaitingBattery = false
                    onboardingChoiceStep()
                }
            }
            .setNegativeButton(t("Not now", "အခုမလုပ်သေးပါ")) { _, _ -> onboardingChoiceStep() }
            .show()
    }

    private fun onboardingChoiceStep() {
        onboardingActive = false
        getSharedPreferences("location_circle", Context.MODE_PRIVATE)
            .edit().putBoolean("onboarded", true).apply()
        ensureSharing()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        box.addView(label(
t("Last step: add people to share with, or set up your server first. " +
                "Scanning a person's QR code can also set the server for you.",
                "နောက်ဆုံးအဆင့်: မျှဝေမည့်လူများ ထည့်ပါ သို့မဟုတ် ဆာဗာ အရင် ဆက်တင်လုပ်ပါ။ " +
                "လူတစ်ဦး၏ QR ကုဒ်ကို စကင်ဖတ်ခြင်းဖြင့်လည်း ဆာဗာ ဆက်တင် ဖြစ်သွားနိုင်သည်။"),
            15f, dialogText
        ).apply { setPadding(0, 0, 0, dp(8)) })
        lateinit var dialog: AlertDialog
        fun choiceButton(text: String, filled: Boolean = false, onClick: () -> Unit) {
            val b = actionButton(text, filled)
            b.setOnClickListener { dialog.dismiss(); onClick() }
            box.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
                .apply { topMargin = dp(10) })
        }
        choiceButton(t("📷 Add people — scan their QR", "📷 လူထည့်ပါ — သူတို့၏ QR စကင်ဖတ်ပါ"), filled = true) { addPersonDialog() }
        if (Engine.brokerHost.isNotBlank()) choiceButton(t("🪪 Add people — show my QR code", "🪪 လူထည့်ပါ — ကျွန်ုပ်၏ QR ကုဒ် ပြပါ")) {
            showQr(t("My QR code", "ကျွန်ုပ်၏ QR ကုဒ်"), Engine.personalJson(),
t("They scan this to add you. This code works one time only — " +
                    "open My QR code again for a fresh one for the next person.",
                    "သူတို့က သင့်ကို ထည့်ရန် ဤကုဒ်ကို စကင်ဖတ်ရမည်။ ဤကုဒ်သည် တစ်ကြိမ်သာ အလုပ်လုပ်သည် — " +
                    "နောက်လူအတွက် ကျွန်ုပ်၏ QR ကုဒ်ကို ထပ်ဖွင့်ပါ။"), copyable = true)
        }
        choiceButton(t("⚙ Set up server", "⚙ ဆာဗာ ဆက်တင်လုပ်ပါ")) { serverSettingsDialog() }
        dialog = AlertDialog.Builder(this)
            .setTitle(t("Add people or set up server", "လူထည့်ပါ သို့မဟုတ် ဆာဗာ ဆက်တင်လုပ်ပါ"))
            .setView(box)
            .setNegativeButton(t("Later", "နောက်မှ"), null)
            .create()
        dialog.show()
    }

    private fun serverSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(label(t("MQTT broker server", "MQTT ဆာဗာ"), 13f, dialogDim))
        val hostInput = EditText(this).apply {
            setText(Engine.brokerHost)
            hint = "e.g. broker.example.com"
            setSingleLine(true)
        }
        box.addView(hostInput)
        box.addView(label("Port", 13f, dialogDim).apply { setPadding(0, dp(10), 0, 0) })
        val portInput = EditText(this).apply {
            setText(Engine.brokerPort.toString())
            hint = "8883"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }
        box.addView(portInput)
        box.addView(label(
t("Enter your MQTT broker. QR codes and share links carry the " +
                "server and port, so adding a person can set it for you.",
                "သင့် MQTT ဆာဗာကို ထည့်ပါ။ QR ကုဒ်နှင့် မျှဝေလင့်ခ်များတွင် ဆာဗာနှင့် port ပါသဖြင့် " +
                "လူထည့်ခြင်းဖြင့် အလိုအလျောက် ဆက်တင် ဖြစ်နိုင်သည်။"),
            13f, dialogDim
        ).apply { setPadding(0, dp(10), 0, 0) })
        AlertDialog.Builder(this)
            .setTitle(t("⚙ Server settings", "⚙ ဆာဗာ ဆက်တင်"))
            .setView(box)
            .setPositiveButton(t("Save & reconnect", "သိမ်း၍ ပြန်ချိတ်ပါ")) { _, _ ->
                val host = hostInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull()
                if (host.isEmpty() || host.contains(" ") || port == null || port !in 1..65535) {
                    toast(t("Enter a valid server and a port between 1 and 65535", "မှန်ကန်သော ဆာဗာနှင့် 1 မှ 65535 အတွင်း port ထည့်ပါ"))
                } else {
                    Engine.setBroker(host, port)
                    toast(t("Broker set to $host:$port — reconnecting", "ဆာဗာ $host:$port ဆက်တင်ပြီးပြီ — ပြန်ချိတ်နေသည်"))
                    refresh()
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun editName() {
        val input = EditText(this).apply {
            setText(Engine.myName)
            hint = t("Your name", "သင့်နာမည်")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Your name")
            .setView(input)
            .setPositiveButton(t("Save", "သိမ်းဆည်းပါ")) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    Engine.myName = name
                    refresh()
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun passwordField(hint: String): EditText {
        return EditText(this).apply {
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(dialogText)
            setHintTextColor(dialogDim)
        }
    }

    private fun backupDialog() {
        val items = arrayOf(
            t("Export backup to file", "အရန်သိမ်းဆည်းမှုကို ဖိုင်သို့ ထုတ်ပါ"),
            t("Copy backup code", "အရန်ကုဒ် ကူးယူပါ"),
            t("Restore from file", "ဖိုင်မှ ပြန်လည်ရယူပါ"),
            t("Restore from pasted code", "ကူးထည့်ထားသော ကုဒ်မှ ပြန်လည်ရယူပါ"),
        )
        AlertDialog.Builder(this)
            .setTitle(t("Backup / Restore", "အရန်သိမ်း / ပြန်လည်ရယူ"))
            .setMessage(t("Backup contains your identity, keys and people, " +
                "encrypted with a password. Restore it after reinstalling " +
                "to get everything back without rejoining.",
                "အရန်သိမ်းဆည်းမှုတွင် သင့် အထောက်အထား၊ သော့များနှင့် လူများ ပါဝင်ပြီး စကားဝှက်ဖြင့် " +
                "ကုဒ်ဝှက်ထားသည်။ အက်ပ် ပြန်ထည့်ပြီးနောက် ပြန်လည်ရယူလျှင် ပြန်ဝင်စရာမလိုဘဲ အားလုံး ပြန်ရမည်။"))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> exportPasswordDialog(toFile = true)
                    1 -> exportPasswordDialog(toFile = false)
                    2 -> {
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        startActivityForResult(intent, 7002)
                    }
                    3 -> restorePasteDialog()
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun exportPasswordDialog(toFile: Boolean) {
        val input = passwordField(t("Backup password (min 6 characters)", "အရန်စကားဝှက် (အနည်းဆုံး 6 လုံး)"))
        AlertDialog.Builder(this)
            .setTitle(t("Set backup password", "အရန်စကားဝှက် သတ်မှတ်ပါ"))
            .setView(input)
            .setPositiveButton("Export") { _, _ ->
                val password = input.text.toString()
                if (password.length < 6) {
                    toast(t("Password too short", "စကားဝှက် တိုလွန်းသည်"))
                    return@setPositiveButton
                }
                val text = Engine.exportBackup(password)
                if (toFile) {
                    pendingExportText = text
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "location-circle-backup.json")
                    }
                    startActivityForResult(intent, 7001)
                } else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("EzyLocShare backup", text))
                    toast(t("Backup code copied — store it somewhere safe", "အရန်ကုဒ် ကူးယူပြီးပြီ — လုံခြုံသောနေရာတွင် သိမ်းပါ"))
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun restorePasteDialog() {
        val input = EditText(this).apply {
            hint = t("Paste backup code", "အရန်ကုဒ် ကူးထည့်ပါ")
            minLines = 3
            setTextColor(dialogText)
            setHintTextColor(dialogDim)
        }
        AlertDialog.Builder(this)
            .setTitle(t("Restore backup", "အရန်သိမ်းဆည်းမှု ပြန်လည်ရယူပါ"))
            .setView(input)
            .setPositiveButton("Next") { _, _ ->
                pendingRestoreText = input.text.toString()
                restorePasswordDialog()
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun restorePasswordDialog() {
        val text = pendingRestoreText ?: return
        val input = passwordField(t("Backup password", "အရန်စကားဝှက်"))
        AlertDialog.Builder(this)
            .setTitle(t("Enter backup password", "အရန်စကားဝှက် ထည့်ပါ"))
            .setMessage(t("This replaces the current identity and people.", "ဤအရာက လက်ရှိ အထောက်အထားနှင့် လူများကို အစားထိုးမည်။"))
            .setView(input)
            .setPositiveButton("Restore") { _, _ ->
                val ok = Engine.importBackup(text, input.text.toString())
                pendingRestoreText = null
                if (ok) {
                    lastMapMemberCount = -1
                    ensureSharing()
                    refresh()
                    toast(t("Backup restored — identity and people are back", "အရန်သိမ်းဆည်းမှု ပြန်လည်ရယူပြီးပြီ — အထောက်အထားနှင့် လူများ ပြန်ရပြီ"))
                } else {
                    toast(t("Restore failed — wrong password or bad backup", "ပြန်လည်ရယူမှု မအောင်မြင်ပါ — စကားဝှက် မှားသည် သို့မဟုတ် အရန်ဖိုင် ပျက်သည်"))
                }
            }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    private fun handleBackupFileResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            7001 -> {
                val text = pendingExportText ?: return
                pendingExportText = null
                try {
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    toast("Backup saved")
                } catch (e: Exception) {
                    toast(t("Could not save backup: ${e.message}", "အရန်သိမ်း၍ မရပါ: ${e.message}"))
                }
            }
            7002 -> {
                try {
                    val text = contentResolver.openInputStream(uri)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    } ?: return
                    pendingRestoreText = text
                    restorePasswordDialog()
                } catch (e: Exception) {
                    toast(t("Could not read backup: ${e.message}", "အရန်ဖိုင် ဖတ်၍ မရပါ: ${e.message}"))
                }
            }
        }
    }

    private fun pasteCodeDialog() {
        val input = EditText(this).apply { hint = t("Paste share link here", "မျှဝေလင့်ခ် ဤနေရာတွင် ကူးထည့်ပါ") }
        AlertDialog.Builder(this)
            .setTitle(t("Paste share link", "မျှဝေလင့်ခ် ကူးထည့်ပါ"))
            .setView(input)
            .setPositiveButton(t("Add", "ထည့်ပါ")) { _, _ -> handleScanned(input.text.toString().trim()) }
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .show()
    }

    /** Add a person: scan their QR, or paste their share link. */
    private fun addPersonDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        lateinit var dialog: AlertDialog
        fun choice(text: String, filled: Boolean = false, onClick: () -> Unit) {
            val b = actionButton(text, filled)
            b.setOnClickListener { dialog.dismiss(); onClick() }
            box.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
                .apply { topMargin = dp(10) })
        }
        choice(t("📷 Scan QR code", "📷 QR ကုဒ် စကင်ဖတ်ပါ"), filled = true) { startScan() }
        choice(t("📋 Paste share link", "📋 မျှဝေလင့်ခ် ကူးထည့်ပါ")) { pasteCodeDialog() }
        dialog = AlertDialog.Builder(this)
            .setTitle(t("Add a person", "လူထည့်ပါ"))
            .setView(box)
            .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
            .create()
        dialog.show()
    }

    private fun startScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt(t("Scan their EzyLocShare QR code", "သူတို့၏ EzyLocShare QR ကုဒ်ကို စကင်ဖတ်ပါ"))
            .setBeepEnabled(false)
            .setOrientationLocked(true)
            .initiateScan()
    }

    @Deprecated("ZXing integration uses onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 7001 || requestCode == 7002) {
            handleBackupFileResult(requestCode, resultCode, data)
            return
        }
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            val contents = result.contents
            if (contents != null) handleScanned(contents)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun handleScanned(rawText: String) {
        try {
            var text = rawText.trim()
            if (text.startsWith("ezylocshare://")) {
                val encoded = text.substringAfter("d=", "")
                val decoded = android.util.Base64.decode(
                    encoded, android.util.Base64.URL_SAFE)
                text = String(decoded, Charsets.UTF_8)
            }
            val o = JSONObject(text)
            when (o.optString("type")) {
                "ezylocshare-member" -> {
                    val targetId = o.getString("memberId")
                    val targetName = o.optString("name", "Person")
                    val targetKey = o.optString("deviceKey")
                    val targetToken = o.optString("token")
                    if (targetId == Engine.memberId) {
                        toast(t("That is your own code", "ဤသည်မှာ သင့်ကိုယ်ပိုင်ကုဒ် ဖြစ်သည်"))
                        return
                    }
                    if (targetToken.isEmpty()) {
                        toast(t("That code is old or already used — ask them for a fresh My QR code", "ဤကုဒ်သည် အဟောင်း သို့မဟုတ် သုံးပြီးသား ဖြစ်သည် — ကုဒ်အသစ် တောင်းပါ"))
                        return
                    }
                    if (Engine.isContact(targetId)) {
                        toast(t("You already share locations with $targetName", "$targetName နှင့် တည်နေရာ မျှဝေနေပြီးဖြစ်သည်"))
                        return
                    }
                    val targetHost0 = o.optString("host", "")
                    val targetPort0 = o.optInt("port", Engine.DEFAULT_PORT)
                    val differentServer = targetHost0.isNotBlank() &&
                        Engine.brokerHost.isNotBlank() &&
                        (targetHost0 != Engine.brokerHost ||
                            targetPort0 != Engine.brokerPort)
                    val addMessage = if (differentServer) {
t("$targetName uses a different server " +
                            "($targetHost0:$targetPort0). To see each other you " +
                            "must use the same server. Switching will stop " +
                            "updates from your people on " +
                            "${Engine.brokerHost}:${Engine.brokerPort}.",
                            "$targetName သည် ဆာဗာအခြား ($targetHost0:$targetPort0) ကို သုံးနေသည်။ " +
                            "အချင်းချင်း မြင်ရရန် ဆာဗာတူညီရမည်။ ဆာဗာပြောင်းလျှင် " +
                            "${Engine.brokerHost}:${Engine.brokerPort} ပေါ်ရှိ သင့်လူများထံမှ အပ်ဒိတ်များ ရပ်သွားမည်။")
                    } else {
t("They will get an approval request. Once they approve, " +
                            "you will see each other's live location.",
                            "သူတို့ထံ လက်ခံရန် တောင်းခံမှု ရောက်မည်။ သူတို့ လက်ခံလျှင် " +
                            "အချင်းချင်း တိုက်ရိုက် တည်နေရာ မြင်ရမည်။")
                    }
                    AlertDialog.Builder(this)
                        .setTitle(t("Add $targetName?", "$targetName ကို ထည့်မည်လား?"))
                        .setMessage(addMessage)
                        .setPositiveButton(
                            if (differentServer) t("Switch server & add", "ဆာဗာပြောင်း၍ ထည့်ပါ") else t("Add", "ထည့်ပါ")
                        ) { _, _ ->
                            if (Engine.brokerHost.isBlank() || differentServer) {
                                Engine.setBroker(targetHost0, targetPort0)
                            }
                            // One-time code: no key in it. Send the token;
                            // they add us and send their key back.
                            Engine.addPending(targetId)
                            ensureSharing()
                            refresh()
                            val targetHost = o.optString("host", Engine.brokerHost)
                            val targetPort = o.optInt("port", Engine.brokerPort)
                            val targetPub = o.optString("pub").ifEmpty { null }
                            Thread {
                                val ok = Engine.sendSubscribeRequest(
                                    targetId, targetPub, targetHost, targetPort,
                                    token = targetToken)
                                runOnUiThread {
                                    if (ok) toast(t("Request sent to $targetName — you will see each other in a moment", "$targetName ထံ တောင်းခံမှု ပို့ပြီးပြီ — ခဏအတွင်း အချင်းချင်း မြင်ရမည်"))
                                    else toast(t("Request could not be sent — check connection and try the code again", "တောင်းခံမှု ပို့၍ မရပါ — ချိတ်ဆက်မှု စစ်ဆေးပြီး ကုဒ်ကို ထပ်ကြိုးစားပါ"))
                                }
                            }.start()
                        }
                        .setNegativeButton(t("Cancel", "မလုပ်တော့ပါ"), null)
                        .show()
                }
                "kzn-circle" ->
                    toast(t("Circles are gone — ask them for their My QR code instead", "အဝိုင်းများ မရှိတော့ပါ — သူတို့၏ QR ကုဒ်ကို တောင်းပါ"))
                else -> toast(t("That QR code is not a EzyLocShare code", "ဤ QR ကုဒ်သည် EzyLocShare ကုဒ် မဟုတ်ပါ"))
            }
        } catch (e: Exception) {
            toast(t("That QR code is not a EzyLocShare code", "ဤ QR ကုဒ်သည် EzyLocShare ကုဒ် မဟုတ်ပါ"))
        }
    }

    private fun showQr(title: String, payload: String, caption: String, copyable: Boolean = false) {
        val size = 720
        val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        box.addView(ImageView(this).apply {
            setImageBitmap(bitmap)
            layoutParams = LinearLayout.LayoutParams(dp(280), dp(280))
        })
        box.addView(label(caption, 14f, dialogDim).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(t("Done", "ပြီးပါပြီ"), null)
        if (copyable) {
            builder.setNeutralButton(t("Copy share link", "မျှဝေလင့်ခ် ကူးယူပါ")) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val encoded = android.util.Base64.encodeToString(
                    payload.toByteArray(Charsets.UTF_8),
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
                val link = "ezylocshare://add?d=$encoded"
                cm.setPrimaryClip(ClipData.newPlainText("EzyLocShare invite", link))
                toast(t("Share link copied — it works one time only, send it privately", "မျှဝေလင့်ခ် ကူးယူပြီးပြီ — တစ်ကြိမ်သာ အလုပ်လုပ်သည်၊ ကိုယ်ပိုင် ပို့ပါ"))
            }
        }
        builder.show()
    }

    companion object {
        private const val REQ_LOCATION = 1251
        private const val REQ_CAMERA = 1252
        private const val REQ_LOCATION_MAP = 1253
        private const val REQ_BACKGROUND_LOCATION = 1254
        private const val REQ_ONBOARD_LOCATION = 1255
        private const val REQ_ONBOARD_BACKGROUND = 1256

        private val MAP_HTML = """
<!DOCTYPE html><html><head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<style>html,body,#map{height:100%;margin:0;padding:0;background:#e8ece9}
.pin{width:34px;height:34px;border-radius:50% 50% 50% 0;transform:rotate(-45deg);
border:2px solid #fff;box-shadow:0 1px 5px rgba(0,0,0,.45);display:flex;align-items:center;justify-content:center}
.pin span{transform:rotate(45deg);color:#fff;font-weight:700;font-size:15px;font-family:sans-serif}
.off{opacity:.45}
.lbl{background:rgba(255,255,255,.92);border:none;box-shadow:0 1px 4px rgba(0,0,0,.35);
font:600 12px sans-serif;color:#17201c;padding:2px 7px;border-radius:9px}
.lbl:before{display:none}</style></head>
<body><div id="map"></div><script>
var map=L.map('map',{zoomControl:false}).setView([16.8409,96.1735],12);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',
 {maxZoom:19,attribution:'© OpenStreetMap'}).addTo(map);
function esc(s){return String(s||'').replace(/[&<>"']/g,function(c){
 return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c];});}
var markers={},circles={},fitted=false,followId=null;
map.on('dragstart',function(){followId=null;});
function updateMembers(list,fit){
 var seen={};
 list.forEach(function(m){
  seen[m.id]=1;
  var safeName=esc(m.name);
  var safeInitial=esc((m.name||'?').charAt(0).toUpperCase());
  var safeColor=esc(m.color);
  var icon=L.divIcon({className:'',iconSize:[34,34],iconAnchor:[17,34],
   html:'<div class="pin'+(m.online?'':' off')+'" style="background:'+safeColor+'"><span>'+
        safeInitial+'</span></div>'});
  if(markers[m.id]){markers[m.id].setLatLng([m.lat,m.lng]);markers[m.id].setIcon(icon);}
  else{markers[m.id]=L.marker([m.lat,m.lng],{icon:icon}).addTo(map);}
  markers[m.id].bindPopup('<b>'+safeName+'</b>'+(m.online?'':' (offline)'));
  markers[m.id].bindTooltip(safeName,{permanent:true,direction:'top',
   offset:[0,-36],className:'lbl'});
  if(circles[m.id]){circles[m.id].setLatLng([m.lat,m.lng]);circles[m.id].setRadius(m.acc||0);}
  else if(m.acc>0){circles[m.id]=L.circle([m.lat,m.lng],{radius:m.acc,color:m.color,weight:1,fillOpacity:.12}).addTo(map);}
 });
 Object.keys(markers).forEach(function(id){
  if(!seen[id]){map.removeLayer(markers[id]);delete markers[id];
   if(circles[id]){map.removeLayer(circles[id]);delete circles[id];}}});
 var fol=list.filter(function(m){return m.id===followId;})[0];
 if(fol){map.panTo([fol.lat,fol.lng],{animate:true});}
 else if(list.length&&(!fitted||fit)){
  var b=L.latLngBounds(list.map(function(m){return[m.lat,m.lng];}));
  if(list.length===1){map.setView(b.getCenter(),15);}
  else{map.fitBounds(b.pad(0.25));}
  fitted=true;}
}
function fitAll(){followId=null;
 var pts=Object.keys(markers).map(function(id){return markers[id].getLatLng();});
 if(!pts.length)return;
 if(pts.length===1){map.setView(pts[0],15);}
 else{map.fitBounds(L.latLngBounds(pts).pad(0.25));}
 fitted=true;
}
function centerOn(lat,lng,id){followId=id||null;map.setView([lat,lng],16);fitted=true;}
function focusMember(id){
 if(markers[id]){followId=id;map.setView(markers[id].getLatLng(),16);markers[id].openPopup();fitted=true;}
}
</script></body></html>
""".trimIndent()
    }
}
