package com.castleve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Message
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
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
import android.widget.FrameLayout
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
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

    private val ui = Handler(Looper.getMainLooper())
    private class Tab(val web: WebView, val popup: Boolean, val opener: Tab?) {
        val media = LinkedHashMap<String, Media>()
        @Volatile var blobSeen = false
        var title = ""
        var url = ""
    }
    private val tabs = ArrayList<Tab>()
    private lateinit var cur: Tab
    private lateinit var holder: FrameLayout
    private lateinit var tabsBtn: Button
    private val web: WebView get() = cur.web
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
    private val media: LinkedHashMap<String, Media> get() = cur.media
    private var tv: Tv? = null
    private var blobSeen: Boolean
        get() = cur.blobSeen
        set(v) { cur.blobSeen = v }
    private var engine = "ddg"
    private var desktop = false
    private var adblock = true

    // ---------- ciclo de vida ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadSettings()

        val pad = (8 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        bar = EditText(this).apply {
            hint = "Buscar ou digitar endereço"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> go(text.toString()); true }
        }
        top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(small("Ir") { go(bar.text.toString()) })

        status = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { showLog() } // toque para ver a mensagem inteira e o histórico
        }
        holder = FrameLayout(this)

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(small("☰") { showMenu() })
        videosBtn = small("Vídeos (0)", 1f) { showVideos() }
        bottom.addView(videosBtn)
        tabsBtn = small("⧉ 1") { showTabs() }
        bottom.addView(tabsBtn)

        root.addView(top)
        root.addView(status)
        root.addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottom)
        setContentView(root)

        openTab(null, false, null)
        refreshSend()
        say(tvText())

        val start = intent?.dataString
        applyNetwork { if (start != null) go(start) else web.loadUrl(homeUrl()) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        cur.web.onResume()
        Bus.onSay = { say(it) }
        tv = Tv.fromJson(prefs.getString("tv", null))
        say(tvText())
        loadSink()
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
        tabs.toList().forEach { it.web.destroy() }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            web.canGoBack() -> web.goBack()
            tabs.size > 1 -> closeTab(cur) // como num navegador: Voltar fecha a aba aberta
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
                applyUserAgent()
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

    // ---------- abas ----------
    private fun openTab(url: String?, popup: Boolean, opener: Tab?, transport: WebView? = null): Tab {
        val w = transport ?: WebView(this)
        val t = Tab(w, popup, opener)
        configure(t)
        tabs.add(t)
        holder.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        switchTo(t)
        if (url != null) w.loadUrl(url)
        return t
    }

    private fun switchTo(t: Tab) {
        cur = t
        for (x in tabs) {
            if (x === t) {
                x.web.visibility = View.VISIBLE
                if (resumed) x.web.onResume()
            } else {
                x.web.visibility = View.GONE
                x.web.onPause()
            }
        }
        if (!bar.hasFocus()) bar.setText(t.url)
        refreshSend()
        tabsBtn.text = "⧉ ${tabs.size}"
    }

    private fun closeTab(t: Tab) {
        if (!tabs.contains(t)) return
        val idx = tabs.indexOf(t)
        tabs.remove(t)
        holder.removeView(t.web)
        t.web.destroy()
        if (tabs.isEmpty()) {
            openTab(homeUrl(), false, null)
            return
        }
        val back = t.opener?.takeIf { tabs.contains(it) } ?: tabs[minOf(idx, tabs.size - 1)]
        switchTo(back)
    }

    private fun showTabs() {
        val names = tabs.map { t ->
            val host = try { URL(t.url).host } catch (e: Exception) { "" }
            (if (t === cur) "● " else "○ ") + (t.title.ifEmpty { host.ifEmpty { "Nova aba" } }).take(40) +
                (if (host.isNotEmpty()) "  ($host)" else "") + (if (t.popup) "  [pop-up]" else "")
        }
        AlertDialog.Builder(this)
            .setTitle("Abas (${tabs.size})")
            .setItems(names.toTypedArray()) { _, i -> switchTo(tabs[i]) }
            .setPositiveButton("Nova aba") { _, _ -> openTab(homeUrl(), false, cur) }
            .setNegativeButton("Fechar esta aba") { _, _ -> closeTab(cur) }
            .setNeutralButton("Fechar pop-ups") { _, _ -> tabs.filter { it.popup }.forEach { closeTab(it) } }
            .show()
    }

    // ---------- navegador ----------
    private fun configure(tab: Tab) {
        val w = tab.web
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.setSupportMultipleWindows(true) // para interceptar pop-ups (onCreateWindow)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        applyUa(w)

        w.setDownloadListener { url, _, _, mime, _ ->
            // Link direto de vídeo que o WebView quis baixar: vira item da lista.
            val k = kindOf(url) ?: if (mime?.startsWith("video/") == true) "video" else null
            if (k != null) addMedia(tab, Media(url, k))
            say("Link de arquivo capturado. Veja 'Vídeos encontrados'.")
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(v: WebView, dialog: Boolean, userGesture: Boolean, resultMsg: Message): Boolean {
                // Pop-up sem toque seu, ou aba demais: bloqueia.
                if (!userGesture || tabs.size >= 8) { countBlocked("pop-up", "(sem toque)"); return false }
                // Com toque: abre como aba nova (como num navegador) e leva você para ela. Se for anúncio,
                // ela se fecha sozinha quando tentar redirecionar; se não, feche em ⧉ > Fechar esta aba ou com Voltar.
                val nt = openTab(null, true, tab, WebView(this@BrowserActivity))
                (resultMsg.obj as WebView.WebViewTransport).webView = nt.web
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                tabs.firstOrNull { it.web === window }?.let { ui.post { closeTab(it) } }
            }

            override fun onReceivedTitle(v: WebView, title: String?) {
                tab.title = title ?: ""
            }
        }

        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                if (adblock && isAd(u)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                kindOf(u)?.let { addMedia(tab, Media(u, it)) }
                return null
            }

            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val sc = r.url.scheme ?: return true
                if (sc != "http" && sc != "https" && sc != "about") return true
                val to = r.url.toString()
                if (adblock && isAd(to)) { blockNav(tab, "anúncio", to); return true }
                // Anúncio típico: a página se redireciona sozinha (sem toque) para outro site.
                if (r.isForMainFrame && !r.hasGesture() && !r.isRedirect) {
                    val from = tab.url.takeIf { it.startsWith("http") }?.let { try { URL(it).host } catch (e: Exception) { "" } } ?: ""
                    val dest = r.url.host ?: ""
                    if (from.isNotEmpty() && site(from) != site(dest)) { blockNav(tab, "redirecionamento", to); return true }
                }
                return false
            }

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                synchronized(tab.media) { tab.media.clear() }
                tab.blobSeen = false
                if (tab === cur) refreshSend()
            }

            override fun onPageFinished(v: WebView, url: String) {
                if (adblock) v.evaluateJavascript(hideAdsJs, null)
            }

            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) {
                tab.url = url
                if (tab === cur && !bar.hasFocus()) bar.setText(url)
                synchronized(tab.media) { tab.media.values.removeAll { it.kind == "youtube" } }
                YouTubeDial.videoId(url)?.let { addMedia(tab, Media(url, "youtube", it)) }
                if (tab === cur) refreshSend()
            }
        }
    }

    /** Navegação bloqueada: avisa e, se a aba só servia para isso (pop-up ou página vazia), fecha. */
    private fun blockNav(tab: Tab, what: String, url: String) {
        ui.post {
            countBlocked(what, url)
            val empty = tab.url.isEmpty() || tab.url == "about:blank"
            if (tab.popup || (empty && tabs.size > 1)) closeTab(tab)
            else if (empty && tab.web.canGoBack()) tab.web.goBack()
        }
    }

    /** Esconde espaços de anúncio comuns que sobram depois que a rede foi bloqueada. */
    private val hideAdsJs =
        "(function(){if(document.getElementById('__cl_ads'))return;var s=document.createElement('style');s.id='__cl_ads';" +
        "s.textContent=\"ins.adsbygoogle,[id^='google_ads'],[id^='div-gpt-ad'],iframe[src*='doubleclick.net']," +
        "iframe[src*='googlesyndication'],[class*='popunder'],[id*='popunder']{display:none!important}\";" +
        "(document.head||document.documentElement).appendChild(s)})()"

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

    private fun applyUa(w: WebView) {
        val st = w.settings
        st.userAgentString = if (desktop) desktopUa else null // null = padrão do aparelho
        st.useWideViewPort = desktop
        st.loadWithOverviewMode = desktop
    }

    private fun applyUserAgent() { tabs.forEach { applyUa(it.web) } }

    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        bar.clearFocus()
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

    private val adHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "imasdk.googleapis.com", "adsystem.com", "amazon-adsystem.com", "adnxs.com", "taboola.com",
        "outbrain.com", "popads.net", "popcash.net", "propellerads.com", "exoclick.com", "exosrv.com",
        "juicyads.com", "trafficjunky.com", "adsterra.com", "onclickads.net", "clickadu.com",
        "pubmatic.com", "rubiconproject.com", "openx.net", "criteo.com", "criteo.net", "adform.net",
        "smartadserver.com", "advertising.com", "mgid.com", "adskeeper.com", "revcontent.com",
        "zedo.com", "adcash.com", "hilltopads.net", "richads.com", "a-ads.com", "ad-maven.com",
        "admaven.com", "bidvertiser.com", "trafficstars.com", "tsyndicate.com", "yieldmo.com",
        "moatads.com", "adsrvr.org", "casalemedia.com", "33across.com", "sharethrough.com",
        "teads.tv", "lijit.com", "realsrv.com", "oclasrv.com", "pemsrv.com", "adspyglass.com",
        "ero-advertising.com", "popunder.net", "adexchangeclear.com", "clksite.com",
    )

    /** Compara por domínio (o próprio ou subdomínio), não por pedaço do texto. */
    private fun isAd(u: String): Boolean {
        val h = try { URL(u).host.lowercase() } catch (e: Exception) { return false }
        return adHosts.any { h == it || h.endsWith(".$it") }
    }

    private fun addMedia(m: Media) = addMedia(cur, m)

    private fun addMedia(tab: Tab, m: Media) {
        val added = synchronized(tab.media) {
            if (tab.media.containsKey(m.url) || tab.media.size >= 30) false else { tab.media[m.url] = m; true }
        }
        if (added && tab === cur) ui.post { refreshSend() }
    }

    /** A cada 2,5 s pergunta à página quais <video>/<audio> estão carregados (pega o que a rede não mostrou). */
    private val poll = object : Runnable {
        override fun run() {
            web.evaluateJavascript(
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
                                u.startsWith("blob:") -> blobSeen = true
                                u.startsWith("http") && !isAd(u) -> addMedia(Media(u, kindOf(u) ?: "video"))
                            }
                        }
                        if (blobSeen && synchronized(media) { media.isEmpty() }) {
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
        val list = synchronized(media) { media.values.toList() }.sortedBy { it.rank }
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
        val items = arrayOf(
            "Voltar", "Avançar", "Recarregar", "Nova aba", "Fechar esta aba", "Escolher a TV", "Controle remoto da TV",
            "Ajustes", "Log / mensagens", if (fullscreen) "Mostrar barra de endereço" else "Tela cheia (esconder barras)",
        )
        AlertDialog.Builder(this).setItems(items) { _, i ->
            when (i) {
                0 -> if (web.canGoBack()) web.goBack()
                1 -> if (web.canGoForward()) web.goForward()
                2 -> web.reload()
                3 -> openTab(homeUrl(), false, cur)
                4 -> closeTab(cur)
                5 -> pickTv()
                6 -> startActivity(Intent(this, RemoteActivity::class.java))
                7 -> settingsDialog()
                8 -> showLog()
                9 -> {
                    fullscreen = !fullscreen
                    top.visibility = if (fullscreen) View.GONE else View.VISIBLE
                    status.visibility = if (fullscreen) View.GONE else View.VISIBLE
                }
            }
        }.show()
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
        if (t == null) { say("Escolha a TV primeiro (botão TV)."); return }
        // O que o site pediu (a TV não manda isso; quem converte manda no lugar dela).
        val job = Job(
            t, m, (prefs.getString("pcAddr", "") ?: "").trim(),
            web.url, CookieManager.getInstance().getCookie(m.url), web.settings.userAgentString
        )
        val mode = convMode()
        // Para o vídeo no celular, para não tocar nos dois lugares.
        web.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){v.pause()})", null)
        if (m.kind == "youtube") {
            bg {
                say("Abrindo o YouTube na TV...")
                say(YouTubeDial.launch(t, m.id!!) + " Pode fechar o app.")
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
                say("Verificando o que há dentro do vídeo...")
                val hd = HashMap<String, String>()
                job.ref?.let { hd["Referer"] = it }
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
                say("$reason Convertendo...")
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
        say("Enviando para ${job.t.name}...")
        try {
            Dlna.play(job.t, job.m.url)
        } catch (e: Exception) {
            if (e.message?.contains("não respondeu") == true) {
                say(e.message ?: "A TV não respondeu.")
                return
            }
            // Ex.: erro 716 da Samsung antiga: não alcança o link (https, link longo, site que exige cabeçalhos).
            // O celular busca o arquivo e entrega à TV em http simples.
            say("${e.message}. Repassando em http pelo celular...")
            passthrough(job, mode)
            return
        }
        val s = watch(job.t, 5)
        val refused = s == "STOPPED" || s == "NO_MEDIA_PRESENT"
        when {
            s == "PLAYING" -> { say("A TV está tocando. Pode fechar o app."); openRemote() }
            refused && mode == 3 -> {
                say("A TV não aceitou este vídeo. Convertendo...")
                convert(job)
            }
            refused && mode == 1 -> ui.post {
                askConvert(job, "A TV recebeu o vídeo, mas não conseguiu tocar (formato não aceito, ou o site exige cookie/Referer).", false)
            }
            refused -> say("A TV não tocou: formato não aceito, ou o site exige cookie/Referer. Ative a conversão nos Ajustes.")
            else -> say("Enviado (estado da TV: $s). Pode fechar o app.")
        }
    }

    /** O celular busca o arquivo original e entrega à TV por http simples, sem converter. */
    private fun passthrough(job: Job, mode: Int) {
        val m = job.m
        val ext = if (m.kind in setOf("mp4", "mov", "mkv", "webm", "mp3", "m4a", "aac", "ogg", "flac", "wav")) m.kind else "mp4"
        val mime = mimeGuess(m) ?: Dlna.mimeOf(m.url)
        try {
            RelayService.start(this, job.t, m.url, "proxy", job.ref, job.cookie, job.ua, mime, ext)
        } catch (e: Exception) {
            throw Exception("O Android não deixou iniciar o serviço (deixe o app aberto até a TV tocar): ${e.message}")
        }
        val s = watch(job.t, 10)
        val refused = s == "STOPPED" || s == "NO_MEDIA_PRESENT"
        when {
            s == "PLAYING" -> { say("A TV está tocando (repassado pelo celular). Pode fechar o app; fica uma notificação com 'Parar'."); openRemote() }
            refused && mode == 3 -> { say("A TV não tocou. Convertendo..."); convert(job) }
            refused && mode == 1 -> ui.post {
                askConvert(job, "A TV recebeu o vídeo em http, mas não conseguiu tocar.", false)
            }
            refused -> say("A TV não tocou mesmo em http: o formato deve ser o problema. Ative a conversão nos Ajustes.")
        }
    }

    /** Sem PC configurado o celular converte sozinho (RelayService); com PC, o PC faz o trabalho pesado. */
    private fun convert(j: Job) {
        if (j.pc.isNotEmpty()) viaPc(j.t, j.m, j.pc, j.ref, j.cookie, j.ua) else viaPhone(j.t, j.m, j.ref, j.cookie, j.ua)
    }

    private fun viaPhone(t: Tv, m: Media, ref: String?, cookie: String?, ua: String?) {
        if (m.kind == "mpd") throw Exception("DASH (.mpd) só dá para converter no PC. Configure o PC nos Ajustes.")
        say("Convertendo no celular...")
        val kind = if (m.kind == "m3u8") "hls" else "transcode"
        try {
            RelayService.start(this, t, m.url, kind, ref, cookie, ua)
        } catch (e: Exception) {
            throw Exception("O Android não deixou iniciar o serviço (deixe o app aberto até a TV tocar): ${e.message}")
        }
        val s = watch(t, 12)
        if (s == "PLAYING") { say("A TV está tocando (convertido no celular). Pode fechar o app; fica uma notificação com 'Parar'."); openRemote() }
    }

    /** O PC baixa, converte para H.264+AAC em MPEG-TS e serve; a TV toca esse endereço. */
    private fun viaPc(t: Tv, m: Media, pc: String, ref: String?, cookie: String?, ua: String?) {
        say("Pedindo ao PC para converter...")
        val stream = Converter.prepare(pc, m.url, ref, cookie, ua)
        Dlna.play(t, stream, "video/mp2t", "00")
        val s = watch(t, 8)
        say(
            if (s == "PLAYING") "A TV está tocando (convertido no PC). Pode fechar o app, mas deixe o PC ligado com o conversor aberto."
            else "Enviado pelo PC (estado da TV: $s). Se não tocar, veja a janela do conversor no PC."
        )
        if (s == "PLAYING") openRemote()
    }

    /** Confere por alguns segundos se a TV realmente começou. Devolve o último estado (ou PLAYING). */
    private fun watch(t: Tv, tries: Int): String {
        var s = "?"
        repeat(tries) {
            Thread.sleep(2000)
            s = try { Dlna.state(t) } catch (e: Exception) { "?" }
            if (s == "PLAYING") return s
        }
        return s
    }

    // ---------- TV ----------
    private fun pickTv() = bg {
        say("Procurando TVs...")
        val list = Dlna.discover(this)
        if (list.isEmpty()) {
            say("Nenhuma TV achada. Na tela inicial dá para digitar o IP.")
            return@bg
        }
        if (list.size == 1) { choose(list[0]); return@bg }
        ui.post {
            AlertDialog.Builder(this)
                .setTitle("Escolha a TV")
                .setItems(list.map { "${it.name} (${it.ip})" }.toTypedArray()) { _, i -> choose(list[i]) }
                .show()
        }
    }

    private fun choose(t: Tv) {
        tv = t
        prefs.edit().putString("tv", t.toJson()).apply()
        say(tvText())
        sink = emptySet()
        ui.post { refreshSend() }
        bg { fetchSink(t) }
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
        say(tvText() + if (s.isEmpty()) " — não consegui ler os formatos dela." else " — aceita ${s.size} formatos.")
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
            try { block() } catch (e: Exception) { say("Erro: ${e.message}") }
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
