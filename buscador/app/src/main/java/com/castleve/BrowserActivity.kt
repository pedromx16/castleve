package com.castleve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem
import android.widget.ProgressBar
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Message
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/**
 * Navegador leve: busca, abre páginas, reconhece o vídeo que a página pede e manda o endereço
 * dele para a TV por DLNA. A TV baixa sozinha, então o app pode ser fechado depois do envio.
 * O DNS usado pela navegação é escolhido nos Ajustes (DnsResolver + LocalProxy).
 */
class BrowserActivity : Activity() {
    private class Media(val url: String, val kind: String, val id: String? = null) {
        /** Cabeçalhos que o navegador mandou ao pedir este vídeo (o do site do player, não o da aba). */
        var ref: String? = null
        var origin: String? = null
        /** Quanto menor, mais provável de tocar numa TV DLNA comum. */
        val rank: Int
            get() = when (kind) {
                "mp4", "video" -> 0
                "mov", "mkv" -> 1
                "m3u8" -> 2
                "mp3", "m4a", "aac", "ogg", "flac", "wav" -> 4
                "youtube" -> 5
                else -> 3 // webm, mpd...
            }
        val warn: String
            get() = when (kind) {
                "m3u8" -> " (HLS: TV antiga pode não tocar)"
                "webm", "mpd" -> " (formato que a TV provavelmente não toca)"
                else -> ""
            }
    }

    /** Uma aba: um WebView próprio, com os vídeos que ele achou e o botão (chip) na barra de abas. */
    private inner class Tab(val web: WebView) {
        val media = LinkedHashMap<String, Media>()
        @Volatile var blobSeen = false
        var title = ""
        var opener: Tab? = null      // aba de onde esta foi aberta (ao fechar, volta para ela)
        var pending: String? = null  // endereço a carregar quando a aba for mostrada (aba restaurada)
        var home = false             // true = mostra a página inicial (atalhos) por cima do WebView
        var thumb: Bitmap? = null    // miniatura para a grade de abas
    }

    private class Fav(var name: String, val url: String)
    private class Item(val label: String, val run: () -> Unit)

    private val ui = Handler(Looper.getMainLooper())
    private val tabs = ArrayList<Tab>()
    private var curIdx = 0
    private val cur: Tab get() = tabs[curIdx]
    private val web: WebView get() = cur.web
    private val maxTabs = 8
    private val favs = ArrayList<Fav>()
    private var lastBlockedPopup: String? = null
    private lateinit var holder: FrameLayout
    private lateinit var omni: LinearLayout
    private lateinit var tabCountBtn: TextView
    private lateinit var ntp: ScrollView
    private lateinit var switcher: FrameLayout
    private lateinit var switcherGrid: LinearLayout
    private lateinit var switcherCount: TextView
    private lateinit var switchSearch: EditText
    private var switcherFilter = ""
    private val recents = ArrayList<Fav>()
    private lateinit var starBtn: TextView
    private lateinit var bar: EditText
    private lateinit var status: TextView
    private lateinit var videosBtn: Button
    private lateinit var top: LinearLayout
    private var fullscreen = false
    private var resumed = false
    private var blocked = 0
    private var shown: List<Media> = emptyList()
    private var sink: Set<String> = emptySet()
    private val prefs by lazy { getSharedPreferences("cast", MODE_PRIVATE) }
    private val proxy = LocalProxy()
    private var tv: Tv? = null
    private var engine = "ddg"
    private var desktop = false
    private var adblock = true

    // ---------- ciclo de vida ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadSettings()
        loadFavs()
        loadRecents()

        val pad = dp(8)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(cBg)
        }
        window.decorView.setBackgroundColor(cBg)

        // Barra de cima (como no Chrome): [início] [ endereço ☆ ] [nº de abas] [⋮]
        bar = EditText(this).apply {
            hint = "Pesquise ou digite o endereço"
            setHintTextColor(cSub)
            setTextColor(cText)
            textSize = 14f
            background = null
            setSingleLine()
            setSelectAllOnFocus(true)
            setPadding(dp(14), dp(10), dp(4), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> go(text.toString()); true }
        }
        starBtn = barButton("☆") { toggleFav() }
        omni = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cSurface, 24, 0, 0)
        }
        omni.addView(bar, LinearLayout.LayoutParams(0, WC, 1f))
        omni.addView(starBtn)

        tabCountBtn = TextView(this).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            setTextColor(cText)
            background = rounded(0, 6, cText, 2)
            setOnClickListener { openSwitcher() }
        }
        val addr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        addr.addView(barButton("⌂") { showHomePage() })
        addr.addView(omni, LinearLayout.LayoutParams(0, WC, 1f).apply { setMargins(dp(2), 0, dp(6), 0) })
        addr.addView(tabCountBtn, LinearLayout.LayoutParams(dp(30), dp(30)).apply { setMargins(dp(2), 0, dp(2), 0) })

        top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        top.addView(addr)

        status = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            setTextColor(cSub)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { showLog() } // toque para ver a mensagem inteira e o histórico
        }
        holder = FrameLayout(this)

        // Página inicial (atalhos): fica POR CIMA dos WebViews, que são colocados no índice 0.
        ntp = ScrollView(this).apply { setBackgroundColor(cBg); isFillViewport = true; visibility = View.GONE }
        holder.addView(ntp, FrameLayout.LayoutParams(MP, MP))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        videosBtn = small("Vídeos (0)", 1f) { showVideos() }
        bottom.addView(videosBtn)

        root.addView(top)
        root.addView(status)
        root.addView(holder, LinearLayout.LayoutParams(MP, 0, 1f))
        root.addView(bottom)

        buildSwitcherShell(pad)
        val frame = FrameLayout(this)
        frame.addView(root, FrameLayout.LayoutParams(MP, MP))
        frame.addView(switcher, FrameLayout.LayoutParams(MP, MP))
        setContentView(frame)
        styleActionBar()

        // Abas: se o Android matou o app e está restaurando, volta com as mesmas abas.
        val saved = savedInstanceState?.getStringArrayList("tabs")
        val start = intent?.dataString
        if (!saved.isNullOrEmpty()) {
            saved.forEach { u ->
                val t = addTab(null)
                if (u.isEmpty() || u == "about:home") t.home = true else t.pending = u
            }
            curIdx = (savedInstanceState?.getInt("cur", 0) ?: 0).coerceIn(0, tabs.size - 1)
        } else {
            val t0 = addTab(null)
            if (start == null) t0.home = true // sem endereço: abre a página inicial
            curIdx = 0
        }
        renderFavs()
        applyBars()
        updateHome()
        refreshSend()
        say(tvText())

        applyNetwork {
            if (!saved.isNullOrEmpty()) select(curIdx)
            else {
                select(0)
                if (start != null) go(start)
            }
        }
    }

    // Girar a tela NÃO recria a tela (configChanges no manifesto): as abas e a busca ficam como estão.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyBars()
    }

    // Se mesmo assim o Android matar o app (pouca memória), guarda os endereços das abas.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            "tabs",
            ArrayList(tabs.map { if (it.home) "about:home" else it.web.url ?: it.pending ?: "" })
        )
        outState.putInt("cur", curIdx)
    }

    private fun applyBars() {
        top.visibility = if (fullscreen) View.GONE else View.VISIBLE
        status.visibility = if (fullscreen) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        tabs.forEach { it.web.onResume() }
        Bus.onSay = { step(it) }
        tv = Tv.fromJson(prefs.getString("tv", null))
        say(tvText())
        loadSink()
        quietCheck()
        ui.postDelayed(poll, 2500)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacks(poll)
        Bus.onSay = null
        tabs.forEach { it.web.onPause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        Dlna.proxy = null
        if (supportsProxy()) {
            try { ProxyController.getInstance().clearProxyOverride(Executor { it.run() }, Runnable { }) } catch (e: Exception) { }
        }
        proxy.stop()
        holder.removeAllViews()
        tabs.forEach { it.web.destroy() }
        tabs.clear()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            switcher.visibility == View.VISIBLE -> closeSwitcher()
            cur.home && web.url != null -> { // voltou da página inicial para a página que estava aberta
                cur.home = false
                updateHome()
                bar.setText(web.url)
            }
            web.canGoBack() -> web.goBack()
            tabs.size > 1 -> closeTab(cur) // aba aberta por link/pop-up: fecha e volta para a anterior
            else -> super.onBackPressed()
        }
    }

    // ---------- configurações ----------
    private fun loadSettings() {
        DnsResolver.providerId = prefs.getString("dns", "system") ?: "system"
        DnsResolver.custom = prefs.getString("dnsCustom", "") ?: ""
        engine = prefs.getString("engine", "ddg") ?: "ddg"
        desktop = prefs.getBoolean("desktop", false)
        adblock = prefs.getBoolean("adblock", true)
    }

    private val engines = listOf(
        Triple("ddg", "DuckDuckGo (leve)", "https://html.duckduckgo.com/html/?q="),
        Triple("google", "Google", "https://www.google.com/search?q="),
        Triple("bing", "Bing", "https://www.bing.com/search?q="),
    )

    private fun homeUrl() = when (engine) {
        "google" -> "https://www.google.com/"
        "bing" -> "https://www.bing.com/"
        else -> "https://html.duckduckgo.com/html/"
    }

    private fun settingsDialog() {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        box.addView(TextView(this).apply { text = "DNS da navegação" })
        val dnsSpin = Spinner(this)
        dnsSpin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, DnsResolver.providers.map { it.label })
        dnsSpin.setSelection(DnsResolver.providers.indexOfFirst { it.id == DnsResolver.providerId }.coerceAtLeast(0))
        box.addView(dnsSpin)
        val custom = EditText(this).apply {
            hint = "IPs (ex.: 9.9.9.9, 1.1.1.1) ou https://servidor/dns-query"
            setText(DnsResolver.custom)
            setSingleLine()
        }
        box.addView(custom)
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "Vale para a navegação aqui dentro. A TV baixa o vídeo usando o DNS dela: " +
                "para mudar, configure o DNS na própria TV ou no roteador."
        })

        box.addView(TextView(this).apply { text = "Buscador" })
        val engSpin = Spinner(this)
        engSpin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, engines.map { it.second })
        engSpin.setSelection(engines.indexOfFirst { it.first == engine }.coerceAtLeast(0))
        box.addView(engSpin)

        val desk = CheckBox(this).apply { text = "Site de computador"; isChecked = desktop }
        val ads = CheckBox(this).apply { text = "Bloquear anúncios conhecidos"; isChecked = adblock }
        val old = CheckBox(this).apply {
            text = "TV antiga (Samsung J4300): webm, m3u8 e mpd sempre convertidos"
            isChecked = prefs.getBoolean("tvAntiga", true)
        }
        box.addView(desk)
        box.addView(ads)
        box.addView(old)

        box.addView(TextView(this).apply { text = "Converter o que a TV não toca" })
        val pcBox = EditText(this).apply {
            hint = "PC (opcional) IP:porta, ex.: 192.168.0.10:8780"
            setText(prefs.getString("pcAddr", ""))
            setSingleLine()
        }
        val pcSpin = Spinner(this)
        pcSpin.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Nunca converter", "Perguntar antes (recomendado)", "Sempre converter", "Converter sozinho o que a TV não toca")
        )
        pcSpin.setSelection(prefs.getInt("pcMode", 1).coerceIn(0, 3))
        box.addView(pcSpin)
        box.addView(TextView(this).apply {
            textSize = 12f
            text = "Sem PC, o celular converte sozinho (precisa ficar ligado no Wi-Fi). " +
                "Com o conversor do PC aberto, digite o endereço dele abaixo para o PC fazer o trabalho."
        })
        box.addView(pcBox)

        AlertDialog.Builder(this)
            .setTitle("Ajustes")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Salvar") { _, _ ->
                val p = DnsResolver.providers[dnsSpin.selectedItemPosition]
                prefs.edit()
                    .putString("dns", p.id)
                    .putString("dnsCustom", custom.text.toString().trim())
                    .putString("engine", engines[engSpin.selectedItemPosition].first)
                    .putBoolean("desktop", desk.isChecked)
                    .putBoolean("adblock", ads.isChecked)
                    .putBoolean("tvAntiga", old.isChecked)
                    .putString("pcAddr", pcBox.text.toString().trim())
                    .putInt("pcMode", pcSpin.selectedItemPosition)
                    .apply()
                loadSettings()
                applyUserAgentAll()
                applyNetwork { web.reload() }
                say("Ajustes salvos. DNS: ${p.label}")
                val pc = pcBox.text.toString().trim()
                if (pc.isNotEmpty() && pcSpin.selectedItemPosition > 0) bg {
                    say(if (Converter.ping(pc)) "Conversor no PC: ligado e respondendo."
                        else "Conversor no PC não respondeu. PC ligado, script aberto e mesmo Wi-Fi?")
                }
            }
            .setNeutralButton("DNS Privado do Android") { _, _ ->
                // O Android não deixa apps ligarem o DNS Privado; abrimos as configurações de rede.
                say("Em Rede e internet > DNS privado, escolha 'Nome do host' e digite, por ex., dns.google")
                try { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (e: Exception) { }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- rede / DNS ----------
    private fun supportsProxy() = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    /** Liga ou desliga o proxy local conforme o DNS escolhido e só então chama [done]. */
    private fun applyNetwork(done: () -> Unit) {
        DnsResolver.clearCache()
        val exec = Executor { it.run() }
        if (DnsResolver.usesSystem()) {
            Dlna.proxy = null
            proxy.stop()
            if (supportsProxy()) {
                ProxyController.getInstance().clearProxyOverride(exec, Runnable { ui.post { done() } })
            } else {
                done()
            }
            return
        }
        if (!supportsProxy()) {
            Dlna.proxy = null
            say("Este WebView não aceita proxy: o DNS escolhido não vale aqui. Use 'DNS Privado do Android' nos Ajustes.")
            done()
            return
        }
        val port = proxy.start()
        Dlna.proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val cfg = ProxyConfig.Builder().addProxyRule("127.0.0.1:$port").build()
        ProxyController.getInstance().setProxyOverride(cfg, exec, Runnable { ui.post { done() } })
    }

    // ---------- navegador ----------
    /** Configura o WebView de uma aba. Cada aba tem os seus próprios clientes, para os vídeos irem para a aba certa. */
    private fun setupTab(t: Tab) {
        val w = t.web
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.setSupportMultipleWindows(true) // para interceptar pop-ups (onCreateWindow)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        applyUserAgent(w)

        w.setDownloadListener { url, _, _, mime, _ ->
            // Link direto de vídeo que o WebView quis baixar: vira item da lista.
            val k = kindOf(url) ?: if (mime?.startsWith("video/") == true) "video" else null
            if (k != null) addMedia(t, Media(url, k))
            say("Link de arquivo capturado. Veja 'Enviar para a TV'.")
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(v: WebView, title: String?) {
                t.title = title ?: ""
                recentTitle(v.url, title)
                renderTabs()
            }

            // window.close(): só vale para aba aberta por link/pop-up; na aba principal é ignorado.
            override fun onCloseWindow(window: WebView) {
                if (t.opener != null) ui.post { closeTab(t) }
            }

            override fun onCreateWindow(v: WebView, dialog: Boolean, userGesture: Boolean, resultMsg: Message): Boolean {
                if (!userGesture) { countBlocked("pop-up", "(sem toque)"); return false }
                // O que foi tocado? Se for um link de verdade, o endereço dele vem em hit.extra.
                // Anúncio costuma abrir por script (um "play" falso), sem ser um link da página.
                val hit = v.hitTestResult
                val anchor: String? =
                    if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                        hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) hit.extra else null
                // Primeiro descobre para onde o pop-up vai (WebView temporário) e só então decide.
                val tmp = WebView(this@BrowserActivity)
                var done = false
                fun take(u: String?) {
                    if (done || u.isNullOrEmpty() || u == "about:blank") return
                    done = true
                    ui.post {
                        tmp.destroy()
                        popup(t, u, anchor)
                    }
                }
                tmp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(w: WebView, r: WebResourceRequest): Boolean {
                        take(r.url.toString()); return true
                    }
                    override fun onPageStarted(w: WebView, url: String, f: Bitmap?) { take(url); w.stopLoading() }
                }
                // Pop-up que nunca chega a ter endereço: não deixa o WebView temporário preso na memória.
                ui.postDelayed({ if (!done) { done = true; tmp.destroy() } }, 8000)
                (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                resultMsg.sendToTarget()
                return true
            }
        }

        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                if (adblock && isAd(u)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                kindOf(u)?.let { k ->
                    val m = Media(u, k)
                    for ((hk, hv) in r.requestHeaders) {
                        if (hk.equals("Referer", true)) m.ref = hv
                        if (hk.equals("Origin", true)) m.origin = hv
                    }
                    addMedia(t, m)
                }
                return null
            }

            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val sc = r.url.scheme ?: return true
                if (sc != "http" && sc != "https" && sc != "about") return true
                val to = r.url.toString()
                if (adblock && isAd(to)) { countBlocked("anúncio", to); return true }
                // Anúncio típico: a página se redireciona sozinha (sem toque) para outro site.
                if (r.isForMainFrame && !r.hasGesture() && !r.isRedirect) {
                    val from = try { URL(v.url ?: "").host } catch (e: Exception) { "" }
                    val dest = r.url.host ?: ""
                    if (from.isNotEmpty() && site(from) != site(dest)) { countBlocked("redirecionamento", to); return true }
                }
                // Anúncio "na mesma aba": um toque na página (um "play" falso, uma faixa invisível) faz o
                // script mudar a aba inteira para outro site. Se o toque NÃO foi num link para esse site,
                // abre em aba própria (como o pop-up) e a sua página continua onde estava.
                if (adblock && r.isForMainFrame && r.hasGesture() && !r.isRedirect) {
                    val from = hostOf(v.url)
                    val dest = r.url.host ?: ""
                    if (from.isNotEmpty() && dest.isNotEmpty() && site(from) != site(dest)) {
                        val hit = v.hitTestResult
                        val tappedLink = (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) &&
                            site(hostOf(hit.extra)) == site(dest)
                        if (!tappedLink) {
                            ui.post { popup(t, to, null) }
                            return true
                        }
                    }
                }
                return false
            }

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                synchronized(t.media) { t.media.clear() }
                t.blobSeen = false
                if (t === tabs.getOrNull(curIdx)) refreshSend()
            }

            override fun onPageFinished(v: WebView, url: String) {
                if (adblock) v.evaluateJavascript(AdBlock.HIDE_JS, null)
            }

            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) {
                val isCur = t === tabs.getOrNull(curIdx)
                if (isCur && !t.home && !bar.hasFocus()) bar.setText(url)
                if (!isReload) noteRecent(url)
                synchronized(t.media) { t.media.values.removeAll { it.kind == "youtube" } }
                YouTubeDial.videoId(url)?.let { addMedia(t, Media(url, "youtube", it)) }
                if (isCur) { refreshSend(); updateStar() }
                renderTabs()
            }
        }
    }

    /** Decide o que fazer com um pop-up (janela nova pedida pela página, com toque do usuário). */
    private fun popup(from: Tab, u: String, anchor: String?) {
        if (!tabs.contains(from)) return
        val to = hostOf(u)
        if (adblock && isAd(u)) { countBlocked("pop-up", u); return }
        val tappedLink = anchor != null && site(hostOf(anchor)) == site(to) // o link que você tocou
        val sameSite = site(hostOf(from.web.url)) == site(to)
        when {
            tappedLink || sameSite -> openTab(u, true, from)
            else -> {
                // Pop-up de outro site que não é anúncio conhecido: abre em ABA PRÓPRIA, na frente,
                // como num navegador normal. Feche a aba (×) e você volta para a sua página original.
                openTab(u, true, from)
                say("Abriu em outra aba ($to). Toque em × para fechar e voltar.")
            }
        }
    }

    private fun countBlocked(what: String, url: String) {
        blocked++
        val h = try { URL(url).host } catch (e: Exception) { url }
        say("Bloqueado: $what ($h). Total bloqueado nesta sessão: $blocked")
    }

    /** "a.b.exemplo.com.br" -> "exemplo.com.br" (aproximado, suficiente para comparar sites). */
    private fun site(h: String): String {
        val p = h.lowercase().split('.')
        val sld = setOf("com", "net", "org", "gov", "edu", "co")
        return if (p.size >= 3 && p[p.size - 2] in sld) p.takeLast(3).joinToString(".") else p.takeLast(2).joinToString(".")
    }

    private val desktopUa =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun applyUserAgent(w: WebView) {
        val s = w.settings
        s.userAgentString = if (desktop) desktopUa else null // null = padrão do aparelho
        s.useWideViewPort = desktop
        s.loadWithOverviewMode = desktop
    }

    private fun applyUserAgentAll() = tabs.forEach { applyUserAgent(it.web) }

    private fun hostOf(u: String?): String = try { URL(u ?: "").host ?: "" } catch (e: Exception) { "" }

    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        bar.clearFocus()
        hideKeyboard()
        cur.home = false // sai da página inicial e mostra o site
        updateHome()
        web.loadUrl(toUrl(t))
    }

    private fun toUrl(t: String): String {
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(t)) return t
        if (!t.contains(' ') && (t.contains('.') || t.startsWith("localhost"))) return "https://$t"
        val base = engines.firstOrNull { it.first == engine }?.third ?: engines[0].third
        return base + java.net.URLEncoder.encode(t, "UTF-8")
    }

    // ---------- reconhecimento do vídeo ----------
    private val extRe = Regex("\\.(mp4|m4v|mov|mkv|webm|m3u8|mpd|mp3|m4a|aac|ogg|flac|wav)$", RegexOption.IGNORE_CASE)

    private fun kindOf(u: String): String? {
        if (!u.startsWith("http") || isAd(u)) return null
        val path = try { URL(u).path } catch (e: Exception) { return null }
        val ext = extRe.find(path)?.groupValues?.get(1)?.lowercase() ?: return null
        return if (ext == "m4v") "mp4" else ext
    }

    private fun isAd(u: String): Boolean = AdBlock.isAd(u)

    private fun mediaKey(u: String): String = try { URL(u).let { it.host + it.path } } catch (e: Exception) { u }

    private fun addMedia(t: Tab, m: Media) {
        val added = synchronized(t.media) {
            val k = mediaKey(m.url)
            val old = t.media.keys.firstOrNull { mediaKey(it) == k }
            when {
                old == m.url -> false
                old != null -> { // mesmo vídeo com token novo: fica o mais recente e herda os cabeçalhos
                    val prev = t.media.remove(old)
                    if (m.ref == null) m.ref = prev?.ref
                    if (m.origin == null) m.origin = prev?.origin
                    t.media[m.url] = m
                    true
                }
                t.media.size >= 30 -> false
                else -> { t.media[m.url] = m; true }
            }
        }
        // Só atualiza o botão se for a aba que está na tela (roda na tela principal, onde "cur" é seguro).
        if (added) ui.post { if (t === tabs.getOrNull(curIdx)) refreshSend() }
    }

    /** A cada 2,5 s pergunta à página quais <video>/<audio> estão carregados (pega o que a rede não mostrou). */
    private val poll = object : Runnable {
        override fun run() {
            val t = tabs.getOrNull(curIdx)
            t?.web?.evaluateJavascript(
                "(function(){var r=[];document.querySelectorAll('video,audio,source').forEach(function(e){" +
                    "var s=e.currentSrc||e.src;if(s)r.push(s)});return JSON.stringify(r)})()"
            ) { res ->
                try {
                    val inner = JSONTokener(res).nextValue() as? String
                    if (inner != null) {
                        val arr = JSONArray(inner)
                        for (i in 0 until arr.length()) {
                            val u = arr.getString(i)
                            when {
                                u.startsWith("blob:") -> t.blobSeen = true
                                u.startsWith("http") && !isAd(u) -> addMedia(t, Media(u, kindOf(u) ?: "video"))
                            }
                        }
                        if (t.blobSeen && synchronized(t.media) { t.media.isEmpty() }) {
                            say("Este player usa blob: (sem link direto). Tente 'Site de computador' ou outra fonte.")
                        }
                    }
                } catch (e: Exception) { }
            }
            ui.postDelayed(this, 2500)
        }
    }

    // ---------- envio ----------
    private fun convMode() = prefs.getInt("pcMode", 1)

    private fun mimeGuess(m: Media): String? = when (m.kind) {
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "m3u8" -> "application/vnd.apple.mpegurl"
        "mpd" -> "application/dash+xml"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        else -> null
    }

    /** true = a TV diz tocar; false = não consta na lista dela; null = não dá para saber antes de tentar. */
    private fun tvAccepts(m: Media): Boolean? {
        // TV antiga (Samsung J4300, 2015): a lista dela às vezes inclui o que ela não toca de fato.
        if (prefs.getBoolean("tvAntiga", true) && m.kind in setOf("webm", "mpd", "m3u8")) return false
        val mime = mimeGuess(m) ?: return null
        Dlna.supports(sink, mime)?.let { return it }
        return if (m.kind == "webm" || m.kind == "mpd") false else null // sem a lista da TV: palpite
    }

    private fun refreshSend() {
        val t = tabs.getOrNull(curIdx)
        val list: List<Media> =
            if (t == null) emptyList() else synchronized(t.media) { t.media.values.toList() }.sortedBy { it.rank }
        shown = list
        ui.post {
            videosBtn.text = if (list.isEmpty()) "Vídeos (0)" else "Vídeos encontrados (${list.size}) — toque para enviar à TV"
        }
    }

    private fun showVideos() {
        if (shown.isEmpty()) {
            say("Nenhum vídeo ainda. Abra a página e toque em play no vídeo.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Enviar qual vídeo para a TV?")
            .setItems(shown.map { label(it) }.toTypedArray()) { _, i -> send(shown[i]) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showMenu() {
        val items = ArrayList<Item>()
        items.add(Item("Nova aba") { newTab() })
        items.add(Item("Abas abertas (${tabs.size})") { openSwitcher() })
        if (tabs.size > 1) items.add(Item("Fechar esta aba") { closeTab(cur) })
        items.add(Item("Página inicial") { showHomePage() })
        items.add(Item("Favoritos") { showFavs() })
        items.add(Item("Salvar / tirar dos favoritos") { toggleFav() })
        items.add(Item("Voltar") { if (web.canGoBack()) web.goBack() })
        items.add(Item("Avançar") { if (web.canGoForward()) web.goForward() })
        items.add(Item("Recarregar") { web.reload() })
        lastBlockedPopup?.let { u ->
            items.add(Item("Abrir pop-up bloqueado (${hostOf(u)})") {
                lastBlockedPopup = null
                openTab(u, true, cur)
            })
        }
        items.add(Item("Escolher a TV") { pickTv() })
        items.add(Item("Controle remoto da TV") { startActivity(Intent(this, RemoteActivity::class.java)) })
        items.add(Item("Ajustes") { settingsDialog() })
        items.add(Item("Histórico") { showHistory() })
        items.add(Item("Log / mensagens") { showLog() })
        items.add(Item(if (fullscreen) "Mostrar barra de endereço" else "Tela cheia (esconder barras)") {
            fullscreen = !fullscreen
            applyBars()
        })
        AlertDialog.Builder(this)
            .setItems(items.map { it.label }.toTypedArray()) { _, i -> items[i].run() }
            .show()
    }

    // ---------- visual (cores e peças) ----------
    private val MP = ViewGroup.LayoutParams.MATCH_PARENT
    private val WC = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // Claro ou escuro, conforme o tema do celular.
    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val cBg: Int get() = if (night) 0xFF1B1B1F.toInt() else 0xFFFFFFFF.toInt()
    private val cSurface: Int get() = if (night) 0xFF2B2D31.toInt() else 0xFFEEF0F4.toInt()
    private val cText: Int get() = if (night) 0xFFE3E3E8.toInt() else 0xFF1B1B1F.toInt()
    private val cSub: Int get() = if (night) 0xFF9AA0A6.toInt() else 0xFF5F6368.toInt()
    private val cAccent: Int get() = if (night) 0xFFA8C7FA.toInt() else 0xFF1A73E8.toInt()
    private val cCardActive: Int get() = if (night) 0xFF3A4A66.toInt() else 0xFFD3E3FD.toInt()

    private val dotColors = intArrayOf(
        0xFF5C6BC0.toInt(), 0xFF26A69A.toInt(), 0xFFEF6C00.toInt(), 0xFF8E24AA.toInt(),
        0xFF3949AB.toInt(), 0xFFD81B60.toInt(), 0xFF00897B.toInt(), 0xFF6D4C41.toInt()
    )

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int, strokeDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    /** Bolinha colorida com a inicial do site (no lugar do ícone). */
    private fun dot(label: String, sizeDp: Int, plus: Boolean = false): TextView = TextView(this).apply {
        text = if (plus) "+" else (label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•")
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = sizeDp * 0.42f
        setTypeface(Typeface.DEFAULT_BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (plus) cSub else dotColors[Math.floorMod(label.lowercase().hashCode(), dotColors.size)])
        }
    }

    /** Botão simples da barra (⌂, ☆, ⋮). */
    private fun barButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(cText)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
    }

    private fun hideKeyboard() {
        val im = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { im.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    // ---------- página inicial (atalhos) ----------
    private fun showHomePage() {
        cur.home = true
        closeSwitcher()
        updateHome()
    }

    /** Mostra ou esconde a página inicial conforme a aba atual. */
    private fun updateHome() {
        val h = tabs.getOrNull(curIdx)?.home == true
        if (h) buildNtp()
        ntp.visibility = if (h) View.VISIBLE else View.GONE
        if (h) { bar.setText(""); bar.clearFocus() }
        if (tabs.isNotEmpty()) updateStar()
    }

    private fun shortcut(label: String, plus: Boolean, onClick: () -> Unit, onLong: (() -> Unit)?): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
            setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
        cell.addView(dot(label, 48, plus), LinearLayout.LayoutParams(dp(48), dp(48)).apply { bottomMargin = dp(6) })
        cell.addView(TextView(this).apply {
            text = label
            textSize = 11f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(cText)
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        return cell
    }

    private fun buildNtp() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(24))
        }
        box.addView(TextView(this).apply {
            text = "Cast Leve"
            textSize = 34f
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            setTextColor(cText)
            setPadding(0, dp(24), 0, dp(24))
        })
        val search = EditText(this).apply {
            hint = "Pesquise ou digite o endereço"
            setHintTextColor(cSub)
            setTextColor(cText)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = rounded(cSurface, 28, 0, 0)
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); go(text.toString()); true }
        }
        box.addView(search, LinearLayout.LayoutParams(MP, WC).apply { bottomMargin = dp(16) })

        // Atalhos = favoritos (4 por linha) + botão de adicionar.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cSurface, 24, 0, 0)
            setPadding(dp(8), dp(12), dp(8), dp(8))
        }
        val cells = ArrayList<View>()
        favs.forEach { f -> cells.add(shortcut(f.name, false, { go(f.url) }, { manageFav(f) })) }
        cells.add(shortcut("Adicionar", true, { addFavDialog() }, null))
        cells.chunked(4).forEach { rowCells ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowCells.forEach { row.addView(it, LinearLayout.LayoutParams(0, WC, 1f)) }
            repeat(4 - rowCells.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            card.addView(row)
        }
        box.addView(card, LinearLayout.LayoutParams(MP, WC))

        // Recentes: as últimas páginas visitadas.
        if (recents.isNotEmpty()) {
            val rc = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(cSurface, 24, 0, 0)
                setPadding(dp(16), dp(12), dp(16), dp(8))
            }
            rc.addView(TextView(this).apply {
                text = "Continuar de onde parou"
                textSize = 14f
                setTextColor(cSub)
                setPadding(0, 0, 0, dp(6))
            })
            recents.take(6).forEach { r ->
                val name = r.name.ifEmpty { hostOf(r.url) }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                    setOnClickListener { go(r.url) }
                }
                row.addView(dot(name, 32), LinearLayout.LayoutParams(dp(32), dp(32)))
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
                col.addView(TextView(this).apply {
                    text = name
                    textSize = 14f
                    maxLines = 1
                    setTextColor(cText)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(TextView(this).apply {
                    text = hostOf(r.url)
                    textSize = 11f
                    maxLines = 1
                    setTextColor(cSub)
                })
                row.addView(col, LinearLayout.LayoutParams(0, WC, 1f))
                rc.addView(row)
            }
            box.addView(rc, LinearLayout.LayoutParams(MP, WC).apply { topMargin = dp(16) })
        }
        ntp.removeAllViews()
        ntp.addView(box)
    }

    // ---------- abas ----------
    private fun tabName(t: Tab): String =
        if (t.home) "Nova aba" else t.title.ifEmpty { hostOf(t.web.url ?: t.pending).ifEmpty { "Nova aba" } }

    /** Cria a aba (sem carregar nada). [from] é a aba de onde ela veio: ao fechar, volta para ela. */
    private fun addTab(from: Tab?): Tab {
        val t = Tab(WebView(this))
        t.opener = from
        setupTab(t)
        t.web.visibility = View.GONE
        // Índice 0: o WebView fica POR BAIXO da página inicial.
        holder.addView(t.web, 0, FrameLayout.LayoutParams(MP, MP))
        tabs.add(t)
        renderTabs()
        return t
    }

    /** Abre uma aba. [show] = true vai para ela; false deixa em segundo plano. */
    private fun openTab(url: String?, show: Boolean, from: Tab? = null): Tab? {
        if (tabs.size >= maxTabs) { say("Limite de $maxTabs abas: feche alguma."); return null }
        val t = addTab(from)
        if (show) select(tabs.indexOf(t))
        if (url != null) t.web.loadUrl(url)
        return t
    }

    /** Aba nova com a página inicial (atalhos), como o Chrome. */
    private fun newTab() {
        val t = openTab(null, true, null) ?: return
        t.home = true
        updateHome()
    }

    private fun select(i: Int) {
        if (i !in tabs.indices) return
        tabs.getOrNull(curIdx)?.let { capture(it) } // guarda a miniatura da aba que está saindo
        curIdx = i
        tabs.forEachIndexed { k, t -> t.web.visibility = if (k == i) View.VISIBLE else View.GONE }
        val t = tabs[i]
        val p = t.pending
        if (p != null) {
            t.pending = null
            t.web.loadUrl(p)
        }
        updateHome()
        if (!t.home) bar.setText(p ?: t.web.url ?: "") // trocar de aba é ação sua: o endereço mostrado acompanha
        refreshSend()
        renderTabs()
        updateStar()
    }

    private fun closeTab(t: Tab) {
        val i = tabs.indexOf(t)
        if (i < 0) return
        if (tabs.size == 1) { // a última aba não fecha: volta para a página inicial
            t.web.stopLoading()
            t.home = true
            updateHome()
            renderTabs()
            say("Esta é a única aba: voltei para a página inicial.")
            return
        }
        holder.removeView(t.web)
        t.web.stopLoading()
        t.web.destroy()
        tabs.removeAt(i)
        tabs.forEach { if (it.opener === t) it.opener = null }
        if (i < curIdx) {
            curIdx--
        } else if (i == curIdx) {
            val back = t.opener?.let { tabs.indexOf(it) } ?: -1
            curIdx = (if (back >= 0) back else i - 1).coerceIn(0, tabs.size - 1)
        }
        select(curIdx)
    }

    private fun renderTabs() {
        tabCountBtn.text = tabs.size.toString()
        if (switcher.visibility == View.VISIBLE) buildSwitcher()
    }

    // ---------- grade de abas (como o Chrome) ----------
    /** Foto reduzida da aba, para o cartão da grade. */
    private fun snapshot(v: View): Bitmap? {
        if (v.width <= 0 || v.height <= 0) return null
        return try {
            val bmp = Bitmap.createBitmap(320, 360, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.WHITE)
            val s = 320f / v.width
            c.scale(s, s)
            v.draw(c)
            bmp
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun capture(t: Tab) {
        val v: View = if (t.home) ntp else t.web
        if (!v.isShown) return // aba escondida: não sobrescreve a miniatura boa
        t.thumb = snapshot(v) ?: t.thumb
    }

    private fun buildSwitcherShell(pad: Int) {
        switcherCount = TextView(this).apply {
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            setTextColor(cText)
        }
        val plus = TextView(this).apply {
            text = "+"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(if (night) 0xFF062E6F.toInt() else Color.WHITE)
            background = rounded(cAccent, 14, 0, 0)
            setOnClickListener { closeSwitcher(); newTab() }
        }
        val topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        topBar.addView(plus, LinearLayout.LayoutParams(dp(48), dp(48)))
        topBar.addView(switcherCount, LinearLayout.LayoutParams(0, WC, 1f))
        topBar.addView(barButton("⋮") { switcherMenu() })

        switchSearch = EditText(this).apply {
            hint = "Pesquise nas abas"
            setHintTextColor(cSub)
            setTextColor(cText)
            setSingleLine()
            background = rounded(cSurface, 24, 0, 0)
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        switchSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                switcherFilter = s?.toString() ?: ""
                if (switcher.visibility == View.VISIBLE) buildSwitcher()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        switcherGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(topBar, LinearLayout.LayoutParams(MP, WC))
            addView(switchSearch, LinearLayout.LayoutParams(MP, WC).apply { topMargin = dp(8); bottomMargin = dp(8) })
            addView(ScrollView(this@BrowserActivity).apply { addView(switcherGrid) }, LinearLayout.LayoutParams(MP, 0, 1f))
        }
        switcher = FrameLayout(this).apply {
            setBackgroundColor(cBg)
            visibility = View.GONE
            isClickable = true // não deixa o toque passar para a tela de baixo
            addView(col, FrameLayout.LayoutParams(MP, MP))
        }
    }

    private fun openSwitcher() {
        hideKeyboard()
        tabs.getOrNull(curIdx)?.let { capture(it) }
        switcherFilter = ""
        switchSearch.setText("")
        switcher.visibility = View.VISIBLE
        buildSwitcher()
    }

    private fun closeSwitcher() { switcher.visibility = View.GONE }

    private fun switcherMenu() {
        val items = listOf(
            Item("Fechar todas as abas") {
                repeat(tabs.size - 1) { closeTab(tabs.last()) }
                closeTab(tabs[0]) // a última vira a página inicial
                buildSwitcher()
            },
            Item("Voltar") { closeSwitcher() }
        )
        AlertDialog.Builder(this)
            .setItems(items.map { it.label }.toTypedArray()) { _, i -> items[i].run() }
            .show()
    }

    private fun buildSwitcher() {
        switcherCount.text = "${tabs.size} " + (if (tabs.size == 1) "aba" else "abas")
        switcherGrid.removeAllViews()
        val q = switcherFilter.trim().lowercase()
        val list = tabs.filter {
            q.isEmpty() || tabName(it).lowercase().contains(q) || (it.web.url ?: "").lowercase().contains(q)
        }
        if (list.isEmpty()) {
            switcherGrid.addView(TextView(this).apply {
                text = "Nenhuma aba encontrada"
                setTextColor(cSub)
                setPadding(dp(16), dp(24), dp(16), dp(24))
            })
            return
        }
        list.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { row.addView(tabCard(it), LinearLayout.LayoutParams(0, WC, 1f).apply { setMargins(dp(5), dp(5), dp(5), dp(5)) }) }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            switcherGrid.addView(row)
        }
    }

    private fun tabCard(t: Tab): View {
        val active = t === tabs.getOrNull(curIdx)
        val name = tabName(t)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(if (active) cCardActive else cSurface, 16, cAccent, if (active) 2 else 0)
            setPadding(dp(8), dp(6), dp(8), dp(8))
            setOnClickListener { select(tabs.indexOf(t)); closeSwitcher() }
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(dot(name, 20), LinearLayout.LayoutParams(dp(20), dp(20)))
        head.addView(TextView(this).apply {
            text = name
            textSize = 13f
            maxLines = 1
            setTextColor(cText)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(4), 0)
        }, LinearLayout.LayoutParams(0, WC, 1f))
        head.addView(TextView(this).apply {
            text = "×"
            textSize = 22f
            setTextColor(cText)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener { closeTab(t); if (switcher.visibility == View.VISIBLE) buildSwitcher() }
        })
        card.addView(head, LinearLayout.LayoutParams(MP, WC))
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(cBg)
            t.thumb?.let { setImageBitmap(it) }
        }
        card.addView(img, LinearLayout.LayoutParams(MP, dp(190)).apply { topMargin = dp(6) })
        return card
    }

    // ---------- favoritos ----------
    private fun loadFavs() {
        favs.clear()
        try {
            val a = JSONArray(prefs.getString("favs", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                favs.add(Fav(o.getString("n"), o.getString("u")))
            }
        } catch (e: Exception) { }
    }

    private fun saveFavs() {
        val a = JSONArray()
        favs.forEach { a.put(JSONObject().put("n", it.name).put("u", it.url)) }
        prefs.edit().putString("favs", a.toString()).apply()
    }

    private fun sameUrl(a: String?, b: String?) =
        a != null && b != null && a.trimEnd('/') == b.trimEnd('/')

    private fun favOf(u: String?): Fav? = favs.firstOrNull { sameUrl(it.url, u) }

    private fun updateStar() {
        starBtn.text = if (!cur.home && favOf(web.url) != null) "★" else "☆"
        starBtn.visibility = if (cur.home) View.INVISIBLE else View.VISIBLE
    }

    /** Os favoritos aparecem como atalhos na página inicial. */
    private fun renderFavs() {
        buildNtp()
        updateStar()
    }

    private fun addFavDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val n = EditText(this).apply { hint = "Nome"; setSingleLine() }
        val u = EditText(this).apply {
            hint = "Endereço (ex.: youtube.com)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(n)
        box.addView(u)
        AlertDialog.Builder(this)
            .setTitle("Novo atalho")
            .setView(box)
            .setPositiveButton("Salvar") { _, _ ->
                val raw = u.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val url = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(raw)) raw else "https://$raw"
                    favs.add(Fav(n.text.toString().trim().ifEmpty { hostOf(url) }, url))
                    saveFavs()
                    renderFavs()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- recentes ----------
    private fun loadRecents() {
        recents.clear()
        try {
            val a = JSONArray(prefs.getString("recent", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                recents.add(Fav(o.getString("n"), o.getString("u")))
            }
        } catch (e: Exception) { }
    }

    private fun saveRecents() {
        val a = JSONArray()
        recents.forEach { a.put(JSONObject().put("n", it.name).put("u", it.url)) }
        prefs.edit().putString("recent", a.toString()).apply()
    }

    private fun noteRecent(url: String) {
        if (!url.startsWith("http") || isAd(url)) return
        val i = recents.indexOfFirst { sameUrl(it.url, url) }
        val item = if (i >= 0) recents.removeAt(i) else Fav("", url)
        recents.add(0, item)
        while (recents.size > 50) recents.removeAt(recents.size - 1)
        saveRecents()
    }

    /** Histórico: as últimas 50 páginas, da mais nova para a mais antiga. */
    private fun showHistory() {
        if (recents.isEmpty()) { say("Histórico vazio."); return }
        AlertDialog.Builder(this)
            .setTitle("Histórico")
            .setItems(recents.map { it.name.ifEmpty { hostOf(it.url) } + "\n" + hostOf(it.url) }.toTypedArray()) { _, i ->
                go(recents[i].url)
            }
            .setNeutralButton("Limpar") { _, _ ->
                recents.clear(); saveRecents(); buildNtp(); say("Histórico apagado.")
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun recentTitle(url: String?, title: String?) {
        if (url == null || title.isNullOrEmpty()) return
        recents.firstOrNull { sameUrl(it.url, url) }?.let {
            if (it.name != title) { it.name = title; saveRecents() }
        }
    }

    /** ☆: salva a página aberta; ★ (já salva): abre as opções dela. */
    private fun toggleFav() {
        val u = web.url
        if (cur.home || u == null || !u.startsWith("http")) { say("Abra um site antes de salvar nos favoritos."); return }
        val old = favOf(u)
        if (old != null) { manageFav(old); return }
        askName("Salvar nos favoritos", tabName(cur).take(30)) { name ->
            favs.add(Fav(name.ifEmpty { hostOf(u) }, u))
            saveFavs()
            renderFavs()
            say("Favorito salvo: ${favs.last().name}")
        }
    }

    private fun manageFav(f: Fav) {
        val items = ArrayList<Item>()
        items.add(Item("Abrir") { go(f.url) })
        items.add(Item("Abrir em nova aba") { openTab(f.url, true, cur) })
        items.add(Item("Renomear") {
            askName("Renomear favorito", f.name) { name ->
                if (name.isNotEmpty()) { f.name = name; saveFavs(); renderFavs() }
            }
        })
        items.add(Item("Remover dos favoritos") {
            favs.remove(f)
            saveFavs()
            renderFavs()
            say("Favorito removido: ${f.name}")
        })
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(items.map { it.label }.toTypedArray()) { _, i -> items[i].run() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showFavs() {
        if (favs.isEmpty()) { say("Sem favoritos ainda. Abra um site e use ☆ ou ☰ > Salvar."); return }
        AlertDialog.Builder(this)
            .setTitle("Favoritos")
            .setItems(favs.map { it.name }.toTypedArray()) { _, i -> go(favs[i].url) }
            .setNeutralButton("Salvar esta página") { _, _ -> toggleFav() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun askName(title: String, initial: String, onOk: (String) -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val et = EditText(this).apply { setText(initial); setSingleLine(); selectAll() }
        box.addView(et)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Salvar") { _, _ -> onOk(et.text.toString().trim()) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun label(m: Media): String {
        if (m.kind == "youtube") return "▶ YouTube • abre o app da TV (${m.id})"
        val u = try { URL(m.url) } catch (e: Exception) { return m.url }
        val name = u.path.substringAfterLast('/').take(40)
        val acc = tvAccepts(m)
        val mode = convMode()
        val mark = when (acc) { true -> "✓"; false -> if (mode > 0) "⟳" else "✗"; null -> "?" }
        val tail = when (acc) {
            false -> when (mode) {
                0 -> " — a TV não toca este formato"
                1 -> " — a TV não toca este formato: pergunto se converte"
                else -> " — a TV não toca este formato: converte"
            }
            null -> m.warn
            true -> ""
        }
        return "$mark ${m.kind.uppercase()} • ${u.host} / $name$tail"
    }

    /** Tudo o que o envio precisa, capturado na tela antes de ir para a thread. */
    private class Job(val t: Tv, val m: Media, val pc: String, val ref: String?, val cookie: String?, val ua: String?)

    private fun send(m: Media) {
        val t = tv
        if (t == null) { pickTv { send(m) }; return } // escolhe a TV, conecta e envia em seguida
        procStart("Enviando para a TV")
        step("Vídeo: ${m.kind.uppercase()} • ${hostOf(m.url)}")
        // O que o site pediu (a TV não manda isso; quem converte manda no lugar dela).
        val job = Job(
            t, m, (prefs.getString("pcAddr", "") ?: "").trim(),
            m.ref ?: web.url, CookieManager.getInstance().getCookie(m.url), web.settings.userAgentString
        )
        val mode = convMode()
        // Para o vídeo no celular, para não tocar nos dois lugares.
        web.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){v.pause()})", null)
        if (m.kind == "youtube") {
            bg {
                step("Abrindo o YouTube na TV...")
                step(YouTubeDial.launch(t, m.id!!) + " Pode fechar o app.")
            }
            return
        }
        // O DLNA aceita qualquer link no envio e só falha ao tocar; por isso decidimos antes,
        // pela lista de formatos que a própria TV declara.
        val accepts = tvAccepts(m)
        val fmt = m.kind.uppercase()
        when {
            mode == 2 -> bg { convert(job) }
            accepts == false -> notSupported(job, mode, "A sua TV (${t.name}) não informa suporte ao formato $fmt.")
            m.kind in setOf("mp4", "mov", "mkv", "video") && mode != 0 -> bg {
                // O tipo (mp4/mkv) passa na lista da TV, mas o que está dentro pode não passar.
                step("Verificando o que há dentro do vídeo...")
                val hd = HashMap<String, String>()
                job.ref?.let { hd["Referer"] = it }
                m.origin?.let { hd["Origin"] = it }
                job.cookie?.let { hd["Cookie"] = it }
                job.ua?.let { hd["User-Agent"] = it }
                val why = MediaProbe.problem(m.url, hd)
                if (why != null) ui.post { notSupported(job, mode, why) } else direct(job, mode)
            }
            else -> bg { direct(job, mode) }
        }
    }

    /** O vídeo não serve para a TV: conforme o modo, converte, pergunta ou deixa enviar assim mesmo. */
    private fun notSupported(job: Job, mode: Int, reason: String) {
        when (mode) {
            3 -> bg {
                step("$reason Convertendo...")
                convert(job)
            }
            1 -> askConvert(job, reason, true)
            else -> AlertDialog.Builder(this)
                .setTitle("A TV não suporta este vídeo")
                .setMessage("$reason\n\nA conversão está desligada nos Ajustes. Enviar assim mesmo?")
                .setPositiveButton("Enviar assim mesmo") { _, _ -> bg { direct(job, 0) } }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    /** "A TV não suporta este formato. Deseja converter?" */
    private fun askConvert(job: Job, reason: String, canSendAnyway: Boolean) {
        val where = if (job.pc.isNotEmpty()) "A conversão será feita no PC (o conversor precisa estar aberto)."
        else "A conversão será feita aqui no celular: ele precisa ficar ligado e no Wi-Fi até o fim do vídeo."
        val b = AlertDialog.Builder(this)
            .setTitle("Converter o vídeo?")
            .setMessage("$reason\n\nDeseja converter para um formato que ela toca?\n$where")
            .setPositiveButton("Converter") { _, _ -> bg { convert(job) } }
            .setNegativeButton("Cancelar", null)
        if (canSendAnyway) b.setNeutralButton("Enviar assim mesmo") { _, _ -> bg { direct(job, 0) } }
        b.show()
    }

    /** Envia o link como está e confere se a TV tocou; se ela recusar, oferece converter conforme o modo. */
    private fun direct(job: Job, mode: Int) {
        step("Enviando para ${job.t.name}...")
        try {
            Dlna.play(job.t, job.m.url)
        } catch (e: Exception) {
            if (e.message?.contains("não respondeu") == true) {
                step(e.message ?: "A TV não respondeu.")
                return
            }
            // Ex.: erro 716 da Samsung antiga: não alcança o link (https, link longo, site que exige cabeçalhos).
            // O celular busca o arquivo e entrega à TV em http simples.
            step("${e.message}. Repassando em http pelo celular...")
            passthrough(job, mode)
            return
        }
        val s = watch(job.t, 5)
        val refused = s == "STOPPED" || s == "NO_MEDIA_PRESENT"
        when {
            s == "PLAYING" -> { step("A TV está tocando. Pode fechar o app."); openRemote() }
            refused && mode == 3 -> {
                step("A TV não aceitou este vídeo. Convertendo...")
                convert(job)
            }
            refused && mode == 1 -> ui.post {
                askConvert(job, "A TV recebeu o vídeo, mas não conseguiu tocar (formato não aceito, ou o site exige cookie/Referer).", false)
            }
            refused -> step("A TV não tocou: formato não aceito, ou o site exige cookie/Referer. Ative a conversão nos Ajustes.")
            else -> step("Enviado (estado da TV: $s). Pode fechar o app.")
        }
    }

    /** O celular busca o arquivo original e entrega à TV por http simples, sem converter. */
    private fun passthrough(job: Job, mode: Int) {
        val m = job.m
        val ext = if (m.kind in setOf("mp4", "mov", "mkv", "webm", "mp3", "m4a", "aac", "ogg", "flac", "wav")) m.kind else "mp4"
        val mime = mimeGuess(m) ?: Dlna.mimeOf(m.url)
        try {
            RelayService.start(this, job.t, m.url, "proxy", job.ref, job.cookie, job.ua, mime, ext, m.origin)
        } catch (e: Exception) {
            throw Exception("O Android não deixou iniciar o serviço (deixe o app aberto até a TV tocar): ${e.message}")
        }
        val s = watch(job.t, 10)
        val refused = s == "STOPPED" || s == "NO_MEDIA_PRESENT"
        when {
            s == "PLAYING" -> { step("A TV está tocando (repassado pelo celular). Pode fechar o app; fica uma notificação com 'Parar'."); openRemote() }
            refused && mode == 3 -> { step("A TV não tocou. Convertendo..."); convert(job) }
            refused && mode == 1 -> ui.post {
                askConvert(job, "A TV recebeu o vídeo em http, mas não conseguiu tocar.", false)
            }
            refused -> step("A TV não tocou mesmo em http: o formato deve ser o problema. Ative a conversão nos Ajustes.")
        }
    }

    /** Sem PC configurado o celular converte sozinho (RelayService); com PC, o PC faz o trabalho pesado. */
    private fun convert(j: Job) {
        if (j.pc.isNotEmpty()) viaPc(j.t, j.m, j.pc, j.ref, j.cookie, j.ua) else viaPhone(j.t, j.m, j.ref, j.cookie, j.ua)
    }

    private fun viaPhone(t: Tv, m: Media, ref: String?, cookie: String?, ua: String?) {
        if (m.kind == "mpd") throw Exception("DASH (.mpd) só dá para converter no PC. Configure o PC nos Ajustes.")
        step("Convertendo no celular...")
        val kind = if (m.kind == "m3u8") "hls" else "transcode"
        try {
            RelayService.start(this, t, m.url, kind, ref, cookie, ua, origin = m.origin)
        } catch (e: Exception) {
            throw Exception("O Android não deixou iniciar o serviço (deixe o app aberto até a TV tocar): ${e.message}")
        }
        val s = watch(t, 12)
        if (s == "PLAYING") { step("A TV está tocando (convertido no celular). Pode fechar o app; fica uma notificação com 'Parar'."); openRemote() }
        else step("Enviado (estado da TV: $s). Se não tocar, veja o Log nos menus.")
    }

    /** O PC baixa, converte para H.264+AAC em MPEG-TS e serve; a TV toca esse endereço. */
    private fun viaPc(t: Tv, m: Media, pc: String, ref: String?, cookie: String?, ua: String?) {
        step("Pedindo ao PC para converter...")
        val stream = Converter.prepare(pc, m.url, ref, cookie, ua)
        Dlna.play(t, stream, "video/mp2t", "00")
        val s = watch(t, 8)
        step(
            if (s == "PLAYING") "A TV está tocando (convertido no PC). Pode fechar o app, mas deixe o PC ligado com o conversor aberto."
            else "Enviado pelo PC (estado da TV: $s). Se não tocar, veja a janela do conversor no PC."
        )
        if (s == "PLAYING") openRemote()
    }

    /** Confere por alguns segundos se a TV realmente começou. Devolve o último estado (ou PLAYING). */
    private fun watch(t: Tv, tries: Int): String {
        var s = "?"
        repeat(tries) { n ->
            step("Esperando a TV começar a tocar... (${n + 1}/$tries)")
            Thread.sleep(2000)
            s = try { Dlna.state(t) } catch (e: Exception) { "?" }
            if (s == "PLAYING") return s
        }
        return s
    }

    // ---------- TV: escolher, conectar, mostrar o andamento ----------
    private var connState = 0 // 0 sem TV, 1 conectando, 2 conectada, 3 sem resposta

    /** Barra de título: nome do app + "● Conectada: TV (IP)" colorido. */
    private fun setConn(state: Int, t: Tv?) {
        connState = state
        ui.post {
            val ab = actionBar ?: return@post
            val (color, text) = when {
                t == null || state == 0 -> Pair(cSub, "Nenhuma TV — toque em 📺")
                state == 1 -> Pair(0xFFF9A825.toInt(), "Conectando a ${t.name}...")
                state == 2 -> Pair(0xFF2E9E4F.toInt(), "Conectada: ${t.name} (${t.ip})")
                else -> Pair(0xFFD93025.toInt(), "Sem resposta: ${t.name} (${t.ip})")
            }
            val sp = SpannableString("● $text")
            sp.setSpan(ForegroundColorSpan(color), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(ForegroundColorSpan(cSub), 1, sp.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ab.subtitle = sp
        }
    }

    /** Confere em silêncio (sem janela) se a TV salva está respondendo. */
    private fun quietCheck() {
        val t = tv
        if (t == null) { setConn(0, null); return }
        setConn(1, t)
        thread {
            val ok = try { Dlna.state(t); true } catch (e: Exception) { false }
            setConn(if (ok) 2 else 3, t)
        }
    }

    private fun styleActionBar() {
        val ab = actionBar ?: return
        ab.setBackgroundDrawable(ColorDrawable(cSurface))
        val title = SpannableString("Cast Leve - Navegador")
        title.setSpan(ForegroundColorSpan(cText), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ab.title = title
    }

    private fun actionBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 22f
        gravity = Gravity.CENTER
        setTextColor(cText)
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { onClick() }
    }

    // Os botões 📺 (TV) e ⋮ (menu) ficam na faixa do título, sempre à vista.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "TV").apply {
            actionView = actionBtn("📺") { tvPanel() }
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, 2, 1, "Menu").apply {
            actionView = actionBtn("⋮") { showMenu() }
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        return true
    }

    private fun tvPanel() {
        val t = tv
        if (t == null) { pickTv(null); return }
        val items = listOf(
            Item("Testar a conexão") { connect(t, null) },
            Item("Escolher outra TV") { pickTv(null) },
            Item("Controle remoto da TV") { startActivity(Intent(this, RemoteActivity::class.java)) }
        )
        AlertDialog.Builder(this)
            .setTitle("📺 ${t.name} — ${t.ip}")
            .setItems(items.map { it.label }.toTypedArray()) { _, i -> items[i].run() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** Procura as TVs, mostra a lista (nome + IP), conecta na escolhida e, se [after] existir, continua (ex.: envia o vídeo). */
    private fun pickTv(after: (() -> Unit)? = null) {
        var cancelled = false
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(8)) }
        box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true })
        box.addView(TextView(this).apply {
            text = "Procurando TVs no Wi-Fi...\nLeva uns 4 segundos."
            textSize = 13f
            setPadding(0, dp(10), 0, 0)
        })
        val d = AlertDialog.Builder(this)
            .setTitle("Procurar TV")
            .setView(box)
            .setNegativeButton("Cancelar") { _, _ -> cancelled = true }
            .setOnCancelListener { cancelled = true }
            .show()
        bg {
            val list = Dlna.discover(this)
            ui.post {
                d.dismiss()
                if (!cancelled) showTvList(list, after)
            }
        }
    }

    private fun showTvList(list: List<Tv>, after: (() -> Unit)?) {
        val b = AlertDialog.Builder(this)
        if (list.isEmpty()) {
            b.setTitle("Nenhuma TV encontrada")
            b.setMessage("Confira se a TV está ligada e se o celular está no mesmo Wi-Fi dela. Se souber o IP da TV, use \"Digitar IP\".")
        } else {
            b.setTitle("Escolha a TV")
            b.setItems(list.map { "📺 ${it.name}\n${it.ip}" + if (it.ip == tv?.ip) "  •  atual" else "" }.toTypedArray()) { _, i ->
                choose(list[i], after)
            }
        }
        b.setNeutralButton("Procurar de novo") { _, _ -> pickTv(after) }
        b.setNegativeButton("Digitar IP") { _, _ -> askIp(after) }
        b.show()
    }

    private fun askIp(after: (() -> Unit)?) {
        val e = EditText(this).apply {
            hint = "Ex.: 192.168.0.25"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(tv?.ip ?: "")
        }
        val box = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e, LinearLayout.LayoutParams(MP, WC)) }
        AlertDialog.Builder(this)
            .setTitle("IP da TV")
            .setView(box)
            .setPositiveButton("Conectar") { _, _ ->
                val ip = e.text.toString().trim()
                if (ip.isNotEmpty()) {
                    procStart("Procurando a TV")
                    step("Perguntando para $ip...")
                    bg {
                        val l = Dlna.discover(this, ip)
                        if (l.isEmpty()) {
                            step("Erro: nenhuma TV respondeu em $ip. Confira o IP e se a TV está ligada.")
                            return@bg
                        }
                        ui.post { choose(l[0], after) }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun choose(t: Tv, after: (() -> Unit)? = null) {
        tv = t
        prefs.edit().putString("tv", t.toJson()).apply()
        sink = emptySet()
        ui.post { refreshSend() }
        connect(t, after)
    }

    /** Conecta: confere que a TV responde, lê o que ela toca e mostra "Conectada". Depois, continua com [after]. */
    private fun connect(t: Tv, after: (() -> Unit)?) {
        setConn(1, t)
        procStart(if (after != null) "Enviando para a TV" else "Conectando à TV")
        step("Conectando à ${t.name} (${t.ip})...")
        bg {
            val st = try { Dlna.state(t) } catch (e: Exception) { null }
            if (st == null) {
                setConn(3, t)
                step("Erro: a TV não respondeu em ${t.ip}. Confira se ela está ligada e no mesmo Wi-Fi.")
                return@bg
            }
            step("A TV respondeu ✓ (estado: $st).")
            step("Lendo os formatos que a TV toca...")
            fetchSink(t)
            setConn(2, t)
            if (after != null) {
                step("Conectada ✓ — enviando o vídeo...")
                ui.post { after() }
            } else {
                step("TV conectada: ${t.name} (${t.ip}).")
            }
        }
    }

    // ---------- janela do andamento (o que está acontecendo, passo a passo) ----------
    private val procLines = ArrayList<String>()
    private var procDialog: AlertDialog? = null
    private var procText: TextView? = null
    private var procSpin: ProgressBar? = null
    private var procTitle = ""
    private var procResult = 0 // 0 em andamento, 1 deu certo, 2 falhou
    private var procActive = false

    private fun finalKind(m: String): Int = when {
        m.startsWith("A TV está tocando") || m.startsWith("Enviado") || m.startsWith("TV conectada") ||
            m.startsWith("O vídeo foi todo enviado") || m.contains("Pode fechar o app") -> 1
        m.startsWith("Erro") || m.startsWith("A TV não respondeu") || m.startsWith("O Android não deixou") ||
            m.startsWith("Parou") || m.startsWith("Repasse parou") ||
            (m.startsWith("A TV não tocou") && !m.contains("Convertendo")) -> 2
        else -> 0
    }

    /** Abre a janela (ou continua a que já está aberta, mantendo o histórico dela). */
    private fun procStart(title: String) {
        procTitle = title
        if (procActive && procDialog?.isShowing == true) { procResult = 0; procRender(); return }
        procLines.clear()
        procResult = 0
        procActive = true
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        val spin = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        val txt = TextView(this).apply { textSize = 13f; setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(6)) }
        box.addView(spin, LinearLayout.LayoutParams(MP, WC))
        box.addView(txt)
        procSpin = spin
        procText = txt
        procDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Fechar", null)
            .setNeutralButton("Controle remoto") { _, _ -> startActivity(Intent(this, RemoteActivity::class.java)) }
            .setOnDismissListener { procActive = false }
            .show()
        procRender()
    }

    private fun procAppend(msg: String) {
        val waiting = msg.startsWith("Esperando a TV")
        if (waiting && procLines.lastOrNull()?.startsWith("Esperando a TV") == true) procLines[procLines.size - 1] = msg
        else procLines.add(msg)
        procResult = finalKind(msg)
        procRender()
    }

    private fun procRender() {
        val sb = StringBuilder()
        procLines.forEachIndexed { i, l ->
            val mark = when {
                i < procLines.lastIndex -> "✓"
                procResult == 1 -> "✅"
                procResult == 2 -> "⚠️"
                else -> "⏳"
            }
            sb.append(mark).append(' ').append(l).append('\n')
        }
        procText?.text = sb.toString().trimEnd()
        procSpin?.visibility = if (procResult == 0) View.VISIBLE else View.GONE
        procDialog?.setTitle(when (procResult) { 1 -> "Pronto"; 2 -> "Não deu certo"; else -> procTitle })
        procDialog?.getButton(AlertDialog.BUTTON_NEUTRAL)?.visibility =
            if (procResult == 1 && tv != null) View.VISIBLE else View.GONE
    }

    /** Mensagem na barra de status E na janela do andamento (quando ela está aberta). */
    private fun step(msg: String) {
        ui.post {
            status.text = msg
            if (procActive) procAppend(msg)
        }
    }

    /** Lê os formatos que a TV declara (guardados por TV, para não perguntar toda vez). */
    private fun loadSink() {
        val t = tv
        if (t == null) { sink = emptySet(); refreshSend(); return }
        sink = if (prefs.getString("sinkTv", "") == t.ip)
            (prefs.getString("sink", "") ?: "").split('|').filter { it.isNotEmpty() }.toSet()
        else emptySet()
        refreshSend()
        if (sink.isEmpty()) bg { fetchSink(t) }
    }

    private fun fetchSink(t: Tv) {
        val s = Dlna.sinkMimes(t)
        prefs.edit().putString("sinkTv", t.ip).putString("sink", s.joinToString("|")).apply()
        sink = s
        ui.post { refreshSend() }
        step(tvText() + if (s.isEmpty()) " — não consegui ler os formatos dela." else " — aceita ${s.size} formatos.")
    }

    private fun tvText() = tv?.let { "TV: ${it.name} (${it.ip})" } ?: "Nenhuma TV escolhida."

    /** Abre o controle da TV (voltar, pausar, avançar, tempo e motivo se parar) assim que ela começa a tocar. */
    private fun openRemote() {
        ui.post { if (resumed) startActivity(Intent(this, RemoteActivity::class.java)) }
    }

    private fun showLog() {
        val tvv = TextView(this).apply {
            text = Bus.dump().ifEmpty { "(vazio: envie um vídeo para a TV e abra de novo)" }
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Log do envio")
            .setView(ScrollView(this).apply { addView(tvv) })
            .setPositiveButton("Fechar", null)
            .show()
    }

    // ---------- helpers ----------
    private fun say(msg: String) { ui.post { status.text = msg } }

    private fun bg(block: () -> Unit) {
        thread {
            try { block() } catch (e: Exception) { step("Erro: ${e.message}") }
        }
    }

    private fun small(label: String, weight: Float = 0f, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            if (weight > 0f) 0 else LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT, weight
        )
    }
}
