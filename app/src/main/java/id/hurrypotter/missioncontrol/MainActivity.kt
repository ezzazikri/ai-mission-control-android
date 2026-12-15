package id.hurrypotter.missioncontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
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

/**
 * AI Mission Control Android.
 *
 * Satu Activity, satu WebView per akun yang dibuat sekali lalu
 * disembunyikan/ditampilkan saat pindah sheet (tidak dihancurkan,
 * tidak reload, akun pekerja tetap hidup di belakang).
 * Sesi login terpisah per akun memakai multi-profile AndroidX WebKit.
 */
class MainActivity : Activity() {

    data class Account(val id: String, val platform: String, val label: String, val role: String)

    companion object {
        private val PLATFORM_URLS = mapOf(
            "Muse" to "https://muse.ai",
            "Claude" to "https://claude.ai",
            "ChatGPT" to "https://chatgpt.com"
        )
        private const val PREFS = "mission_control"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE = "active_id"
        private const val KEY_PENDING_DELETE = "pending_profile_delete"
        private const val KEY_WARNED_NO_PROFILE = "warned_no_multiprofile"

        private val COLOR_BG = Color.parseColor("#101613")
        private val COLOR_SURFACE = Color.parseColor("#151D18")
        private val COLOR_CARD = Color.parseColor("#18211B")
        private val COLOR_BORDER = Color.parseColor("#2E4234")
        private val COLOR_TEXT = Color.parseColor("#EEF3EE")
        private val COLOR_MUTED = Color.parseColor("#93A698")
        private val COLOR_ACCENT = Color.parseColor("#35E0A1")
        private val COLOR_DANGER = Color.parseColor("#FFB4A2")
    }

    private lateinit var prefs: SharedPreferences
    private var accounts: MutableList<Account> = mutableListOf()
    private var activeId: String? = null

    /** WebView per akun; dibuat sekali, lalu hide/show. */
    private val webViews = mutableMapOf<String, WebView>()

    private lateinit var chipRow: LinearLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var webContainer: FrameLayout
    private lateinit var emptyText: TextView
    private lateinit var bannerText: TextView

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // Bersihkan profile akun yang kemarin gagal dihapus (masih terkunci),
        // sebelum WebView akun mana pun dibuat.
        processPendingProfileDeletes()

        loadAccounts()
        buildUi()
        renderChips()
        activeId?.let { showAccount(it) }
        warnIfMultiProfileUnsupported()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }

        // Bar atas: judul + menu akun aktif.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(16), dp(10), dp(8), dp(10))
        }
        topBar.addView(TextView(this).apply {
            text = "AI Mission Control"
            setTextColor(COLOR_TEXT)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(Button(this).apply {
            text = "⋮"
            setTextColor(COLOR_TEXT)
            background = roundedBg(Color.TRANSPARENT, Color.TRANSPARENT)
            setOnClickListener { showAccountMenu(it) }
        })
        root.addView(topBar)

        // Chip sheet akun, bisa digeser horizontal.
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(COLOR_SURFACE)
            addView(chipRow)
        }
        root.addView(chipScroll)

        // Banner peringatan (mis. multi-profile tidak didukung).
        bannerText = TextView(this).apply {
            visibility = View.GONE
            setTextColor(COLOR_DANGER)
            setBackgroundColor(COLOR_CARD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            textSize = 13f
        }
        root.addView(bannerText)

        // Area WebView akun.
        webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setBackgroundColor(Color.WHITE)
        }
        emptyText = TextView(this).apply {
            text = "Belum ada akun.\nKlik Control Account untuk menambah akun."
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        webContainer.addView(emptyText)
        root.addView(webContainer)

        // Navigasi bawah: Room Chat / Control Account / Setting.
        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        fun navButton(label: String, active: Boolean, action: () -> Unit): Button =
            Button(this).apply {
                text = label
                setTextColor(if (active) COLOR_ACCENT else COLOR_TEXT)
                background = roundedBg(
                    if (active) Color.parseColor("#1B2A20") else Color.TRANSPARENT,
                    if (active) COLOR_BORDER else Color.TRANSPARENT
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { action() }
            }
        bottomNav.addView(navButton("Room Chat", true) { /* sudah di Room Chat */ })
        bottomNav.addView(navButton("Control Account", false) { showAddAccountDialog() })
        bottomNav.addView(navButton("Setting", false) { showSettingDialog() })
        root.addView(bottomNav)

        setContentView(root)
    }

    private fun renderChips() {
        chipRow.removeAllViews()
        for (account in accounts) {
            val isActive = account.id == activeId
            val chip = Button(this).apply {
                text = account.label
                setTextColor(if (isActive) COLOR_ACCENT else COLOR_TEXT)
                background = roundedBg(
                    if (isActive) Color.parseColor("#1B2A20") else COLOR_CARD,
                    if (isActive) COLOR_ACCENT else COLOR_BORDER
                )
                setPadding(dp(16), dp(6), dp(16), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener { showAccount(account.id) }
            }
            chipRow.addView(chip)
        }
        emptyText.visibility = if (accounts.isEmpty()) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------- Akun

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
                    o.getString("label"), o.optString("role")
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
                put("label", a.label); put("role", a.role)
            })
        }
        prefs.edit()
            .putString(KEY_ACCOUNTS, arr.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    private fun profileName(accountId: String): String = "mc-$accountId"

    /** Tampilkan sheet akun: buat WebView-nya sekali, sesudah itu hide/show saja. */
    private fun showAccount(id: String) {
        val account = accounts.firstOrNull { it.id == id } ?: return
        activeId = id
        saveAccounts()
        renderChips()

        val webView = webViews.getOrPut(id) { createWebView(account) }
        for ((otherId, other) in webViews) {
            other.visibility = if (otherId == id) View.VISIBLE else View.GONE
        }
        webView.bringToFront()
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
        webView.loadUrl(PLATFORM_URLS[account.platform] ?: PLATFORM_URLS.getValue("Muse"))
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
        val account = accounts.firstOrNull { it.id == activeId }
        if (account == null) {
            Toast.makeText(this, "Belum ada akun aktif", Toast.LENGTH_SHORT).show()
            return
        }
        PopupMenu(this, anchor).apply {
            menu.add("Muat Ulang")
            menu.add("Logout Akun Ini")
            menu.add("Hapus Akun")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Muat Ulang" -> webViews[account.id]?.reload()
                    "Logout Akun Ini" -> confirmDialog(
                        "Logout akun ini",
                        "Logout total ${account.label}? Sesi dan data lokal akun ini dihapus."
                    ) { logoutAccount(account) }
                    "Hapus Akun" -> confirmDialog(
                        "Hapus akun",
                        "Hapus sheet ${account.label} beserta data loginnya dari Mission Control?"
                    ) { deleteAccount(account) }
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
        activeId?.let { showAccount(it) }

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

    // ------------------------------------------------------------- Dialog

    private fun confirmDialog(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Ya, lanjutkan") { _, _ -> onYes() }
            .show()
    }

    private fun showAddAccountDialog() {
        val platforms = PLATFORM_URLS.keys.toList()
        val platformSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, platforms
            )
        }
        val labelInput = EditText(this).apply {
            hint = "Contoh: Muse-6"
            setText("Muse-" + (accounts.count { it.platform == "Muse" } + 1))
        }
        val roleInput = EditText(this).apply { hint = "Contoh: Coding" }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(TextView(this@MainActivity).apply { text = "Platform" })
            addView(platformSpinner)
            addView(TextView(this@MainActivity).apply { text = "Label akun" })
            addView(labelInput)
            addView(TextView(this@MainActivity).apply { text = "Peran" })
            addView(roleInput)
        }

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Tambah akun")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("Batal", null)
            .setPositiveButton("Tambah & Login") { _, _ ->
                val platform = platforms[platformSpinner.selectedItemPosition]
                val label = labelInput.text.toString().trim().ifBlank { platform }
                val role = roleInput.text.toString().trim()
                val id = platform.lowercase() + "-" + System.currentTimeMillis().toString(36)
                accounts.add(Account(id, platform, label, role))
                saveAccounts()
                showAccount(id)
            }
            .show()
    }

    private fun showSettingDialog() {
        val profileStatus = if (multiProfileSupported) {
            "Sesi terpisah per akun: AKTIF (multi-profile WebView didukung perangkat ini)."
        } else {
            "Sesi terpisah per akun: TIDAK DIDUKUNG WebView perangkat ini. " +
                "Semua akun berbagi satu sesi, jadi login akun lain bisa menendang akun sebelumnya. " +
                "Perbarui Android System WebView / Chrome di Play Store lalu buka lagi aplikasi ini."
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Setting")
            .setMessage(
                "$profileStatus\n\n" +
                    "Akun tersimpan: ${accounts.size}\n" +
                    "Versi aplikasi: 1.0.0\n\n" +
                    "Setting keamanan dashboard ada di hurrypotter.ai.id. " +
                    "Aplikasi ini khusus Room Chat per akun."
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
        val webView = activeId?.let { webViews[it] }
        if (webView != null && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        // WebView hanya dihancurkan saat aplikasi benar-benar ditutup.
        for (webView in webViews.values) webView.destroy()
        webViews.clear()
        super.onDestroy()
    }
}
