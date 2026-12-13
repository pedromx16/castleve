package com.castleve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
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
    private lateinit var web: WebView
    private lateinit var bar: EditText
    private lateinit var status: TextView
    private lateinit var sendBtn: Button
    private val prefs by lazy { getSharedPreferences("cast", MODE_PRIVATE) }
    private val proxy = LocalProxy()
    private val media = LinkedHashMap<String, Media>()
    private var tv: Tv? = null
    private var blobSeen = false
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
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(small("Ir") { go(bar.text.toString()) })

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(small("Voltar", 1f) { if (web.canGoBack()) web.goBack() })
        row2.addView(small("Recarregar", 1f) { web.reload() })
        row2.addView(small("TV", 1f) { pickTv() })
        row2.addView(small("Ajustes", 1f) { settingsDialog() })

        status = TextView(this).apply { textSize = 12f }
        web = WebView(this)
        sendBtn = Button(this).apply { setOnClickListener { sendClicked() } }

        root.addView(row1)
        root.addView(row2)
        root.addView(status)
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(sendBtn)
        setContentView(root)

        setupWeb()
        refreshSend()
        say(tvText())

        val start = intent?.dataString
        applyNetwork { if (start != null) go(start) else web.loadUrl(homeUrl()) }
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        tv = Tv.fromJson(prefs.getString("tv", null))
        say(tvText())
        ui.postDelayed(poll, 2500)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
        web.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        Dlna.proxy = null
        if (supportsProxy()) {
            try { ProxyController.getInstance().clearProxyOverride(Executor { it.run() }, Runnable { }) } catch (e: Exception) { }
        }
        proxy.stop()
        web.destroy()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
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
        box.addView(desk)
        box.addView(ads)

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
                    .apply()
                loadSettings()
                applyUserAgent()
                applyNetwork { web.reload() }
                say("Ajustes salvos. DNS: ${p.label}")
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
    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.setSupportMultipleWindows(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        applyUserAgent()

        web.setDownloadListener { url, _, _, mime, _ ->
            // Link direto de vídeo que o WebView quis baixar: vira item da lista.
            val k = kindOf(url) ?: if (mime?.startsWith("video/") == true) "video" else null
            if (k != null) addMedia(Media(url, k))
            say("Link de arquivo capturado. Veja 'Enviar para a TV'.")
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                if (adblock && isAd(u)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                kindOf(u)?.let { addMedia(Media(u, it)) }
                return null
            }

            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val sc = r.url.scheme ?: return true
                return sc != "http" && sc != "https" && sc != "about"
            }

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                synchronized(media) { media.clear() }
                blobSeen = false
                refreshSend()
            }

            override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) {
                if (!bar.hasFocus()) bar.setText(url)
                synchronized(media) { media.values.removeAll { it.kind == "youtube" } }
                YouTubeDial.videoId(url)?.let { addMedia(Media(url, "youtube", it)) }
                refreshSend()
            }
        }
    }

    private val desktopUa =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun applyUserAgent() {
        val s = web.settings
        s.userAgentString = if (desktop) desktopUa else null // null = padrão do aparelho
        s.useWideViewPort = desktop
        s.loadWithOverviewMode = desktop
    }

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
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google",
        "imasdk.googleapis.com", "adsystem.com", "adnxs.com", "taboola.com", "outbrain.com",
        "popads", "popcash", "propellerads", "exoclick", "juicyads", "trafficjunky", "adsterra",
        "onclickads", "clickadu", "ad.doubleclick", "pubmatic.com", "rubiconproject.com",
    )

    private fun isAd(u: String): Boolean {
        val h = try { URL(u).host.lowercase() } catch (e: Exception) { return false }
        return adHosts.any { h.contains(it) }
    }

    private fun addMedia(m: Media) {
        val added = synchronized(media) {
            if (media.containsKey(m.url) || media.size >= 30) false else { media[m.url] = m; true }
        }
        if (added) ui.post { refreshSend() }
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
    private fun refreshSend() {
        val n = synchronized(media) { media.size }
        sendBtn.text = if (n == 0) "Enviar para a TV (nenhum vídeo detectado)" else "Enviar para a TV ($n)"
    }

    private fun label(m: Media): String {
        if (m.kind == "youtube") return "YouTube • abre o app da TV (${m.id})"
        val u = try { URL(m.url) } catch (e: Exception) { return m.url }
        val name = u.path.substringAfterLast('/').take(40)
        return "${m.kind.uppercase()} • ${u.host} / $name${m.warn}"
    }

    private fun sendClicked() {
        val list = synchronized(media) { media.values.toList() }.sortedBy { it.rank }
        when {
            list.isEmpty() -> say("Nenhum vídeo detectado. Abra a página e toque em play no vídeo; ele aparece aqui.")
            list.size == 1 -> send(list[0])
            else -> AlertDialog.Builder(this)
                .setTitle("Qual enviar?")
                .setItems(list.map { label(it) }.toTypedArray()) { _, i -> send(list[i]) }
                .show()
        }
    }

    private fun send(m: Media) {
        val t = tv
        if (t == null) { say("Escolha a TV primeiro (botão TV)."); return }
        // Para o vídeo no celular, para não tocar nos dois lugares.
        web.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){v.pause()})", null)
        bg {
            if (m.kind == "youtube") {
                say("Abrindo o YouTube na TV...")
                say(YouTubeDial.launch(t, m.id!!) + " Pode fechar o app.")
            } else {
                say("Enviando para ${t.name}...")
                Dlna.play(t, m.url)
                watch(t)
            }
        }
    }

    /** Confere por alguns segundos se a TV realmente começou; assim o erro não passa em silêncio. */
    private fun watch(t: Tv) {
        var s = "?"
        repeat(5) {
            Thread.sleep(2000)
            s = try { Dlna.state(t) } catch (e: Exception) { "?" }
            if (s == "PLAYING") { say("A TV está tocando. Pode fechar o app."); return }
        }
        when (s) {
            "STOPPED", "NO_MEDIA_PRESENT" ->
                say("A TV não tocou: formato não aceito, ou o site exige cookie/Referer que a TV não envia. Tente outro item da lista.")
            else -> say("Enviado (estado da TV: $s). Pode fechar o app.")
        }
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
    }

    private fun tvText() = tv?.let { "TV: ${it.name} (${it.ip})" } ?: "Nenhuma TV escolhida."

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
