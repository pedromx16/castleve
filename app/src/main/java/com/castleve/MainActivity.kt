package com.castleve

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var linkBox: EditText
    private lateinit var ipBox: EditText
    private var tv: Tv? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tv = Tv.fromJson(getSharedPreferences("cast", MODE_PRIVATE).getString("tv", null))

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply { textSize = 16f }
        ipBox = EditText(this).apply { hint = "IP da TV (opcional), ex.: 192.168.0.20"; setSingleLine() }
        linkBox = EditText(this).apply { hint = "Link do vídeo"; setSingleLine() }

        root.addView(status)
        root.addView(button("Procurar TVs na rede") { findTvs(null) })
        root.addView(ipBox)
        root.addView(button("Usar este IP") { findTvs(ipBox.text.toString().trim()) })
        root.addView(linkBox)
        root.addView(button("Enviar link para a TV") { sendLink() })
        root.addView(button("Play") { act("Play") { Dlna.resume(it) } })
        root.addView(button("Pause") { act("Pause") { Dlna.pause(it) } })
        root.addView(button("Stop") { act("Stop") { Dlna.stop(it) } })
        root.addView(button("Estado da TV") { actSay { Dlna.state(it) } })
        root.addView(button("Espelhar a tela do celular") { startMirror() })
        root.addView(button("Parar espelhamento") {
            startService(Intent(this, MirrorService::class.java).setAction("STOP"))
        })
        setContentView(ScrollView(this).apply { addView(root) })

        // Compartilhar um link de outro app (navegador, YouTube...) abre aqui.
        if (intent?.action == Intent.ACTION_SEND) {
            val t = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            Regex("https?://\\S+").find(t)?.let { linkBox.setText(it.value) }
        }
        say(tv?.let { "TV: ${it.name} (${it.ip})" } ?: "Nenhuma TV escolhida.")
    }

    // ---------- helpers ----------
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun say(msg: String) { ui.post { status.text = msg } }

    private fun bg(block: () -> Unit) {
        thread {
            try { block() } catch (e: Exception) { say("Erro: ${e.message}") }
        }
    }

    private fun need(): Tv? {
        val t = tv
        if (t == null) say("Escolha uma TV primeiro.")
        return t
    }

    private fun act(name: String, f: (Tv) -> Unit) {
        val t = need() ?: return
        bg { f(t); say("$name: ok") }
    }

    private fun actSay(f: (Tv) -> String) {
        val t = need() ?: return
        bg { say("Estado: " + f(t)) }
    }

    private fun choose(t: Tv) {
        tv = t
        getSharedPreferences("cast", MODE_PRIVATE).edit().putString("tv", t.toJson()).apply()
        say("TV: ${t.name} (${t.ip})")
    }

    // ---------- TV ----------
    private fun findTvs(ip: String?) = bg {
        say("Procurando...")
        val ipOk = if (ip.isNullOrEmpty()) null else ip
        val list = Dlna.discover(this, ipOk)
        if (list.isEmpty()) {
            say("Nenhuma TV encontrada. Celular e TV estão no mesmo Wi-Fi?")
            return@bg
        }
        if (ipOk != null || list.size == 1) {
            choose(list[0])
            return@bg
        }
        ui.post {
            AlertDialog.Builder(this)
                .setTitle("Escolha a TV")
                .setItems(list.map { "${it.name} (${it.ip})" }.toTypedArray()) { _, i -> choose(list[i]) }
                .show()
        }
    }

    // ---------- link ----------
    private val direto = Regex("\\.(mp4|m3u8|webm|mkv|mp3)(\\?|$)", RegexOption.IGNORE_CASE)

    private fun sendLink() {
        val t = need() ?: return
        val link = linkBox.text.toString().trim()
        if (link.isEmpty()) { say("Cole um link."); return }
        bg {
            say("Procurando o vídeo...")
            val url = if (direto.containsMatchIn(link)) link else sniff(link)
            if (url == null) {
                say("Não achei um vídeo nessa página. (Links do YouTube precisam do extrator, ainda não incluído.)")
                return@bg
            }
            Dlna.play(t, url)
            say("Enviado (${Dlna.mimeOf(url)}). Pode fechar o app.")
        }
    }

    /** Abre a página num WebView invisível e pega o primeiro .mp4/.m3u8 que ela pedir. */
    private fun sniff(page: String): String? {
        val found = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        var web: WebView? = null
        ui.post {
            val w = WebView(this)
            web = w
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.mediaPlaybackRequiresUserGesture = false
            w.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                    val u = r.url.toString()
                    if (direto.containsMatchIn(u) && !isAd(u) && found.compareAndSet(null, u)) latch.countDown()
                    return null
                }
            }
            w.loadUrl(page)
        }
        latch.await(25, TimeUnit.SECONDS)
        ui.post { web?.destroy() }
        return found.get()
    }

    private fun isAd(u: String): Boolean {
        val s = u.lowercase()
        return listOf("doubleclick", "googlesyndication", "adservice", "imasdk", "/ads/", "adsystem", "adnxs")
            .any { s.contains(it) }
    }

    // ---------- espelhamento ----------
    private fun startMirror() {
        if (need() == null) return
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val t = tv
        if (requestCode == 1 && resultCode == RESULT_OK && data != null && t != null) {
            val i = Intent(this, MirrorService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("tv", t.toJson())
            startForegroundService(i)
            say("Espelhando... a TV deve mostrar a tela em alguns segundos.")
        }
    }
}
