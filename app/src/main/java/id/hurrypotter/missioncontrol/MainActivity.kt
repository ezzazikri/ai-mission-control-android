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

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }

        // Navbar atas satu baris: judul kiri, tombol titik tiga lingkaran kanan.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(16), dp(10), dp(12), dp(6))
        }
        topBar.addView(TextView(this).apply {
            text = "Mission Control"
            setTextColor(COLOR_TEXT)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(Button(this).apply {
            text = "⋮"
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
            setOnClickListener { showAccountMenu(it) }
        })
        root.addView(topBar)

        // Chip sheet akun, bisa digeser horizontal.
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(10))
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
            text = "Belum ada akun.\nTekan + Akun di atas untuk menambah akun."
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        webContainer.addView(emptyText)
        root.addView(webContainer)

        setContentView(root)
    }

    private fun renderChips() {
        chipRow.removeAllViews()
        for (account in accounts) {
            val isActive = account.id == activeId
            val chip = Button(this).apply {
                text = if (isActive) "● ${account.label}" else account.label
                setTextColor(if (isActive) COLOR_DARK_TEXT else COLOR_CHIP_TEXT)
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
        // Chip "+ Akun": satu-satunya jalan tambah akun.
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
        PopupMenu(this, anchor).apply {
            menu.add("Muat Ulang").isEnabled = account != null
            menu.add("Logout Akun Ini").isEnabled = account != null
            menu.add("Hapus Akun").isEnabled = account != null
            menu.add("Tentang")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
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

        fun fieldLabel(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(COLOR_MUTED)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }

        val platformSpinner = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(
                this@MainActivity, android.R.layout.simple_spinner_item, platforms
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
            background = roundedBg(COLOR_BG, COLOR_BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val labelInput = EditText(this).apply {
            hint = "Contoh: Muse-6"
            setText("Muse-" + (accounts.count { it.platform == "Muse" } + 1))
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_BG, COLOR_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val roleInput = EditText(this).apply {
            hint = "Contoh: Coding"
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            background = roundedBg(COLOR_BG, COLOR_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val cancelButton = Button(this).apply {
            text = "Batal"
            setTextColor(COLOR_CHIP_TEXT)
            isAllCaps = false
            background = roundedBg(Color.TRANSPARENT, COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) }
        }
        val addButton = Button(this).apply {
            text = "Tambah"
            setTextColor(COLOR_DARK_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = roundedBg(COLOR_ACCENT, COLOR_ACCENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_CARD, COLOR_BORDER, radiusDp = 16)
            setPadding(dp(20), dp(16), dp(20), dp(16))
            addView(TextView(this@MainActivity).apply {
                text = "Tambah Akun"
                setTextColor(COLOR_TEXT)
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(fieldLabel("Platform"))
            addView(platformSpinner)
            addView(fieldLabel("Label akun"))
            addView(labelInput)
            addView(fieldLabel("Peran"))
            addView(roleInput)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(16), 0, 0)
                addView(cancelButton)
                addView(addButton)
            })
        }

        val dialog = AlertDialog.Builder(this)
            .setView(ScrollView(this).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(card)
            })
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        cancelButton.setOnClickListener { dialog.dismiss() }
        addButton.setOnClickListener {
            val platform = platforms[platformSpinner.selectedItemPosition]
            val label = labelInput.text.toString().trim().ifBlank { platform }
            val role = roleInput.text.toString().trim()
            val id = platform.lowercase() + "-" + System.currentTimeMillis().toString(36)
            accounts.add(Account(id, platform, label, role))
            saveAccounts()
            dialog.dismiss()
            showAccount(id)
        }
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
                    "Login dan chat di dalam Room Chat, pindah sheet tidak reload, " +
                    "akun pekerja tetap hidup di belakang layar.\n\n" +
                    "$profileStatus\n\n" +
                    "Akun tersimpan: ${accounts.size}\n" +
                    "Versi aplikasi: 1.1"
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
