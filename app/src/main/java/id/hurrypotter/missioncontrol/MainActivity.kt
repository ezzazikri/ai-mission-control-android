package id.hurrypotter.missioncontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * AI Mission Control Android.
 *
 * Satu Activity, satu WebView per akun yang dibuat sekali lalu
 * disembunyikan/ditampilkan saat pindah sheet (tidak dihancurkan,
 * tidak reload, akun pekerja tetap hidup di belakang).
 * Sesi login terpisah per akun memakai multi-profile AndroidX WebKit.
 *
 * Sidebar berisi navigasi Room Chat dan Email. Tampilan Email adalah
 * panel Email OTP semi-otomatis yang terhubung ke inbox.hurrypotter.ai.id:
 * aplikasi membuat alamat, mengisi kolom email/kode di sheet aktif, dan
 * menunggu kode masuk; klik daftar/captcha/verifikasi tetap oleh pengguna.
 */
class MainActivity : Activity() {

    data class Account(
        val id: String,
        var platform: String,
        var label: String,
        var role: String,
        var email: String = "",
        var pinned: Boolean = false,
        var lastUrl: String = ""
    )

    companion object {
        private val PLATFORM_URLS = mapOf(
            "Muse" to "https://muse.ai",
            "Claude" to "https://claude.ai",
            "ChatGPT" to "https://chatgpt.com",
            "DeepSeek" to "https://chat.deepseek.com",
            "Gemini" to "https://gemini.google.com"
        )
        private const val PREFS = "mission_control"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE = "active_id"
        private const val KEY_PENDING_DELETE = "pending_profile_delete"
        private const val KEY_WARNED_NO_PROFILE = "warned_no_multiprofile"
        private const val KEY_API_KEY = "inbox_api_key"
        private const val KEY_DOMAIN = "inbox_domain"
        private const val KEY_SLEEP_MINUTES = "sleep_minutes"
        private const val INBOX_BASE = "https://inbox.hurrypotter.ai.id"
        private val FALLBACK_DOMAINS = listOf("hurrypotter.ai.id", "autodc.web.id")

        private val COLOR_BG = Color.parseColor("#101613")
        private val COLOR_SURFACE = Color.parseColor("#151D18")
        private val COLOR_CARD = Color.parseColor("#182219")
        private val COLOR_BORDER = Color.parseColor("#2E4234")
        private val COLOR_TEXT = Color.parseColor("#EEF3EE")
        private val COLOR_CHIP_TEXT = Color.parseColor("#C7D4C9")
        private val COLOR_MUTED = Color.parseColor("#93A698")
        private val COLOR_ACCENT = Color.parseColor("#35E0A1")
        private val COLOR_DARK_TEXT = Color.parseColor("#07130C")
        private val COLOR_DANGER = Color.parseColor("#FFB4A2")
    }

    private lateinit var prefs: SharedPreferences
    private var accounts: MutableList<Account> = mutableListOf()
    private var activeId: String? = null

    /** WebView per akun; dibuat sekali, lalu hide/show. */
    private val webViews = mutableMapOf<String, WebView>()
    private val lastUsed = mutableMapOf<String, Long>()
    private var searchQuery = ""
    private var sleepMinutes = 30
    private val sleepHandler = Handler(Looper.getMainLooper())
    // Deteksi agent selesai menjawab: polling keadaan halaman tiap akun hidup.
    private data class DoneState(
        var wasBusy: Boolean = false,
        var busyStartLen: Int = 0,
        var lastLen: Int = 0,
        var lastChange: Long = System.currentTimeMillis(),
        var grew: Boolean = false
    )
    private val doneStates = mutableMapOf<String, DoneState>()
    private val doneUnread = mutableSetOf<String>()
    private val doneHandler = Handler(Looper.getMainLooper())
    private val doneRunnable = object : Runnable {
        override fun run() {
            for ((id, webView) in webViews.toMap()) {
                val account = accounts.firstOrNull { it.id == id } ?: continue
                webView.evaluateJavascript(
                    "(function(){var els=document.querySelectorAll('button[aria-label*=\"stop\" i],[data-testid*=\"stop\" i],button[aria-label*=\"berhenti\" i]');" +
                    "var busy=false;for(var i=0;i<els.length;i++){if(els[i].offsetParent!==null||els[i].getClientRects().length>0){busy=true;break;}}" +
                    "return JSON.stringify({busy:busy,len:(document.body&&document.body.innerText||'').length});})()"
                ) { result ->
                    try {
                        val decoded = org.json.JSONTokener(result ?: return@evaluateJavascript).nextValue() as? String ?: return@evaluateJavascript
                        val obj = JSONObject(decoded)
                        val busy = obj.optBoolean("busy")
                        val len = obj.optInt("len")
                        val state = doneStates.getOrPut(id) { DoneState() }
                        val now = System.currentTimeMillis()
                        if (busy && !state.wasBusy) state.busyStartLen = len
                        if (state.wasBusy && !busy && len > state.busyStartLen + 20) {
                            notifyAgentDone(account)
                            state.grew = false
                        }
                        if (len > state.lastLen + 200) {
                            state.grew = true
                            state.lastChange = now
                        }
                        if (state.grew && !busy && now - state.lastChange > 8000) {
                            notifyAgentDone(account)
                            state.grew = false
                        }
                        state.lastLen = len
                        state.wasBusy = busy
                    } catch (e: Exception) { /* halaman belum siap */ }
                }
            }
            doneHandler.postDelayed(this, 3000L)
        }
    }

    /** Tanpa popup: tandai sheet dengan lampu biru sampai dibuka. */
    private fun notifyAgentDone(account: Account) {
        if (account.id == activeId && currentView == "room") return
        if (doneUnread.add(account.id)) {
            renderSidebar()
            renderChips()
        }
    }

    private val autoSleepRunnable = object : Runnable {
        override fun run() {
            if (sleepMinutes > 0) {
                val limit = sleepMinutes * 60_000L
                val now = System.currentTimeMillis()
                for (account in accounts.toList()) {
                    if (account.id == activeId) continue
                    if (!webViews.containsKey(account.id)) continue
                    if (now - (lastUsed[account.id] ?: 0L) > limit) sleepAccount(account)
                }
            }
            sleepHandler.postDelayed(this, 60_000L)
        }
    }

    private lateinit var chipRow: LinearLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var webContainer: FrameLayout
    private lateinit var emptyText: TextView
    private lateinit var bannerText: TextView

    // Sidebar + navigasi Room Chat / Email.
    private lateinit var sidebarOverlay: FrameLayout
    private lateinit var navRoomButton: Button
    private lateinit var navEmailButton: Button
    private lateinit var sidebarAccountList: LinearLayout
    private var currentView = "room"

    // Tampilan Email.
    private lateinit var emailScroll: ScrollView
    private lateinit var apiKeySection: LinearLayout
    private lateinit var apiKeyInput: EditText
    private lateinit var emailMainSection: LinearLayout
    private lateinit var emailSheetLabel: TextView
    private lateinit var emailAddressText: TextView
    private lateinit var domainSpinner: Spinner
    private lateinit var emailStatusText: TextView
    private lateinit var waitButton: Button
    private lateinit var codeSection: LinearLayout
    private lateinit var codeText: TextView
    private lateinit var linkButton: Button
    private var domainOptions: List<String> = FALLBACK_DOMAINS
    private var lastActionAt: Long = 0L
    private var pendingOtp: String = ""
    private var pendingLink: String = ""
    private var codeForEmail: String = ""

    @Volatile
    private var waitingForCode = false

    @Volatile
    private var waitGeneration = 0

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // Bersihkan profile akun yang kemarin gagal dihapus (masih terkunci),
        // sebelum WebView akun mana pun dibuat.
        processPendingProfileDeletes()

        loadAccounts()
        sleepMinutes = prefs.getInt(KEY_SLEEP_MINUTES, 30)
        buildUi()
        sleepHandler.postDelayed(autoSleepRunnable, 60_000L)
        doneHandler.postDelayed(doneRunnable, 3000L)
        renderChips()
        renderSidebar()
        activeId?.let { showAccount(it) }
        warnIfMultiProfileUnsupported()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int = 10): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    /** Latar kapsul (sudut penuh) untuk chip sheet akun. */
    private fun pillBg(fill: Int, stroke: Int, dashed: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(fill)
            if (dashed) {
                setStroke(dp(1), stroke, dp(4).toFloat(), dp(3).toFloat())
            } else {
                setStroke(dp(1), stroke)
            }
        }

    private fun circleButton(symbol: String, onClick: (View) -> Unit): Button =
        Button(this).apply {
            text = symbol
            setTextColor(COLOR_ACCENT)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), COLOR_BORDER)
            }
            minWidth = 0
            minHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { onClick(it) }
        }

    private fun primaryButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(COLOR_DARK_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = roundedBg(COLOR_ACCENT, COLOR_ACCENT, radiusDp = 999)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener { onClick() }
        }

    private fun outlineButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(COLOR_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = roundedBg(Color.TRANSPARENT, COLOR_ACCENT, radiusDp = 999)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener { onClick() }
        }

    private fun fieldLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(COLOR_MUTED)
        textSize = 12f
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun styledAdapter(items: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(
            this@MainActivity, android.R.layout.simple_spinner_item, items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(COLOR_TEXT)
                }
            }

            override fun getDropDownView(
                position: Int, convertView: View?, parent: ViewGroup
            ): View {
                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(COLOR_TEXT)
                    setBackgroundColor(COLOR_CARD)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
            }
        }.apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun styledSpinner(items: List<String>): Spinner = Spinner(this).apply {
        adapter = styledAdapter(items)
        background = roundedBg(COLOR_BG, COLOR_BORDER)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun styledInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(COLOR_TEXT)
        setHintTextColor(COLOR_MUTED)
        background = roundedBg(COLOR_BG, COLOR_BORDER)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun buildUi() {
        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Navbar atas: hamburger kiri, judul, tombol titik tiga kanan.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }
        topBar.addView(circleButton("☰") { openSidebar() })
        topBar.addView(TextView(this).apply {
            text = "Mission Control"
            setTextColor(COLOR_TEXT)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(circleButton("⋮") { showAccountMenu(it) })
        mainColumn.addView(topBar)

        // Chip sheet akun, bisa digeser horizontal (tampilan Room Chat saja).
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(10))
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(COLOR_SURFACE)
            addView(chipRow)
        }
        mainColumn.addView(chipScroll)

        // Banner peringatan (mis. multi-profile tidak didukung).
        bannerText = TextView(this).apply {
            visibility = View.GONE
            setTextColor(COLOR_DANGER)
            setBackgroundColor(COLOR_CARD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            textSize = 13f
        }
        mainColumn.addView(bannerText)

        // Area isi: WebView akun (Room Chat) atau panel Email, bergantian.
        val contentArea = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        webContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.WHITE)
        }
        emptyText = TextView(this).apply {
            text = "Belum ada akun.\nTekan + Akun di atas untuk menambah akun."
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        webContainer.addView(emptyText)
        contentArea.addView(webContainer)

        emailScroll = buildEmailView()
        emailScroll.visibility = View.GONE
        contentArea.addView(emailScroll)
        mainColumn.addView(contentArea)

        val root = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            addView(mainColumn)
            addView(buildSidebar())
        }
        setContentView(root)
    }

    // ------------------------------------------------------------- Sidebar

    private fun buildSidebar(): FrameLayout {
        sidebarOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        // Area gelap di luar panel: tap untuk menutup.
        sidebarOverlay.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { closeSidebar() }
        })

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                dp(270), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START
            )
            isClickable = true
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = "Mission Control"
            setTextColor(COLOR_TEXT)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        titleRow.addView(circleButton("✕") { closeSidebar() })
        panel.addView(titleRow)

        navRoomButton = Button(this).apply {
            text = "Room Chat"
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setOnClickListener { showView("room"); closeSidebar() }
        }
        panel.addView(navRoomButton)

        navEmailButton = Button(this).apply {
            text = "Email"
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { showView("email"); closeSidebar() }
        }
        panel.addView(navEmailButton)

        panel.addView(fieldLabel("Akun"))

        panel.addView(styledInput("Cari akun...").apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    renderSidebar()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        })
        val sleepOptions = listOf(0, 15, 30, 60)
        panel.addView(styledSpinner(sleepOptions.map {
            if (it == 0) "Tidur otomatis: mati" else "Tidur otomatis: $it menit"
        }).apply {
            setSelection(sleepOptions.indexOf(sleepMinutes).coerceAtLeast(0))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    sleepMinutes = sleepOptions[pos]
                    prefs.edit().putInt(KEY_SLEEP_MINUTES, sleepMinutes).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        })
        panel.addView(outlineButton("Tidurkan semua kecuali aktif") {
            for (account in accounts.toList()) {
                if (account.id != activeId) sleepAccount(account)
            }
            renderSidebar()
            renderChips()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        sidebarAccountList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        panel.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(sidebarAccountList)
        })

        sidebarOverlay.addView(panel)
        return sidebarOverlay
    }

    private fun renderSidebar() {
        fun styleNav(button: Button, active: Boolean) {
            button.setTextColor(if (active) COLOR_DARK_TEXT else COLOR_CHIP_TEXT)
            if (active) button.setTypeface(button.typeface, Typeface.BOLD)
            else button.setTypeface(button.typeface, Typeface.NORMAL)
            button.background = roundedBg(
                if (active) COLOR_ACCENT else Color.TRANSPARENT,
                if (active) COLOR_ACCENT else COLOR_BORDER,
                radiusDp = 12
            )
        }
        styleNav(navRoomButton, currentView == "room")
        styleNav(navEmailButton, currentView == "email")

        sidebarAccountList.removeAllViews()
        for (account in sortedAccounts().filter {
            searchQuery.isBlank() ||
                "${it.label} ${it.platform} ${it.role} ${it.email}".lowercase().contains(searchQuery)
        }) {
            val isActive = account.id == activeId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(
                    if (isActive) COLOR_CARD else Color.TRANSPARENT,
                    if (isActive) COLOR_ACCENT else Color.TRANSPARENT,
                    radiusDp = 12
                )
                setPadding(dp(12), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                isClickable = true
                setOnClickListener {
                    showAccount(account.id)
                    closeSidebar()
                }
                setOnLongClickListener {
                    showMoveAccountDialog(account)
                    true
                }
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            texts.addView(TextView(this).apply {
                val awakeMark = when {
                    account.id == activeId -> "●"
                    doneUnread.contains(account.id) -> "●"
                    webViews.containsKey(account.id) -> "●"
                    else -> "○"
                }
                text = "$awakeMark ${account.label}"
                setTextColor(
                    when {
                        isActive -> COLOR_ACCENT
                        doneUnread.contains(account.id) -> Color.parseColor("#3B82F6")
                        else -> COLOR_TEXT
                    }
                )
                if (isActive) setTypeface(typeface, Typeface.BOLD)
                textSize = 15f
            })
            texts.addView(TextView(this).apply {
                val base = if (account.role.isBlank()) account.platform
                else "${account.platform} · ${account.role}"
                text = if (webViews.containsKey(account.id)) base else "$base · tidur"
                setTextColor(COLOR_MUTED)
                textSize = 12f
            })
            row.addView(texts)
            fun miniButton(symbol: String, active: Boolean, action: () -> Unit) = Button(this).apply {
                text = symbol
                setTextColor(if (active) COLOR_ACCENT else COLOR_MUTED)
                textSize = 14f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), if (active) COLOR_ACCENT else COLOR_BORDER)
                }
                minWidth = 0
                minHeight = 0
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(4) }
                setOnClickListener { action() }
            }
            row.addView(miniButton("📌", account.pinned) {
                account.pinned = !account.pinned
                saveAccounts()
                renderSidebar()
                renderChips()
            })
            row.addView(miniButton("↻", false) { restartAccount(account) })
            row.addView(miniButton("⏻", webViews.containsKey(account.id)) {
                if (webViews.containsKey(account.id)) {
                    sleepAccount(account)
                    renderSidebar()
                    renderChips()
                } else {
                    showAccount(account.id)
                    closeSidebar()
                }
            })
            row.addView(Button(this).apply {
                text = "✎"
                setTextColor(COLOR_ACCENT)
                textSize = 16f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), COLOR_BORDER)
                }
                minWidth = 0
                minHeight = 0
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                setOnClickListener { showEditAccountDialog(account) }
            })
            sidebarAccountList.addView(row)
        }

        sidebarAccountList.addView(Button(this).apply {
            text = "+ Akun"
            setTextColor(COLOR_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = pillBg(Color.TRANSPARENT, COLOR_ACCENT, dashed = true)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                closeSidebar()
                showAddAccountDialog()
            }
        })
    }

    private fun openSidebar() {
        renderSidebar()
        sidebarOverlay.visibility = View.VISIBLE
        sidebarOverlay.bringToFront()
    }

    private fun closeSidebar() {
        sidebarOverlay.visibility = View.GONE
    }

    /** Pindah Room Chat <-> Email tanpa menghancurkan/reload WebView akun. */
    private fun showView(name: String) {
        currentView = name
        val isRoom = name == "room"
        webContainer.visibility = if (isRoom) View.VISIBLE else View.GONE
        chipScroll.visibility = if (isRoom) View.VISIBLE else View.GONE
        emailScroll.visibility = if (isRoom) View.GONE else View.VISIBLE
        renderSidebar()
        if (!isRoom) {
            refreshEmailView()
            loadDomains()
        }
    }

    private fun renderChips() {
        chipRow.removeAllViews()
        for (account in sortedAccounts()) {
            val isActive = account.id == activeId
            val chip = Button(this).apply {
                val awakeMark = if (webViews.containsKey(account.id) || doneUnread.contains(account.id)) "●" else "○"
                text = "$awakeMark ${account.label}"
                setTextColor(
                    when {
                        isActive -> COLOR_DARK_TEXT
                        doneUnread.contains(account.id) -> Color.parseColor("#3B82F6")
                        else -> COLOR_CHIP_TEXT
                    }
                )
                if (isActive) setTypeface(typeface, Typeface.BOLD)
                isAllCaps = false
                background = pillBg(
                    if (isActive) COLOR_ACCENT else Color.TRANSPARENT,
                    if (isActive) COLOR_ACCENT else COLOR_BORDER
                )
                minWidth = 0
                minHeight = 0
                setPadding(dp(16), dp(7), dp(16), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener { showAccount(account.id) }
            }
            chipRow.addView(chip)
        }
        // Chip "+ Akun": jalan tambah akun dari Room Chat.
        chipRow.addView(Button(this).apply {
            text = "+ Akun"
            setTextColor(COLOR_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = pillBg(Color.TRANSPARENT, COLOR_ACCENT, dashed = true)
            minWidth = 0
            minHeight = 0
            setPadding(dp(16), dp(7), dp(16), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showAddAccountDialog() }
        })
        val activeAsleep = activeId != null && !webViews.containsKey(activeId)
        emptyText.visibility = if (accounts.isEmpty() || activeAsleep) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------- Akun

    private fun activeAccount(): Account? = accounts.firstOrNull { it.id == activeId }

    private fun loadAccounts() {
        val raw = prefs.getString(KEY_ACCOUNTS, null)
        accounts = if (raw.isNullOrBlank()) {
            (1..5).map { i ->
                Account("muse-$i", "Muse", "Muse-$i", if (i == 1) "Otak utama" else "Pekerja")
            }.toMutableList()
        } else {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Account(
                    o.getString("id"), o.getString("platform"),
                    o.getString("label"), o.optString("role"),
                    o.optString("email"), o.optBoolean("pinned"),
                    o.optString("lastUrl")
                )
            }
        }
        activeId = prefs.getString(KEY_ACTIVE, null)?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.firstOrNull()?.id
        saveAccounts()
    }

    private fun saveAccounts() {
        val arr = JSONArray()
        for (a in accounts) {
            arr.put(JSONObject().apply {
                put("id", a.id); put("platform", a.platform)
                put("label", a.label); put("role", a.role); put("email", a.email)
                put("pinned", a.pinned); put("lastUrl", a.lastUrl)
            })
        }
        prefs.edit()
            .putString(KEY_ACCOUNTS, arr.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    private fun profileName(accountId: String): String = "mc-$accountId"

    /** Akun ter-pin di atas; urutan manual dipertahankan di tiap grup.
     *  Pin hanya soal posisi: akun ter-pin tetap tidur otomatis. */
    private fun sortedAccounts(): List<Account> =
        accounts.filter { it.pinned } + accounts.filter { !it.pinned }

    /** Tidurkan akun: catat halaman terakhir, tutup WebView-nya supaya
     *  RAM/CPU bebas. Sesi login tetap tersimpan di profile-nya. */
    private fun sleepAccount(account: Account) {
        val webView = webViews[account.id] ?: return
        webView.url?.let { if (it.startsWith("https://")) account.lastUrl = it }
        destroyWebView(account.id)
        saveAccounts()
        if (account.id == activeId) {
            emptyText.text = "Sheet ${account.label} sedang tidur.\nKetuk nama akunnya untuk membangunkan."
            emptyText.visibility = View.VISIBLE
        }
    }

    private fun restartAccount(account: Account) {
        sleepAccount(account)
        if (account.id == activeId) showAccount(account.id)
        renderSidebar()
        renderChips()
    }

    /** Pindah posisi sheet, mis. dari sheet 3 ke sheet 1 (tekan lama barisnya). */
    private fun showMoveAccountDialog(account: Account) {
        val positions = accounts.indices.map { "Posisi ${it + 1}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pindah ${account.label} ke...")
            .setItems(positions) { _, which ->
                accounts.remove(account)
                accounts.add(which.coerceIn(0, accounts.size), account)
                saveAccounts()
                renderSidebar()
                renderChips()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Tampilkan sheet akun: buat WebView-nya sekali, sesudah itu hide/show saja. */
    private fun showAccount(id: String) {
        val account = accounts.firstOrNull { it.id == id } ?: return
        activeId = id
        doneUnread.remove(id)
        lastUsed[id] = System.currentTimeMillis()
        emptyText.visibility = View.GONE
        saveAccounts()
        renderChips()
        renderSidebar()

        val webView = webViews.getOrPut(id) { createWebView(account) }
        for ((otherId, other) in webViews) {
            other.visibility = if (otherId == id) View.VISIBLE else View.GONE
        }
        webView.bringToFront()
        if (currentView == "email") refreshEmailView()
    }

    private fun createWebView(account: Account): WebView {
        val webView = WebView(this)

        // Profile dipasang SEBELUM halaman dimuat supaya sesi akun ini
        // terpisah dari akun lain (cookie/storage sendiri).
        if (multiProfileSupported) {
            try {
                WebViewCompat.setProfile(webView, profileName(account.id))
            } catch (e: Exception) {
                showBanner("Sesi terpisah gagal dipasang untuk ${account.label}: ${e.message}")
            }
        }

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                // Tautan non-http (mis. intent aplikasi lain) jangan dibuka di WebView.
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            // Popup login (mis. Google) dibuka di sheet yang sama,
            // bukan dilempar ke browser luar.
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
            ): Boolean {
                val popup = WebView(this@MainActivity)
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?, request: WebResourceRequest?
                    ): Boolean {
                        val url = request?.url?.toString() ?: return true
                        webView.loadUrl(url)
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        webView.visibility = View.GONE
        webContainer.addView(webView)
        val restore = account.lastUrl.takeIf { it.startsWith("https://") }
        webView.loadUrl(restore ?: PLATFORM_URLS[account.platform] ?: PLATFORM_URLS.getValue("Muse"))
        return webView
    }

    private fun destroyWebView(id: String) {
        webViews.remove(id)?.let { webView ->
            webContainer.removeView(webView)
            webView.stopLoading()
            webView.destroy()
        }
    }

    // ------------------------------------------------------------- Aksi

    private fun showAccountMenu(anchor: View) {
        val account = activeAccount()
        PopupMenu(this, anchor).apply {
            menu.add("Edit Sheet").isEnabled = account != null
            menu.add(if (account != null && webViews.containsKey(account.id)) "Tidurkan Sheet" else "Bangunkan Sheet")
                .isEnabled = account != null
            menu.add("Restart Sheet").isEnabled = account != null
            menu.add("Muat Ulang").isEnabled = account != null
            menu.add("Logout Akun Ini").isEnabled = account != null
            menu.add("Hapus Akun").isEnabled = account != null
            menu.add("Tentang")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Edit Sheet" -> account?.let { showEditAccountDialog(it) }
                    "Tidurkan Sheet" -> account?.let { sleepAccount(it); renderSidebar(); renderChips() }
                    "Bangunkan Sheet" -> account?.let { showAccount(it.id) }
                    "Restart Sheet" -> account?.let { restartAccount(it) }
                    "Muat Ulang" -> account?.let { webViews[it.id]?.reload() }
                    "Logout Akun Ini" -> account?.let {
                        confirmDialog(
                            "Logout akun ini",
                            "Logout total ${it.label}? Sesi dan data lokal akun ini dihapus."
                        ) { logoutAccount(it) }
                    }
                    "Hapus Akun" -> account?.let {
                        confirmDialog(
                            "Hapus akun",
                            "Hapus sheet ${it.label} beserta data loginnya dari Mission Control?"
                        ) { deleteAccount(it) }
                    }
                    "Tentang" -> showAboutDialog()
                }
                true
            }
            show()
        }
    }

    private fun logoutAccount(account: Account) {
        // Bersihkan cookie/storage profile akun ini, lalu muat ulang
        // halaman awalnya. Sheet dan WebView-nya tetap ada.
        if (multiProfileSupported) {
            try {
                val profile = ProfileStore.getInstance().getProfile(profileName(account.id))
                profile?.cookieManager?.removeAllCookies(null)
                profile?.webStorage?.deleteAllData()
            } catch (e: Exception) {
                // Lanjut ke pembersihan WebView di bawah.
            }
        }
        webViews[account.id]?.apply {
            clearCache(true)
            clearHistory()
            loadUrl(PLATFORM_URLS[account.platform] ?: PLATFORM_URLS.getValue("Muse"))
        }
        Toast.makeText(this, "${account.label} sudah logout", Toast.LENGTH_SHORT).show()
    }

    private fun deleteAccount(account: Account) {
        // Akun langsung hilang dari daftar; WebView-nya dihancurkan.
        destroyWebView(account.id)
        accounts.removeAll { it.id == account.id }
        if (activeId == account.id) activeId = accounts.firstOrNull()?.id
        saveAccounts()
        renderChips()
        renderSidebar()
        activeId?.let { showAccount(it) }
        if (currentView == "email") refreshEmailView()

        // Hapus data profile. Bila masih terkunci (WebView baru saja
        // dihancurkan), jadwalkan penghapusan saat aplikasi dibuka lagi.
        if (multiProfileSupported) {
            val deleted = try {
                ProfileStore.getInstance().deleteProfile(profileName(account.id))
            } catch (e: Exception) {
                false
            }
            if (!deleted) queuePendingProfileDelete(profileName(account.id))
        }
        Toast.makeText(this, "${account.label} dihapus", Toast.LENGTH_SHORT).show()
    }

    private fun queuePendingProfileDelete(profileName: String) {
        val pending = prefs.getStringSet(KEY_PENDING_DELETE, emptySet())!!.toMutableSet()
        pending.add(profileName)
        prefs.edit().putStringSet(KEY_PENDING_DELETE, pending).apply()
    }

    private fun processPendingProfileDeletes() {
        if (!multiProfileSupported) return
        val pending = prefs.getStringSet(KEY_PENDING_DELETE, emptySet())!!.toMutableSet()
        if (pending.isEmpty()) return
        val stillPending = mutableSetOf<String>()
        for (name in pending) {
            val deleted = try {
                ProfileStore.getInstance().deleteProfile(name)
            } catch (e: Exception) {
                false
            }
            if (!deleted) stillPending.add(name)
        }
        prefs.edit().putStringSet(KEY_PENDING_DELETE, stillPending).apply()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label disalin", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------- Email

    private fun apiKey(): String = prefs.getString(KEY_API_KEY, "") ?: ""

    private fun buildEmailView(): ScrollView {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }
        column.addView(TextView(this).apply {
            text = "Email OTP"
            setTextColor(COLOR_TEXT)
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        })
        column.addView(TextView(this).apply {
            text = "Buat alamat email untuk sheet aktif, isi ke halaman daftar, " +
                "lalu aplikasi menunggu kode OTP-nya. Klik daftar, captcha, dan " +
                "verifikasi tetap kamu yang menekan."
            setTextColor(COLOR_MUTED)
            textSize = 13f
            setPadding(0, dp(4), 0, dp(6))
        })

        // Bagian API key: tampil hanya bila key belum disimpan.
        apiKeySection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, COLOR_BORDER, radiusDp = 16)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        apiKeySection.addView(TextView(this).apply {
            text = "Hubungkan ke inbox kamu"
            setTextColor(COLOR_TEXT)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        })
        apiKeySection.addView(TextView(this).apply {
            text = "Buat API key di dashboard inbox.hurrypotter.ai.id " +
                "(panel API buat Bot), lalu tempel di sini sekali saja."
            setTextColor(COLOR_MUTED)
            textSize = 13f
            setPadding(0, dp(4), 0, dp(4))
        })
        apiKeyInput = styledInput("Tempel API key (otp_...)")
        apiKeySection.addView(apiKeyInput)
        apiKeySection.addView(primaryButton("Simpan API Key") {
            val key = apiKeyInput.text.toString().trim()
            if (key.isBlank()) {
                Toast.makeText(this, "API key masih kosong", Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putString(KEY_API_KEY, key).apply()
                apiKeyInput.setText("")
                Toast.makeText(this, "API key tersimpan", Toast.LENGTH_SHORT).show()
                refreshEmailView()
                loadDomains()
            }
        })
        column.addView(apiKeySection)

        // Bagian utama panel Email.
        emailMainSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val sheetCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, COLOR_BORDER, radiusDp = 16)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        sheetCard.addView(TextView(this).apply {
            text = "Sheet aktif"
            setTextColor(COLOR_MUTED)
            textSize = 12f
        })
        emailSheetLabel = TextView(this).apply {
            setTextColor(COLOR_TEXT)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(8))
        }
        sheetCard.addView(emailSheetLabel)
        emailAddressText = TextView(this).apply {
            setTextColor(COLOR_ACCENT)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        }
        sheetCard.addView(emailAddressText)
        sheetCard.addView(outlineButton("Salin Email") {
            val email = activeAccount()?.email ?: ""
            if (email.isBlank()) {
                Toast.makeText(this, "Belum ada email untuk sheet ini", Toast.LENGTH_SHORT).show()
            } else {
                copyToClipboard("Email", email)
            }
        })
        emailMainSection.addView(sheetCard)

        emailMainSection.addView(fieldLabel("Domain"))
        domainSpinner = styledSpinner(domainOptions)
        val savedDomain = prefs.getString(KEY_DOMAIN, null)
        val savedIndex = domainOptions.indexOf(savedDomain)
        if (savedIndex >= 0) domainSpinner.setSelection(savedIndex)
        domainSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                domainOptions.getOrNull(position)?.let { domain ->
                    prefs.edit().putString(KEY_DOMAIN, domain).apply()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        emailMainSection.addView(domainSpinner)

        emailMainSection.addView(primaryButton("Buat Email") { createEmailForActiveSheet() })
        emailMainSection.addView(outlineButton("Isi ke Halaman") { fillEmailToPage() })
        waitButton = outlineButton("Tunggu Kode") { toggleWaitForCode() }
        emailMainSection.addView(waitButton)

        emailStatusText = TextView(this).apply {
            setTextColor(COLOR_MUTED)
            textSize = 13f
            setPadding(0, dp(12), 0, 0)
        }
        emailMainSection.addView(emailStatusText)

        // Kartu kode masuk.
        codeSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, COLOR_ACCENT, radiusDp = 16)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            visibility = View.GONE
        }
        codeSection.addView(TextView(this).apply {
            text = "Kode OTP masuk"
            setTextColor(COLOR_MUTED)
            textSize = 12f
            gravity = Gravity.CENTER
        })
        codeText = TextView(this).apply {
            setTextColor(COLOR_ACCENT)
            textSize = 34f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        codeSection.addView(codeText)
        val codeButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        codeButtons.addView(Button(this).apply {
            text = "Salin Kode"
            setTextColor(COLOR_CHIP_TEXT)
            isAllCaps = false
            background = roundedBg(Color.TRANSPARENT, COLOR_BORDER, radiusDp = 999)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(8) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                if (pendingOtp.isNotBlank()) copyToClipboard("Kode OTP", pendingOtp)
            }
        })
        codeButtons.addView(Button(this).apply {
            text = "Isi Kode"
            setTextColor(COLOR_DARK_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = roundedBg(COLOR_ACCENT, COLOR_ACCENT, radiusDp = 999)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { fillCodeToPage() }
        })
        codeSection.addView(codeButtons)
        linkButton = outlineButton("Buka Link di Sheet Ini") { openPendingLink() }
        linkButton.visibility = View.GONE
        codeSection.addView(linkButton)
        emailMainSection.addView(codeSection)

        emailMainSection.addView(Button(this).apply {
            text = "Ganti / Hapus API Key"
            setTextColor(COLOR_MUTED)
            isAllCaps = false
            background = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setOnClickListener {
                confirmDialog(
                    "Hapus API key",
                    "API key inbox dihapus dari aplikasi ini? Panel Email berhenti terhubung sampai key baru ditempel."
                ) {
                    prefs.edit().remove(KEY_API_KEY).apply()
                    refreshEmailView()
                }
            }
        })
        column.addView(emailMainSection)

        return ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(column)
        }
    }

    private fun refreshEmailView() {
        val hasKey = apiKey().isNotBlank()
        apiKeySection.visibility = if (hasKey) View.GONE else View.VISIBLE
        emailMainSection.visibility = if (hasKey) View.VISIBLE else View.GONE

        val account = activeAccount()
        emailSheetLabel.text = account?.let {
            if (it.role.isBlank()) "${it.label} · ${it.platform}"
            else "${it.label} · ${it.platform} · ${it.role}"
        } ?: "Belum ada sheet aktif"
        val email = account?.email ?: ""
        if (email.isBlank()) {
            emailAddressText.text = "Belum ada email terkait sheet ini"
            emailAddressText.setTextColor(COLOR_MUTED)
            emailAddressText.textSize = 14f
        } else {
            emailAddressText.text = email
            emailAddressText.setTextColor(COLOR_ACCENT)
            emailAddressText.textSize = 17f
        }
        if (codeForEmail.isNotBlank() && codeForEmail != email) {
            codeSection.visibility = View.GONE
        }
        waitButton.text = if (waitingForCode) "Batalkan Menunggu" else "Tunggu Kode"
    }

    private fun setEmailStatus(text: String) {
        emailStatusText.text = text
    }

    // --- HTTP ke backend inbox (background thread, tanpa library baru) ---

    private data class HttpResult(val code: Int, val json: JSONObject?)

    /** Jalankan request di thread latar; callback selalu di main thread. */
    private fun httpAsync(
        method: String,
        path: String,
        body: JSONObject?,
        readTimeoutMs: Int = 15000,
        callback: (HttpResult?, String?) -> Unit
    ) {
        Thread {
            var result: HttpResult? = null
            var error: String? = null
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(INBOX_BASE + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 10000
                    readTimeout = readTimeoutMs
                    setRequestProperty("x-api-key", apiKey())
                    setRequestProperty("Accept", "application/json")
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
                if (body != null) {
                    connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                val json = try {
                    if (text.isBlank()) null else JSONObject(text)
                } catch (e: Exception) {
                    null
                }
                result = HttpResult(code, json)
            } catch (e: Exception) {
                error = e.message ?: "koneksi gagal"
            } finally {
                connection?.disconnect()
            }
            runOnUiThread {
                if (!isDestroyed && !isFinishing) callback(result, error)
            }
        }.start()
    }

    private fun apiErrorText(result: HttpResult?, networkError: String?): String {
        if (networkError != null) {
            return "Tidak bisa terhubung ke inbox. Periksa internet HP. ($networkError)"
        }
        if (result == null) return "Tidak ada respons dari inbox."
        if (result.code == 401) {
            return "API key salah atau sudah dicabut. Buat API key baru di dashboard inbox lalu tempel ulang."
        }
        val err = result.json?.optString("error") ?: ""
        return if (err.isNotBlank()) "Inbox menolak permintaan: $err (HTTP ${result.code})"
        else "Inbox bermasalah (HTTP ${result.code}). Coba lagi sebentar."
    }

    private fun loadDomains() {
        if (apiKey().isBlank()) return
        httpAsync("GET", "/api/inbox/api/domains", null) { result, error ->
            if (error != null || result == null || result.code != 200) {
                // Tetap pakai daftar cadangan yang sudah tampil.
                return@httpAsync
            }
            val arr = result.json?.optJSONArray("domains") ?: return@httpAsync
            val domains = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val domain = arr.optJSONObject(i)?.optString("domain") ?: ""
                if (domain.isNotBlank()) domains.add(domain)
            }
            if (domains.isEmpty()) return@httpAsync
            domainOptions = domains
            val wanted = prefs.getString(KEY_DOMAIN, null)
            domainSpinner.adapter = styledAdapter(domainOptions)
            val index = domainOptions.indexOf(wanted)
            if (index >= 0) domainSpinner.setSelection(index)
        }
    }

    private fun createEmailForActiveSheet() {
        val account = activeAccount()
        if (account == null) {
            Toast.makeText(this, "Belum ada sheet aktif", Toast.LENGTH_SHORT).show()
            return
        }
        val domain = domainOptions.getOrNull(domainSpinner.selectedItemPosition)
            ?: FALLBACK_DOMAINS[0]
        setEmailStatus("Membuat alamat @$domain untuk ${account.label}...")
        val body = JSONObject().apply {
            put("domain", domain)
            put("format", "name-number")
            put("label", account.label)
        }
        httpAsync("POST", "/api/inbox/api/addresses", body) { result, error ->
            val created = result?.json?.optJSONArray("created")
            val address = created?.optJSONObject(0)?.optString("address") ?: ""
            if (error == null && result != null && result.code in 200..299 && address.isNotBlank()) {
                account.email = address
                saveAccounts()
                lastActionAt = System.currentTimeMillis()
                codeSection.visibility = View.GONE
                pendingOtp = ""
                pendingLink = ""
                codeForEmail = ""
                refreshEmailView()
                setEmailStatus(
                    "Alamat dibuat: $address\n" +
                        "Tekan Isi ke Halaman, lalu klik tombol daftar/kirim kode di sheet."
                )
                Toast.makeText(this, "Email dibuat untuk ${account.label}", Toast.LENGTH_SHORT).show()
            } else {
                setEmailStatus(apiErrorText(result, error))
            }
        }
    }

    // --- Isi kolom di WebView sheet aktif ---

    private fun fillScript(value: String, selectors: List<String>): String {
        val selectorArray = selectors.joinToString(",") { JSONObject.quote(it) }
        return """
            (function() {
              var v = ${JSONObject.quote(value)};
              var sels = [$selectorArray];
              var el = null;
              for (var i = 0; i < sels.length && !el; i++) {
                el = document.querySelector(sels[i]);
              }
              if (!el) return 'notfound';
              var setter = Object.getOwnPropertyDescriptor(
                window.HTMLInputElement.prototype, 'value').set;
              setter.call(el, v);
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              el.focus();
              return 'ok';
            })()
        """.trimIndent()
    }

    private fun fillEmailToPage() {
        val account = activeAccount()
        val email = account?.email ?: ""
        if (account == null || email.isBlank()) {
            Toast.makeText(this, "Buat email dulu untuk sheet ini", Toast.LENGTH_SHORT).show()
            return
        }
        lastActionAt = System.currentTimeMillis()
        showView("room")
        showAccount(account.id)
        val webView = webViews[account.id]
        if (webView == null) {
            Toast.makeText(this, "Sheet belum terbuka, salin email manual ya", Toast.LENGTH_LONG).show()
            return
        }
        val script = fillScript(
            email,
            listOf(
                "input[type=\"email\"]",
                "input[autocomplete=\"email\"]",
                "input[name*=\"email\" i]",
                "input[placeholder*=\"email\" i]"
            )
        )
        webView.evaluateJavascript(script) { result ->
            if (result != null && result.contains("ok")) {
                Toast.makeText(
                    this, "Email terisi. Klik tombol daftar/kirim kode di halaman.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this, "Kolom email tidak ditemukan di halaman ini, salin manual dari panel Email.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun fillCodeToPage() {
        val account = activeAccount()
        if (account == null || pendingOtp.isBlank()) {
            Toast.makeText(this, "Belum ada kode yang masuk", Toast.LENGTH_SHORT).show()
            return
        }
        val code = pendingOtp
        showView("room")
        showAccount(account.id)
        val webView = webViews[account.id]
        if (webView == null) {
            Toast.makeText(this, "Sheet belum terbuka, salin kode manual ya", Toast.LENGTH_LONG).show()
            return
        }
        // Deretan kotak satu karakter diisi per karakter; selain itu satu kolom kode.
        val script = """
            (function() {
              var v = ${JSONObject.quote(code)};
              var setter = Object.getOwnPropertyDescriptor(
                window.HTMLInputElement.prototype, 'value').set;
              function setVal(el, val) {
                setter.call(el, val);
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
              }
              var boxes = Array.prototype.slice.call(
                document.querySelectorAll('input[maxlength="1"]')
              ).filter(function(b) { return b.offsetParent !== null; });
              if (boxes.length >= v.length && boxes.length >= 4) {
                for (var i = 0; i < v.length; i++) setVal(boxes[i], v[i]);
                boxes[v.length - 1].focus();
                return 'ok';
              }
              var sels = [
                'input[autocomplete="one-time-code"]',
                'input[name*="code" i]',
                'input[name*="otp" i]',
                'input[placeholder*="code" i]',
                'input[placeholder*="otp" i]'
              ];
              var el = null;
              for (var j = 0; j < sels.length && !el; j++) {
                el = document.querySelector(sels[j]);
              }
              if (!el) return 'notfound';
              setVal(el, v);
              el.focus();
              return 'ok';
            })()
        """.trimIndent()
        webView.evaluateJavascript(script) { result ->
            if (result != null && result.contains("ok")) {
                Toast.makeText(
                    this, "Kode terisi. Klik tombol verifikasi di halaman.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this, "Kolom kode tidak ditemukan di halaman ini, salin manual dari panel Email.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openPendingLink() {
        val account = activeAccount()
        if (account == null || pendingLink.isBlank()) return
        showView("room")
        showAccount(account.id)
        webViews[account.id]?.loadUrl(pendingLink)
        Toast.makeText(this, "Link verifikasi dibuka di sheet ${account.label}", Toast.LENGTH_SHORT).show()
    }

    // --- Menunggu kode masuk ---

    private fun toggleWaitForCode() {
        if (waitingForCode) {
            waitingForCode = false
            waitGeneration++
            refreshEmailView()
            setEmailStatus("Menunggu kode dibatalkan.")
            return
        }
        val account = activeAccount()
        val email = account?.email ?: ""
        if (account == null || email.isBlank()) {
            Toast.makeText(this, "Buat email dulu untuk sheet ini", Toast.LENGTH_SHORT).show()
            return
        }
        val since = if (lastActionAt > 0) lastActionAt - 5000
        else System.currentTimeMillis() - 5 * 60 * 1000
        waitingForCode = true
        val generation = ++waitGeneration
        refreshEmailView()
        setEmailStatus("Menunggu kode masuk ke $email...")
        waitLoop(email, since, System.currentTimeMillis() + 3 * 60 * 1000, generation)
    }

    private fun waitLoop(email: String, since: Long, deadline: Long, generation: Int) {
        if (!waitingForCode || generation != waitGeneration) return
        val remainingSec = ((deadline - System.currentTimeMillis()) / 1000).toInt()
        if (remainingSec <= 0) {
            waitingForCode = false
            refreshEmailView()
            setEmailStatus(
                "Belum ada kode masuk ke $email dalam 3 menit. " +
                    "Pastikan tombol kirim kode di halaman sudah diklik, lalu tekan Tunggu Kode lagi."
            )
            return
        }
        val timeout = remainingSec.coerceIn(1, 25)
        val encoded = URLEncoder.encode(email, "UTF-8")
        val path = "/api/inbox/wait?address=$encoded&since=$since&timeout=$timeout"
        httpAsync("GET", path, null, readTimeoutMs = (timeout + 10) * 1000) { result, error ->
            if (!waitingForCode || generation != waitGeneration) return@httpAsync
            when {
                error == null && result != null && result.code == 200 -> {
                    waitingForCode = false
                    val json = result.json
                    pendingOtp = json?.optString("otp") ?: ""
                    val links = json?.optJSONArray("links")
                    pendingLink = if (links != null && links.length() > 0) {
                        links.optString(0)
                    } else ""
                    codeForEmail = email
                    codeText.text = if (pendingOtp.isNotBlank()) pendingOtp else "Link masuk"
                    linkButton.visibility = if (pendingLink.isNotBlank()) View.VISIBLE else View.GONE
                    codeSection.visibility = View.VISIBLE
                    refreshEmailView()
                    val from = json?.optString("from") ?: ""
                    setEmailStatus(
                        if (pendingOtp.isNotBlank()) {
                            "Kode masuk ke $email" + if (from.isNotBlank()) " dari $from." else "."
                        } else {
                            "Email masuk ke $email, isinya link verifikasi."
                        }
                    )
                    Toast.makeText(
                        this,
                        if (pendingOtp.isNotBlank()) "Kode OTP masuk: $pendingOtp"
                        else "Link verifikasi masuk",
                        Toast.LENGTH_LONG
                    ).show()
                }
                error == null && result != null && result.code == 408 -> {
                    // Belum masuk; ulangi sampai batas total 3 menit.
                    waitLoop(email, since, deadline, generation)
                }
                else -> {
                    waitingForCode = false
                    refreshEmailView()
                    setEmailStatus(apiErrorText(result, error))
                }
            }
        }
    }

    // ------------------------------------------------------------- Dialog

    private fun confirmDialog(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Ya, lanjutkan") { _, _ -> onYes() }
            .show()
    }

    private fun dialogCard(title: String, content: LinearLayout): AlertDialog {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, COLOR_BORDER, radiusDp = 16)
            setPadding(dp(20), dp(16), dp(20), dp(16))
            addView(TextView(this@MainActivity).apply {
                text = title
                setTextColor(COLOR_TEXT)
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(content)
        }
        return AlertDialog.Builder(this)
            .setView(ScrollView(this).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(card)
            })
            .create()
            .apply { window?.setBackgroundDrawableResource(android.R.color.transparent) }
    }

    private fun dialogButtons(
        cancelLabel: String,
        okLabel: String,
        onCancel: () -> Unit,
        onOk: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, 0)
        }
        row.addView(Button(this).apply {
            text = cancelLabel
            setTextColor(COLOR_CHIP_TEXT)
            isAllCaps = false
            background = roundedBg(Color.TRANSPARENT, COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) }
            setOnClickListener { onCancel() }
        })
        row.addView(Button(this).apply {
            text = okLabel
            setTextColor(COLOR_DARK_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = roundedBg(COLOR_ACCENT, COLOR_ACCENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onOk() }
        })
        return row
    }

    private fun showAddAccountDialog() {
        val platforms = PLATFORM_URLS.keys.toList()
        val platformSpinner = styledSpinner(platforms)
        val labelInput = styledInput("Contoh: Muse-6").apply {
            setText("Muse-" + (accounts.count { it.platform == "Muse" } + 1))
        }
        val roleInput = styledInput("Contoh: Coding")

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldLabel("Platform"))
            addView(platformSpinner)
            addView(fieldLabel("Label akun"))
            addView(labelInput)
            addView(fieldLabel("Peran"))
            addView(roleInput)
        }
        val dialog = dialogCard("Tambah Akun", content)
        content.addView(dialogButtons("Batal", "Tambah", { dialog.dismiss() }) {
            val platform = platforms[platformSpinner.selectedItemPosition]
            val label = labelInput.text.toString().trim().ifBlank { platform }
            val role = roleInput.text.toString().trim()
            val id = platform.lowercase() + "-" + System.currentTimeMillis().toString(36)
            accounts.add(Account(id, platform, label, role))
            saveAccounts()
            dialog.dismiss()
            showView("room")
            showAccount(id)
        })
        dialog.show()
    }

    private fun showEditAccountDialog(account: Account) {
        val platforms = PLATFORM_URLS.keys.toList()
        val platformSpinner = styledSpinner(platforms).apply {
            val index = platforms.indexOf(account.platform)
            if (index >= 0) setSelection(index)
        }
        val labelInput = styledInput("Label akun").apply { setText(account.label) }
        val roleInput = styledInput("Contoh: Coding").apply { setText(account.role) }
        val emailInput = styledInput("Email terkait sheet ini").apply { setText(account.email) }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldLabel("Platform"))
            addView(platformSpinner)
            addView(fieldLabel("Label akun"))
            addView(labelInput)
            addView(fieldLabel("Peran"))
            addView(roleInput)
            addView(fieldLabel("Email terkait"))
            addView(emailInput)
        }
        val dialog = dialogCard("Edit Sheet", content)
        content.addView(dialogButtons("Batal", "Simpan", { dialog.dismiss() }) {
            val newPlatform = platforms[platformSpinner.selectedItemPosition]
            val platformChanged = newPlatform != account.platform
            account.platform = newPlatform
            // Label kosong tidak boleh: tetap pakai label lama.
            account.label = labelInput.text.toString().trim().ifBlank { account.label }
            account.role = roleInput.text.toString().trim()
            account.email = emailInput.text.toString().trim()
            saveAccounts()
            renderChips()
            renderSidebar()
            if (currentView == "email") refreshEmailView()
            if (platformChanged) {
                // Sesi profile tetap sama, halamannya pindah ke platform baru.
                webViews[account.id]?.loadUrl(
                    PLATFORM_URLS[newPlatform] ?: PLATFORM_URLS.getValue("Muse")
                )
            }
            dialog.dismiss()
            Toast.makeText(this, "Sheet ${account.label} tersimpan", Toast.LENGTH_SHORT).show()
        })
        dialog.show()
    }

    private fun showAboutDialog() {
        val profileStatus = if (multiProfileSupported) {
            "Sesi terpisah per akun: AKTIF (multi-profile WebView didukung perangkat ini)."
        } else {
            "Sesi terpisah per akun: TIDAK DIDUKUNG WebView perangkat ini. " +
                "Semua akun berbagi satu sesi, jadi login akun lain bisa menendang akun sebelumnya. " +
                "Perbarui Android System WebView / Chrome di Play Store lalu buka lagi aplikasi ini."
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Tentang Mission Control")
            .setMessage(
                "Kontrol banyak akun Muse, Claude, dan ChatGPT dari satu aplikasi. " +
                    "Sidebar berisi Room Chat dan Email: login dan chat di dalam Room Chat, " +
                    "pindah sheet tidak reload, akun pekerja tetap hidup di belakang layar. " +
                    "Panel Email membuat alamat OTP untuk sheet aktif, mengisi kolom " +
                    "email/kode, dan menunggu kode masuk dari inbox kamu.\n\n" +
                    "$profileStatus\n\n" +
                    "Akun tersimpan: ${accounts.size}\n" +
                    "Versi aplikasi: 1.2"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showBanner(message: String) {
        bannerText.text = message
        bannerText.visibility = View.VISIBLE
    }

    private fun warnIfMultiProfileUnsupported() {
        if (multiProfileSupported) return
        showBanner(
            "WebView perangkat ini tidak mendukung sesi terpisah per akun. " +
                "Login akun lain bisa menendang akun sebelumnya. " +
                "Perbarui Android System WebView / Chrome lalu buka lagi aplikasi ini."
        )
        if (!prefs.getBoolean(KEY_WARNED_NO_PROFILE, false)) {
            prefs.edit().putBoolean(KEY_WARNED_NO_PROFILE, true).apply()
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Sesi terpisah tidak didukung")
                .setMessage(
                    "Perangkat ini belum mendukung multi-profile WebView, " +
                        "jadi semua akun berbagi satu sesi login.\n\n" +
                        "Perbarui Android System WebView / Chrome di Play Store, " +
                        "lalu buka lagi aplikasi ini supaya tiap akun punya sesi sendiri."
                )
                .setPositiveButton("Mengerti", null)
                .show()
        }
    }

    // ------------------------------------------------------------- Lifecycle

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (sidebarOverlay.visibility == View.VISIBLE) {
            closeSidebar()
            return
        }
        if (currentView == "email") {
            showView("room")
            return
        }
        val webView = activeId?.let { webViews[it] }
        if (webView != null && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        waitingForCode = false
        // WebView hanya dihancurkan saat aplikasi benar-benar ditutup.
        for (webView in webViews.values) webView.destroy()
        webViews.clear()
        super.onDestroy()
    }
}
