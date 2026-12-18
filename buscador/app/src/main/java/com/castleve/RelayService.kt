package com.castleve

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Relé no celular, sem PC: segura o vídeo para a TV mesmo com o app fechado (fica uma notificação com "Parar").
 *  - m3u8: repassa os pedaços TS da lista (HlsRelay), com os cabeçalhos do site;
 *  - outros formatos: converte para H.264 + AAC com os codificadores do celular (Transcoder).
 * A TV busca http://IP-DO-CELULAR:8766/relay.ts e este serviço produz o fluxo na hora.
 */
class RelayService : Service() {
    companion object {
        const val PORT = 8766

        fun start(ctx: Context, tv: Tv, url: String, kind: String, referer: String?, cookie: String?, ua: String?, mime: String = "", ext: String = "mp4", origin: String? = null) {
            val i = Intent(ctx, RelayService::class.java)
                .putExtra("tv", tv.toJson())
                .putExtra("url", url)
                .putExtra("kind", kind)
                .putExtra("ref", referer ?: "")
                .putExtra("origin", origin ?: "")
                .putExtra("cookie", cookie ?: "")
                .putExtra("ua", ua ?: "")
                .putExtra("mime", mime)
                .putExtra("ext", ext)
            ctx.startForegroundService(i)
        }
    }

    @Volatile private var running = false
    @Volatile private var everConnected = false
    @Volatile private var finished = false
    /** Número do último pedaço HLS entregue: uma conexão nova continua dali, não do começo. */
    @Volatile private var hlsLast = -1L
    private var dnsProxy: LocalProxy? = null
    @Volatile private var lastNote = ""

    private fun note(m: String) {
        lastNote = m
        Bus.say(m)
    }
    private val gen = AtomicInteger(0)
    private var server: ServerSocket? = null
    private val socks = CopyOnWriteArrayList<Socket>()
    private var tv: Tv? = null
    private var url = ""
    private var kind = "transcode"
    private var mime = ""
    private var ext = "mp4"
    private var headers: Map<String, String> = emptyMap()
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Bus.loadBoost(this)
        if (intent == null || intent.action == "STOP") {
            startFg() // exigido pelo Android mesmo para parar logo em seguida
            stopAll()
            return START_NOT_STICKY
        }
        if (running) cleanup(stopTv = false) // um novo pedido substitui o anterior
        // DNS escolhido nos Ajustes (vale mesmo se o app foi reaberto só pelo serviço) e proxy com DNS seguro de reserva.
        getSharedPreferences("cast", MODE_PRIVATE).let {
            DnsResolver.providerId = it.getString("dns", "system") ?: "system"
            DnsResolver.custom = it.getString("dnsCustom", "") ?: ""
        }
        SafeNet.reset()
        try {
            val lp = dnsProxy ?: LocalProxy().also { dnsProxy = it }
            SafeNet.proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", lp.start()))
        } catch (e: Exception) {
            SafeNet.proxy = null
        }
        tv = Tv.fromJson(intent.getStringExtra("tv"))
        url = intent.getStringExtra("url") ?: ""
        kind = intent.getStringExtra("kind") ?: "transcode"
        mime = intent.getStringExtra("mime") ?: ""
        ext = intent.getStringExtra("ext")?.takeIf { it.isNotEmpty() } ?: "mp4"
        val h = LinkedHashMap<String, String>()
        val refer = intent.getStringExtra("ref")?.takeIf { it.isNotEmpty() }
        refer?.let { h["Referer"] = it }
        // Origin: o que o navegador mandou; se não houver, o endereço do site do Referer (os CDNs costumam conferir).
        (intent.getStringExtra("origin")?.takeIf { it.isNotEmpty() }
            ?: refer?.let { r -> try { java.net.URL(r).let { u -> "${u.protocol}://${u.authority}" } } catch (e: Exception) { null } })
            ?.let { h["Origin"] = it }
        intent.getStringExtra("cookie")?.takeIf { it.isNotEmpty() }?.let { h["Cookie"] = it }
        h["User-Agent"] = intent.getStringExtra("ua")?.takeIf { it.isNotEmpty() }
            ?: "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        headers = h
        startFg()
        running = true
        everConnected = false
        finished = false
        hlsLast = -1L // um vídeo novo começa do primeiro pedaço, não de onde o anterior parou
        thread {
            try {
                begin()
            } catch (e: Exception) {
                Log.e("Relay", "falhou", e)
                Bus.say("Erro: ${e.message}")
                stopAll()
            }
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("relay", "Envio para a TV", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RelayService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, "relay")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(if (kind == "transcode") "Convertendo o vídeo para a TV" else "Repassando o vídeo para a TV")
            .addAction(android.R.drawable.ic_media_pause, "Parar", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(2, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun begin() {
        val t = tv ?: throw Exception("TV não escolhida")
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "castleve:relay").apply { acquire(4 * 3600 * 1000L) }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "castleve:relay").apply { acquire() }

        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT))
        server = s
        thread { acceptLoop(s) }

        val ip = phoneIp()
        val mine = if (kind == "proxy") "http://$ip:$PORT/relay.$ext" else "http://$ip:$PORT/relay.ts"
        try {
            if (kind == "proxy") {
                // Arquivo repassado como está, em http simples e com suporte a pedaços (op 01).
                Dlna.play(t, mine, mime.ifEmpty { Dlna.mimeOf("x.$ext") }, "01")
            } else {
                Dlna.play(t, mine, "video/mp2t", "00")
            }
        } catch (e: Exception) {
            val dica = if (e.message?.contains("716") == true) " Confira se celular e TV estão no mesmo Wi-Fi e se o roteador não isola os aparelhos." else ""
            throw Exception("${e.message} (endereço enviado: $mine).$dica")
        }
        Bus.say("A TV aceitou o fluxo. Aguarde alguns segundos.")
        monitor(t)
    }

    /** Fecha o serviço quando a TV desiste, o vídeo termina ou ela nunca busca o fluxo. */
    private fun monitor(t: Tv) {
        val t0 = System.currentTimeMillis()
        var bad = 0
        var finishedAt = 0L
        while (running) {
            try { Thread.sleep(3000) } catch (e: InterruptedException) { return }
            if (!running) return
            val st = try { Dlna.state(t) } catch (e: Exception) { "?" }
            val stopped = st == "STOPPED" || st == "NO_MEDIA_PRESENT"
            // A Samsung antiga às vezes diz STOPPED mesmo tocando. Só desisto se, além disso, a TV
            // não mantém nenhuma conexão aberta comigo por ~30 s (conexão aberta = ainda está lendo).
            bad = if (everConnected && stopped && socks.isEmpty()) bad + 1 else 0
            if (finished && finishedAt == 0L) finishedAt = System.currentTimeMillis()
            when {
                !everConnected && System.currentTimeMillis() - t0 > 40000 -> {
                    Bus.say("A TV não buscou o vídeo em 40 s. Confira se celular e TV estão no mesmo Wi-Fi.")
                    stopAll(); return
                }
                bad >= 10 -> {
                    Bus.say("A TV parou de tocar (estado: $st)." + if (lastNote.isNotEmpty()) " Último aviso: $lastNote" else "")
                    stopAll(stopTv = false); return
                }
                finished && System.currentTimeMillis() - finishedAt > 90000 -> {
                    stopAll(); return
                }
            }
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running && !s.isClosed) {
            try {
                val c = s.accept()
                socks.add(c)
                thread { handle(c) }
            } catch (e: Exception) {
                break
            }
        }
    }

    private fun handle(c: Socket) {
        try {
            c.tcpNoDelay = true
            val r = BufferedReader(InputStreamReader(c.getInputStream()))
            val first = r.readLine() ?: return
            var range: String? = null
            while (true) {
                val l = r.readLine() ?: break
                if (l.isEmpty()) break
                if (l.startsWith("Range:", ignoreCase = true)) range = l.substringAfter(':').trim()
            }
            val head = first.startsWith("HEAD")
            Bus.log("TV pediu: ${first.take(60)}  Range=${range ?: "-"}")
            val o = c.getOutputStream()
            // Só GET/HEAD são pedidos de vídeo. Qualquer outra coisa (ex.: "AUTH", sondagem de rede) é recusada
            // SEM mexer no vídeo que já está tocando: antes, um pedido assim derrubava a transmissão.
            val method = first.substringBefore(' ').uppercase()
            if (method != "GET" && method != "HEAD") {
                Bus.log("Ignorei um pedido que não é de vídeo: ${first.take(40)}")
                try {
                    o.write("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    o.flush()
                } catch (e: Exception) { }
                return
            }
            if (kind == "proxy") {
                everConnected = true
                try {
                    Passthrough.serve(url, headers, mime, head, range, o, { running }, { note(it) }, { Bus.log(it) })
                } catch (e: Exception) {
                    if (running) Bus.say("Repasse parou: ${e.message ?: e.javaClass.simpleName}")
                }
                return
            }
            o.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\nCache-Control: no-cache\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n\r\n")
                    .toByteArray()
            )
            o.flush()
            if (head) return
            if (kind == "hls" && finished) return // já mandei o vídeo inteiro: nada mais a enviar

            val my = gen.incrementAndGet() // uma nova conexão da TV substitui a anterior
            everConnected = true
            val alive = { running && gen.get() == my }
            val say = { m: String -> if (alive()) Bus.say(m) }
            try {
                if (kind == "hls") {
                    // Se a TV reconectou no meio do vídeo, volta 1 pedaço (sobreposição pequena) e segue dali.
                    val from = if (hlsLast >= 0) hlsLast - 2 else -1L
                    HlsRelay(
                        url, headers, o, alive, say, startAfter = from, onSeq = { hlsLast = it },
                        audioBoost = { Bus.boost }, autoLevel = { Bus.auto }, boostCodec = { AacBoostCodec { Bus.auto } }
                    ).run()
                }
                else Transcoder(url, headers, o, alive, say).run()
                if (alive()) {
                    finished = true
                    Bus.say("O vídeo foi todo enviado; a TV toca o que falta.")
                }
            } catch (e: Exception) {
                if (alive()) {
                    Log.e("Relay", "pipeline", e)
                    Bus.say("Parou: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } catch (e: Exception) {
            // a TV fechou a conexão
        } finally {
            socks.remove(c)
            try { c.close() } catch (e: Exception) { }
        }
    }

    @Suppress("DEPRECATION")
    private fun phoneIp(): String {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ip = wm.connectionInfo.ipAddress
        if (ip == 0) throw Exception("Sem Wi-Fi")
        return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
    }

    private fun cleanup(stopTv: Boolean) {
        val was = running
        running = false
        // (o proxy de DNS fica ligado entre um vídeo e outro; é fechado em onDestroy)
        gen.incrementAndGet()
        try { server?.close() } catch (e: Exception) { }
        socks.forEach { try { it.close() } catch (e: Exception) { } }
        socks.clear()
        try { wake?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        try { wifi?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        val t = tv
        if (was && stopTv && t != null) thread { try { Dlna.stop(t) } catch (e: Exception) { } }
    }

    private fun stopAll(stopTv: Boolean = true) {
        cleanup(stopTv = stopTv)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try { dnsProxy?.stop() } catch (e: Exception) { }
        SafeNet.proxy = null
        cleanup(stopTv = false)
        super.onDestroy()
    }
}
